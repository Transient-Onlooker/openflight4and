package com.example.openflight4and.ui.inflight

internal data class Map3DCameraPose(
    val heading: Double,
    val tilt: Double,
    val range: Double
)

internal object Map3DVRCameraMath {
    const val DEFAULT_TILT_DEGREES = 60.0
    const val DEFAULT_RANGE_METERS = 4500.0
    const val DEFAULT_ALTITUDE_METERS = 1200.0
    const val MIN_TILT_DEGREES = 5.0
    const val MAX_TILT_DEGREES = 88.0
    const val MIN_RANGE_METERS = 1200.0
    const val MAX_RANGE_METERS = 25000.0
    const val HEADING_DEGREES_PER_DP = 0.35
    const val TILT_DEGREES_PER_DP = 0.25

    fun normalizeHeading(degrees: Double): Double {
        return ((degrees % 360.0) + 360.0) % 360.0
    }

    fun trackingPoseForBearing(bearing: Float): Map3DCameraPose {
        return Map3DCameraPose(
            heading = normalizeHeading(bearing.toDouble()),
            tilt = DEFAULT_TILT_DEGREES,
            range = DEFAULT_RANGE_METERS
        )
    }

    fun applyDragGesture(
        pose: Map3DCameraPose,
        deltaX: Float,
        deltaY: Float,
        density: Float
    ): Map3DCameraPose {
        val safeDensity = density.coerceAtLeast(0.5f)
        val deltaXDp = deltaX / safeDensity
        val deltaYDp = deltaY / safeDensity
        val updatedHeading = normalizeHeading(pose.heading - deltaXDp * HEADING_DEGREES_PER_DP)
        val updatedTilt = (pose.tilt + deltaYDp * TILT_DEGREES_PER_DP)
            .coerceIn(MIN_TILT_DEGREES, MAX_TILT_DEGREES)
        return pose.copy(
            heading = updatedHeading,
            tilt = updatedTilt
        )
    }

    fun applyPinchZoom(
        pose: Map3DCameraPose,
        scaleFactor: Float
    ): Map3DCameraPose {
        if (!scaleFactor.isFinite() || scaleFactor <= 0f) {
            return pose
        }
        val updatedRange = (pose.range / scaleFactor.toDouble())
            .coerceIn(MIN_RANGE_METERS, MAX_RANGE_METERS)
        return pose.copy(range = updatedRange)
    }
}
