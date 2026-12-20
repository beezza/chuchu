package com.jossephus.chuchu.service.linux

import com.jossephus.chuchu.service.terminal.LocalShellLaunch

/** Where the pieces of one Linux environment live on the device. */
data class LinuxPaths(
    /** libproot.so in the app's native library directory. */
    val proot: String,
    /** libproot-loader.so next to it. */
    val loader: String,
    val rootfs: String,
    /** PRoot's scratch directory (link2symlink and sysvipc state). */
    val prootTmp: String,
    /** Host files standing in for /proc entries Android hides from apps. */
    val fakeProc: String,
)

/**
 * Command lines that run programs inside the rootfs through PRoot.
 *
 * The guest sees itself as root (-0) in a normal Linux tree: the real /dev, /proc
 * and /sys are bound in, hard links are emulated with symlinks (Android forbids
 * link(2) in app storage, and dpkg uses it), and System V IPC is emulated because
 * Android kernels lack it.
 */
object ProotCommand {
    const val GUEST_HOME = "/root"
    const val GUEST_SHELL = "/bin/bash"
    const val GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    /**
     * An interactive login shell for a terminal tab. [timeZone] is the device's
     * IANA zone, or null while the guest has no zoneinfo for it (Ubuntu Base ships
     * without tzdata; an unknown TZ makes glibc print odd zone names).
     */
    fun shell(paths: LinuxPaths, term: String, fakeProcEntries: List<String>, timeZone: String?): LocalShellLaunch =
        LocalShellLaunch(
            argv =
                prootArgs(paths, fakeProcEntries) +
                    guestEnv(term) +
                    listOfNotNull(timeZone?.let { "TZ=$it" }, GUEST_SHELL, "-l"),
            env = hostEnv(paths),
            cwd = paths.rootfs,
        )

    /** A non-interactive `sh -c` inside the rootfs, for setup steps. */
    fun script(paths: LinuxPaths, script: String): List<String> =
        prootArgs(paths, fakeProcEntries = emptyList()) +
            guestEnv(term = "dumb") +
            listOf("/bin/sh", "-c", script)

    /** Environment for PRoot itself (not the guest, which [guestEnv] resets). */
    fun hostEnv(paths: LinuxPaths): List<String> =
        listOf(
            // Apps may not exec files they own, so the loader must be the packaged
            // copy rather than one PRoot extracts to its temp directory.
            "PROOT_LOADER=${paths.loader}",
            "PROOT_TMP_DIR=${paths.prootTmp}",
            "PATH=/system/bin",
        )

    private fun prootArgs(paths: LinuxPaths, fakeProcEntries: List<String>): List<String> {
        val args =
            mutableListOf(
                paths.proot,
                // Tabs close by killing the shell; take its background jobs along.
                "--kill-on-exit",
                "--link2symlink",
                "--sysvipc",
                "-0",
                "-r", paths.rootfs,
                "-w", GUEST_HOME,
                "-b", "/dev",
                "-b", "/proc",
                "-b", "/sys",
                // Android has no /dev/shm; POSIX shared memory (Python
                // multiprocessing, Chromium) needs a writable one.
                "-b", "${paths.rootfs}/tmp:/dev/shm",
            )
        for (name in fakeProcEntries) {
            args += listOf("-b", "${paths.fakeProc}/$name:/proc/$name")
        }
        return args
    }

    /** `env -i` so nothing from the app (Android's PATH, ANDROID_*) leaks in. */
    private fun guestEnv(term: String): List<String> =
        listOf(
            "/usr/bin/env",
            "-i",
            "HOME=$GUEST_HOME",
            "USER=root",
            "LOGNAME=root",
            "SHELL=$GUEST_SHELL",
            "PATH=$GUEST_PATH",
            "TERM=$term",
            "COLORTERM=truecolor",
            "TERM_PROGRAM=ghostty",
            "LANG=C.UTF-8",
            "TMPDIR=/tmp",
        )
}
