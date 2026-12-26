package com.example.openflight4and.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlightClockTest {
    private var now = 0L

    @Test
    fun countsElapsedTimeEvenWhenTicksAreDelayed() {
        val clock = FlightClock(60, 1f) { now }
        now = 7_400
        assertEquals(7L, clock.elapsedSeconds())
        now = 8_000
        assertEquals(8L, clock.elapsedSeconds())
    }

    @Test
    fun pausePreservesFractionalProgressAndExcludesPausedTime() {
        val clock = FlightClock(60, 1f) { now }
        now = 1_750
        assertEquals(1L, clock.setPaused(true))
        now = 10_000
        assertEquals(1L, clock.elapsedSeconds())
        now = 20_000
        assertEquals(1L, clock.setPaused(false))
        now = 20_250
        assertEquals(2L, clock.elapsedSeconds())
    }

    @Test
    fun scaledProgressIsClampedToFlightDuration() {
        val fast = FlightClock(60, 100f) { now }
        val slow = FlightClock(60, 0.01f) { now }
        now = 250
        assertEquals(25L, fast.elapsedSeconds())
        now = 100_000
        assertEquals(60L, fast.elapsedSeconds())
        assertEquals(1L, slow.elapsedSeconds())
    }

    @Test
    fun seekWhilePausedKeepsItsTargetAndUsesANewTimeAnchor() {
        val clock = FlightClock(600, 1f) { now }
        clock.setPaused(true)
        now = 10_000
        assertEquals(599L, clock.seekTo(599))
        now = 20_000
        assertEquals(599L, clock.setPaused(false))
        now = 21_000
        assertEquals(600L, clock.elapsedSeconds())
        assertEquals(600L, clock.seekTo(601))
    }

    @Test
    fun seekingToEndWhilePausedCompletesOnlyAfterResume() {
        val clock = FlightClock(600, 1f) { now }
        clock.setPaused(true)
        val elapsed = clock.seekTo(600)
        assertFalse(clock.isComplete(elapsed))
        now += 10_000
        assertFalse(clock.isComplete(clock.elapsedSeconds()))
        assertTrue(clock.isComplete(clock.setPaused(false)))
    }
}
