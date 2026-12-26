package com.example.openflight4and.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.openflight4and.R
import com.example.openflight4and.data.local.AppDatabase
import com.example.openflight4and.model.FlightSession
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppRepositoryInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule
    val storageDirectory = TemporaryFolder(context.cacheDir)

    private val storeJob = SupervisorJob()
    private val testDispatcher = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private lateinit var database: AppDatabase
    private lateinit var tickets: TicketRepository
    private lateinit var store: DataStore<Preferences>
    private var authenticatedUid: String? = null
    private var postEvent: suspend (String?, String) -> String = { _, _ -> error("Unexpected ticket event") }
    private var mergeTickets: suspend (String?) -> String = { error("Unexpected ticket merge") }
    private var redeemResponse: () -> String = { """{"ok":true,"rewardAmount":10}""" }
    private val reportedErrors = mutableListOf<Throwable>()

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + storeJob)) {
            storageDirectory.root.resolve("tickets.preferences_pb")
        }
        tickets = TicketRepository(
            context,
            getIdToken = { uid -> authenticatedUid?.takeIf { it == uid }?.let { "token-$it" } },
            reportDataError = { _, error -> reportedErrors += error },
            preferencesStore = store,
            api = TicketApi { path, token, body ->
                if (path == "/tickets/events") return@TicketApi postEvent(token, body)
                if (path == "/tickets/merge") return@TicketApi mergeTickets(token)
                assertEquals("/redeem", path)
                assertNull(token)
                val request = Json.parseToJsonElement(body).jsonObject
                assertEquals("TEST_CODE", request.getValue("code").jsonPrimitive.content)
                assertTrue(request.getValue("deviceId").jsonPrimitive.content.isNotBlank())
                redeemResponse()
            }
        )
    }

    @After
    fun tearDown() = runBlocking {
        storeJob.cancelAndJoin()
        testDispatcher.close()
        database.close()
    }

    @Test
    fun dailyCheckInAndRedeemCodePersistTicketHistoryInDataStore() = runBlocking {
        val checkInResult = tickets.claimDailyCheckIn()
        val redeemResult = tickets.redeemCode("test_code")

        assertTrue(checkInResult is DailyCheckInResult.Success)
        assertTrue(redeemResult is RedeemCodeResult.Success)
        assertEquals(11, tickets.flightTickets.first())

        val deltas = tickets.ticketHistory.first().associate { it.title to it.amount }
        assertEquals(
            mapOf(
                context.getString(R.string.repo_redeem_title) to 10,
                context.getString(R.string.repo_daily_check_in_title) to 1
            ),
            deltas
        )
    }

    @Test
    fun redeemNetworkFailureDoesNotMutateBalanceOrHistory() = runBlocking {
        redeemResponse = { throw IOException("Network unavailable") }
        assertTrue(tickets.redeemCode("test_code") is RedeemCodeResult.Error)
        assertEquals(0, tickets.flightTickets.first())
        assertTrue(tickets.ticketHistory.first().isEmpty())
        assertTrue(reportedErrors.single() is IOException)
    }

    @Test
    fun redeemCancellationPropagatesWithoutMutatingTickets() = runBlocking {
        redeemResponse = { throw CancellationException("Cancelled") }
        var cancelled = false
        try {
            tickets.redeemCode("test_code")
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(0, tickets.flightTickets.first())
        assertTrue(tickets.ticketHistory.first().isEmpty())
        assertTrue(reportedErrors.isEmpty())
    }

    @Test
    fun signedOutWalletAllowsOneCheckInAndOneSpend() = runBlocking {
        assertFalse(tickets.canStartFlight().success)
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Success)
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Error)
        assertTrue(tickets.canStartFlight().success)
        assertEquals(1, tickets.consumeTicketForLongFlight().spent)
        assertFalse(tickets.consumeTicketForLongFlight().success)
        assertEquals(0, tickets.flightTickets.first())
        assertEquals(setOf(-1, 1), tickets.ticketHistory.first().map { it.amount }.toSet())
        assertEquals(2, tickets.ticketHistory.first().size)
    }

    @Test
    fun concurrentRetriesForSameFlightChargeOnlyOnce() = runBlocking {
        store.edit { it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 3 }

        val results = (1..8).map {
            async(Dispatchers.IO) { tickets.consumeTicketForLongFlight("same-flight") }
        }.map { it.await() }

        assertEquals(1, results.count { it.spent == 1 })
        assertEquals(7, results.count { it.success && it.spent == 0 })
        assertEquals(2, tickets.flightTickets.first())
        assertEquals(1, tickets.ticketHistory.first().size)
    }

    @Test
    fun insufficientFundsDoesNotRememberFlightAndRetryCanCharge() = runBlocking {
        val first = tickets.consumeTicketForLongFlight("retry-flight")
        assertFalse(first.success)
        assertNull(store.data.first()[AppPreferenceKeys.KEY_CHARGED_FLIGHT_IDS])

        store.edit { it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 1 }
        val retry = tickets.consumeTicketForLongFlight("retry-flight")

        assertTrue(retry.success)
        assertEquals(1, retry.spent)
        assertEquals(0, tickets.flightTickets.first())
        assertEquals(1, tickets.ticketHistory.first().size)
    }

    @Test
    fun differentFlightsEachChargeAndCreateDistinctEvents() = runBlocking {
        store.edit { it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 2 }
        linkAccount("A")

        val first = tickets.consumeTicketForLongFlight("flight-one")
        val second = tickets.consumeTicketForLongFlight("flight-two")
        val events = Json.parseToJsonElement(
            requireNotNull(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
        ).jsonArray.map { it.jsonObject.getValue("clientEventId").jsonPrimitive.content }

        assertEquals(1, first.spent)
        assertEquals(1, second.spent)
        assertEquals(0, tickets.flightTickets.first())
        assertEquals(2, tickets.ticketHistory.first().size)
        assertEquals(2, events.toSet().size)
    }

    @Test
    fun chargeRetryAfterOwnerTransitionKeepsOriginalPendingOwnerAndEventId() = runBlocking {
        store.edit { it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 1 }
        linkAccount("A")
        assertEquals(1, tickets.consumeTicketForLongFlight("owned-flight").spent)
        val firstPending = requireNotNull(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
        linkAccount("B")

        val retry = tickets.consumeTicketForLongFlight("owned-flight")
        val pending = requireNotNull(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])

        assertTrue(retry.success)
        assertEquals(0, retry.spent)
        assertEquals(firstPending, pending)
        assertTrue(pending.contains("\"ownerUid\":\"A\""))
        assertEquals(0, tickets.flightTickets.first())
        assertEquals(1, tickets.ticketHistory.first().size)
    }

    @Test
    fun syncedChargeRemainsIdempotentAfterPendingEventIsRemoved() = runBlocking {
        store.edit { it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 1 }
        linkAccount("A")
        authenticatedUid = "A"
        postEvent = { _, _ -> """{"ok":true,"ticketCount":0}""" }

        val first = tickets.consumeTicketForLongFlight("synced-flight")
        assertEquals(1, first.spent)
        assertNull(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])

        val retry = tickets.consumeTicketForLongFlight("synced-flight")
        assertTrue(retry.success)
        assertEquals(0, retry.spent)
        assertEquals(0, tickets.flightTickets.first())
        assertEquals(1, tickets.ticketHistory.first().size)
    }

    @Test
    fun corruptChargedFlightLedgerFailsClosedAndPreservesOriginalValue() = runBlocking {
        val corruptLedger = "not-json"
        store.edit {
            it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 2
            it[AppPreferenceKeys.KEY_CHARGED_FLIGHT_IDS] = corruptLedger
        }

        val result = tickets.consumeTicketForLongFlight("corrupt-ledger-flight")

        assertFalse(result.success)
        assertEquals(0, result.spent)
        assertEquals(context.getString(R.string.repo_ticket_charge_unavailable), result.message)
        assertEquals(2, tickets.flightTickets.first())
        assertTrue(tickets.ticketHistory.first().isEmpty())
        assertEquals(corruptLedger, store.data.first()[AppPreferenceKeys.KEY_CHARGED_FLIGHT_IDS])
        assertEquals(1, reportedErrors.size)
    }

    @Test
    fun serverEventIdCollisionKeepsChargePendingAndDoesNotChargeAgain() = runBlocking {
        store.edit { it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 1 }
        linkAccount("A")
        authenticatedUid = "A"
        val eventId = java.util.UUID.nameUUIDFromBytes(
            "openflight:flight-ticket-charge:collision-flight".toByteArray(Charsets.UTF_8)
        ).toString()
        var sends = 0
        postEvent = { _, body ->
            sends++
            assertTrue(body.contains(eventId))
            """{"ok":false,"error":"Ticket event ID conflict","ticketCount":42}"""
        }

        val first = tickets.consumeTicketForLongFlight("collision-flight")
        val pendingAfterFirst = requireNotNull(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
        val retry = tickets.consumeTicketForLongFlight("collision-flight")

        assertEquals(1, first.spent)
        assertTrue(retry.success)
        assertEquals(0, retry.spent)
        assertEquals(0, tickets.flightTickets.first())
        assertEquals(1, tickets.ticketHistory.first().size)
        assertEquals(pendingAfterFirst, store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
        assertEquals(2, sends)
    }

    @Test
    fun pendingEventsStayWithTheirAccountAndLegacyEventsStayUnsent() = runBlocking {
        val legacy = """{"clientEventId":"legacy","eventCode":"D","delta":1,"title":"","detail":"","createdAt":0}"""
        store.edit { it[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS] = "[$legacy]" }
        linkAccount("A")
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Success)

        linkAccount("B")
        authenticatedUid = "B"
        tickets.syncPendingTicketEvents()

        linkAccount("A")
        authenticatedUid = "A"
        postEvent = { token, body ->
            assertEquals("token-A", token)
            assertFalse(body.contains("legacy"))
            """{"ok":true,"ticketCount":1}"""
        }
        tickets.syncPendingTicketEvents()
        val pending = store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS]
        assertEquals(Json.parseToJsonElement("[$legacy]"), Json.parseToJsonElement(requireNotNull(pending)))
    }

    @Test
    fun responseForPreviousAccountDoesNotRemoveNewEventsOrOverwriteBalance() = runBlocking {
        linkAccount("A")
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Success)
        authenticatedUid = "A"
        val sendStarted = CompletableDeferred<Unit>()
        val releaseResponse = CompletableDeferred<Unit>()
        postEvent = { token, _ ->
            assertEquals("token-A", token)
            sendStarted.complete(Unit)
            releaseResponse.await()
            """{"ok":true,"ticketCount":99}"""
        }

        withTimeout(5_000) {
            val sync = async(testDispatcher) { tickets.syncPendingTicketEvents() }
            sendStarted.await()
            linkAccount("B")
            authenticatedUid = null
            val reward = async(testDispatcher) { tickets.rewardTicketsFromAd() }
            store.data.first { prefs ->
                prefs[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS]?.contains("\"ownerUid\":\"B\"") == true
            }
            releaseResponse.complete(Unit)
            sync.await()
            assertEquals(1, reward.await().grantedAmount)
        }

        assertEquals(2, tickets.flightTickets.first())
        val pending = requireNotNull(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
        assertTrue(pending.contains("\"ownerUid\":\"B\""))
        assertFalse(pending.contains("\"ownerUid\":\"A\""))
    }

    @Test
    fun addingOfflineEventDoesNotDropEventsBeyondPreviousQueueLimit() = runBlocking {
        linkAccount("A")
        val original = (1..200).joinToString(",", "[", "]") { id ->
            """{"clientEventId":"event-$id","eventCode":"D","delta":1,"title":"","detail":"","createdAt":0,"ownerUid":"A"}"""
        }
        store.edit { it[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS] = original }
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Success)

        val pending = requireNotNull(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
        val events = Json.parseToJsonElement(pending).jsonArray
        assertEquals(201, events.size)
        assertEquals("event-1", events.first().jsonObject.getValue("clientEventId").jsonPrimitive.content)
    }

    private suspend fun linkAccount(uid: String) {
        store.edit {
            it[AppPreferenceKeys.KEY_ACCOUNT_FIREBASE_UID] = uid
            it[AppPreferenceKeys.KEY_ACCOUNT_USER_CODE] = "code-$uid"
        }
    }

    @Test
    fun loginMergeMatchesAccountAndIgnoresResponseAfterAccountSwitch() = runBlocking {
        linkAccount("A")
        authenticatedUid = "B"
        assertEquals(4, tickets.mergeLocalTicketsWithAccount("A", 4))
        assertEquals(0, tickets.flightTickets.first())

        authenticatedUid = "A"
        mergeTickets = { token ->
            assertEquals("token-A", token)
            linkAccount("B")
            authenticatedUid = "B"
            """{"ok":true,"ticketCount":42}"""
        }
        assertEquals(4, tickets.mergeLocalTicketsWithAccount("A", 4))
        assertEquals(0, tickets.flightTickets.first())
    }

    @Test
    fun pendingOfflineRewardIsNotIncludedInMergeAndThenAppliedAgain() = runBlocking {
        linkAccount("A")
        store.edit { it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 1 }
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Success)
        assertEquals(2, tickets.flightTickets.first())
        authenticatedUid = "A"
        var sends = 0
        postEvent = { token, _ ->
            assertEquals("token-A", token)
            sends++
            """{"ok":true,"ticketCount":2}"""
        }

        assertEquals(2, tickets.mergeLocalTicketsWithAccount("A", 1))
        assertEquals(2, tickets.flightTickets.first())
        assertEquals(1, sends)
        assertNull(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
    }

    @Test
    fun lostEventResponseDoesNotDoubleCountPendingRewardOnLogin() = runBlocking {
        linkAccount("A")
        store.edit { it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 1 }
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Success)
        authenticatedUid = "A"
        postEvent = { _, _ -> throw IOException("Response lost") }

        assertEquals(2, tickets.mergeLocalTicketsWithAccount("A", 2))
        assertEquals(2, tickets.flightTickets.first())
        assertTrue(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS] != null)
        assertTrue(reportedErrors.single() is IOException)

        postEvent = { _, _ -> """{"ok":true,"ticketCount":2}""" }
        tickets.syncPendingTicketEvents()
        assertEquals(2, tickets.flightTickets.first())
        assertNull(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
    }

    @Test
    fun eventAddedWhileMergeIsInFlightRemainsInDisplayedBalance() = runBlocking {
        linkAccount("A")
        authenticatedUid = "A"
        val mergeStarted = CompletableDeferred<Unit>()
        val releaseMerge = CompletableDeferred<Unit>()
        mergeTickets = {
            mergeStarted.complete(Unit)
            releaseMerge.await()
            """{"ok":true,"ticketCount":5}"""
        }
        val eventStarted = CompletableDeferred<Unit>()
        val releaseEvent = CompletableDeferred<Unit>()
        postEvent = { _, _ ->
            eventStarted.complete(Unit)
            releaseEvent.await()
            """{"ok":true,"ticketCount":6}"""
        }

        withTimeout(5_000) {
            val merging = async(testDispatcher) { tickets.mergeLocalTicketsWithAccount("A", 5) }
            mergeStarted.await()
            val reward = async(testDispatcher) { tickets.rewardTicketsFromAd() }
            store.data.first { prefs -> prefs[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS] != null }
            releaseMerge.complete(Unit)
            eventStarted.await()
            assertEquals(6, tickets.flightTickets.first())
            releaseEvent.complete(Unit)
            assertEquals(6, merging.await())
            assertEquals(1, reward.await().grantedAmount)
        }
        assertEquals(6, tickets.flightTickets.first())
    }

    @Test
    fun saveSessionPersistsCompletedFlightsInRoomBackedFlows() = runBlocking {
        val repository = FlightSessionRepository(database.flightSessionDao())
        repository.saveSession(
            FlightSession(
                flightNumber = "OF101",
                originIata = "ICN",
                originName = "Incheon Intl",
                destinationIata = "NRT",
                destinationName = "Narita Intl",
                seatNumber = "1A",
                focusCategory = "Focus",
                distanceKm = 1200,
                durationMinutes = 95,
                startTime = 1000L,
                endTime = 2000L,
                isCompleted = true,
                flightId = "r05-flight-001"
            )
        )

        val recent = repository.recentSessions.first()
        val totalFlights = repository.totalFlights.first()
        val totalDistance = repository.totalDistance.first()
        val totalFocusMinutes = repository.totalFocusMinutes.first()

        assertEquals(1, recent.size)
        assertEquals("OF101", recent.first().flightNumber)
        assertEquals("r05-flight-001", recent.first().flightId)
        assertEquals(1, totalFlights)
        assertEquals(1200, totalDistance)
        assertEquals(95, totalFocusMinutes)
    }

}
