package com.jossephus.chuchu.service.terminal

import java.io.Closeable
import java.io.File

/**
 * A program running on a PTY inside the app: the Android shell or, through PRoot,
 * the Linux environment. [launch] is asked for the command on every start.
 */
class NativeLocalShellService(
    private val bridge: NativeLocalShellBridge = NativeLocalShellBridge(),
    private val launch: () -> LocalShellLaunch,
) : Closeable {
    constructor(homeDir: File, tempDir: File) :
        this(launch = { LocalShellLaunch.androidShell(homeDir, tempDir) })

    private var handle: Long = 0L

    fun start(cols: Int, rows: Int, widthPx: Int, heightPx: Int) {
        require(bridge.isLoaded()) { "Native local shell unavailable: ${bridge.nativeStatus()}" }
        val command = launch()
        close()
        handle = bridge.nativeCreateSession()
        check(handle != 0L) { "Failed to create native local shell session" }
        val ok =
            bridge.nativeStart(
                handle = handle,
                argv = command.argv.toTypedArray(),
                env = command.env.toTypedArray(),
                cwd = command.cwd,
                cols = cols,
                rows = rows,
                widthPx = widthPx,
                heightPx = heightPx,
            )
        if (!ok) {
            val message = bridge.nativeGetLastError(handle) ?: "Native local shell start failed"
            close()
            throw IllegalStateException(message)
        }
    }

    fun read(maxBytes: Int): ByteArray? {
        if (handle == 0L) return null
        return bridge.nativeRead(handle, maxBytes.coerceAtLeast(1))
    }

    fun write(data: ByteArray) {
        check(handle != 0L) { "Local shell not open" }
        if (data.isEmpty()) return
        val written = bridge.nativeWrite(handle, data)
        if (written < 0) {
            throw IllegalStateException(bridge.nativeGetLastError(handle) ?: "Local shell write failed")
        }
        check(written == data.size) { "Local shell write incomplete" }
    }

    /** Waits briefly for the ended shell to be reaped; its exit status, or null when unknown. */
    fun waitExit(timeoutMs: Int): Int? {
        if (handle == 0L) return null
        return bridge.nativeWaitExit(handle, timeoutMs).takeIf { it >= 0 }
    }

    fun resize(cols: Int, rows: Int, widthPx: Int, heightPx: Int) {
        if (handle == 0L) return
        if (!bridge.nativeResize(handle, cols, rows, widthPx, heightPx)) {
            throw IllegalStateException(bridge.nativeGetLastError(handle) ?: "Local shell resize failed")
        }
    }

    override fun close() {
        val localHandle = handle
        handle = 0L
        if (localHandle != 0L) {
            bridge.nativeDestroySession(localHandle)
        }
    }
}
