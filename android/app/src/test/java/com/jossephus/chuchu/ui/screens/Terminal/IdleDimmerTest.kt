package com.jossephus.chuchu.ui.screens.Terminal

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IdleDimmerTest {
    @Test
    fun dimsAfterIdleAndWakesOnActivity() = runBlocking {
        val dimmer = IdleDimmer()
        val job = launch { dimmer.run(idleMs = 100) }
        delay(40)
        assertFalse(dimmer.dimmed)
        delay(200)
        assertTrue(dimmer.dimmed)

        dimmer.wake()
        assertFalse(dimmer.dimmed)
        delay(40)
        assertFalse(dimmer.dimmed)
        delay(200)
        assertTrue(dimmer.dimmed)
        job.cancel()
    }

    @Test
    fun activityKeepsItBright() = runBlocking {
        val dimmer = IdleDimmer()
        val job = launch { dimmer.run(idleMs = 150) }
        repeat(6) {
            delay(50)
            dimmer.wake()
        }
        assertFalse(dimmer.dimmed)
        job.cancel()
    }

    @Test
    fun stoppingLeavesItBright() = runBlocking {
        val dimmer = IdleDimmer()
        val job = launch { dimmer.run(idleMs = 20) }
        delay(150)
        assertTrue(dimmer.dimmed)
        job.cancel()
        job.join()
        assertFalse(dimmer.dimmed)
    }
}
