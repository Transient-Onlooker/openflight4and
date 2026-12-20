package com.example.openflight4and.ui.inflight

import org.junit.Assert.assertEquals
import org.junit.Test

class Map3DVRCameraMathTest {

    @Test
    fun normalizeHeading_wrapsNegativeAndOverflowAngles() {
        assertEquals(0.0, Map3DVRCameraMath.normalizeHeading(0.0), 1e-6)
        assertEquals(0.0, Map3DVRCameraMath.normalizeHeading(360.0), 1e-6)
        assertEquals(350.0, Map3DVRCameraMath.normalizeHeading(-10.0), 1e-6)
        assertEquals(45.0, Map3DVRCameraMath.normalizeHeading(405.0), 1e-6)
    }

    @Test
    fun trackingPoseForBearing_usesDefaultTiltAndRange() {
        val pose = Map3DVRCameraMath.trackingPoseForBearing(-30f)

        assertEquals(330.0, pose.heading, 1e-6)
        assertEquals(Map3DVRCameraMath.DEFAULT_TILT_DEGREES, pose.tilt, 1e-6)
        assertEquals(Map3DVRCameraMath.DEFAULT_RANGE_METERS, pose.range, 1e-6)
    }

    @Test
    fun applyDragGesture_wrapsHeadingClampsTiltAndScalesByDensity() {
        val initial = Map3DCameraPose(heading = 10.0, tilt = 60.0, range = 4500.0)

        val wrappedHeading = Map3DVRCameraMath.applyDragGesture(
            pose = initial,
            deltaX = 100f,
            deltaY = 0f,
            density = 1f
        )
        assertEquals(335.0, wrappedHeading.heading, 1e-6)
        assertEquals(60.0, wrappedHeading.tilt, 1e-6)

        val densityScaled = Map3DVRCameraMath.applyDragGesture(
            pose = initial,
            deltaX = 200f,
            deltaY = 80f,
            density = 2f
        )
        assertEquals(
            Map3DVRCameraMath.applyDragGesture(initial, deltaX = 100f, deltaY = 40f, density = 1f),
            densityScaled
        )

        val clampedHigh = Map3DVRCameraMath.applyDragGesture(
            pose = initial,
            deltaX = 0f,
            deltaY = 1000f,
            density = 1f
        )
        assertEquals(Map3DVRCameraMath.MAX_TILT_DEGREES, clampedHigh.tilt, 1e-6)

        val clampedLow = Map3DVRCameraMath.applyDragGesture(
            pose = initial,
            deltaX = 0f,
            deltaY = -1000f,
            density = 1f
        )
        assertEquals(Map3DVRCameraMath.MIN_TILT_DEGREES, clampedLow.tilt, 1e-6)
    }

    @Test
    fun applyPinchZoom_zoomsInOutClampsBoundsAndIgnoresInvalidScale() {
        val initial = Map3DCameraPose(heading = 90.0, tilt = 60.0, range = 4500.0)

        val zoomedIn = Map3DVRCameraMath.applyPinchZoom(initial, scaleFactor = 1.5f)
        assertEquals(3000.0, zoomedIn.range, 1e-6)

        val zoomedOut = Map3DVRCameraMath.applyPinchZoom(initial, scaleFactor = 0.5f)
        assertEquals(9000.0, zoomedOut.range, 1e-6)

        val clampedMin = Map3DVRCameraMath.applyPinchZoom(initial, scaleFactor = 100f)
        assertEquals(Map3DVRCameraMath.MIN_RANGE_METERS, clampedMin.range, 1e-6)

        val clampedMax = Map3DVRCameraMath.applyPinchZoom(initial, scaleFactor = 0.01f)
        assertEquals(Map3DVRCameraMath.MAX_RANGE_METERS, clampedMax.range, 1e-6)

        assertEquals(initial, Map3DVRCameraMath.applyPinchZoom(initial, scaleFactor = 0f))
        assertEquals(initial, Map3DVRCameraMath.applyPinchZoom(initial, scaleFactor = -2f))
        assertEquals(initial, Map3DVRCameraMath.applyPinchZoom(initial, scaleFactor = Float.NaN))
        assertEquals(initial, Map3DVRCameraMath.applyPinchZoom(initial, scaleFactor = Float.POSITIVE_INFINITY))
    }
}
