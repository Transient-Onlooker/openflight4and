package com.example.openflight4and.data

import com.example.openflight4and.TestAirports
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AirportRepositoryTest {
    @Test
    fun arrivalRetriesFailedLoadAndPublishesRecoveredAirports() = runTest {
        var attempts = 0
        val repository = AirportRepository(
            loadAirports = {
                if (++attempts <= 2) throw java.io.IOException("unavailable")
                listOf(TestAirports.icn)
            },
            reportDataError = { _, _ -> },
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )
        val failed = runCatching { repository.airportsForArrival() }
        assertTrue(failed.exceptionOrNull() is java.io.IOException)
        assertEquals(listOf(TestAirports.icn), repository.airportsForArrival())
        assertEquals(AirportLoadState.Loaded(listOf(TestAirports.icn)), repository.state.value)
    }

    @Test
    fun loadsOnceOffCallerAndPublishesSharedResult() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var loads = 0
        val repository = AirportRepository(
            loadAirports = { loads++; listOf(TestAirports.icn) },
            reportDataError = { _, _ -> error("Unexpected load error") },
            scope = CoroutineScope(SupervisorJob() + dispatcher),
            ioDispatcher = dispatcher
        )

        assertEquals(AirportLoadState.Loading, repository.state.value)
        assertEquals(0, loads)
        advanceUntilIdle()
        assertEquals(1, loads)
        assertEquals(AirportLoadState.Loaded(listOf(TestAirports.icn)), repository.state.value)
    }

    @Test
    fun reportsFailureState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val failure = IllegalStateException("broken asset")
        var reported: Throwable? = null
        val repository = AirportRepository(
            loadAirports = { throw failure },
            reportDataError = { _, error -> reported = error },
            scope = CoroutineScope(SupervisorJob() + dispatcher),
            ioDispatcher = dispatcher
        )

        advanceUntilIdle()
        assertEquals(AirportLoadState.Failed("broken asset"), repository.state.value)
        assertTrue(reported === failure)
    }

    @Test
    fun propagatesCancellationInsteadOfReportingFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var reported = false
        val repository = AirportRepository(
            loadAirports = { throw CancellationException("cancelled") },
            reportDataError = { _, _ -> reported = true },
            scope = CoroutineScope(SupervisorJob() + dispatcher),
            ioDispatcher = dispatcher
        )

        advanceUntilIdle()
        assertEquals(AirportLoadState.Loading, repository.state.value)
        assertEquals(false, reported)
    }
}
