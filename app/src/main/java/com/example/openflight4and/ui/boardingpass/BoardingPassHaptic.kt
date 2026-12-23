package com.example.openflight4and.ui.boardingpass

private const val BoardingPassHapticSteps = 8

internal fun shouldTriggerBoardingPassHaptic(previousProgress: Float, progress: Float): Boolean {
    val previousHapticIndex = (previousProgress * BoardingPassHapticSteps).toInt()
    val currentHapticIndex = (progress * BoardingPassHapticSteps).toInt()
    return currentHapticIndex > previousHapticIndex && currentHapticIndex < BoardingPassHapticSteps
}
