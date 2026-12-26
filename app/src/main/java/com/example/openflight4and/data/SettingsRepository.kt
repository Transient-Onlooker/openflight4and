package com.example.openflight4and.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.example.openflight4and.focus.FocusLockUtils
import com.example.openflight4and.model.Airport
import com.example.openflight4and.model.FlightBackgroundSound
import com.example.openflight4and.model.FlightTimeDisplayMode
import com.example.openflight4and.model.FocusLockAllowedAppEntry
import com.example.openflight4and.model.FocusLockAllowedAppsCodec
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class FlightSoundSettings(
    val enabled: Boolean,
    val sound: String,
    val customUri: String?
)

internal fun Preferences.flightSoundSettings(): FlightSoundSettings {
    val sound = this[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND] ?: FlightBackgroundSound.AIRPLANE_WHITE_NOISE
    return FlightSoundSettings(
        enabled = this[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_ENABLED] ?: false,
        sound = sound,
        customUri = if (sound == FlightBackgroundSound.CUSTOM_MP3) {
            this[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_URI]
        } else null
    )
}

internal fun MutablePreferences.selectCustomFlightSound(uri: String, name: String): String? {
    val previousUri = this[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_URI]
    this[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_URI] = uri
    this[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_NAME] = name
    this[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND] = FlightBackgroundSound.CUSTOM_MP3
    this[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_ENABLED] = true
    return previousUri?.takeUnless { it == uri }
}

class SettingsRepository(
    private val context: Context,
    private val reportDataError: (String, Throwable) -> Unit
) {
    val unitSystem: Flow<String> = context.dataStore.data.map { it[AppPreferenceKeys.KEY_UNIT_SYSTEM] ?: "km" }
    val appLanguage: Flow<String> = context.dataStore.data.map { it[AppPreferenceKeys.KEY_APP_LANGUAGE] ?: "system" }
    val mapStyle: Flow<String> = context.dataStore.data.map { it[AppPreferenceKeys.KEY_MAP_STYLE] ?: "standard" }
    val mapOverlayStyle: Flow<String> = context.dataStore.data.map { it[AppPreferenceKeys.KEY_MAP_OVERLAY_STYLE] ?: "dark" }
    val mapPerspective: Flow<String> = context.dataStore.data.map {
        it[AppPreferenceKeys.KEY_MAP_PERSPECTIVE] ?: "2_5d"
    }
    val notificationsEnabled: Flow<Boolean> = context.dataStore.data.map { it[AppPreferenceKeys.KEY_NOTIFICATIONS] ?: true }
    val notificationUpdateSeconds: Flow<Int> = context.dataStore.data.map {
        (it[AppPreferenceKeys.KEY_NOTIFICATION_UPDATE_SECONDS] ?: 10).coerceIn(1, 30)
    }
    val focusLockEnabled: Flow<Boolean> = context.dataStore.data.map {
        it[AppPreferenceKeys.KEY_FOCUS_LOCK_ENABLED] ?: false
    }
    val advancedLockEnabled: Flow<Boolean> = context.dataStore.data.map {
        it[AppPreferenceKeys.KEY_ADVANCED_LOCK_ENABLED] ?: false
    }
    val focusLockPinEnabled: Flow<Boolean> = context.dataStore.data.map { preferences ->
        !preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_PIN_HASH].isNullOrBlank() &&
            !preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_PIN_SALT].isNullOrBlank()
    }
    val focusLockAllowedAppEntries: Flow<List<FocusLockAllowedAppEntry>> = context.dataStore.data.map { preferences ->
        val json = preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_ALLOWED_APPS]
        val decodedEntries = runCatching {
            FocusLockAllowedAppsCodec.decode(json)
        }.getOrElse {
            reportDataError("Failed to decode focus lock allowed apps", it)
            emptyList()
        }
        val baseEntries = decodedEntries
            ?: FocusLockUtils.getDefaultAllowedPackages(context).map { FocusLockAllowedAppEntry(it) }
        FocusLockAllowedAppsCodec.normalize(
            entries = baseEntries,
            selfPackageName = context.packageName
        )
    }
    val focusLockAllowedApps: Flow<List<String>> = focusLockAllowedAppEntries.map { entries ->
        entries.map { it.packageName }
    }
    val focusLockTemporaryAllowedApps: Flow<Set<String>> = context.dataStore.data.map { preferences ->
        val activeUntil = preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_TEMPORARY_ALLOWED_UNTIL] ?: 0L
        val json = preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_TEMPORARY_ALLOWED_APPS]
        if (activeUntil <= System.currentTimeMillis() || json.isNullOrBlank()) {
            emptySet()
        } else {
            runCatching {
                Json.decodeFromString<List<String>>(json)
                    .filter { it.isNotBlank() }
                    .toSet()
            }.getOrElse {
                reportDataError("Failed to decode temporary focus lock allowed apps", it)
                emptySet()
            }
        }
    }
    val focusLockTemporaryAllowedUntilMillis: Flow<Long> = context.dataStore.data.map { preferences ->
        preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_TEMPORARY_ALLOWED_UNTIL] ?: 0L
    }
    val screenOrientationMode: Flow<String> = context.dataStore.data.map {
        it[AppPreferenceKeys.KEY_SCREEN_ORIENTATION_MODE] ?: "auto"
    }
    val initialOriginSetupCompleted: Flow<Boolean> = context.dataStore.data.map {
        it[AppPreferenceKeys.KEY_INITIAL_ORIGIN_SETUP_COMPLETED] ?: false
    }
    val currentLocation: Flow<Airport?> = context.dataStore.data.map { preferences ->
        val json = preferences[AppPreferenceKeys.KEY_CURRENT_LOCATION]
        json?.let {
            try {
                Json.decodeFromString<Airport>(it)
            } catch (e: Exception) {
                reportDataError("Failed to decode current location", e)
                null
            }
        }
    }
    val sandboxTimeScale: Flow<Float> = context.dataStore.data.map { preferences ->
        preferences[AppPreferenceKeys.KEY_SANDBOX_TIME_SCALE]?.toFloatOrNull() ?: 1f
    }
    val debugFlightMode: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[AppPreferenceKeys.KEY_DEBUG_FLIGHT_MODE] ?: false
    }
    internal val flightSoundSettings = context.dataStore.data.map { it.flightSoundSettings() }.distinctUntilChanged()
    val flightBackgroundSoundEnabled: Flow<Boolean> = flightSoundSettings.map { it.enabled }
    val flightBackgroundSound: Flow<String> = flightSoundSettings.map { it.sound }
    val flightBackgroundSoundCustomUri: Flow<String?> = context.dataStore.data.map { preferences ->
        preferences[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_URI]
    }
    val flightBackgroundSoundCustomName: Flow<String?> = context.dataStore.data.map { preferences ->
        preferences[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_NAME]
    }
    val flightTimeDisplayMode: Flow<String> = context.dataStore.data.map { preferences ->
        preferences[AppPreferenceKeys.KEY_FLIGHT_TIME_DISPLAY_MODE] ?: FlightTimeDisplayMode.REMAINING
    }
    val emergencyUnlockActiveUntilMillis: Flow<Long> = context.dataStore.data.map { preferences ->
        preferences[AppPreferenceKeys.KEY_EMERGENCY_UNLOCK_ACTIVE_UNTIL] ?: 0L
    }
    val canUseEmergencyUnlockToday: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[AppPreferenceKeys.KEY_EMERGENCY_UNLOCK_LAST_USED_DATE] != LocalDate.now().toString()
    }

    suspend fun setUnitSystem(unit: String) {
        context.dataStore.edit { it[AppPreferenceKeys.KEY_UNIT_SYSTEM] = unit }
    }

    suspend fun setAppLanguage(language: String) {
        context.dataStore.edit { it[AppPreferenceKeys.KEY_APP_LANGUAGE] = language }
    }

    suspend fun setMapStyle(style: String) {
        context.dataStore.edit { it[AppPreferenceKeys.KEY_MAP_STYLE] = style }
    }

    suspend fun setMapPerspective(perspective: String) {
        context.dataStore.edit { it[AppPreferenceKeys.KEY_MAP_PERSPECTIVE] = perspective }
    }

    suspend fun setNotificationsEnabled(enabled: Boolean) {
        context.dataStore.edit { it[AppPreferenceKeys.KEY_NOTIFICATIONS] = enabled }
    }

    suspend fun setNotificationUpdateSeconds(seconds: Int) {
        context.dataStore.edit {
            it[AppPreferenceKeys.KEY_NOTIFICATION_UPDATE_SECONDS] = seconds.coerceIn(1, 30)
        }
    }

    suspend fun setFocusLockEnabled(enabled: Boolean) {
        context.dataStore.edit { it[AppPreferenceKeys.KEY_FOCUS_LOCK_ENABLED] = enabled }
    }

    suspend fun setAdvancedLockEnabled(enabled: Boolean) {
        context.dataStore.edit { it[AppPreferenceKeys.KEY_ADVANCED_LOCK_ENABLED] = enabled }
    }

    suspend fun setFocusLockAllowedAppEntries(entries: List<FocusLockAllowedAppEntry>) {
        val normalized = FocusLockAllowedAppsCodec.normalize(
            entries = entries,
            selfPackageName = context.packageName
        )
        context.dataStore.edit { preferences ->
            preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_ALLOWED_APPS] =
                FocusLockAllowedAppsCodec.encode(normalized)
        }
    }

    suspend fun setFocusLockAllowedApps(packages: Collection<String>) {
        setFocusLockAllowedAppEntries(packages.map { FocusLockAllowedAppEntry(it) })
    }

    suspend fun allowTemporaryFocusLockPackages(packages: Set<String>, activeUntilMillis: Long) {
        val normalizedPackages = packages.filter { it.isNotBlank() }.toSet()
        if (normalizedPackages.isEmpty()) {
            return
        }
        context.dataStore.edit { preferences ->
            preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_TEMPORARY_ALLOWED_APPS] =
                Json.encodeToString(normalizedPackages.sorted())
            preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_TEMPORARY_ALLOWED_UNTIL] = activeUntilMillis
        }
    }

    suspend fun setFocusLockPin(pin: String) {
        val pinHash = FocusLockPinSecurity.createHash(pin)
        context.dataStore.edit { preferences ->
            preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_PIN_HASH] = pinHash.hashBase64
            preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_PIN_SALT] = pinHash.saltBase64
        }
    }

    suspend fun verifyFocusLockPin(pin: String): Boolean {
        val preferences = context.dataStore.data.map { it }.firstOrNull() ?: return false
        val hash = preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_PIN_HASH] ?: return false
        val salt = preferences[AppPreferenceKeys.KEY_FOCUS_LOCK_PIN_SALT] ?: return false
        return FocusLockPinSecurity.verify(pin, salt, hash)
    }

    suspend fun changeFocusLockPin(currentPin: String, newPin: String): Boolean {
        if (!verifyFocusLockPin(currentPin)) {
            return false
        }
        setFocusLockPin(newPin)
        return true
    }

    suspend fun clearFocusLockPin(currentPin: String): Boolean {
        if (!verifyFocusLockPin(currentPin)) {
            return false
        }
        context.dataStore.edit { preferences ->
            preferences.remove(AppPreferenceKeys.KEY_FOCUS_LOCK_PIN_HASH)
            preferences.remove(AppPreferenceKeys.KEY_FOCUS_LOCK_PIN_SALT)
        }
        return true
    }

    suspend fun setScreenOrientationMode(mode: String) {
        context.dataStore.edit { it[AppPreferenceKeys.KEY_SCREEN_ORIENTATION_MODE] = mode }
    }

    suspend fun setCurrentLocation(airport: Airport) {
        context.dataStore.edit { preferences ->
            preferences[AppPreferenceKeys.KEY_CURRENT_LOCATION] = Json.encodeToString(Airport.serializer(), airport)
            preferences[AppPreferenceKeys.KEY_INITIAL_ORIGIN_SETUP_COMPLETED] = true
        }
    }

    suspend fun setInitialOriginSetupCompleted(completed: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[AppPreferenceKeys.KEY_INITIAL_ORIGIN_SETUP_COMPLETED] = completed
        }
    }

    suspend fun setSandboxTimeScale(scale: Float) {
        context.dataStore.edit { preferences ->
            preferences[AppPreferenceKeys.KEY_SANDBOX_TIME_SCALE] = scale.toString()
        }
    }

    suspend fun setDebugFlightMode(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[AppPreferenceKeys.KEY_DEBUG_FLIGHT_MODE] = enabled
        }
    }

    suspend fun setFlightBackgroundSoundEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_ENABLED] = enabled
        }
    }

    suspend fun setFlightBackgroundSound(sound: String) {
        context.dataStore.edit { preferences ->
            preferences[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND] = sound
        }
    }

    suspend fun setFlightBackgroundSoundCustomFile(uri: String, name: String) {
        var replacedUri: String? = null
        context.dataStore.edit { preferences ->
            replacedUri = preferences.selectCustomFlightSound(uri, name)
        }
        releasePersistedReadPermission(replacedUri)
    }

    suspend fun clearFlightBackgroundSoundCustomFile() {
        context.dataStore.edit { preferences ->
            releasePersistedReadPermission(preferences[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_URI])
            preferences.remove(AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_URI)
            preferences.remove(AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_NAME)
            if (preferences[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND] == FlightBackgroundSound.CUSTOM_MP3) {
                preferences[AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND] = FlightBackgroundSound.AIRPLANE_WHITE_NOISE
            }
        }
    }

    private fun releasePersistedReadPermission(uri: String?) {
        if (uri.isNullOrBlank()) {
            return
        }
        runCatching {
            context.contentResolver.releasePersistableUriPermission(
                Uri.parse(uri),
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
    }

    suspend fun setFlightTimeDisplayMode(mode: String) {
        context.dataStore.edit { preferences ->
            preferences[AppPreferenceKeys.KEY_FLIGHT_TIME_DISPLAY_MODE] = mode
        }
    }

    suspend fun startEmergencyUnlock(
        nowMillis: Long = System.currentTimeMillis(),
        durationMinutes: Int = 20
    ): Boolean {
        val today = LocalDate.now().toString()
        var started = false
        context.dataStore.edit { preferences ->
            val alreadyUsedToday =
                preferences[AppPreferenceKeys.KEY_EMERGENCY_UNLOCK_LAST_USED_DATE] == today
            if (alreadyUsedToday) {
                return@edit
            }

            preferences[AppPreferenceKeys.KEY_EMERGENCY_UNLOCK_LAST_USED_DATE] = today
            preferences[AppPreferenceKeys.KEY_EMERGENCY_UNLOCK_ACTIVE_UNTIL] =
                nowMillis + durationMinutes.coerceAtLeast(1) * 60_000L
            started = true
        }
        return started
    }

    suspend fun isEmergencyUnlockActive(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val preferences = context.dataStore.data.firstOrNull() ?: return false
        val activeUntil = preferences[AppPreferenceKeys.KEY_EMERGENCY_UNLOCK_ACTIVE_UNTIL] ?: 0L
        return activeUntil > nowMillis
    }

    suspend fun clearEmergencyUnlockActive() {
        context.dataStore.edit { preferences ->
            preferences[AppPreferenceKeys.KEY_EMERGENCY_UNLOCK_ACTIVE_UNTIL] = 0L
        }
    }

    suspend fun resetAppSettings() {
        context.dataStore.edit { preferences ->
            preferences.remove(AppPreferenceKeys.KEY_UNIT_SYSTEM)
            preferences.remove(AppPreferenceKeys.KEY_APP_LANGUAGE)
            preferences.remove(AppPreferenceKeys.KEY_MAP_STYLE)
            preferences.remove(AppPreferenceKeys.KEY_MAP_OVERLAY_STYLE)
            preferences.remove(AppPreferenceKeys.KEY_MAP_PERSPECTIVE)
            preferences.remove(AppPreferenceKeys.KEY_NOTIFICATIONS)
            preferences.remove(AppPreferenceKeys.KEY_NOTIFICATION_UPDATE_SECONDS)
            preferences.remove(AppPreferenceKeys.KEY_FOCUS_LOCK_ENABLED)
            preferences.remove(AppPreferenceKeys.KEY_ADVANCED_LOCK_ENABLED)
            preferences.remove(AppPreferenceKeys.KEY_FOCUS_LOCK_ALLOWED_APPS)
            preferences.remove(AppPreferenceKeys.KEY_FOCUS_LOCK_TEMPORARY_ALLOWED_APPS)
            preferences.remove(AppPreferenceKeys.KEY_FOCUS_LOCK_TEMPORARY_ALLOWED_UNTIL)
            preferences.remove(AppPreferenceKeys.KEY_FOCUS_LOCK_PIN_HASH)
            preferences.remove(AppPreferenceKeys.KEY_FOCUS_LOCK_PIN_SALT)
            preferences.remove(AppPreferenceKeys.KEY_SCREEN_ORIENTATION_MODE)
            preferences.remove(AppPreferenceKeys.KEY_CURRENT_LOCATION)
            preferences.remove(AppPreferenceKeys.KEY_INITIAL_ORIGIN_SETUP_COMPLETED)
            preferences.remove(AppPreferenceKeys.KEY_SANDBOX_TIME_SCALE)
            preferences.remove(AppPreferenceKeys.KEY_DEBUG_FLIGHT_MODE)
            preferences.remove(AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_ENABLED)
            preferences.remove(AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND)
            preferences.remove(AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_URI)
            preferences.remove(AppPreferenceKeys.KEY_FLIGHT_BACKGROUND_SOUND_CUSTOM_NAME)
            preferences.remove(AppPreferenceKeys.KEY_FLIGHT_TIME_DISPLAY_MODE)
            preferences.remove(AppPreferenceKeys.KEY_EMERGENCY_UNLOCK_LAST_USED_DATE)
            preferences.remove(AppPreferenceKeys.KEY_EMERGENCY_UNLOCK_ACTIVE_UNTIL)
        }
    }

    suspend fun resetAllPreferences() {
        context.dataStore.edit { preferences ->
            preferences.clear()
        }
    }
}
