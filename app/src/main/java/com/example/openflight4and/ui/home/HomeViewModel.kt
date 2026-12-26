package com.example.openflight4and.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.openflight4and.data.AppRepositoryDataSource
import com.example.openflight4and.data.AirportLoadState
import com.example.openflight4and.model.Airport
import com.example.openflight4and.model.FlightSession
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HomeUiState(
    val currentAirport: Airport,
    val locationDisplayText: String = formatLocationDisplayText(currentAirport),
    val ticketBalance: Int = 0,
    val mapStyle: String = "standard",
    val mapOverlayStyle: String = "dark",
    val totalFlights: Int = 0,
    val airportLoadState: AirportLoadState = AirportLoadState.Loading
)

private fun formatLocationDisplayText(airport: Airport): String {
    return "${airport.cityEn.uppercase(Locale.ROOT)}, ${airport.country}"
}

private data class LocationAndTicketsState(
    val currentLocation: Airport?,
    val recentSessions: List<FlightSession>,
    val ticketBalance: Int,
    val airportState: AirportLoadState
)

class HomeViewModel(
    private val repository: AppRepositoryDataSource,
    private val initialAirports: List<Airport> = emptyList()
) : ViewModel() {
    private val fallbackOrigin = initialAirports.find { it.iata == "ICN" }
        ?: initialAirports.firstOrNull() ?: Airport(
            iata = "ICN",
            nameKo = "Incheon Intl",
            nameEn = "Incheon Intl",
            cityKo = "Incheon Seoul",
            cityEn = "Incheon Seoul",
            country = "KR",
            latitude = 37.46,
            longitude = 126.44
        )

    private val _uiState = MutableStateFlow(HomeUiState(currentAirport = fallbackOrigin))
    val uiState = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val locationAndTicketsFlow = combine(
                repository.currentLocation,
                repository.recentSessions,
                repository.flightTickets,
                repository.airports
            ) { currentLocation, recentSessions, ticketBalance, airportState ->
                LocationAndTicketsState(currentLocation, recentSessions, ticketBalance, airportState)
            }
            val mapAndStatsFlow = combine(
                repository.mapStyle,
                repository.mapOverlayStyle,
                repository.totalFlights
            ) { mapStyle, mapOverlayStyle, totalFlights ->
                Triple(mapStyle, mapOverlayStyle, totalFlights)
            }

            combine(locationAndTicketsFlow, mapAndStatsFlow) { locationAndTickets, mapAndStats ->
                val currentLocation = locationAndTickets.currentLocation
                val recentSessions = locationAndTickets.recentSessions
                val ticketBalance = locationAndTickets.ticketBalance
                val airportState = locationAndTickets.airportState
                val (mapStyle, mapOverlayStyle, totalFlights) = mapAndStats
                val resolvedAirport = resolveCurrentAirport(currentLocation, recentSessions, airportState)
                HomeUiState(
                    currentAirport = resolvedAirport,
                    airportLoadState = airportState,
                    locationDisplayText = formatLocationDisplayText(resolvedAirport),
                    ticketBalance = ticketBalance,
                    mapStyle = mapStyle,
                    mapOverlayStyle = mapOverlayStyle,
                    totalFlights = totalFlights
                )
            }.collectLatest { state ->
                _uiState.update { state }
            }
        }
    }

    private fun resolveCurrentAirport(
        currentLocation: Airport?,
        recentSessions: List<FlightSession>,
        airportState: AirportLoadState
    ): Airport {
        currentLocation?.let { return it }
        val lastDestinationIata = recentSessions.firstOrNull()?.destinationIata
        val airports = (airportState as? AirportLoadState.Loaded)?.airports.orEmpty()
        return airports.find { it.iata == lastDestinationIata }
            ?: airports.find { it.iata == "ICN" }
            ?: fallbackOrigin
    }

    class Factory(
        private val repository: AppRepositoryDataSource
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(HomeViewModel::class.java)) {
                return HomeViewModel(repository) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}
