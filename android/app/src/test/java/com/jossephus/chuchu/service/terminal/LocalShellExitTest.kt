package com.jossephus.chuchu.service.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalShellExitTest {
    @Test
    fun cleanExitClosesTheTab() {
        assertEquals(LocalShellExit.CloseTab, localShellExit(0))
    }

    @Test
    fun failureKeepsTheOutputWithTheCode() {
        val exit = localShellExit(127) as LocalShellExit.AwaitEnter

        assertTrue("code 127" in exit.notice)
        assertTrue("press Enter" in exit.notice)
        assertTrue(exit.notice.startsWith("\r\n"))
    }

    @Test
    fun unknownStatusAlsoWaitsForEnter() {
        val exit = localShellExit(null) as LocalShellExit.AwaitEnter

        assertFalse("code" in exit.notice)
    }

    @Test
    fun onlyEnterClosesAnEndedShell() {
        assertTrue(closesEndedShell(byteArrayOf('\r'.code.toByte())))
        assertTrue(closesEndedShell("ls\n".toByteArray()))
        assertFalse(closesEndedShell("q".toByteArray()))
        assertFalse(closesEndedShell(byteArrayOf(0x1b, '['.code.toByte(), 'A'.code.toByte())))
    }
}
