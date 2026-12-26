package com.example.openflight4and.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.openflight4and.R
import com.example.openflight4and.data.local.AppDatabase
import com.example.openflight4and.model.FlightSession
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
    private lateinit var database: AppDatabase
    private lateinit var tickets: TicketRepository
    private var redeemResponse: () -> String = { """{"ok":true,"rewardAmount":10}""" }
    private val reportedErrors = mutableListOf<Throwable>()

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + storeJob)) {
            storageDirectory.root.resolve("tickets.preferences_pb")
        }
        tickets = TicketRepository(
            context,
            getIdToken = { null },
            reportDataError = { _, error -> reportedErrors += error },
            preferencesStore = store,
            api = TicketApi { path, token, body ->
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
