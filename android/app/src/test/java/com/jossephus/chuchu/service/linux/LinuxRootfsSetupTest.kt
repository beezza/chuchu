package com.jossephus.chuchu.service.linux

import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxRootfsSetupTest {
    private val directory: File = createTempDirectory("fake-proc").toFile()

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun resolvConfPutsIpv4FirstThenFallbacksThenIpv6() {
        val text = LinuxRootfsSetup.resolvConfText(listOf("2001:4860:4860::8888", "192.168.1.1"))

        assertEquals(
            listOf("192.168.1.1", "8.8.8.8", "1.1.1.1"),
            nameservers(text),
        )
    }

    @Test
    fun resolvConfDropsLinkLocalAndSiteLocalIpv6() {
        val text = LinuxRootfsSetup.resolvConfText(listOf("fec0::3", "fe80::1", "10.0.2.3"))

        assertEquals(listOf("10.0.2.3", "8.8.8.8", "1.1.1.1"), nameservers(text))
    }

    @Test
    fun resolvConfFallsBackToPublicResolvers() {
        assertEquals(listOf("8.8.8.8", "1.1.1.1"), nameservers(LinuxRootfsSetup.resolvConfText(emptyList())))
    }

    @Test
    fun resolvConfKeepsGlobalIpv6WhenThereIsRoom() {
        val text = LinuxRootfsSetup.resolvConfText(listOf("2001:db8::53"))

        assertEquals(listOf("8.8.8.8", "1.1.1.1", "2001:db8::53"), nameservers(text))
    }

    @Test
    fun androidGroupsAreNamedOnce() {
        val existing = "root:x:0:\nusers:x:100:\n"

        val updated = LinuxRootfsSetup.groupsWithAndroidGroups(existing, listOf(3003, 100, 9997, 3003))

        assertEquals("root:x:0:\nusers:x:100:\naid_3003:x:3003:\naid_9997:x:9997:\n", updated)
        assertNull(LinuxRootfsSetup.groupsWithAndroidGroups(updated!!, listOf(3003, 9997)))
    }

    @Test
    fun androidGroupsAddANewlineWhenTheFileLacksOne() {
        assertEquals("root:x:0:\naid_1:x:1:\n", LinuxRootfsSetup.groupsWithAndroidGroups("root:x:0:", listOf(1)))
    }

    @Test
    fun parsesSupplementaryGroupsFromProcStatus() {
        val status = "Name:\tapp\nUid:\t10217\t10217\t10217\t10217\nGroups:\t3003 9997 20217 50217 \nVmPeak:\t1 kB\n"

        assertEquals(listOf(3003, 9997, 20217, 50217), LinuxRootfsSetup.parseStatusGroups(status))
        assertEquals(emptyList<Int>(), LinuxRootfsSetup.parseStatusGroups("Name:\tapp\n"))
    }

    @Test
    fun fakeProcIsWrittenOnlyForUnreadableEntries() {
        val written =
            LinuxRootfsSetup.writeFakeProc(
                directory = directory,
                canRead = { it != "stat" && it != "uptime" },
                cpuCount = 2,
                uptimeSeconds = 12.5,
                kernelRelease = "6.6.66",
            )

        assertEquals(listOf("stat", "uptime"), written)
        assertEquals("12.50 12.50\n", File(directory, "uptime").readText())
        val stat = File(directory, "stat").readText()
        assertTrue(stat.startsWith("cpu  "))
        assertTrue("cpu1 " in stat)
        assertFalse(File(directory, "loadavg").exists())
    }

    @Test
    fun fakeProcWritesNothingWhenEverythingIsReadable() {
        val written = LinuxRootfsSetup.writeFakeProc(directory, { true }, 4, 1.0, "6.1")

        assertEquals(emptyList<String>(), written)
        assertEquals(0, directory.listFiles()?.size ?: 0)
    }

    private fun nameservers(text: String): List<String> =
        text.lines().filter { it.startsWith("nameserver ") }.map { it.removePrefix("nameserver ") }
}
