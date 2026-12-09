package com.jossephus.chuchu.service.forward

import com.jossephus.chuchu.service.ssh.NativeSshService
import java.io.Closeable

/**
 * Channels to the remote side of a forward. Every call happens on the
 * forward's pump thread; implementations need not be thread-safe.
 */
interface ForwardTransport : Closeable {
    /** Opens a channel to [host]:[port] on the remote side; throws with the server's reason. */
    fun open(host: String, port: Int): Int

    /** Bytes received, empty when nothing is pending, null once the remote side closed. */
    fun read(id: Int, maxBytes: Int): ByteArray?

    /** Bytes accepted now, possibly 0 while the channel window is full. Throws on failure. */
    fun write(id: Int, data: ByteArray): Int

    /** Tells the remote side no more data will be sent on [id]. */
    fun sendEof(id: Int)

    fun close(id: Int)

    /** Waits up to [timeoutMs] for remote traffic; false when the connection is gone. */
    fun await(timeoutMs: Int): Boolean
}

/** Forward channels carried by a dedicated, already authenticated SSH connection. */
class SshForwardTransport(private val ssh: NativeSshService) : ForwardTransport {
    override fun open(host: String, port: Int): Int = ssh.tunnelOpen(host, port)

    override fun read(id: Int, maxBytes: Int): ByteArray? = ssh.tunnelRead(id, maxBytes)

    override fun write(id: Int, data: ByteArray): Int = ssh.tunnelWrite(id, data)

    override fun sendEof(id: Int) = ssh.tunnelSendEof(id)

    override fun close(id: Int) = ssh.tunnelClose(id)

    override fun await(timeoutMs: Int): Boolean = ssh.tunnelWait(timeoutMs)

    override fun close() = ssh.close()
}
