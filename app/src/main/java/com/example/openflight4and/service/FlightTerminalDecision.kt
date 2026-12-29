package com.example.openflight4and.service

import java.util.concurrent.atomic.AtomicReference

internal class FlightTerminalDecision {
    enum class Outcome {
        STOPPED,
        COMPLETED
    }

    private val outcome = AtomicReference<Outcome?>(null)

    fun isOpen(): Boolean = outcome.get() == null

    fun tryStop(): Boolean = outcome.compareAndSet(null, Outcome.STOPPED)

    fun tryComplete(): Boolean = outcome.compareAndSet(null, Outcome.COMPLETED)
}
