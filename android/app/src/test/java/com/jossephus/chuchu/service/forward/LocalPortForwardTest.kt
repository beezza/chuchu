package com.jossephus.chuchu.service.forward

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LocalPortForwardTest {
    /** Remote side that upper-cases what it receives, like a tiny server behind sshd. */
    private class UppercaseTransport(private val refuse: Boolean = false) : ForwardTransport {
        private class Channel {
            val pending = ByteArrayOutputStream()
            var eof = false
        }

        private val channels = HashMap<Int, Channel>()
        private var nextId = 0
        @Volatile var alive = true
        val opened = AtomicInteger()
        val closedChannels = AtomicInteger()

        @Synchronized
        override fun open(host: String, port: Int): Int {
            check(alive) { "Forward open failed: socket disconnected" }
            if (refuse) throw IllegalStateException("Channel open failure (connect failed)")
            opened.incrementAndGet()
            return nextId++.also { channels[it] = Channel() }
        }

        @Synchronized
        override fun read(id: Int, maxBytes: Int): ByteArray? {
            val channel = channels[id] ?: return null
            if (channel.pending.size() > 0) {
                return channel.pending.toByteArray().also { channel.pending.reset() }
            }
            return if (channel.eof) null else ByteArray(0)
        }

        @Synchronized
        override fun write(id: Int, data: ByteArray): Int {
            val channel = checkNotNull(channels[id])
            channel.pending.write(String(data).uppercase().toByteArray())
            return data.size
        }

        @Synchronized
        override fun sendEof(id: Int) {
            channels[id]?.eof = true
        }

        @Synchronized
        override fun close(id: Int) {
            if (channels.remove(id) != null) closedChannels.incrementAndGet()
        }

        override fun await(timeoutMs: Int): Boolean {
            Thread.sleep(timeoutMs.coerceAtMost(5).toLong())
            return alive
        }

        override fun close() {
            alive = false
        }
    }

    private val forwards = mutableListOf<LocalPortForward>()

    @After
    fun tearDown() {
        forwards.forEach { it.close() }
    }

    private fun forward(
        preferredPort: Int = 0,
        connect: () -> ForwardTransport,
    ): LocalPortForward =
        LocalPortForward("localhost", 3000, preferredPort, connect).also { forwards += it }

    private fun connectLocal(port: Int): Socket =
        Socket(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port).apply { soTimeout = 5_000 }

    private fun Socket.exchange(text: String): String {
        getOutputStream().write(text.toByteArray())
        getOutputStream().flush()
        val buffer = ByteArray(text.length)
        var read = 0
        while (read < buffer.size) {
            val n = getInputStream().read(buffer, read, buffer.size - read)
            if (n < 0) break
            read += n
        }
        return String(buffer, 0, read)
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    @Test
    fun carriesDataBothWays() {
        val transport = UppercaseTransport()
        val forward = forward { transport }

        connectLocal(forward.localPort).use { socket ->
            assertEquals("HELLO", socket.exchange("hello"))
            assertEquals("AGAIN", socket.exchange("again"))
        }
    }

    @Test
    fun parallelConnectionsUseSeparateChannels() {
        val transport = UppercaseTransport()
        val forward = forward { transport }

        connectLocal(forward.localPort).use { first ->
            connectLocal(forward.localPort).use { second ->
                assertEquals("ONE", first.exchange("one"))
                assertEquals("TWO", second.exchange("two"))
            }
        }
        // One probe channel plus one per connection.
        assertEquals(3, transport.opened.get())
    }

    @Test
    fun localHalfCloseFinishesAfterRemoteReply() {
        val transport = UppercaseTransport()
        val forward = forward { transport }

        connectLocal(forward.localPort).use { socket ->
            socket.getOutputStream().write("bye".toByteArray())
            socket.shutdownOutput()
            val reply = socket.getInputStream().readBytes()
            assertEquals("BYE", String(reply))
        }
        val deadline = System.currentTimeMillis() + 2_000
        while (transport.closedChannels.get() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(2, transport.closedChannels.get())
    }

    @Test
    fun refusedRemotePortFailsBeforeListening() {
        val transport = UppercaseTransport(refuse = true)
        try {
            forward { transport }
            fail("Expected the probe to fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("connect failed"))
        }
        assertFalse(transport.alive)
    }

    @Test
    fun usesPreferredPortAndFallsBackWhenTaken() {
        val port = freePort()
        val first = forward(port) { UppercaseTransport() }
        assertEquals(port, first.localPort)

        val second = forward(port) { UppercaseTransport() }
        assertNotEquals(port, second.localPort)
        connectLocal(second.localPort).use { assertEquals("OK", it.exchange("ok")) }
    }

    @Test
    fun reconnectsAfterSshConnectionDies() {
        val connects = AtomicInteger()
        var current = UppercaseTransport()
        val forward = forward {
            connects.incrementAndGet()
            UppercaseTransport().also { current = it }
        }
        connectLocal(forward.localPort).use { assertEquals("A", it.exchange("a")) }

        current.alive = false
        Thread.sleep(50)
        connectLocal(forward.localPort).use { assertEquals("B", it.exchange("b")) }
        assertEquals(2, connects.get())
    }

    @Test
    fun closeStopsListening() {
        val forward = forward { UppercaseTransport() }
        val port = forward.localPort
        forward.close()

        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            val refused = runCatching { connectLocal(port).close() }.isFailure
            if (refused) return
            Thread.sleep(20)
        }
        fail("Port $port still accepts connections after close")
    }

    @Test
    fun managerReusesLiveForwardAndStopsByEndpoint() {
        val manager = PortForwardManager()
        val target = LocalLinkTarget.parse("http://localhost:${freePort()}/")!!
        val a = manager.ensure("ssh|me@host:22", target) { UppercaseTransport() }
        val b = manager.ensure("ssh|me@host:22", target) { UppercaseTransport() }
        assertSame(a, b)

        manager.stopEndpoint("ssh|me@host:22")
        assertFalse(a.isAlive)
        val c = manager.ensure("ssh|me@host:22", target) { UppercaseTransport() }
        assertNotEquals(a, c)
        manager.stopAll()
    }
}
