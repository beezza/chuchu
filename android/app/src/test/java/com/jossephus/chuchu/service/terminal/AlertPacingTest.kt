package com.jossephus.chuchu.service.terminal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertPacingTest {
    private val note = TerminalAlert.Notification(null, "done")

    @Test
    fun bellsAreLimitedToOnePerGap() {
        val pacing = AlertPacing()
        assertTrue(pacing.allow(TerminalAlert.Bell, 0))
        assertFalse(pacing.allow(TerminalAlert.Bell, 5_000))
        assertTrue(pacing.allow(TerminalAlert.Bell, AlertPacing.BELL_GAP_MS))
    }

    @Test
    fun bellRightAfterANotificationIsTheSameEvent() {
        val pacing = AlertPacing()
        assertTrue(pacing.allow(note, 0))
        assertFalse(pacing.allow(TerminalAlert.Bell, 500))
    }

    @Test
    fun bellSecondsAfterANotificationIsShown() {
        val pacing = AlertPacing()
        assertTrue(pacing.allow(note, 0))
        assertTrue(pacing.allow(TerminalAlert.Bell, 10_000))
    }

    @Test
    fun notificationsAreNotHeldBackByBells() {
        val pacing = AlertPacing()
        assertTrue(pacing.allow(TerminalAlert.Bell, 0))
        assertTrue(pacing.allow(note, 3_000))
        assertFalse(pacing.allow(note, 3_500))
        assertTrue(pacing.allow(note, 4_000))
    }
}
