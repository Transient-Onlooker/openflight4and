package com.example.openflight4and.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlightCheckpointTest {
    @Test
    fun sameBootKeepsFractionalProgressAndScale() {
        val saved = FlightCheckpoint(4, 1000L, 250.5, 500L)
        val recovered = saved.recover(4, 1500L, 2.0, 60_000.0)
        assertEquals(1250.5, recovered.progressMillis, 0.0)
        assertEquals(1000L, recovered.observedMillis)
        assertFalse(recovered.paused)
    }

    @Test
    fun pausedCheckpointDoesNotAdvanceProgressOnSameBoot() {
        val saved = FlightCheckpoint(4, 1000L, 900.0, 500L, paused = true)
        val recovered = saved.recover(4, 5000L, 10.0, 60_000.0)
        assertEquals(900.0, recovered.progressMillis, 0.0)
        assertEquals(4500L, recovered.observedMillis)
        assertTrue(recovered.paused)
    }

    @Test
    fun lateRecoveryAndDelayedTicksExcludeTimePastArrivalAtScaledSpeed() {
        val saved = FlightCheckpoint(4, 1000L, 1_140_000.0, 570_000L)
        val now = 3_601_000L
        val recovered = saved.recover(4, now, 2.0, 1_200_000.0)
        assertEquals(600_000L, recovered.observedMillis)
        assertEquals(1_200_000.0, recovered.progressMillis, 0.0)
        val clock = FlightClock(1200, 2f) { now }
        clock.restore(saved)
        assertEquals(600_000L, clock.checkpoint(4).observedMillis)
        clock.restore(recovered)
        assertEquals(600_000L, clock.checkpoint(4).observedMillis)
    }

    @Test
    fun rebootOrUnknownBootOrRegressedClockRestoresPausedWithoutElapsedTime() {
        val saved = FlightCheckpoint(4, 1000L, 599_900.5, 500L)
        for ((boot, now) in listOf(5 to 50_000L, -1 to 50_000L, 4 to 10L)) {
            val recovered = saved.recover(boot, now, 2.0, 1_200_000.0)
            assertEquals(saved.progressMillis, recovered.progressMillis, 0.0)
            assertEquals(saved.observedMillis, recovered.observedMillis)
            assertTrue(recovered.paused)
        }
    }

    @Test
    fun resumedClockContinuesFromRebootCheckpoint() {
        var now = 10_000L
        val clock = FlightClock(1200, 2f) { now }
        clock.restore(FlightCheckpoint(1, 1000, 400_500.0, 200_000).recover(2, now, 2.0, 1_200_000.0))
        now += 50_000
        assertEquals(400L, clock.elapsedSeconds())
        clock.setPaused(false)
        now += 250
        assertEquals(401L, clock.elapsedSeconds())
    }

    @Test
    fun checkpointsAccumulateObservedTimeAcrossPauseAndSeek() {
        var now = 0L
        val clock = FlightClock(120, 1f) { now }
        now = 5_000L
        assertEquals(5_000L, clock.checkpoint(1).observedMillis)
        clock.setPaused(true)
        val paused = clock.checkpoint(1)
        assertEquals(5_000.0, paused.progressMillis, 0.0)
        assertEquals(5_000L, paused.observedMillis)
        now += 20_000L
        val stillPaused = clock.checkpoint(1)
        assertEquals(5_000.0, stillPaused.progressMillis, 0.0)
        assertEquals(25_000L, stillPaused.observedMillis)
        clock.setPaused(false)
        now += 3_000L
        clock.seekTo(30)
        val sought = clock.checkpoint(1)
        assertEquals(30_000.0, sought.progressMillis, 0.0)
        assertEquals(28_000L, sought.observedMillis)
    }
}
