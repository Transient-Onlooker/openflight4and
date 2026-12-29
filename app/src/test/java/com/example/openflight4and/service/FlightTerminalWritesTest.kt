package com.example.openflight4and.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlightTerminalWritesTest {
    @Test
    fun newFlightWaitsForPreviousDestinationWriteAndRetainsCommandOrder() = runTest {
        val writes = FlightTerminalWrites<String>(backgroundScope)
        val releaseWrite = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        var location = "origin"
        var isOldFlightCurrent = true
        writes.start {
            events += "old destination write started"
            releaseWrite.await()
            location = "old destination"
            events += "old destination write finished"
        }

        val handle: (String) -> Unit = { command ->
            events += command
            if (command == "start") location = "new flight location"
        }
        assertTrue(writes.deferCommand("start", true, { isOldFlightCurrent = false }, handle))
        assertTrue(writes.deferCommand("pause", false, {}, handle))
        assertTrue(writes.deferCommand("resume", false, {}, handle))
        runCurrent()
        assertEquals("origin", location)
        assertFalse(isOldFlightCurrent)
        assertEquals(listOf("old destination write started"), events)

        releaseWrite.complete(Unit)
        runCurrent()
        assertEquals("new flight location", location)
        assertEquals(
            listOf("old destination write started", "old destination write finished", "start", "pause", "resume"),
            events
        )
    }

    @Test
    fun newFlightWaitsForPreviousEmergencyUnlockClear() = runTest {
        val writes = FlightTerminalWrites<String>(backgroundScope)
        val releaseClear = CompletableDeferred<Unit>()
        var unlock = "old flight unlock"
        var flightStarted = false
        writes.start {
            releaseClear.await()
            unlock = "cleared"
        }
        assertTrue(writes.deferCommand("start", true, {}, {
            flightStarted = true
            unlock = "new flight unlock"
        }))
        runCurrent()
        assertFalse(flightStarted)
        assertEquals("old flight unlock", unlock)

        releaseClear.complete(Unit)
        runCurrent()
        assertTrue(flightStarted)
        assertEquals("new flight unlock", unlock)
    }

    @Test
    fun commandsAreNotDeferredWhenNoTerminalWriteIsRunning() = runTest {
        val writes = FlightTerminalWrites<String>(backgroundScope)
        assertFalse(writes.deferCommand("start", true, {}, {}))
        assertFalse(writes.deferCommand("stop", false, {}, {}))
    }
}
