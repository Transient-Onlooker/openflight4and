package com.example.openflight4and.service

import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.openflight4and.data.TicketSpendResult
import com.example.openflight4and.data.FlightSoundSettings
import com.example.openflight4and.model.FlightSession
import com.example.openflight4and.model.FocusLockAllowedAppEntry
import com.example.openflight4and.model.FlightTimeDisplayMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FlightServiceTest {
    private val testRepository = TestRepository()

    @Before
    fun installIsolatedRepository() {
        FlightService.repositoryFactoryForTests = { testRepository }
    }

    @After
    fun stopServiceAndAwaitWork() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.stopService(Intent(context, FlightService::class.java))
        withTimeout(10_000) {
            while (FlightService.getServiceInstance() != null) delay(25)
        }
        withTimeout(10_000) { FlightService.awaitPendingTicketChargeForTests() }
        FlightService.repositoryFactoryForTests = null
    }

    private class TestRepository : FlightService.Repository {
        @Volatile var balance = 3
        private val chargedFlights = mutableSetOf<String>()

        override val focusLockEnabled = flowOf(false)
        override val advancedLockEnabled = flowOf(false)
        override val focusLockAllowedAppEntries = flowOf(emptyList<FocusLockAllowedAppEntry>())
        override val focusLockTemporaryAllowedApps = flowOf(emptySet<String>())
        override val focusLockTemporaryAllowedUntilMillis = flowOf(0L)
        override val notificationUpdateSeconds = flowOf(10)
        override val emergencyUnlockActiveUntilMillis = flowOf(0L)
        override val flightSoundSettings = flowOf(FlightSoundSettings(false, "", null))
        override val flightTimeDisplayMode = flowOf(FlightTimeDisplayMode.REMAINING)

        override suspend fun saveSession(session: FlightSession) = Unit
        override suspend fun saveDestinationAsCurrentLocation(destinationIata: String) = Unit
        override suspend fun clearEmergencyUnlockActive() = Unit
        override suspend fun syncPendingTicketEvents() = Unit
        override suspend fun consumeTicketForLongFlightLocally(flightId: String): TicketSpendResult = synchronized(chargedFlights) {
            if (!chargedFlights.add(flightId)) TicketSpendResult(true, 0)
            else if (balance > 0) {
                balance -= 1
                TicketSpendResult(true, 1)
            } else TicketSpendResult(false, 0, "insufficient")
        }
    }

    @Test
    fun nullStartCommandDoesNotInterruptRunningFlight() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val flightId = "r05-null-intent-flight"
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, FlightService::class.java)
                    .putExtra("duration_minutes", 10)
                    .putExtra("flight_id", flightId)
            )
            withTimeout(10_000) {
                FlightService.runtimeState.first { it.isRunning && it.flightId == flightId }
            }

            // A null restart intent has no command payload. It must not fabricate a new
            // flight or use a guessed startId to stop the currently running service.
            var result = 0
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                result = FlightService.getServiceInstance()!!.onStartCommand(null, 0, 0)
            }

            assertEquals(android.app.Service.START_STICKY, result)
            assertEquals(flightId, FlightService.runtimeState.value.flightId)
            assertTrue(FlightService.isServiceRunning())
        } finally {
            context.stopService(Intent(context, FlightService::class.java))
        }
    }

    @Test
    fun serviceChargesOnceAtTenMinutesWithoutInflightScreen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val flightId = "r05-headless-charge-flight"
        val startIntent = Intent(context, FlightService::class.java)
            .putExtra("duration_minutes", 20)
            .putExtra("flight_id", flightId)
        try {
            ContextCompat.startForegroundService(context, startIntent)
            withTimeout(10_000) {
                FlightService.runtimeState.first { it.isRunning && it.flightId == flightId }
            }
            assertFalse(FlightService.runtimeState.value.isRunning && FlightService.runtimeState.value.ticketCharged)
            FlightService.jumpToElapsedSeconds(600)
            withTimeout(15_000) {
                FlightService.runtimeState.first { it.flightId == flightId && it.ticketCharged }
            }
            FlightService.jumpToElapsedSeconds(600)
            delay(1500)
            assertEquals(2, testRepository.balance)
        } finally {
            context.stopService(Intent(context, FlightService::class.java))
        }
    }

    @Test
    fun chargeAt600SecondsIsCommittedWhenFlightCompletesAtSameBoundary() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val flightId = "r05-completion-boundary-charge"
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, FlightService::class.java)
                    .putExtra("duration_minutes", 10)
                    .putExtra("flight_id", flightId)
            )
            withTimeout(10_000) {
                FlightService.runtimeState.first { it.isRunning && it.flightId == flightId }
            }
            FlightService.jumpToElapsedSeconds(600)
            withTimeout(10_000) {
                FlightService.runtimeState.first { it.flightId == flightId && !it.isRunning }
            }
            withTimeout(5_000) {
                while (testRepository.balance != 2) delay(25)
            }
            assertEquals(2, testRepository.balance)
        } finally {
            context.stopService(Intent(context, FlightService::class.java))
        }
    }

    @Test
    fun repeatedStopPauseAndResumeRequestsDoNotKeepStoppedServiceAlive() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val startIntent = Intent(context, FlightService::class.java)
            .putExtra("duration_minutes", 10)
            .putExtra("flight_id", "r05-service-flight")
        try {
            ContextCompat.startForegroundService(context, startIntent)
            val runningState = withTimeout(10_000) {
                FlightService.runtimeState.first { it.isRunning && it.flightId == "r05-service-flight" }
            }
            assertEquals("r05-service-flight", runningState.flightId)

            val stopIntent = Intent(context, FlightService::class.java).setAction(FlightService.ACTION_STOP)
            context.startService(stopIntent)
            context.startService(stopIntent)
            context.startService(Intent(context, FlightService::class.java).setAction(FlightService.ACTION_PAUSE))
            context.startService(Intent(context, FlightService::class.java).setAction(FlightService.ACTION_RESUME))

            withTimeout(10_000) {
                while (FlightService.getServiceInstance() != null) delay(25)
            }
            assertFalse(FlightService.isServiceRunning())
        } finally {
            context.stopService(Intent(context, FlightService::class.java))
        }
    }

    @Test
    fun pausedFlightDoesNotCompleteAtSeekTargetUntilResumed() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, FlightService::class.java).putExtra("duration_minutes", 10)
        try {
            ContextCompat.startForegroundService(context, intent)
            withTimeout(10_000) { FlightService.runtimeState.first { it.isRunning } }
            context.startService(Intent(context, FlightService::class.java).setAction(FlightService.ACTION_PAUSE))
            withTimeout(10_000) { FlightService.runtimeState.first { it.isRunning && it.isPaused } }
            FlightService.jumpToElapsedSeconds(600)
            withTimeout(10_000) { FlightService.runtimeState.first { it.secondsElapsed == 600L } }
            delay(500)
            assertTrue(FlightService.runtimeState.value.isRunning)
            assertTrue(FlightService.runtimeState.value.isPaused)
            context.startService(Intent(context, FlightService::class.java).setAction(FlightService.ACTION_RESUME))
            withTimeout(10_000) { FlightService.runtimeState.first { !it.isRunning } }
        } finally {
            context.stopService(Intent(context, FlightService::class.java))
        }
        Unit
    }
}
