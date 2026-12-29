package com.example.openflight4and.service

import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.openflight4and.data.TicketSpendResult
import com.example.openflight4and.data.AppPreferenceKeys
import com.example.openflight4and.data.TicketRepository
import com.example.openflight4and.data.FlightSoundSettings
import com.example.openflight4and.model.FlightSession
import com.example.openflight4and.model.FocusLockAllowedAppEntry
import com.example.openflight4and.model.FlightTimeDisplayMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FlightServiceTest {
    private val testRepository = TestRepository()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = ActiveFlightStore(context, "active-flight-test.json")
    @get:Rule val storageDirectory = TemporaryFolder(context.cacheDir)

    @Before
    fun installIsolatedRepository() {
        store.save(null)
        FlightService.storeFactoryForTests = { store }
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
        FlightService.storeFactoryForTests = null
        store.save(null)
    }

    private class TestRepository : FlightService.Repository {
        @Volatile var balance = 3
        @Volatile var destination: String? = null
        @Volatile var clearCount = 0
        @Volatile var failClear = false
        @Volatile var failNextCharge = false
        val sessions = java.util.concurrent.ConcurrentHashMap<String, FlightSession>()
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

        override suspend fun saveSession(session: FlightSession) {
            sessions.putIfAbsent(checkNotNull(session.flightId), session)
        }
        override suspend fun saveDestinationAsCurrentLocation(destinationIata: String) {
            destination = destinationIata
        }
        override suspend fun clearEmergencyUnlockActive() {
            if (failClear) error("simulated interrupted terminal cleanup")
            clearCount++
        }
        override fun requestTicketSync() = Unit
        override suspend fun consumeTicketForLongFlightLocally(flightId: String, walletOwner: String): TicketSpendResult = synchronized(chargedFlights) {
            if (failNextCharge) {
                failNextCharge = false
                throw java.io.IOException("temporary charge failure")
            }
            if (flightId in chargedFlights) TicketSpendResult(true, 0)
            else if (balance > 0) {
                chargedFlights.add(flightId)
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
            .putExtra("wallet_owner", "uid_A")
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
                    .putExtra("wallet_owner", "uid_A")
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

    // AtomicFile readers must not run concurrently with the service's main-thread writes.
    private suspend fun readJournal() = withContext(Dispatchers.Main) { checkNotNull(store.loadJournal()) }

    private fun startRecovery() {
        ContextCompat.startForegroundService(
            context, Intent(context, FlightService::class.java).setAction(FlightService.ACTION_RECOVER)
        )
    }

    private suspend fun destroyService() {
        context.stopService(Intent(context, FlightService::class.java))
        withTimeout(10_000) {
            while (FlightService.getServiceInstance() != null) delay(25)
        }
    }

    private fun savedFlight(checkpoint: FlightCheckpoint, terminal: FlightEnding? = null) = ActiveFlight(
        walletOwner = "uid_A",
        flightId = "durable-flight",
        durationMinutes = 20,
        originIata = "ICN",
        destinationIata = "NRT",
        originName = "Incheon",
        destinationName = "Narita",
        flightNumber = "OF123",
        seatNumber = "3A",
        focusCategory = "Study",
        distanceKm = 1260,
        startedAtMillis = 1000L,
        timeScale = 1f,
        notificationUpdateSeconds = 10,
        checkpoint = checkpoint,
        terminal = terminal
    )

    @Test
    fun pausedFlightSurvivesServiceRecreationWithSameIdentityAndProgress() = runBlocking {
        val id = "paused-recreation"
        ContextCompat.startForegroundService(context, Intent(context, FlightService::class.java)
            .putExtra("duration_minutes", 20).putExtra("flight_id", id)
            .putExtra("origin_iata", "ICN").putExtra("destination_iata", "NRT"))
        withTimeout(10_000) { FlightService.runtimeState.first { it.isRunning && it.flightId == id } }
        context.startService(Intent(context, FlightService::class.java).setAction(FlightService.ACTION_PAUSE))
        withTimeout(10_000) { FlightService.runtimeState.first { it.isPaused } }
        FlightService.jumpToElapsedSeconds(321)
        withTimeout(10_000) { FlightService.runtimeState.first { it.secondsElapsed == 321L } }
        destroyService()
        startRecovery()
        val state = withTimeout(10_000) { FlightService.runtimeState.first { it.isRunning && it.flightId == id } }
        assertTrue(state.isPaused)
        assertEquals(321L, state.secondsElapsed)
        assertEquals("ICN", state.originIata)
        assertEquals("NRT", state.destinationIata)
        assertEquals(1200L, state.totalSeconds)
    }

    @Test
    fun recoveryAfterAccountSwitchDebitsOnlyTheDepartureWalletOnce() = runBlocking {
        val storeJob = SupervisorJob()
        val preferences = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + storeJob)) {
            storageDirectory.root.resolve("recovery.preferences_pb")
        }
        val tickets = TicketRepository(context, { null }, { _, error -> throw error }, preferences)
        val walletA = AppPreferenceKeys.walletBalance("uid_A")
        val walletB = AppPreferenceKeys.walletBalance("uid_B")
        FlightService.repositoryFactoryForTests = {
            object : FlightService.Repository by testRepository {
                override suspend fun consumeTicketForLongFlightLocally(flightId: String, walletOwner: String) =
                    tickets.consumeTicketForLongFlightLocally(flightId, walletOwner)
            }
        }
        try {
            preferences.edit {
                it[AppPreferenceKeys.KEY_ACCOUNT_FIREBASE_UID] = "A"
                it[AppPreferenceKeys.KEY_ACCOUNT_USER_CODE] = "code-A"
                it[walletA] = 2
                it[walletB] = 5
            }
            val owner = checkNotNull(tickets.canStartFlight().walletOwner)
            val id = "account-switch-recovery"
            ContextCompat.startForegroundService(context, Intent(context, FlightService::class.java)
                .putExtra("duration_minutes", 20).putExtra("flight_id", id).putExtra("wallet_owner", owner))
            withTimeout(10_000) { FlightService.runtimeState.first { it.isRunning && it.flightId == id } }
            destroyService()
            preferences.edit {
                it[AppPreferenceKeys.KEY_ACCOUNT_FIREBASE_UID] = "B"
                it[AppPreferenceKeys.KEY_ACCOUNT_USER_CODE] = "code-B"
            }
            val saved = checkNotNull(store.load())
            assertEquals("uid_A", saved.walletOwner)
            val due = saved.copy(checkpoint = saved.checkpoint.copy(progressMillis = 600_000.0))
            repeat(2) {
                // Replay the same checkpoint, including a crash before journal acknowledgement.
                store.save(due)
                startRecovery()
                withTimeout(10_000) {
                    FlightService.runtimeState.first { it.isRunning && it.flightId == id && it.ticketCharged }
                }
                destroyService()
            }
            val snapshot = preferences.data.first()
            assertEquals(1, snapshot[walletA])
            assertEquals(5, snapshot[walletB])
            assertEquals(5, tickets.flightTickets.first())
            val events = checkNotNull(snapshot[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
            assertTrue(events.contains("\"ownerUid\":\"A\""))
            assertFalse(events.contains("\"ownerUid\":\"B\""))
        } finally {
            storeJob.cancelAndJoin()
        }
    }

    @Test
    fun recoveryDoesNotAssignLegacyChargesToAnUnrelatedWallet() = runBlocking {
        val checkpoint = FlightCheckpoint(ActiveFlightStore.bootCount(context), android.os.SystemClock.elapsedRealtime())
        val legacy = savedFlight(checkpoint, FlightEnding(false, 1000L)).copy(
            finished = true, walletOwner = null, outstandingCharges = setOf("legacy-unowned")
        )
        val next = savedFlight(checkpoint).copy(flightId = "new-flight", walletOwner = "uid_B")
        store.save(legacy, listOf(DeferredFlightCommand(start = next)))
        startRecovery()
        withTimeout(10_000) { FlightService.runtimeState.first { it.isRunning && it.flightId == "new-flight" } }
        FlightService.jumpToElapsedSeconds(600)
        withTimeout(10_000) { FlightService.runtimeState.first { it.ticketCharged } }
        destroyService()
        val saved = readJournal().flight
        assertEquals(2, testRepository.balance)
        assertEquals(setOf("legacy-unowned"), saved.outstandingCharges)
        assertTrue(saved.pendingCharges.isEmpty())
    }

    @Test
    fun queuedFlightRetainsPriorWalletForUnpaidCharge() = runBlocking {
        val checkpoint = FlightCheckpoint(ActiveFlightStore.bootCount(context), android.os.SystemClock.elapsedRealtime())
        val previous = savedFlight(checkpoint, FlightEnding(false, 1000L)).copy(
            finished = true, chargePending = true, pendingCharges = mapOf("durable-flight" to "uid_A")
        )
        val next = savedFlight(checkpoint).copy(flightId = "next-B", walletOwner = "uid_B")
        store.save(previous, listOf(DeferredFlightCommand(start = next)))
        testRepository.balance = 0
        startRecovery()
        withTimeout(10_000) { FlightService.runtimeState.first { it.isRunning && it.flightId == "next-B" } }
        FlightService.jumpToElapsedSeconds(600)
        withTimeout(10_000) { FlightService.runtimeState.first { it.secondsElapsed >= 600 } }
        destroyService()
        val recovered = checkNotNull(store.load())
        assertEquals("uid_B", recovered.walletOwner)
        assertEquals(mapOf("durable-flight" to "uid_A", "next-B" to "uid_B"), recovered.pendingCharges)
    }

    @Test
    fun rebootRecoveryPausesAtLastCheckpointAndKeepsPendingCharge() = runBlocking {
        val now = android.os.SystemClock.elapsedRealtime()
        val boot = ActiveFlightStore.bootCount(context)
        store.save(savedFlight(FlightCheckpoint(boot + 1, now, 600_000.0, 600_000L))
            .copy(chargePending = true))
        // The debit completed, but the service died before acknowledging it in the journal.
        testRepository.consumeTicketForLongFlightLocally("durable-flight", "uid_A")
        startRecovery()
        val state = withTimeout(10_000) {
            FlightService.runtimeState.first { it.isRunning && it.flightId == "durable-flight" && it.ticketCharged }
        }
        assertTrue(state.isPaused)
        assertEquals(600L, state.secondsElapsed)
        assertEquals(2, testRepository.balance)
        assertFalse(readJournal().flight.chargePending)
    }

    @Test
    fun recoveryDrainsQueuedStartAndPauseAfterInterruptedTerminalCleanup() = runBlocking {
        val checkpoint = FlightCheckpoint(ActiveFlightStore.bootCount(context), android.os.SystemClock.elapsedRealtime())
        testRepository.failClear = true
        store.save(savedFlight(checkpoint, FlightEnding(false, 1000L)))
        startRecovery()
        withTimeout(10_000) {
            FlightService.runtimeState.first { it.flightId == "durable-flight" && !it.isRunning }
        }
        context.startService(Intent(context, FlightService::class.java)
            .putExtra("duration_minutes", 30).putExtra("flight_id", "next-flight"))
        context.startService(Intent(context, FlightService::class.java).setAction(FlightService.ACTION_PAUSE))
        withTimeout(10_000) {
            while (readJournal().deferred.size != 2) delay(25)
        }
        destroyService()
        testRepository.failClear = false
        startRecovery()
        val state = withTimeout(10_000) {
            FlightService.runtimeState.first { it.flightId == "next-flight" && it.isPaused }
        }
        assertEquals(1800L, state.totalSeconds)
        assertEquals(1, testRepository.clearCount)
        assertTrue(readJournal().deferred.isEmpty())
    }

    @Test
    fun corruptJournalIsPreservedWhenRecoveryFails() {
        val file = java.io.File(context.noBackupFilesDir, "active-flight-test.json")
        file.writeText("{broken")
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertTrue(store.readForRecovery(context).isFailure)
        }
        assertEquals("{broken", file.readText())
    }

    @Test
    fun recoveryDiscardsControlsAfterQueuedStopAndPersistsEmptyQueue() = runBlocking {
        val checkpoint = FlightCheckpoint(ActiveFlightStore.bootCount(context), android.os.SystemClock.elapsedRealtime())
        val previous = savedFlight(checkpoint, FlightEnding(false, 1000L))
        store.save(previous, listOf(
            DeferredFlightCommand(start = savedFlight(checkpoint).copy(flightId = "next-flight")),
            DeferredFlightCommand(action = FlightService.ACTION_STOP),
            DeferredFlightCommand(action = FlightService.ACTION_PAUSE),
            DeferredFlightCommand(action = FlightService.ACTION_RESUME)
        ))
        startRecovery()
        withTimeout(10_000) {
            while (!readJournal().flight.finished || FlightService.getServiceInstance() != null) delay(25)
        }
        val journal = checkNotNull(store.loadJournal())
        assertEquals("next-flight", journal.flight.flightId)
        assertTrue(journal.deferred.isEmpty())
    }

    @Test
    fun failedTimerWriteStopsServiceAndKeepsLastCheckpoint() = runBlocking {
        val saved = savedFlight(FlightCheckpoint(
            ActiveFlightStore.bootCount(context), android.os.SystemClock.elapsedRealtime()
        ))
        store.save(saved)
        val firstWrite = kotlinx.coroutines.CompletableDeferred<ActiveFlight>()
        FlightService.storeFactoryForTests = {
            object : ActiveFlightStore(context, "active-flight-test.json") {
                override fun save(flight: ActiveFlight?, deferred: List<DeferredFlightCommand>) {
                    if (firstWrite.isCompleted) throw java.io.IOException("storage full")
                    super.save(flight, deferred)
                    firstWrite.complete(checkNotNull(flight))
                }
            }
        }
        startRecovery()
        val committed = withTimeout(10_000) { firstWrite.await() }
        FlightService.jumpToElapsedSeconds(42)
        withTimeout(10_000) {
            while (FlightService.getServiceInstance() != null) delay(25)
        }
        assertEquals(committed, store.load())
        assertFalse(FlightService.isServiceRunning())
    }

    @Test
    fun finishedFlightRetriesTransientChargeFailureWithoutAnotherLaunch() = runBlocking {
        val checkpoint = FlightCheckpoint(
            ActiveFlightStore.bootCount(context), android.os.SystemClock.elapsedRealtime(),
            600_000.0, 600_000L
        )
        testRepository.failNextCharge = true
        store.save(savedFlight(checkpoint, FlightEnding(false, 601_000L)).copy(
            finished = true, chargePending = true, pendingCharges = mapOf("durable-flight" to "uid_A")
        ))
        startRecovery()
        withTimeout(10_000) {
            while (!readJournal().flight.ticketCharged || FlightService.getServiceInstance() != null) delay(25)
        }
        assertEquals(2, testRepository.balance)
        assertTrue(checkNotNull(store.load()).pendingCharges.isEmpty())
        assertTrue(testRepository.sessions.isEmpty())
    }

    @Test
    fun stoppedFlightRetainsUnpaidChargeUntilLaterRecovery() = runBlocking {
        val checkpoint = FlightCheckpoint(
            ActiveFlightStore.bootCount(context), android.os.SystemClock.elapsedRealtime(),
            600_000.0, 600_000L
        )
        testRepository.balance = 0
        store.save(savedFlight(checkpoint, FlightEnding(false, 601_000L)).copy(chargePending = true))
        startRecovery()
        withTimeout(10_000) {
            while (testRepository.clearCount == 0 || FlightService.getServiceInstance() != null) delay(25)
        }
        val unpaid = readJournal().flight
        assertTrue(unpaid.finished)
        assertEquals(mapOf("durable-flight" to "uid_A"), unpaid.pendingCharges)
        assertFalse(testRepository.sessions.getValue("durable-flight").isCompleted)
        assertTrue(testRepository.destination == null)
        testRepository.balance = 1
        startRecovery()
        withTimeout(10_000) {
            while (testRepository.balance != 0 || FlightService.getServiceInstance() != null) delay(25)
        }
        assertTrue(readJournal().flight.pendingCharges.isEmpty())
        assertEquals(0, testRepository.balance)
        assertEquals(1, testRepository.clearCount)
        assertEquals(1, testRepository.sessions.size)
    }

    @Test
    fun terminalReplayUsesFrozenSessionAndRetriesInterruptedCleanup() = runBlocking {
        val boot = ActiveFlightStore.bootCount(context)
        val ending = FlightEnding(true, 601_000L)
        val checkpoint = FlightCheckpoint(boot, android.os.SystemClock.elapsedRealtime(), 1_200_000.0, 600_000L)
        store.save(savedFlight(checkpoint, ending).copy(chargePending = true))
        testRepository.failClear = true
        startRecovery()
        withTimeout(10_000) {
            while (testRepository.sessions.isEmpty()) delay(25)
        }
        assertFalse(readJournal().flight.finished)
        destroyService()
        testRepository.failClear = false
        startRecovery()
        withTimeout(10_000) {
            while (!readJournal().flight.finished) delay(25)
        }
        val session = testRepository.sessions.getValue("durable-flight")
        assertEquals(1, testRepository.sessions.size)
        assertEquals(ending.endTime, session.endTime)
        assertTrue(session.isCompleted)
        assertEquals(10, session.durationMinutes)
        assertEquals("NRT", testRepository.destination)
        assertEquals(2, testRepository.balance)
        assertEquals(1, testRepository.clearCount)
    }
}
