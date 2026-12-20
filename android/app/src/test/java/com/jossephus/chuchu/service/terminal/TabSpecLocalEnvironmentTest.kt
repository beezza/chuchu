package com.jossephus.chuchu.service.terminal

import com.jossephus.chuchu.model.LocalEnvironment
import com.jossephus.chuchu.model.Transport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TabSpecLocalEnvironmentTest {
    private val android = TabSpec(transport = Transport.LocalShell, host = "localhost")
    private val linux = android.copy(localEnvironment = LocalEnvironment.Linux)

    @Test
    fun linuxAndAndroidTabsAreSeparateSessions() {
        assertEquals("local-shell", android.sessionKey)
        assertEquals("local-linux", linux.sessionKey)
        assertNotEquals(android.sessionKey, linux.sessionKey)
    }

    @Test
    fun isLocalMatchesOnlyItsOwnEnvironment() {
        assertTrue(android.isLocal(LocalEnvironment.Android))
        assertFalse(android.isLocal(LocalEnvironment.Linux))
        assertTrue(linux.isLocal(LocalEnvironment.Linux))
        assertFalse(TabSpec(hostId = 3, transport = Transport.SSH).isLocal(LocalEnvironment.Android))
    }

    @Test
    fun defaultLabelsNameTheEnvironment() {
        assertEquals("local shell", android.tabLabel)
        assertEquals("linux", linux.tabLabel)
        assertEquals("linux", linux.notificationLabel)
        assertEquals("work", linux.copy(displayName = "work").tabLabel)
    }
}
