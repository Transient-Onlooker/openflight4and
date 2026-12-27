package com.example.openflight4and.service

internal class FlightClock(
    private val totalSeconds: Long,
    speed: Float,
    private val elapsedRealtime: () -> Long
) {
    private val speed = normalizedSpeed(speed)
    private val limit = totalSeconds * 1000.0
    private var anchorTime = elapsedRealtime()
    private var anchorProgress = 0.0
    private var observedMillis = 0L
    private var paused = false
    val sampleIntervalMillis = (1000 / this.speed).toLong().coerceIn(100L, 1000L)

    fun elapsedSeconds(): Long = (progressAt(elapsedRealtime()) / 1000.0).toLong()

    fun isComplete(elapsedSeconds: Long): Boolean = !paused && elapsedSeconds >= totalSeconds

    fun restore(checkpoint: FlightCheckpoint) {
        anchorTime = checkpoint.realtimeMillis
        anchorProgress = checkpoint.progressMillis
        observedMillis = checkpoint.observedMillis
        paused = checkpoint.paused
    }

    fun checkpoint(bootCount: Int): FlightCheckpoint {
        val now = elapsedRealtime()
        return FlightCheckpoint(bootCount, now, progressAt(now), observedMillis + (now - anchorTime), paused)
    }

    fun setPaused(paused: Boolean): Long {
        val now = elapsedRealtime()
        reanchor(now, progressAt(now))
        this.paused = paused
        return (anchorProgress / 1000.0).toLong()
    }

    fun seekTo(seconds: Long): Long {
        val target = seconds.coerceIn(0L, totalSeconds)
        reanchor(elapsedRealtime(), target * 1000.0)
        return target
    }

    private fun reanchor(now: Long, progress: Double) {
        observedMillis += now - anchorTime
        anchorTime = now
        anchorProgress = progress
    }

    private fun progressAt(now: Long): Double =
        if (paused) anchorProgress else (anchorProgress + (now - anchorTime) * speed).coerceIn(0.0, limit)

    companion object {
        fun normalizedSpeed(speed: Float): Double =
            if (speed.isFinite()) speed.toString().toDouble().coerceIn(0.001, 1000.0) else 1.0
    }
}
