package com.jossephus.chuchu.service.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalAlertTest {
    private fun parse(text: String) = TerminalAlert.parseNotifications(text.toByteArray(Charsets.UTF_8))

    @Test
    fun readsTitleAndBody() {
        assertEquals(
            listOf(TerminalAlert.Notification("Claude", "needs your input")),
            parse("Claude\u001fneeds your input\u001e"),
        )
    }

    @Test
    fun osc9HasNoTitle() {
        assertEquals(listOf(TerminalAlert.Notification(null, "build done")), parse("\u001fbuild done\u001e"))
    }

    @Test
    fun readsSeveralRecordsAndSkipsEmptyOnes() {
        assertEquals(
            listOf(
                TerminalAlert.Notification(null, "一つ目"),
                TerminalAlert.Notification("two", null),
            ),
            parse("\u001f一つ目\u001e \u001f \u001etwo\u001f\u001e"),
        )
    }

    @Test
    fun emptyQueueGivesNothing() {
        assertEquals(emptyList<TerminalAlert.Notification>(), parse(""))
    }
}
