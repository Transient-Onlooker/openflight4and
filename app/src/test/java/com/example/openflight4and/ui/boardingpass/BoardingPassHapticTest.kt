package com.example.openflight4and.ui.boardingpass

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardingPassHapticTest {
    @Test
    fun triggersWhenDragMovesForwardAcrossOneStep() {
        assertTrue(shouldTriggerBoardingPassHaptic(previousProgress = 0.24f, progress = 0.26f))
    }

    @Test
    fun doesNotRepeatWithinTheSameStep() {
        assertFalse(shouldTriggerBoardingPassHaptic(previousProgress = 0.251f, progress = 0.255f))
    }

    @Test
    fun doesNotTriggerAtCompletion() {
        assertFalse(shouldTriggerBoardingPassHaptic(previousProgress = 0.99f, progress = 1f))
    }

    @Test
    fun doesNotTriggerWhenDragMovesBackward() {
        assertFalse(shouldTriggerBoardingPassHaptic(previousProgress = 0.26f, progress = 0.24f))
    }

    @Test
    fun triggersWhenDragSkipsForwardAcrossMultipleSteps() {
        assertTrue(shouldTriggerBoardingPassHaptic(previousProgress = 0.1f, progress = 0.6f))
    }
}
