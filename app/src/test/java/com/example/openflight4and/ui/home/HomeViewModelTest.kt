package com.example.openflight4and.ui.home

import com.example.openflight4and.FakeAppRepository
import com.example.openflight4and.MainDispatcherRule
import com.example.openflight4and.TestAirports
import com.example.openflight4and.model.FlightSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun init_withoutLocationOrSessions_fallsBackToIcn() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.hnd, TestAirports.icn))
        val viewModel = HomeViewModel(repository)

        advanceUntilIdle()

        assertEquals("ICN", viewModel.uiState.value.currentAirport.iata)
        assertEquals("INCHEON, KR", viewModel.uiState.value.locationDisplayText)
    }

    @Test
    fun init_withoutCurrentLocation_usesMostRecentSessionDestination() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd)).apply {
            recentSessions.value = listOf(
                FlightSession(
                    flightNumber = "OF102",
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
        val viewModel = HomeViewModel(repository)

        advanceUntilIdle()

        assertEquals("HND", viewModel.uiState.value.currentAirport.iata)
        assertEquals("TOKYO, JP", viewModel.uiState.value.locationDisplayText)
    }

    @Test
    fun currentLocation_overridesRecentSessionDestination() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn, TestAirports.hnd, TestAirports.lax)).apply {
            recentSessions.value = listOf(
                FlightSession(
                    flightNumber = "OF102",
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
            currentLocation.value = TestAirports.lax
        }
        val viewModel = HomeViewModel(repository)

        advanceUntilIdle()

        assertEquals("LAX", viewModel.uiState.value.currentAirport.iata)
        assertEquals("LOS ANGELES, US", viewModel.uiState.value.locationDisplayText)
    }

    @Test
    fun repositoryFlows_updateTicketBalanceStatsAndMapPreferences() = runTest {
        val repository = FakeAppRepository(listOf(TestAirports.icn))
        val viewModel = HomeViewModel(repository)

        repository.flightTickets.value = 7
        repository.totalFlights.value = 12
        repository.mapStyle.value = "satellite"
        repository.mapOverlayStyle.value = "light"
        advanceUntilIdle()

        assertEquals(7, viewModel.uiState.value.ticketBalance)
        assertEquals(12, viewModel.uiState.value.totalFlights)
        assertEquals("satellite", viewModel.uiState.value.mapStyle)
        assertEquals("light", viewModel.uiState.value.mapOverlayStyle)
    }
}
