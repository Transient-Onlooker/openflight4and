package com.example.openflight4and.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

internal class FlightTerminalWrites<T>(private val scope: CoroutineScope) {
    private var active: Deferred<Unit>? = null
    private val pending = ArrayDeque<T>()
    private var drainJob: Job? = null

    fun start(block: suspend () -> Unit): Deferred<Unit> =
        scope.async(start = CoroutineStart.UNDISPATCHED) { block() }.also { active = it }

    fun deferCommand(
        command: T,
        isFlightStart: Boolean,
        onDeferredStart: () -> Unit,
        handleCommand: (T) -> Unit
    ): Boolean {
        if (drainJob != null) {
            pending.addLast(command)
            return true
        }
        val writes = active
        if (!isFlightStart || writes?.isActive != true) return false

        onDeferredStart()
        pending.addLast(command)
        drainJob = scope.launch {
            writes.join()
            while (pending.isNotEmpty()) handleCommand(pending.removeFirst())
            drainJob = null
        }
        return true
    }
}
