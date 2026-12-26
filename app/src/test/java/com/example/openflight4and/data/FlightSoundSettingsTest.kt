package com.example.openflight4and.data

import androidx.datastore.preferences.core.mutablePreferencesOf
import com.example.openflight4and.model.FlightBackgroundSound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FlightSoundSettingsTest {
    @Test
    fun builtInSoundStartsMutedAndIgnoresSavedCustomFile() {
        val prefs = mutablePreferencesOf()
        val defaultSound = FlightSoundSettings(false, FlightBackgroundSound.AIRPLANE_WHITE_NOISE, null)
        assertEquals(defaultSound, prefs.flightSoundSettings())
        prefs[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_URI] = "content://music/1"
        assertEquals(defaultSound, prefs.flightSoundSettings())
    }

    @Test
    fun selectingCustomSoundEnablesPlaybackAndOnlyReleasesReplacedFiles() {
        val prefs = mutablePreferencesOf()
        val first = "content://music/1"
        val second = "content://music/2"
        assertNull(prefs.selectCustomFlightSound(first, "first.mp3"))
        assertEquals(FlightSoundSettings(true, FlightBackgroundSound.CUSTOM_MP3, first), prefs.flightSoundSettings())
        assertNull(prefs.selectCustomFlightSound(first, "renamed.mp3"))
        assertEquals("renamed.mp3", prefs[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_NAME])
        assertEquals(first, prefs.selectCustomFlightSound(second, "second.mp3"))
        assertEquals(FlightSoundSettings(true, FlightBackgroundSound.CUSTOM_MP3, second), prefs.flightSoundSettings())
    }
}
