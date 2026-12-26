package com.example.openflight4and.service

import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FlightServiceTest {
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
