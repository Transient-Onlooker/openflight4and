package com.example.openflight4and.data

import android.content.Context
import com.example.openflight4and.model.Airport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

sealed interface AirportLoadState {
    data object Loading : AirportLoadState
    data class Loaded(val airports: List<Airport>) : AirportLoadState
    data class Failed(val message: String) : AirportLoadState
}

class AirportRepository(
    private val loadAirports: suspend () -> List<Airport>,
    private val reportDataError: (String, Throwable) -> Unit,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO
) {
    constructor(
        context: Context,
        reportDataError: (String, Throwable) -> Unit
    ) : this(
        loadAirports = {
            context.assets.open("airports.json").bufferedReader().use { reader ->
                Json.decodeFromString<List<Airport>>(reader.readText())
            }
        },
        reportDataError = reportDataError
    )

    private val _state = MutableStateFlow<AirportLoadState>(AirportLoadState.Loading)
    val state: StateFlow<AirportLoadState> = _state.asStateFlow()

    internal suspend fun airportsForArrival(): List<Airport> {
        val result = state.first { it !is AirportLoadState.Loading }
        if (result is AirportLoadState.Loaded) return result.airports
        // Let terminal recovery retry a failed asset read before acknowledging arrival.
        val airports = withContext(ioDispatcher) { loadAirports() }
        _state.value = AirportLoadState.Loaded(airports)
        return airports
    }

    init {
        scope.launch(ioDispatcher) {
            try {
                _state.value = AirportLoadState.Loaded(loadAirports())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportDataError("Failed to load airports.json", e)
                _state.value = AirportLoadState.Failed(e.message ?: e::class.java.simpleName)
            }
        }
    }
}
