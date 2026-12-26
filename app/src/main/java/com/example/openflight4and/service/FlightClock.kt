package com.example.openflight4and.service

internal class FlightClock(
    private val totalSeconds: Long,
    speed: Float,
    private val elapsedRealtime: () -> Long
) {
    private val speed = if (speed.isFinite()) speed.toString().toDouble().coerceIn(0.001, 1000.0) else 1.0
    private val limit = totalSeconds * 1000.0
    private var anchorTime = elapsedRealtime()
    private var anchorProgress = 0.0
    private var paused = false
    val sampleIntervalMillis = (1000 / this.speed).toLong().coerceIn(100L, 1000L)

    fun elapsedSeconds(): Long = (progressAt(elapsedRealtime()) / 1000.0).toLong()

    fun isComplete(elapsedSeconds: Long): Boolean = !paused && elapsedSeconds >= totalSeconds

    fun setPaused(paused: Boolean): Long {
        val now = elapsedRealtime()
        anchorProgress = progressAt(now)
        anchorTime = now
        this.paused = paused
        return (anchorProgress / 1000.0).toLong()
    }

    fun seekTo(seconds: Long): Long {
        anchorTime = elapsedRealtime()
        val target = seconds.coerceIn(0L, totalSeconds)
        anchorProgress = target * 1000.0
        return target
    }

    private fun progressAt(now: Long): Double =
        if (paused) anchorProgress else (anchorProgress + (now - anchorTime) * speed).coerceAtMost(limit)
}
