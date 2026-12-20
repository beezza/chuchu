package com.jossephus.chuchu.service.terminal

import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalShellLaunchTest {
    private val base: File = createTempDirectory("local-shell").toFile()

    @After
    fun cleanUp() {
        base.deleteRecursively()
    }

    @Test
    fun androidShellKeepsTheEnvironmentTheNativeCodeUsedToSet() {
        val home = File(base, "home")
        val tmp = File(base, "tmp")

        val launch = LocalShellLaunch.androidShell(home, tmp)

        assertEquals(listOf("/system/bin/sh"), launch.argv)
        assertEquals(home.absolutePath, launch.cwd)
        assertTrue("TERM=xterm-ghostty" in launch.env)
        assertTrue("HOME=${home.absolutePath}" in launch.env)
        assertTrue("TMPDIR=${tmp.absolutePath}" in launch.env)
        assertTrue(launch.env.any { it.startsWith("PATH=/system/bin:") })
        assertTrue(home.isDirectory && tmp.isDirectory)
    }

    @Test
    fun rejectsAnEmptyCommandAndMalformedEnvironment() {
        assertThrows(IllegalArgumentException::class.java) { LocalShellLaunch(emptyList(), emptyList(), "/") }
        assertThrows(IllegalArgumentException::class.java) { LocalShellLaunch(listOf("/bin/sh"), listOf("NOEQUALS"), "/") }
    }
}
