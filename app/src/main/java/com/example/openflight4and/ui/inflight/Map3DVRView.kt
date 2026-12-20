package com.example.openflight4and.ui.inflight

import android.annotation.SuppressLint
import android.util.Log
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps3d.GoogleMap3D
import com.google.android.gms.maps3d.Map3DInitConfig
import com.google.android.gms.maps3d.Map3DView
import com.google.android.gms.maps3d.OnMap3DViewReadyCallback
import com.google.android.gms.maps3d.model.Map3DMode
import com.google.android.gms.maps3d.model.camera
import com.google.android.gms.maps3d.model.latLngAltitude
import kotlin.math.abs

private const val Maps3DTag = "Map3DVRView"
private const val Maps3DDragThresholdPixels = 0.5f

private fun applyCameraPose(
    googleMap3D: GoogleMap3D?,
    centerPosition: LatLng,
    pose: Map3DCameraPose
) {
    googleMap3D?.setCamera(
        camera {
            center = latLngAltitude {
                latitude = centerPosition.latitude
                longitude = centerPosition.longitude
                altitude = Map3DVRCameraMath.DEFAULT_ALTITUDE_METERS
            }
            heading = pose.heading
            tilt = pose.tilt
            roll = 0.0
            range = pose.range
        }
    )
}

@SuppressLint("ClickableViewAccessibility")
@Composable
fun Map3DVRView(
    currentPosition: LatLng,
    bearing: Float,
    isCameraTracking: Boolean,
    modifier: Modifier = Modifier,
    overlayContent: (@Composable BoxScope.() -> Unit)? = null,
    onUserInteraction: () -> Unit = {},
    onMapError: (Exception) -> Unit = {}
) {
    var map3D by remember { mutableStateOf<GoogleMap3D?>(null) }
    var map3DView by remember { mutableStateOf<Map3DView?>(null) }
    var isUserCameraOverride by remember { mutableStateOf(false) }
    var cameraPose by remember {
        mutableStateOf(Map3DVRCameraMath.trackingPoseForBearing(bearing))
    }
    var activePointerId by remember { mutableStateOf(MotionEvent.INVALID_POINTER_ID) }
    var lastTouchX by remember { mutableStateOf(0f) }
    var lastTouchY by remember { mutableStateOf(0f) }

    val latestCurrentPosition by rememberUpdatedState(currentPosition)
    val latestOnUserInteraction by rememberUpdatedState(onUserInteraction)
    val latestOnMapError by rememberUpdatedState(onMapError)
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner, map3DView) {
        val view = map3DView
        if (view == null) {
            return@DisposableEffect onDispose {}
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> Unit
            }
        }

        lifecycleOwner.lifecycle.addObserver(observer)
        val currentState = lifecycleOwner.lifecycle.currentState
        if (currentState.isAtLeast(Lifecycle.State.STARTED)) {
            view.onStart()
        }
        if (currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            view.onResume()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { viewContext ->
                val initialPose = Map3DVRCameraMath.trackingPoseForBearing(bearing)
                val density = viewContext.resources.displayMetrics.density
                val initConfig = Map3DInitConfig.create(
                    centerLat = latestCurrentPosition.latitude,
                    centerLng = latestCurrentPosition.longitude,
                    centerAlt = Map3DVRCameraMath.DEFAULT_ALTITUDE_METERS,
                    heading = initialPose.heading,
                    tilt = initialPose.tilt,
                    roll = 0.0,
                    range = initialPose.range,
                    mapMode = Map3DMode.HYBRID
                )
                val scaleGestureDetector = ScaleGestureDetector(
                    viewContext,
                    object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                            isUserCameraOverride = true
                            latestOnUserInteraction()
                            return true
                        }

                        override fun onScale(detector: ScaleGestureDetector): Boolean {
                            val updatedPose = Map3DVRCameraMath.applyPinchZoom(
                                pose = cameraPose,
                                scaleFactor = detector.scaleFactor
                            )
                            cameraPose = updatedPose
                            applyCameraPose(map3D, latestCurrentPosition, updatedPose)
                            return true
                        }
                    }
                )

                Map3DView(viewContext, initConfig).apply {
                    map3DView = this
                    setOnTouchListener { _, event ->
                        scaleGestureDetector.onTouchEvent(event)
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                isUserCameraOverride = true
                                latestOnUserInteraction()
                                activePointerId = event.getPointerId(0)
                                lastTouchX = event.x
                                lastTouchY = event.y
                                true
                            }

                            MotionEvent.ACTION_POINTER_DOWN -> {
                                isUserCameraOverride = true
                                latestOnUserInteraction()
                                true
                            }

                            MotionEvent.ACTION_MOVE -> {
                                if (!scaleGestureDetector.isInProgress) {
                                    val pointerIndex = event.findPointerIndex(activePointerId)
                                    if (pointerIndex >= 0) {
                                        val currentX = event.getX(pointerIndex)
                                        val currentY = event.getY(pointerIndex)
                                        val deltaX = currentX - lastTouchX
                                        val deltaY = currentY - lastTouchY
                                        if (
                                            abs(deltaX) > Maps3DDragThresholdPixels ||
                                            abs(deltaY) > Maps3DDragThresholdPixels
                                        ) {
                                            val updatedPose = Map3DVRCameraMath.applyDragGesture(
                                                pose = cameraPose,
                                                deltaX = deltaX,
                                                deltaY = deltaY,
                                                density = density
                                            )
                                            cameraPose = updatedPose
                                            applyCameraPose(map3D, latestCurrentPosition, updatedPose)
                                            lastTouchX = currentX
                                            lastTouchY = currentY
                                        }
                                    }
                                }
                                true
                            }

                            MotionEvent.ACTION_POINTER_UP -> {
                                val liftedIndex = event.actionIndex
                                val liftedPointerId = event.getPointerId(liftedIndex)
                                if (liftedPointerId == activePointerId && event.pointerCount > 1) {
                                    val newIndex = if (liftedIndex == 0) 1 else 0
                                    activePointerId = event.getPointerId(newIndex)
                                    lastTouchX = event.getX(newIndex)
                                    lastTouchY = event.getY(newIndex)
                                }
                                true
                            }

                            MotionEvent.ACTION_UP,
                            MotionEvent.ACTION_CANCEL -> {
                                activePointerId = MotionEvent.INVALID_POINTER_ID
                                true
                            }

                            else -> false
                        }
                    }
                    onCreate(null)
                    getMap3DViewAsync(
                        object : OnMap3DViewReadyCallback {
                            override fun onMap3DViewReady(googleMap3D: GoogleMap3D) {
                                map3D = googleMap3D
                            }

                            override fun onError(error: Exception) {
                                Log.e(Maps3DTag, "Map3D initialization failed", error)
                                latestOnMapError(error)
                            }
                        }
                    )
                }
            },
            onRelease = { view ->
                map3D = null
                map3DView = null
                runCatching { view.onPause() }
                runCatching { view.onStop() }
                view.onDestroy()
            }
        )

        overlayContent?.invoke(this)
    }

    LaunchedEffect(isCameraTracking) {
        if (isCameraTracking) {
            isUserCameraOverride = false
            cameraPose = Map3DVRCameraMath.trackingPoseForBearing(bearing)
        }
    }

    LaunchedEffect(map3D, currentPosition, bearing, isCameraTracking, isUserCameraOverride) {
        val activeMap = map3D ?: return@LaunchedEffect
        val targetPose = if (!isUserCameraOverride && isCameraTracking) {
            Map3DVRCameraMath.trackingPoseForBearing(bearing).also { cameraPose = it }
        } else if (isUserCameraOverride) {
            // Keep the user's custom VR look angle/zoom while traveling with the aircraft.
            cameraPose
        } else {
            return@LaunchedEffect
        }
        applyCameraPose(activeMap, currentPosition, targetPose)
    }
}
