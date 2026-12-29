package com.example.openflight4and.ui

import com.example.openflight4and.FakeAppRepository
import com.example.openflight4and.MainDispatcherRule
import com.example.openflight4and.TestAirports
import com.example.openflight4and.data.AppRepositoryDataSource
import com.example.openflight4and.data.TicketSpendResult
import com.example.openflight4and.data.AirportLoadState
import com.example.openflight4and.data.UpdateRequirement
import com.example.openflight4and.data.VersionStatus
import com.example.openflight4and.model.FlightDraft
import com.example.openflight4and.model.FlightSession
import com.example.openflight4and.InFlightLaunchRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainScreenViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun requestBoardingPass_withoutDestination_emitsToast() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd))
        val viewModel = MainScreenViewModel(
            repository = repository,
            startFlightService = { _, _ -> },
            estimateFlight = { _, _ -> 1200 to 115 }
        )
        val eventDeferred = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.first()
        }

        viewModel.requestBoardingPass(ticketBalance = 1)
        advanceUntilIdle()

        assertTrue(eventDeferred.await() is MainScreenEvent.ShowToast)
    }

    @Test
    fun requestBoardingPass_whenValid_navigatesToBoardingPass() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd))
        repository.nextStartFlightResult = TicketSpendResult(success = true, spent = 0)
        val startedDrafts = mutableListOf<Pair<FlightDraft, Int>>()
        val viewModel = MainScreenViewModel(
            repository = repository,
            startFlightService = { draft, updateSeconds -> startedDrafts += draft to updateSeconds },
            estimateFlight = { _, _ -> 1200 to 115 }
        )
        val eventDeferred = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.first()
        }

        viewModel.updateDestination(TestAirports.hnd)
        viewModel.requestBoardingPass(ticketBalance = 1)
        advanceUntilIdle()

        assertTrue(startedDrafts.isEmpty())
        assertEquals(MainScreenEvent.NavigateToBoardingPass, eventDeferred.await())
    }

    @Test
    fun startFlightAfterBoardingPass_whenValid_startsServiceAndNavigates() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd))
        repository.nextStartFlightResult = TicketSpendResult(success = true, spent = 0, walletOwner = "uid_A")
        val startedDrafts = mutableListOf<Pair<FlightDraft, Int>>()
        val viewModel = MainScreenViewModel(
            repository = repository,
            startFlightService = { draft, updateSeconds -> startedDrafts += draft to updateSeconds },
            estimateFlight = { _, _ -> 1200 to 115 }
        )
        val eventDeferred = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.first()
        }

        viewModel.updateDestination(TestAirports.hnd)
        viewModel.startFlightAfterBoardingPass(
            sandboxTimeScale = 4f,
            notificationUpdateSeconds = 20
        )
        advanceUntilIdle()

        assertEquals(1, startedDrafts.size)
        assertEquals(20, startedDrafts.single().second)
        assertEquals(4f, startedDrafts.single().first.timeScale)
        val flightId = startedDrafts.single().first.flightId
        assertEquals("uid_A", startedDrafts.single().first.walletOwner)
        assertEquals(flightId, java.util.UUID.fromString(requireNotNull(flightId)).toString())
        assertEquals(flightId, viewModel.uiState.value.currentDraft.flightId)
        assertEquals(MainScreenEvent.NavigateToInFlight, eventDeferred.await())

        repository.currentLocation.value = TestAirports.hnd
        advanceUntilIdle()
        val active = viewModel.uiState.value.currentDraft
        assertEquals("ICN", active.origin.iata)
        assertEquals("HND", active.destination?.iata)
        assertEquals(1200, active.distanceKm)
        assertEquals(115, active.estimatedMinutes)
        viewModel.prepareNewFlight()
        assertEquals("HND", viewModel.uiState.value.currentDraft.origin.iata)
    }

    @Test
    fun boardingPassWithInvalidatedDestinationReturnsToSelection() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd))
        val viewModel = MainScreenViewModel(
            repository,
            startFlightService = { _, _ -> error("Invalid route started") },
            estimateFlight = { _, _ -> 1200 to 115 }
        )
        advanceUntilIdle()
        viewModel.updateDestination(TestAirports.hnd)
        viewModel.requestBoardingPass(ticketBalance = 1)
        repository.currentLocation.value = TestAirports.hnd
        repository.nextStartFlightResult = TicketSpendResult(success = false, spent = 0)
        advanceUntilIdle()
        val event = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.first()
        }
        viewModel.startFlightAfterBoardingPass(1f, 10)
        advanceUntilIdle()
        assertEquals(MainScreenEvent.ReselectDestination, event.await())
    }

    @Test
    fun repeatedBoardingWhileCheckingTicketsStartsOneFlight() = runTest {
        val fake = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd))
        val allowed = CompletableDeferred<TicketSpendResult>()
        var checks = 0
        val repository = object : AppRepositoryDataSource by fake {
            override suspend fun canStartFlight(estimatedMinutes: Int): TicketSpendResult {
                checks++
                return allowed.await()
            }
        }
        val starts = mutableListOf<FlightDraft>()
        val viewModel = MainScreenViewModel(repository, { draft, _ -> starts += draft }, { _, _ -> 1200 to 115 })
        advanceUntilIdle()
        viewModel.updateDestination(TestAirports.hnd)
        viewModel.startFlightAfterBoardingPass(1f, 10)
        runCurrent()
        viewModel.startFlightAfterBoardingPass(1f, 10)
        allowed.complete(TicketSpendResult(true, 0, walletOwner = "uid_A"))
        advanceUntilIdle()
        viewModel.startFlightAfterBoardingPass(1f, 10)
        advanceUntilIdle()
        assertEquals(1, checks)
        assertEquals(starts.single().flightId, viewModel.uiState.value.currentDraft.flightId)
        viewModel.prepareNewFlight()
        viewModel.updateDestination(TestAirports.hnd)
        viewModel.startFlightAfterBoardingPass(1f, 10)
        advanceUntilIdle()
        assertEquals(2, checks)
        assertEquals(2, starts.size)
        assertEquals(2, starts.map { it.flightId }.distinct().size)
    }

    @Test
    fun changedOriginDuringTicketCheckRequiresRouteReselection() = runTest {
        val fake = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd, TestAirports.lax))
        val allowStart = CompletableDeferred<TicketSpendResult>()
        val repository = object : AppRepositoryDataSource by fake {
            override suspend fun canStartFlight(estimatedMinutes: Int): TicketSpendResult {
                assertEquals(115, estimatedMinutes)
                return allowStart.await()
            }
        }
        val viewModel = MainScreenViewModel(
            repository,
            startFlightService = { _, _ -> error("Unchecked route started") },
            estimateFlight = { origin, _ -> if (origin.iata == "ICN") 1200 to 115 else 900 to 90 }
        )
        advanceUntilIdle()
        val event = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.first()
        }
        viewModel.updateDestination(TestAirports.lax)
        viewModel.startFlightAfterBoardingPass(1f, 10)
        runCurrent()
        fake.currentLocation.value = TestAirports.hnd
        runCurrent()
        allowStart.complete(TicketSpendResult(success = true, spent = 0))
        advanceUntilIdle()
        assertEquals(MainScreenEvent.ReselectDestination, event.await())
    }

    @Test
    fun validateSeatSelection_withoutTickets_returnsFalse() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd))
        val viewModel = MainScreenViewModel(
            repository = repository,
            startFlightService = { _, _ -> },
            estimateFlight = { _, _ -> 1200 to 115 }
        )

        viewModel.updateDestination(TestAirports.hnd)

        assertFalse(viewModel.validateSeatSelection(ticketBalance = 0))
    }

    @Test
    fun init_whenCurrentLocationExists_updatesDraftOriginToCurrentLocation() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd)).apply {
            currentLocation.value = TestAirports.hnd
        }

        val viewModel = MainScreenViewModel(
            repository = repository,
            startFlightService = { _, _ -> },
            estimateFlight = { _, _ -> 1200 to 115 }
        )

        advanceUntilIdle()

        assertEquals("HND", viewModel.uiState.value.currentLocation?.iata)
        assertEquals("HND", viewModel.uiState.value.currentDraft.origin.iata)
    }

    @Test
    fun init_withoutCurrentLocation_usesRecentSessionDestinationAsDefaultOrigin() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd)).apply {
            recentSessions.value = listOf(
                FlightSession(
                    flightNumber = "OF101",
                    originIata = "ICN",
                    originName = "Incheon Intl",
                    destinationIata = "HND",
                    destinationName = "Haneda Airport",
                    seatNumber = null,
                    focusCategory = null,
                    distanceKm = 1200,
                    durationMinutes = 115,
                    startTime = 1L,
                    endTime = 2L,
                    isCompleted = true
                )
            )
        }

        val viewModel = MainScreenViewModel(
            repository = repository,
            startFlightService = { _, _ -> },
            estimateFlight = { _, _ -> 1200 to 115 }
        )

        advanceUntilIdle()

        assertEquals("HND", viewModel.uiState.value.currentDraft.origin.iata)
    }

    @Test
    fun airportLoadCompletion_preservesRecentDestinationDefaultOrigin() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd)).apply {
            airports.value = AirportLoadState.Loading
            recentSessions.value = listOf(
                FlightSession(
                    flightNumber = "OF101",
                    originIata = "ICN",
                    originName = "Incheon Intl",
                    destinationIata = "HND",
                    destinationName = "Haneda Airport",
                    seatNumber = null,
                    focusCategory = null,
                    distanceKm = 1200,
                    durationMinutes = 115,
                    startTime = 1L,
                    endTime = 2L,
                    isCompleted = true
                )
            )
        }
        val viewModel = MainScreenViewModel(
            repository,
            startFlightService = { _, _ -> },
            estimateFlight = { origin, _ -> if (origin.iata == "HND") 8810 to 620 else 9630 to 680 }
        )

        advanceUntilIdle()
        viewModel.updateDestination(TestAirports.lax)
        repository.airports.value = AirportLoadState.Loaded(listOf(TestAirports.icn, TestAirports.hnd))
        advanceUntilIdle()

        assertEquals("HND", viewModel.uiState.value.currentDraft.origin.iata)
        assertEquals(8810, viewModel.uiState.value.currentDraft.distanceKm)
        assertEquals(620, viewModel.uiState.value.currentDraft.estimatedMinutes)
        assertEquals(listOf(TestAirports.icn, TestAirports.hnd), viewModel.uiState.value.allAirports)
    }

    @Test
    fun airportLoadCompletionReplacesBootstrapOriginWithLoadedAirportMetadata() = runTest {
        val repository = FakeAppRepository().apply {
            airports.value = AirportLoadState.Loading
        }
        val viewModel = MainScreenViewModel(repository, startFlightService = { _, _ -> })

        assertEquals("ICN", viewModel.uiState.value.currentDraft.origin.iata)
        repository.airports.value = AirportLoadState.Loaded(listOf(TestAirports.icn))
        advanceUntilIdle()

        assertEquals(TestAirports.icn, viewModel.uiState.value.currentDraft.origin)
    }

    @Test
    fun inflightLaunchRequest_waitsForAirportsBeforeResolvingIataCodes() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd)).apply {
            airports.value = AirportLoadState.Loading
        }
        val viewModel = MainScreenViewModel(
            repository = repository,
            startFlightService = { _, _ -> },
            estimateFlight = { origin, destination ->
                if (origin.iata == "HND" && destination.iata == "ICN") 6543 to 520 else 1200 to 115
            },
            isFlightServiceRunning = { true }
        )

        val handling = backgroundScope.async {
            viewModel.handleInflightLaunchRequest(
                InFlightLaunchRequest("HND", "ICN", 115)
            )
        }
        runCurrent()

        assertFalse(handling.isCompleted)
        repository.airports.value = AirportLoadState.Loaded(listOf(TestAirports.icn, TestAirports.hnd))
        advanceUntilIdle()

        assertTrue(handling.await())
        repository.currentLocation.value = TestAirports.icn
        advanceUntilIdle()
        assertEquals("HND", viewModel.uiState.value.currentDraft.origin.iata)
        assertEquals("ICN", viewModel.uiState.value.currentDraft.destination?.iata)
        assertEquals(115, viewModel.uiState.value.currentDraft.estimatedMinutes)
        assertEquals(6543, viewModel.uiState.value.currentDraft.distanceKm)
    }

    @Test
    fun init_whenRequiredUpdateExists_exposesRequiredUpdateOnly() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd)).apply {
            nextVersionStatus = VersionStatus(
                currentVersion = "2.7.9",
                allowedVersion = "2.8.0",
                recentVersion = "2.8.1",
                requirement = UpdateRequirement.REQUIRED
            )
        }

        val viewModel = MainScreenViewModel(
            repository = repository,
            startFlightService = { _, _ -> },
            estimateFlight = { _, _ -> 1200 to 115 }
        )

        advanceUntilIdle()

        assertEquals(UpdateRequirement.REQUIRED, viewModel.uiState.value.requiredUpdate?.requirement)
        assertEquals(null, viewModel.uiState.value.recommendedUpdate)
    }

    @Test
    fun dismissRecommendedUpdate_clearsRecommendedState() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd)).apply {
            nextVersionStatus = VersionStatus(
                currentVersion = "2.7.9",
                allowedVersion = "2.7.0",
                recentVersion = "2.8.0",
                requirement = UpdateRequirement.RECOMMENDED
            )
        }

        val viewModel = MainScreenViewModel(
            repository = repository,
            startFlightService = { _, _ -> },
            estimateFlight = { _, _ -> 1200 to 115 }
        )

        advanceUntilIdle()
        assertEquals(UpdateRequirement.RECOMMENDED, viewModel.uiState.value.recommendedUpdate?.requirement)

        viewModel.dismissRecommendedUpdate()

        assertEquals(null, viewModel.uiState.value.recommendedUpdate)
    }
}
