package com.jossephus.chuchu.service.terminal

import java.io.File

/**
 * What a local tab runs on its PTY: the program, its whole environment and where it
 * starts. Built fresh for every start, so a reconnect picks up current state such
 * as the Linux environment's DNS servers.
 */
data class LocalShellLaunch(
    /** argv[0] is the executable's absolute path. */
    val argv: List<String>,
    /** `NAME=value` entries; nothing is inherited from the app's environment. */
    val env: List<String>,
    val cwd: String,
) {
    init {
        require(argv.isNotEmpty()) { "Local shell needs a command" }
        require(env.all { '=' in it }) { "Environment entries must be NAME=value" }
    }

    companion object {
        private const val ANDROID_SHELL = "/system/bin/sh"
        private const val ANDROID_PATH =
            "/system/bin:/system/xbin:/vendor/bin:/product/bin:/apex/com.android.runtime/bin"

        /** The device's own toybox shell, sandboxed to the app's files. */
        fun androidShell(homeDir: File, tempDir: File): LocalShellLaunch {
            homeDir.mkdirs()
            tempDir.mkdirs()
            return LocalShellLaunch(
                argv = listOf(ANDROID_SHELL),
                env =
                    listOf(
                        "TERM=xterm-ghostty",
                        "COLORTERM=truecolor",
                        "TERM_PROGRAM=ghostty",
                        "TERM_PROGRAM_VERSION=1",
                        "HOME=${homeDir.absolutePath}",
                        "TMPDIR=${tempDir.absolutePath}",
                        "SHELL=$ANDROID_SHELL",
                        "PATH=$ANDROID_PATH",
                    ),
                cwd = homeDir.absolutePath,
            )
        }
    }
}
