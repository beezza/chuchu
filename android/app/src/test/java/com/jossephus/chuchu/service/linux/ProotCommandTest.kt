package com.jossephus.chuchu.service.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProotCommandTest {
    private val paths =
        LinuxPaths(
            proot = "/data/app/x/lib/arm64/libproot.so",
            loader = "/data/app/x/lib/arm64/libproot-loader.so",
            rootfs = "/data/user/0/app/files/linux/ubuntu/rootfs",
            prootTmp = "/data/user/0/app/files/linux/tmp",
            fakeProc = "/data/user/0/app/files/linux/proc",
        )

    @Test
    fun shellRunsALoginBashThroughProotAsFakeRoot() {
        val launch = ProotCommand.shell(paths, "xterm-ghostty", emptyList(), timeZone = null)

        assertEquals(paths.proot, launch.argv.first())
        assertEquals(listOf("/bin/bash", "-l"), launch.argv.takeLast(2))
        assertTrue("-0" in launch.argv)
        assertTrue("--link2symlink" in launch.argv)
        assertEquals(paths.rootfs, launch.argv[launch.argv.indexOf("-r") + 1])
        assertEquals(paths.rootfs, launch.cwd)
    }

    @Test
    fun prootFindsThePackagedLoaderNotAnExtractedOne() {
        val launch = ProotCommand.shell(paths, "xterm-256color", emptyList(), timeZone = null)

        assertTrue("PROOT_LOADER=${paths.loader}" in launch.env)
        assertTrue("PROOT_TMP_DIR=${paths.prootTmp}" in launch.env)
    }

    @Test
    fun guestEnvironmentIsResetAndCarriesTerm() {
        val argv = ProotCommand.shell(paths, "xterm-ghostty", emptyList(), timeZone = null).argv
        val envStart = argv.indexOf("/usr/bin/env")

        assertEquals("-i", argv[envStart + 1])
        assertTrue("TERM=xterm-ghostty" in argv)
        assertTrue("HOME=/root" in argv)
        assertTrue("PATH=${ProotCommand.GUEST_PATH}" in argv)
        assertFalse(argv.any { it.startsWith("TZ=") })
    }

    @Test
    fun timeZoneIsPassedOnlyWhenKnown() {
        val argv = ProotCommand.shell(paths, "xterm-ghostty", emptyList(), timeZone = "Asia/Tokyo").argv

        assertTrue("TZ=Asia/Tokyo" in argv)
        assertTrue(argv.indexOf("TZ=Asia/Tokyo") < argv.indexOf("/bin/bash"))
    }

    @Test
    fun hiddenProcEntriesAreBoundFromTheirStandIns() {
        val argv = ProotCommand.shell(paths, "xterm", listOf("stat", "uptime"), timeZone = null).argv

        assertTrue("${paths.fakeProc}/stat:/proc/stat" in argv)
        assertTrue("${paths.fakeProc}/uptime:/proc/uptime" in argv)
        // The fake binds come after the real /proc so they shadow it.
        assertTrue(argv.indexOf("/proc") < argv.indexOf("${paths.fakeProc}/stat:/proc/stat"))
    }

    @Test
    fun scriptRunsShDashC() {
        val argv = ProotCommand.script(paths, "tic -x -")

        assertEquals(listOf("/bin/sh", "-c", "tic -x -"), argv.takeLast(3))
        assertTrue("TERM=dumb" in argv)
    }
}
