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
    private var redeemResponse: suspend () -> String = { """{"ok":true,"rewardAmount":10}""" }
    private var redeemRequestCount = 0
    private var expectedRedeemToken: String? = null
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
                if (path == "/tickets/merge") {
                    assertEquals(0, Json.parseToJsonElement(body).jsonObject.getValue("localTicketCount").jsonPrimitive.content.toInt())
                    return@TicketApi mergeTickets(token)
                }
                assertEquals("/redeem", path)
                assertEquals(expectedRedeemToken, token)
                val request = Json.parseToJsonElement(body).jsonObject
                assertEquals("TEST_CODE", request.getValue("code").jsonPrimitive.content)
                assertTrue(request.getValue("deviceId").jsonPrimitive.content.isNotBlank())
                redeemRequestCount++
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
    fun signedInRedeemWaitsForPendingSyncAndAddsEventsQueuedDuringRequest() = runBlocking {
        linkAccount("A")
        authenticatedUid = "A"
        expectedRedeemToken = "token-A"
        val redeemStarted = CompletableDeferred<Unit>()
        val releaseRedeem = CompletableDeferred<Unit>()
        redeemResponse = {
            redeemStarted.complete(Unit)
            releaseRedeem.await()
            """{"ok":true,"rewardAmount":10,"ticketCount":10}"""
        }
        postEvent = { token, _ ->
            assertEquals("token-A", token)
            """{"ok":true,"ticketCount":11}"""
        }

        withTimeout(5_000) {
            val redeem = async(testDispatcher) { tickets.redeemCode("test_code") }
            redeemStarted.await()
            val checkIn = async(testDispatcher) { tickets.claimDailyCheckIn() }
            store.data.first { it[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS]?.contains("\"ownerUid\":\"A\"") == true }
            releaseRedeem.complete(Unit)
            assertTrue(redeem.await() is RedeemCodeResult.Success)
            assertTrue(checkIn.await() is DailyCheckInResult.Success)
        }

        assertEquals(11, tickets.flightTickets.first())
        assertTrue(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS].isNullOrBlank())
    }

    @Test
    fun signedInRedeemStopsWhenPendingEventOutcomeIsUnknown() = runBlocking {
        linkAccount("A")
        authenticatedUid = "A"
        expectedRedeemToken = "token-A"
        postEvent = { _, _ -> throw IOException("Event response lost") }
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Success)
        assertTrue(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS].orEmpty().contains("ownerUid"))

        assertTrue(tickets.redeemCode("test_code") is RedeemCodeResult.Error)
        assertEquals(0, redeemRequestCount)
        assertEquals(1, tickets.flightTickets.first())
        assertTrue(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS].orEmpty().contains("ownerUid"))
    }

    @Test
    fun signedInRedeemRetriesAnUncertainEventBeforeSendingCode() = runBlocking {
        linkAccount("A")
        authenticatedUid = "A"
        expectedRedeemToken = "token-A"
        var eventAttempts = 0
        postEvent = { _, _ ->
            eventAttempts++
            if (eventAttempts == 1) throw IOException("Event response lost after server commit")
            """{"ok":true,"ticketCount":11}"""
        }
        redeemResponse = { """{"ok":true,"rewardAmount":10,"ticketCount":21}""" }

        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Success)
        assertTrue(tickets.redeemCode("test_code") is RedeemCodeResult.Success)

        assertEquals(2, eventAttempts)
        assertEquals(1, redeemRequestCount)
        assertEquals(21, tickets.flightTickets.first())
        assertTrue(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS].isNullOrBlank())
    }

    @Test
    fun signedInRedeemRetryDoesNotDuplicateCodeHistoryOrAcceptMissingBalance() = runBlocking {
        linkAccount("A")
        authenticatedUid = "A"
        expectedRedeemToken = "token-A"
        redeemResponse = { """{"ok":true,"rewardAmount":10,"ticketCount":10}""" }

        assertTrue(tickets.redeemCode("test_code") is RedeemCodeResult.Success)
        assertTrue(tickets.redeemCode("TEST_CODE") is RedeemCodeResult.Success)
        assertEquals(10, tickets.flightTickets.first())
        assertEquals(1, tickets.ticketHistory.first().count { it.title == context.getString(R.string.repo_redeem_title) })

        redeemResponse = { """{"ok":true,"rewardAmount":10}""" }
        assertTrue(tickets.redeemCode("test_code") is RedeemCodeResult.Error)
        assertEquals(10, tickets.flightTickets.first())
        assertEquals(1, tickets.ticketHistory.first().count { it.title == context.getString(R.string.repo_redeem_title) })
    }

    @Test
    fun anonymousRedeemKeepsHistoryForEachReward() = runBlocking {
        assertTrue(tickets.redeemCode("test_code") is RedeemCodeResult.Success)
        assertTrue(tickets.redeemCode("test_code") is RedeemCodeResult.Success)
        assertEquals(20, tickets.flightTickets.first())
        assertEquals(2, tickets.ticketHistory.first().count { it.title == context.getString(R.string.repo_redeem_title) })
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

        assertEquals(1, tickets.flightTickets.first())
        val pending = requireNotNull(store.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
        assertTrue(pending.contains("\"ownerUid\":\"B\""))
        assertFalse(pending.contains("\"ownerUid\":\"A\""))
        linkAccount("A")
        assertEquals(99, tickets.flightTickets.first())
        linkAccount("B")
        assertEquals(1, tickets.flightTickets.first())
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
    fun walletBalanceReturnsToSameUidAfterSignOutAndAnotherAccount() = runBlocking {
        linkAccount("A")
        store.edit { it[AppPreferenceKeys.walletBalance("uid_A")] = 7 }
        assertEquals(7, tickets.flightTickets.first())
        signOutFromStore()
        assertEquals(0, tickets.flightTickets.first())
        linkAccount("B")
        assertEquals(0, tickets.flightTickets.first())
        store.edit { it[AppPreferenceKeys.walletBalance("uid_B")] = 3 }
        assertEquals(3, tickets.flightTickets.first())
        linkAccount("A")
        assertEquals(7, tickets.flightTickets.first())
    }

    @Test
    fun legacySharedBalanceRemainsUnattributedAndPreserved() = runBlocking {
        store.edit { it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 9 }
        linkAccount("A")
        assertEquals(0, tickets.flightTickets.first())
        signOutFromStore()
        assertEquals(0, tickets.flightTickets.first())
        assertFalse(tickets.canStartFlight().success)
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Success)
        val preferences = store.data.first()
        assertEquals(1, preferences[AppPreferenceKeys.walletBalance("signed_out_local")])
        assertNull(preferences[AppPreferenceKeys.walletBalance("legacy_local")])
        assertEquals(9, preferences[AppPreferenceKeys.KEY_FLIGHT_TICKETS])
        assertNull(preferences[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
        linkAccount("B")
        assertEquals(0, tickets.flightTickets.first())
    }

    @Test
    fun legacyWalletRemainsLocalAcrossAccountSwitchAndDoesNotSeedTwice() = runBlocking {
        val originalHistory = "[]"
        store.edit {
            it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 4
            it[AppPreferenceKeys.KEY_TICKET_HISTORY] = originalHistory
            it[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS] =
                """[{"clientEventId":"ownerless","eventCode":"D","delta":1,"title":"","detail":"","createdAt":0}]"""
        }
        linkAccount("A")
        assertEquals(0, tickets.flightTickets.first())
        signOutFromStore()
        assertEquals(0, tickets.flightTickets.first())
        assertFalse(tickets.consumeTicketForLongFlight().success)
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Success)
        assertEquals(1, tickets.flightTickets.first())
        assertEquals(1, tickets.consumeTicketForLongFlight().spent)
        assertEquals(0, tickets.flightTickets.first())
        linkAccount("B")
        assertEquals(0, tickets.flightTickets.first())
        signOutFromStore()
        assertEquals(0, tickets.flightTickets.first())
        tickets.syncPendingTicketEvents()

        val preferences = store.data.first()
        assertEquals(4, preferences[AppPreferenceKeys.KEY_FLIGHT_TICKETS])
        assertEquals(originalHistory, preferences[AppPreferenceKeys.KEY_TICKET_HISTORY])
        assertNull(preferences[AppPreferenceKeys.walletBalance("legacy_local")])
        assertEquals(0, preferences[AppPreferenceKeys.walletBalance("signed_out_local")])
        assertEquals(4, tickets.legacyTicketData.first().balance)
        assertEquals("ownerless", Json.parseToJsonElement(requireNotNull(preferences[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])).jsonArray.single().jsonObject.getValue("clientEventId").jsonPrimitive.content)
        assertEquals(0, tickets.mergeLocalTicketsWithAccount("B", 0))
        assertEquals(0, tickets.flightTickets.first())
    }

    @Test
    fun legacyBalanceCannotBeSpentAndNewSignedOutWalletSpendsAtomically() = runBlocking {
        store.edit { it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 1 }
        assertFalse(tickets.consumeTicketForLongFlight().success)
        assertEquals(1, tickets.legacyTicketData.first().balance)
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Success)
        val results = kotlinx.coroutines.coroutineScope {
            listOf(
                async(Dispatchers.IO) { tickets.consumeTicketForLongFlight() },
                async(Dispatchers.IO) { tickets.consumeTicketForLongFlight() }
            ).map { it.await() }
        }
        assertEquals(1, results.count { it.success })
        assertEquals(0, tickets.flightTickets.first())
        assertEquals(1, tickets.legacyTicketData.first().balance)
        assertFalse(tickets.canStartFlight().success)
        tickets.resetTicketData()
        val reset = store.data.first()
        assertNull(reset[AppPreferenceKeys.KEY_FLIGHT_TICKETS])
        assertNull(reset[AppPreferenceKeys.KEY_TICKET_HISTORY])
        assertNull(reset[AppPreferenceKeys.KEY_LEGACY_WALLET_INITIALIZED])
        assertEquals(0, tickets.flightTickets.first())
    }

    @Test
    fun malformedLegacyHistoryRemainsAvailableForRecoveryAcrossAccountSwitch() = runBlocking {
        store.edit {
            it[AppPreferenceKeys.KEY_FLIGHT_TICKETS] = 9
            it[AppPreferenceKeys.KEY_TICKET_HISTORY] = "{invalid"
        }
        linkAccount("A")
        val legacy = tickets.legacyTicketData.first()
        assertEquals(9, legacy.balance)
        assertTrue(legacy.historyCorrupted)
        assertEquals("{invalid", store.data.first()[AppPreferenceKeys.KEY_TICKET_HISTORY])
        linkAccount("B")
        assertEquals(legacy, tickets.legacyTicketData.first())
    }

    @Test
    fun dailyAndAdRewardLimitsRemainDeviceSharedAcrossAccountSwitch() = runBlocking {
        linkAccount("A")
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Success)
        assertEquals(1, tickets.rewardTicketsFromAd().grantedAmount)
        linkAccount("B")
        assertTrue(tickets.claimDailyCheckIn() is DailyCheckInResult.Error)
        val secondAd = tickets.rewardTicketsFromAd()
        assertEquals(1, secondAd.grantedAmount)
        assertEquals(1, tickets.flightTickets.first())
        linkAccount("A")
        assertEquals(2, tickets.flightTickets.first())
    }

    @Test
    fun redeemResponseAfterAccountSwitchDoesNotChangeOtherWallet() = runBlocking {
        linkAccount("A")
        authenticatedUid = "A"
        expectedRedeemToken = "token-A"
        val responseStarted = CompletableDeferred<Unit>()
        val releaseResponse = CompletableDeferred<Unit>()
        redeemResponse = {
            runBlocking {
                responseStarted.complete(Unit)
                releaseResponse.await()
            }
            """{"ok":true,"rewardAmount":5,"ticketCount":88}"""
        }
        withTimeout(5_000) {
            val redeem = async(testDispatcher) { tickets.redeemCode("test_code") }
            responseStarted.await()
            linkAccount("B")
            releaseResponse.complete(Unit)
            assertTrue(redeem.await() is RedeemCodeResult.Error)
        }
        assertEquals(0, tickets.flightTickets.first())
        linkAccount("A")
        assertEquals(0, tickets.flightTickets.first())
        assertTrue(tickets.ticketHistory.first().isEmpty())
    }

    @Test
    fun anonymousRedeemDoesNotRequestFirebaseTokenEvenWhenSessionExists() = runBlocking {
        authenticatedUid = "stale-session-user"
        expectedRedeemToken = null
        assertTrue(tickets.redeemCode("test_code") is RedeemCodeResult.Success)
        assertEquals(10, tickets.flightTickets.first())
    }

    @Test
    fun legacyLocalWalletCannotCollideWithUidNamedLegacyLocal() = runBlocking {
        store.edit {
            it[AppPreferenceKeys.walletBalance("legacy_local")] = 2
            it[AppPreferenceKeys.walletBalance("uid_legacy_local")] = 8
            it[AppPreferenceKeys.KEY_LEGACY_WALLET_INITIALIZED] = true
        }
        assertEquals(0, tickets.flightTickets.first())
        assertEquals(2, tickets.legacyTicketData.first().previousLocalBalance)
        linkAccount("legacy_local")
        assertEquals(8, tickets.flightTickets.first())
    }

    @Test
    fun anonymousRedeemUsesNewWalletAndLeavesPreviousLocalBalanceUntouched() = runBlocking {
        store.edit {
            it[AppPreferenceKeys.walletBalance("legacy_local")] = 2
            it[AppPreferenceKeys.KEY_LEGACY_WALLET_INITIALIZED] = true
        }

        assertTrue(tickets.redeemCode("test_code") is RedeemCodeResult.Success)
        assertEquals(10, tickets.flightTickets.first())
        val preferences = store.data.first()
        assertEquals(2, preferences[AppPreferenceKeys.walletBalance("legacy_local")])
        assertEquals(10, preferences[AppPreferenceKeys.walletBalance("signed_out_local")])
    }

    private suspend fun signOutFromStore() {
        store.edit {
            it.remove(AppPreferenceKeys.KEY_ACCOUNT_FIREBASE_UID)
            it.remove(AppPreferenceKeys.KEY_ACCOUNT_USER_CODE)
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
    fun loginDoesNotMergeStaleCachedAccountBalanceIntoServer() = runBlocking {
        linkAccount("A")
        authenticatedUid = "A"
        store.edit { it[AppPreferenceKeys.walletBalance("uid_A")] = 10 }
        mergeTickets = { """{"ok":true,"ticketCount":3}""" }
        assertEquals(3, tickets.mergeLocalTicketsWithAccount("A", 3))
        assertEquals(3, tickets.flightTickets.first())
    }

    @Test
    fun pendingOfflineRewardIsNotIncludedInMergeAndThenAppliedAgain() = runBlocking {
        linkAccount("A")
        store.edit { it[AppPreferenceKeys.walletBalance("uid_A")] = 1 }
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
        store.edit { it[AppPreferenceKeys.walletBalance("uid_A")] = 1 }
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
                isCompleted = true
            )
        )

        val recent = repository.recentSessions.first()
        val totalFlights = repository.totalFlights.first()
        val totalDistance = repository.totalDistance.first()
        val totalFocusMinutes = repository.totalFocusMinutes.first()

        assertEquals(1, recent.size)
        assertEquals("OF101", recent.first().flightNumber)
        assertEquals(1, totalFlights)
        assertEquals(1200, totalDistance)
        assertEquals(95, totalFocusMinutes)
    }

}
