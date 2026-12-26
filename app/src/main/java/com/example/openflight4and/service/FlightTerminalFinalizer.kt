package com.example.openflight4and.service

import com.example.openflight4and.model.FlightSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class FlightTerminalFinalizer(private val scope: CoroutineScope) {
    fun launch(
        session: FlightSession?,
        saveSession: suspend (FlightSession) -> Unit,
        isCurrent: () -> Boolean,
        finishCurrent: suspend () -> Unit
    ): Job = scope.launch {
        session?.let { saveSession(it) }
        if (isCurrent()) finishCurrent()
    }
}
