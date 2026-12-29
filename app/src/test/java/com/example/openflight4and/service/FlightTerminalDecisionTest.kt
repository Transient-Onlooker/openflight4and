package com.example.openflight4and.service

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import com.example.openflight4and.model.FlightSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlightTerminalDecisionTest {
    @Test
    fun stopAndCompletionCanClaimOnlyOneTerminalOutcome() {
        val decision = FlightTerminalDecision()
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val wins = AtomicInteger()
        val stop = Thread {
            ready.countDown()
            start.await()
            if (decision.tryStop()) wins.incrementAndGet()
        }
        val complete = Thread {
            ready.countDown()
            start.await()
            if (decision.tryComplete()) wins.incrementAndGet()
        }

        stop.start()
        complete.start()
        ready.await()
        start.countDown()
        stop.join()
        complete.join()

        assertEquals(1, wins.get())
        assertFalse(decision.tryStop())
        assertFalse(decision.tryComplete())
    }

    @Test
    fun aNewFlightGetsAnIndependentTerminalDecision() {
        val stoppedFlight = FlightTerminalDecision()
        val nextFlight = FlightTerminalDecision()

        assertTrue(stoppedFlight.tryStop())
        assertTrue(nextFlight.tryComplete())
    }

    @Test
    fun newRunAndTimerCancellationDoNotCancelCapturedTerminalPersistence() = runTest {
        val finalizer = FlightTerminalFinalizer(backgroundScope)
        val session = FlightSession(
            flightNumber = "OF123",
            originIata = "ICN",
            originName = "Seoul",
            destinationIata = "NRT",
            destinationName = "Tokyo",
            seatNumber = null,
            focusCategory = null,
            distanceKm = 100,
            durationMinutes = 10,
            startTime = 1L,
            endTime = 2L,
            isCompleted = true
        )
        val persistenceStarted = CompletableDeferred<Unit>()
        val releasePersistence = CompletableDeferred<Unit>()
        val savedSessions = mutableListOf<FlightSession>()
        var isCurrentRun = true
        var currentRunFinished = false
        val timerJob = backgroundScope.launch { awaitCancellation() }

        finalizer.launch(
            session = session,
            saveSession = {
                persistenceStarted.complete(Unit)
                releasePersistence.await()
                savedSessions += it
            },
            isCurrent = { isCurrentRun },
            finishCurrent = { currentRunFinished = true }
        )
        runCurrent()
        assertTrue(persistenceStarted.isCompleted)

        timerJob.cancel()
        isCurrentRun = false
        releasePersistence.complete(Unit)
        runCurrent()

        assertEquals(listOf(session), savedSessions)
        assertFalse(currentRunFinished)
    }
}
