package com.jossephus.chuchu.ui.screens.Terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class ServerSessionDetailTest {
    @Test
    fun tmuxDetailsJoinWindowsAttachmentAndDirectory() {
        val session =
            DrawerServerSession(name = "work", attached = true, windowCount = 3, workingDirectory = "/home/u/proj")
        assertEquals("3 windows · attached · /home/u/proj", serverSessionDetail(session))
        assertEquals("1 window", serverSessionDetail(session.copy(attached = false, windowCount = 1, workingDirectory = "")))
    }

    @Test
    fun namesOnlyMultiplexersShowNothingExtra() {
        assertEquals("", serverSessionDetail(DrawerServerSession(name = "zmx-1", attached = false)))
    }
}
