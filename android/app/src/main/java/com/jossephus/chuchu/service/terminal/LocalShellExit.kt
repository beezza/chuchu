package com.jossephus.chuchu.service.terminal

/**
 * What a local tab does when its shell ends, following Termux: a clean exit
 * closes the tab, anything else keeps it so the output (a failed start, a
 * crash) stays readable until the user presses Enter.
 */
internal sealed interface LocalShellExit {
    data object CloseTab : LocalShellExit

    /** [notice] is written into the terminal below the last output. */
    data class AwaitEnter(val notice: String) : LocalShellExit
}

/** [exitStatus] is the shell-style status (code, or 128 + signal), null when unknown. */
internal fun localShellExit(exitStatus: Int?): LocalShellExit =
    if (exitStatus == 0) {
        LocalShellExit.CloseTab
    } else {
        val detail = exitStatus?.let { " (code $it)" }.orEmpty()
        LocalShellExit.AwaitEnter("\r\n[process completed$detail - press Enter to close]\r\n")
    }

/** Whether [input] typed into an ended tab should close it: Enter, as a key or in a paste. */
internal fun closesEndedShell(input: ByteArray): Boolean =
    input.any { it == '\r'.code.toByte() || it == '\n'.code.toByte() }
