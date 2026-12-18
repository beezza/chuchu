package com.jossephus.chuchu.service.terminal

import com.jossephus.chuchu.service.terminal.TerminalProgress.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalProgressTest {
    private fun code(state: Int, percent: Int? = null) = (state shl 8) or (percent ?: 0xff)

    @Test
    fun setCarriesThePercent() {
        assertEquals(TerminalProgress(State.Normal, 42), TerminalProgress.next(null, code(1, 42)))
    }

    @Test
    fun removeClears() {
        assertNull(TerminalProgress.next(TerminalProgress(State.Normal, 42), code(0)))
    }

    @Test
    fun unchangedKeepsThePrevious() {
        val previous = TerminalProgress(State.Normal, 10)
        assertEquals(previous, TerminalProgress.next(previous, TerminalProgress.UNCHANGED))
    }

    @Test
    fun errorAndPauseWithoutPercentKeepTheLastOne() {
        val previous = TerminalProgress(State.Normal, 60)
        assertEquals(TerminalProgress(State.Error, 60), TerminalProgress.next(previous, code(2)))
        assertEquals(TerminalProgress(State.Paused, 60), TerminalProgress.next(previous, code(4)))
        assertEquals(TerminalProgress(State.Paused, 70), TerminalProgress.next(previous, code(4, 70)))
    }

    @Test
    fun indeterminateHasNoPercent() {
        assertEquals(
            TerminalProgress(State.Indeterminate, null),
            TerminalProgress.next(TerminalProgress(State.Normal, 60), code(3, 50)),
        )
    }

    @Test
    fun unknownStateClears() {
        assertNull(TerminalProgress.next(TerminalProgress(State.Normal, 5), code(9, 5)))
    }
}
