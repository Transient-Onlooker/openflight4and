package com.example.openflight4and.ui

import android.app.Application
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.openflight4and.InFlightLaunchRequest
import com.example.openflight4and.data.AppRepository
import com.example.openflight4and.data.AppRepositoryDataSource
import com.example.openflight4and.data.AirportLoadState
import com.example.openflight4and.data.UpdateRequirement
import com.example.openflight4and.data.VersionStatus
import com.example.openflight4and.model.Airport
import com.example.openflight4and.model.FlightDraft
import com.example.openflight4and.model.FlightSession
import com.example.openflight4and.service.FlightService
import com.example.openflight4and.utils.FlightUtils
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MainScreenUiState(
    val allAirports: List<Airport> = emptyList(),
    val currentLocation: Airport? = null,
    val recentSessions: List<FlightSession> = emptyList(),
    val currentDraft: FlightDraft,
    val requiredUpdate: VersionStatus? = null,
    val recommendedUpdate: VersionStatus? = null,
    val airportLoadState: AirportLoadState = AirportLoadState.Loading
)

sealed interface MainScreenEvent {
    data class ShowToast(val message: String) : MainScreenEvent
    data class ShowTicketInsufficientDialog(val message: String) : MainScreenEvent
    data object NavigateToBoardingPass : MainScreenEvent
    data object ReselectDestination : MainScreenEvent
    data object NavigateToInFlight : MainScreenEvent
}

class MainScreenViewModel(
    private val repository: AppRepositoryDataSource,
    private val startFlightService: (FlightDraft, Int) -> Unit,
    private val estimateFlight: (Airport, Airport) -> Pair<Int, Int> = { origin, destination ->
        val distance = FlightUtils.calculateDistance(origin, destination)
        distance.toInt() to FlightUtils.estimateDurationMinutes(distance)
    },
    private val initialAirports: List<Airport> = emptyList(),
    private val isFlightServiceRunning: () -> Boolean = { FlightService.isServiceRunning() }
) : ViewModel() {

    private var restoredLaunchOriginIata: String? = null
    private var startFlightJob: Job? = null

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

    private val _uiState = MutableStateFlow(
        MainScreenUiState(
            allAirports = initialAirports,
            currentDraft = FlightDraft(origin = fallbackOrigin)
        )
    )
    val uiState = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<MainScreenEvent>(extraBufferCapacity = 1)
    val events = _events.asSharedFlow()

    init {
        viewModelScope.launch {
            combine(
                repository.currentLocation,
                repository.recentSessions,
                repository.airports
            ) { currentLocation, recentSessions, airportLoadState ->
                Triple(currentLocation, recentSessions, airportLoadState)
            }.collect { (currentLocation, recentSessions, airportLoadState) ->
                val airports = (airportLoadState as? AirportLoadState.Loaded)?.airports.orEmpty()
                val defaultOrigin = resolveDefaultOrigin(currentLocation, recentSessions, airports)
                _uiState.update { state ->
                    val draft = state.currentDraft
                    val destination = draft.destination
                    val updatedDraft = when {
                        restoredLaunchOriginIata == draft.origin.iata || draft.origin == defaultOrigin -> draft
                        destination == null -> draft.copy(origin = defaultOrigin)
                        destination.iata == defaultOrigin.iata ->
                            draft.copy(origin = defaultOrigin, destination = null, distanceKm = 0, estimatedMinutes = 0)
                        else -> {
                            val (distance, duration) = estimateFlight(defaultOrigin, destination)
                            draft.copy(origin = defaultOrigin, distanceKm = distance, estimatedMinutes = duration)
                        }
                    }

                    state.copy(
                        allAirports = airports,
                        currentLocation = currentLocation,
                        recentSessions = recentSessions,
                        airportLoadState = airportLoadState,
                        currentDraft = updatedDraft
                    )
                }
            }
        }

        viewModelScope.launch {
            val versionStatus = repository.fetchVersionStatus() ?: return@launch
            _uiState.update { state ->
                state.copy(
                    requiredUpdate = versionStatus.takeIf { it.requirement == UpdateRequirement.REQUIRED },
                    recommendedUpdate = versionStatus.takeIf { it.requirement == UpdateRequirement.RECOMMENDED }
                )
            }
        }
    }

    fun prepareNewFlight() {
        startFlightJob?.cancel()
        restoredLaunchOriginIata = null
        _uiState.update { state ->
            state.copy(
                currentDraft = FlightDraft(
                    origin = state.currentLocation ?: resolveDefaultOrigin(
                        state.currentLocation,
                        state.recentSessions,
                        state.allAirports
                    )
                )
            )
        }
    }

    fun updateDestination(destination: Airport) {
        _uiState.update { state ->
            val (distance, duration) = estimateFlight(state.currentDraft.origin, destination)
            state.copy(
                currentDraft = state.currentDraft.copy(
                    destination = destination,
                    distanceKm = distance,
                    estimatedMinutes = duration
                )
            )
        }
    }

    fun updateSeatAndCategory(seat: String, category: String?) {
        _uiState.update { state ->
            state.copy(
                currentDraft = state.currentDraft.copy(
                    seatNumber = seat,
                    focusCategory = category
                )
            )
        }
    }

    fun prepareBoardingPass() {
        val now = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        _uiState.update { state ->
            state.copy(currentDraft = state.currentDraft.copy(boardingTime = now))
        }
    }

    fun dismissRecommendedUpdate() {
        _uiState.update { it.copy(recommendedUpdate = null) }
    }

    fun requestBoardingPass(ticketBalance: Int) {
        val draft = _uiState.value.currentDraft
        if (draft.destination == null) {
            _events.tryEmit(
                MainScreenEvent.ShowToast(
                    repository.getString(com.example.openflight4and.R.string.message_select_destination_first)
                )
            )
            return
        }

        if (ticketBalance <= 0) {
            _events.tryEmit(
                MainScreenEvent.ShowTicketInsufficientDialog(
                    repository.getString(com.example.openflight4and.R.string.message_ticket_insufficient)
                )
            )
            return
        }

        prepareBoardingPass()
        _events.tryEmit(MainScreenEvent.NavigateToBoardingPass)
    }

    fun validateSeatSelection(ticketBalance: Int): Boolean {
        val draft = _uiState.value.currentDraft
        return when {
            draft.destination == null -> {
                _events.tryEmit(
                    MainScreenEvent.ShowToast(
                        repository.getString(com.example.openflight4and.R.string.message_select_destination_first)
                    )
                )
                false
            }

            ticketBalance <= 0 -> {
                _events.tryEmit(
                    MainScreenEvent.ShowTicketInsufficientDialog(
                        repository.getString(com.example.openflight4and.R.string.message_ticket_insufficient)
                    )
                )
                false
            }

            else -> true
        }
    }

    suspend fun handleInflightLaunchRequest(request: InFlightLaunchRequest?): Boolean {
        val launchRequest = request ?: return false
        if (!isFlightServiceRunning()) {
            return false
        }

        val hasAirportRequest = launchRequest.originIata != null ||
            launchRequest.destinationIata?.let { it != "N/A" } == true
        val airports = if (hasAirportRequest) {
            val airportState = repository.airports.first { it !is AirportLoadState.Loading }
            (airportState as? AirportLoadState.Loaded)?.airports.orEmpty()
        } else {
            _uiState.value.allAirports
        }
        if (!isFlightServiceRunning()) {
            return false
        }

        val state = _uiState.value
        val origin = launchRequest.originIata?.let { requestedIata ->
            airports.find { it.iata == requestedIata }
        } ?: state.currentDraft.origin
        val destination = launchRequest.destinationIata
            ?.takeUnless { it == "N/A" }
            ?.let { requestedIata -> airports.find { it.iata == requestedIata } }
            ?: state.currentDraft.destination
        val estimatedMinutes = launchRequest.durationMinutes
            .takeIf { it > 0 }
            ?: (FlightService.getTotalSeconds() / 60L).toInt()
        val distanceKm = destination
            ?.let { estimateFlight(origin, it).first }
            ?: state.currentDraft.distanceKm

        if (launchRequest.originIata != null && origin.iata == launchRequest.originIata) {
            restoredLaunchOriginIata = origin.iata
        }

        _uiState.update {
            it.copy(
                currentDraft = it.currentDraft.copy(
                    origin = origin,
                    destination = destination,
                    estimatedMinutes = estimatedMinutes,
                    distanceKm = distanceKm
                )
            )
        }
        return true
    }

    private fun startFlightInternal(
        sandboxTimeScale: Float,
        notificationUpdateSeconds: Int
    ) {
        if (startFlightJob?.isActive == true || _uiState.value.currentDraft.flightId != null) return
        startFlightJob = viewModelScope.launch {
            val selected = _uiState.value.currentDraft
            if (selected.destination == null || selected.destination.iata == selected.origin.iata) {
                _events.emit(MainScreenEvent.ReselectDestination)
                return@launch
            }
            val spendResult = repository.canStartFlight(selected.estimatedMinutes)
            val draft = _uiState.value.currentDraft
            if (draft.origin != selected.origin || draft.destination != selected.destination) {
                _events.emit(MainScreenEvent.ReselectDestination)
                return@launch
            }
            if (!spendResult.success) {
                _events.emit(
                    MainScreenEvent.ShowTicketInsufficientDialog(
                        spendResult.message ?: "\uBE44\uD589\uAD8C\uC774 \uBD80\uC871\uD569\uB2C8\uB2E4."
                    )
                )
                return@launch
            }

            val draftToStart = draft.copy(
                timeScale = sandboxTimeScale,
                walletOwner = spendResult.walletOwner,
                flightId = UUID.randomUUID().toString()
            )
            restoredLaunchOriginIata = draftToStart.origin.iata
            _uiState.update { it.copy(currentDraft = draftToStart) }
            startFlightService(draftToStart, notificationUpdateSeconds)
            _events.emit(MainScreenEvent.NavigateToInFlight)
        }
    }

    fun startFlightAfterBoardingPass(
        sandboxTimeScale: Float,
        notificationUpdateSeconds: Int
    ) {
        startFlightInternal(sandboxTimeScale, notificationUpdateSeconds)
    }

    private fun resolveDefaultOrigin(
        currentLocation: Airport?,
        recentSessions: List<FlightSession>,
        airports: List<Airport>
    ): Airport {
        currentLocation?.let { return it }
        val lastDestIata = recentSessions.firstOrNull()?.destinationIata
        return airports.find { it.iata == lastDestIata }
            ?: airports.find { it.iata == "ICN" }
            ?: fallbackOrigin
    }

    class Factory(
        private val application: Application
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(MainScreenViewModel::class.java)) {
                val repository = AppRepository(application)
                return MainScreenViewModel(
                    repository = repository,
                    startFlightService = { draftToStart, notificationUpdateSeconds ->
                        val languageTag = application.resources.configuration.locales[0]?.toLanguageTag()
                            ?: Locale.getDefault().toLanguageTag()
                        val intent = Intent(application, FlightService::class.java).apply {
                            putExtra("origin_iata", draftToStart.origin.iata)
                            putExtra("destination_iata", draftToStart.destination?.iata ?: "N/A")
                            putExtra("origin_name", draftToStart.origin.localizedName(languageTag))
                            putExtra("destination_name", draftToStart.destination?.localizedName(languageTag) ?: "N/A")
                            putExtra("flight_number", draftToStart.flightNumber)
                            putExtra("seat_number", draftToStart.seatNumber)
                            putExtra("focus_category", draftToStart.focusCategory)
                            putExtra("distance_km", draftToStart.distanceKm)
                            putExtra("duration_minutes", draftToStart.estimatedMinutes)
                            putExtra("time_scale", draftToStart.timeScale)
                            putExtra("notification_update_seconds", notificationUpdateSeconds)
                            putExtra("flight_id", draftToStart.flightId)
                            putExtra("wallet_owner", draftToStart.walletOwner)
                        }
                        application.startForegroundService(intent)
                    },
                    estimateFlight = { origin, destination ->
                        val distance = FlightUtils.calculateDistance(origin, destination)
                        distance.toInt() to FlightUtils.estimateDurationMinutes(distance)
                    }
                ) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}
