package com.jossephus.chuchu.service.terminal

class NativeLocalShellBridge {
    companion object {
        private val loadError: Throwable? =
            runCatching { System.loadLibrary("chuchu_jni") }.exceptionOrNull()
    }

    fun isLoaded(): Boolean = loadError == null

    fun nativeStatus(): String {
        return if (loadError == null) {
            "loaded"
        } else {
            val message = loadError.message?.takeIf { it.isNotBlank() } ?: "unknown"
            "not loaded (${loadError::class.simpleName}: $message)"
        }
    }

    external fun nativeCreateSession(): Long

    external fun nativeDestroySession(handle: Long)

    /** Execs argv[0] on a new PTY with exactly [env] as its environment. */
    external fun nativeStart(
        handle: Long,
        argv: Array<String>,
        env: Array<String>,
        cwd: String,
        cols: Int,
        rows: Int,
        widthPx: Int,
        heightPx: Int,
    ): Boolean

    external fun nativeRead(handle: Long, maxBytes: Int): ByteArray?

    external fun nativeWrite(handle: Long, data: ByteArray): Int

    external fun nativeResize(
        handle: Long,
        cols: Int,
        rows: Int,
        widthPx: Int,
        heightPx: Int,
    ): Boolean

    external fun nativeGetLastError(handle: Long): String?

    /** The shell's exit status (code, or 128 + signal), or -1 if it has not exited within [timeoutMs]. */
    external fun nativeWaitExit(handle: Long, timeoutMs: Int): Int
}
