package com.jossephus.chuchu.service.forward

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

/**
 * Listens on the phone's loopback interface and carries each accepted TCP
 * connection over its own channel to [remoteHost]:[remotePort] on the server,
 * like `ssh -L`.
 *
 * The constructor connects and probes the remote port, so a server that is not
 * running fails here with a message instead of as an opaque browser error.
 * Afterwards a single daemon thread owns the transport and every socket:
 * libssh2 must not be entered from two threads at once.
 */
class LocalPortForward(
    val remoteHost: String,
    val remotePort: Int,
    preferredLocalPort: Int,
    private val connectTransport: () -> ForwardTransport,
    threadName: String = "port-forward",
) : Closeable {
    private companion object {
        const val BUFFER_SIZE = 32 * 1024

        /** Poll interval while connections exist and traffic just stopped. */
        const val ACTIVE_WAIT_MS = 5

        /**
         * Sleep once connections sat idle for a while (browser keep-alive).
         * Local sockets wake it at once; only server-initiated data, such as
         * a dev server's live-reload push, waits up to this long.
         */
        const val IDLE_WAIT_MS = 50L

        /** Longer sleep once nothing moved for about 5 s, so held-open sockets cost almost nothing. */
        const val DORMANT_WAIT_MS = 250L

        /** Idle passes before [DORMANT_WAIT_MS]: 0.5 s active plus 100 x [IDLE_WAIT_MS]. */
        const val IDLE_PASSES_BEFORE_DORMANT = 200

        /** Idle passes (about 0.5 s at [ACTIVE_WAIT_MS]) before backing off. */
        const val IDLE_PASSES_BEFORE_BACKOFF = 100

        /**
         * Wake-up period with no connections, so the SSH keepalive still goes
         * out and a dead connection is noticed before the next request.
         */
        const val NO_CONNECTION_WAKE_MS = 10_000L

        val IPV4_LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val IPV6_LOOPBACK: InetAddress =
            InetAddress.getByAddress(ByteArray(16).also { it[15] = 1 })
    }

    private class Connection(val socket: SocketChannel, val channelId: Int) {
        /** Local bytes not yet accepted by the channel. */
        var upstream: ByteArray? = null
        /** Remote bytes not yet written to the local socket. */
        var downstream: ByteBuffer? = null
        var localEof = false
        var eofSent = false
        var remoteClosed = false
    }

    private enum class Pump { Idle, Progress, Done }

    /** Port the forward listens on; equals [remotePort] unless that was taken. */
    val localPort: Int

    @Volatile private var closed = false
    private val selector: Selector = Selector.open()
    private val servers: List<ServerSocketChannel>
    private var transport: ForwardTransport?
    private val connections = mutableListOf<Connection>()
    private val thread: Thread

    init {
        var opened: ForwardTransport? = null
        var bound: List<ServerSocketChannel> = emptyList()
        try {
            opened = connectTransport()
            opened.close(opened.open(remoteHost, remotePort))
            bound = bindLoopback(preferredLocalPort)
            for (server in bound) {
                server.configureBlocking(false)
                server.register(selector, SelectionKey.OP_ACCEPT)
            }
        } catch (e: Throwable) {
            bound.forEach { runCatching { it.close() } }
            opened?.let { runCatching { it.close() } }
            runCatching { selector.close() }
            throw e
        }
        transport = opened
        servers = bound
        localPort = bound.first().socket().localPort
        thread = Thread(::run, threadName).apply {
            isDaemon = true
            start()
        }
    }

    /** False once closed or after the pump thread stopped on an unexpected error. */
    val isAlive: Boolean
        get() = !closed && thread.isAlive

    override fun close() {
        if (closed) return
        closed = true
        selector.wakeup()
    }

    private fun bindLoopback(preferredPort: Int): List<ServerSocketChannel> {
        val v4 =
            (if (preferredPort > 0) bindOrNull(IPV4_LOOPBACK, preferredPort) else null)
                ?: bindOrNull(IPV4_LOOPBACK, 0)
                ?: throw IOException("Could not open a local port")
        // Browsers may resolve localhost to ::1 first; listen there too when
        // the same port is free, but IPv4 alone is enough to work.
        val v6 = bindOrNull(IPV6_LOOPBACK, v4.socket().localPort)
        return listOfNotNull(v4, v6)
    }

    private fun bindOrNull(address: InetAddress, port: Int): ServerSocketChannel? {
        val channel = ServerSocketChannel.open()
        return try {
            channel.bind(InetSocketAddress(address, port))
            channel
        } catch (_: IOException) {
            channel.close()
            null
        }
    }

    private fun run() {
        val readBuffer = ByteBuffer.allocate(BUFFER_SIZE)
        var idlePasses = 0
        try {
            while (!closed) {
                var progressed = acceptPending()
                val iterator = connections.iterator()
                while (iterator.hasNext()) {
                    val connection = iterator.next()
                    val result =
                        try {
                            pump(connection, readBuffer)
                        } catch (_: IOException) {
                            Pump.Done
                        } catch (_: IllegalStateException) {
                            Pump.Done
                        }
                    if (result == Pump.Done) {
                        finish(connection)
                        iterator.remove()
                    }
                    if (result != Pump.Idle) progressed = true
                }
                if (progressed) {
                    idlePasses = 0
                    continue
                }
                idlePasses += 1
                waitForWork(idlePasses)
            }
        } finally {
            connections.forEach { finish(it) }
            connections.clear()
            transport?.let { runCatching { it.close() } }
            transport = null
            servers.forEach { runCatching { it.close() } }
            runCatching { selector.close() }
        }
    }

    private fun waitForWork(idlePasses: Int) {
        val current = transport
        if (connections.isEmpty()) {
            // Only a new local connection can need work: sleep on accept.
            selector.select(NO_CONNECTION_WAKE_MS)
            selector.selectedKeys().clear()
            if (current != null && !current.await(0)) dropTransport()
            return
        }
        if (idlePasses <= IDLE_PASSES_BEFORE_BACKOFF) {
            // Mid-exchange: replies arrive on the SSH socket, so wait there
            // with a short timeout that also catches local data soon.
            if (current == null || !current.await(ACTIVE_WAIT_MS)) dropTransport()
            return
        }
        // Long idle: sleep on the local sockets, then check SSH without
        // blocking. A socket left readable while its channel window is full
        // wakes select at once; the short SSH wait then bounds the spin.
        val sleepMs = if (idlePasses > IDLE_PASSES_BEFORE_DORMANT) DORMANT_WAIT_MS else IDLE_WAIT_MS
        val ready = selector.select(sleepMs)
        selector.selectedKeys().clear()
        if (current == null || !current.await(if (ready > 0) ACTIVE_WAIT_MS else 0)) dropTransport()
    }

    /** The SSH connection died: its channels are gone, so close their sockets too. */
    private fun dropTransport() {
        connections.forEach { runCatching { it.socket.close() } }
        connections.clear()
        transport?.let { runCatching { it.close() } }
        transport = null
    }

    private fun acceptPending(): Boolean {
        var accepted = false
        for (server in servers) {
            while (!closed) {
                val socket = server.accept() ?: break
                accepted = true
                val channelId = openChannel()
                if (channelId == null) {
                    // Nothing to talk to: closing makes the browser report a
                    // connection error instead of hanging.
                    runCatching { socket.close() }
                    continue
                }
                socket.configureBlocking(false)
                socket.socket().tcpNoDelay = true
                socket.register(selector, SelectionKey.OP_READ)
                connections += Connection(socket, channelId)
            }
        }
        return accepted
    }

    /** Opens a channel, reconnecting once when the SSH connection itself went away. */
    private fun openChannel(): Int? {
        repeat(2) {
            val current =
                transport
                    ?: runCatching { connectTransport() }.getOrNull()?.also { transport = it }
                    ?: return null
            try {
                return current.open(remoteHost, remotePort)
            } catch (_: Exception) {
                // A live connection means the server refused (nothing listening).
                if (current.await(0)) return null
                dropTransport()
            }
        }
        return null
    }

    private fun pump(connection: Connection, readBuffer: ByteBuffer): Pump {
        val channel = transport ?: return Pump.Done
        val id = connection.channelId
        var progressed = false

        if (connection.upstream == null && !connection.localEof) {
            readBuffer.clear()
            val read = connection.socket.read(readBuffer)
            if (read < 0) {
                connection.localEof = true
                // A socket at EOF stays readable forever; stop selecting on it
                // so an idle wait does not wake on it every time.
                connection.socket.keyFor(selector)?.interestOps(0)
                progressed = true
            } else if (read > 0) {
                connection.upstream = readBuffer.array().copyOf(read)
                progressed = true
            }
        }
        connection.upstream?.let { pending ->
            val written = channel.write(id, pending)
            if (written > 0) {
                connection.upstream =
                    if (written >= pending.size) null else pending.copyOfRange(written, pending.size)
                progressed = true
            }
        }
        if (connection.localEof && connection.upstream == null && !connection.eofSent) {
            channel.sendEof(id)
            connection.eofSent = true
        }

        if (connection.downstream == null && !connection.remoteClosed) {
            val data = channel.read(id, BUFFER_SIZE)
            if (data == null) {
                connection.remoteClosed = true
                progressed = true
            } else if (data.isNotEmpty()) {
                connection.downstream = ByteBuffer.wrap(data)
                progressed = true
            }
        }
        connection.downstream?.let { pending ->
            if (connection.socket.write(pending) > 0) progressed = true
            if (!pending.hasRemaining()) connection.downstream = null
        }

        if (connection.remoteClosed && connection.downstream == null) return Pump.Done
        return if (progressed) Pump.Progress else Pump.Idle
    }

    private fun finish(connection: Connection) {
        runCatching { connection.socket.close() }
        transport?.let { current -> runCatching { current.close(connection.channelId) } }
    }
}
