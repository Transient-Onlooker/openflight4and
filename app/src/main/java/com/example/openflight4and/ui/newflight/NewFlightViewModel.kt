package com.example.openflight4and.ui.newflight

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.openflight4and.data.AppRepository
import com.example.openflight4and.data.AppRepositoryDataSource
import com.example.openflight4and.data.AirportLoadState
import com.example.openflight4and.model.Airport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class NewFlightUiState(
    val allAirports: List<Airport> = emptyList(),
    val selectedDestination: Airport? = null,
    val searchRadiusKm: Int = 1000,
    val previousManualSearchRadiusKm: Int = 1000,
    val showSameAirportDialog: Boolean = false,
    val showQuickFlightDialog: Boolean = false,
    val searchQuery: String = "",
    val initializedOriginIata: String? = null,
    val airportLoadState: AirportLoadState = AirportLoadState.Loading
)

class NewFlightViewModel(
    repository: AppRepositoryDataSource
) : ViewModel() {

    private val _uiState = MutableStateFlow(NewFlightUiState())
    val uiState = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            repository.airports.collect { loadState ->
                _uiState.update {
                    it.copy(
                        allAirports = (loadState as? AirportLoadState.Loaded)?.airports.orEmpty(),
                        airportLoadState = loadState
                    )
                }
            }
        }
    }

    fun initialize(
        originIata: String,
        destination: Airport?
    ) {
        _uiState.update { state ->
            if (state.initializedOriginIata == originIata && state.selectedDestination?.iata == destination?.iata) {
                state
            } else {
                state.copy(
                    initializedOriginIata = originIata,
                    selectedDestination = destination,
                    showSameAirportDialog = false,
                    showQuickFlightDialog = false
                )
            }
        }
    }

    fun selectDestination(airport: Airport) {
        _uiState.update { it.copy(selectedDestination = airport) }
    }

    fun updateSearchRadius(searchRadiusKm: Int) {
        _uiState.update { state ->
            if (state.searchQuery.isBlank()) {
                state.copy(
                    searchRadiusKm = searchRadiusKm,
                    previousManualSearchRadiusKm = searchRadiusKm
                )
            } else {
                state.copy(previousManualSearchRadiusKm = searchRadiusKm)
            }
        }
    }

    fun updateSearchQuery(searchQuery: String, unlimitedRadiusKm: Int) {
        _uiState.update { state ->
            val wasSearching = state.searchQuery.isNotBlank()
            val isSearching = searchQuery.isNotBlank()
            when {
                !wasSearching && isSearching -> state.copy(
                    searchQuery = searchQuery,
                    previousManualSearchRadiusKm = state.searchRadiusKm,
                    searchRadiusKm = unlimitedRadiusKm
                )
                wasSearching && !isSearching -> state.copy(
                    searchQuery = searchQuery,
                    searchRadiusKm = state.previousManualSearchRadiusKm
                )
                isSearching -> state.copy(
                    searchQuery = searchQuery,
                    searchRadiusKm = unlimitedRadiusKm
                )
                else -> state.copy(searchQuery = searchQuery)
            }
        }
    }

    fun showSameAirportDialog() {
        _uiState.update { it.copy(showSameAirportDialog = true) }
    }

    fun hideSameAirportDialog() {
        _uiState.update { it.copy(showSameAirportDialog = false) }
    }

    fun showQuickFlightDialog() {
        _uiState.update { it.copy(showQuickFlightDialog = true) }
    }

    fun hideQuickFlightDialog() {
        _uiState.update { it.copy(showQuickFlightDialog = false) }
    }

    class Factory(
        private val application: Application
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(NewFlightViewModel::class.java)) {
                return NewFlightViewModel(AppRepository(application)) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}
