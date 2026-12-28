package com.example.openflight4and.data

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.toMutablePreferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive

internal object LegacyWalletDataMigration : DataMigration<Preferences> {
    private val legacyKeys = setOf(
        "flight_tickets",
        "ticket_history",
        "used_redeem_codes",
        "wallet_legacy_initialized"
    )
    private const val previousLocalWalletPrefix = "wallet_legacy_local_"
    private val json = Json

    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        currentData.asMap().keys.any { it.name in legacyKeys || it.name.startsWith(previousLocalWalletPrefix) } ||
            hasOwnerlessPendingEvents(currentData[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])

    override suspend fun migrate(currentData: Preferences): Preferences {
        val updated = currentData.toMutablePreferences()
        updated.asMap().keys
            .filter { it.name in legacyKeys || it.name.startsWith(previousLocalWalletPrefix) }
            .forEach { updated.remove(it) }

        val pending = currentData[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS]
        if (hasOwnerlessPendingEvents(pending)) {
            val events = json.parseToJsonElement(requireNotNull(pending)).jsonArray
            val retained = events.filter { event ->
                (event.jsonObject["ownerUid"] as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true
            }
            if (retained.isEmpty()) updated.remove(AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS)
            else updated[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS] = JsonArray(retained).toString()
        }
        return updated
    }

    override suspend fun cleanUp() = Unit

    private fun hasOwnerlessPendingEvents(value: String?): Boolean = try {
        value?.let { raw ->
            json.parseToJsonElement(raw).jsonArray.any { event ->
                (event.jsonObject["ownerUid"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()
            }
        } ?: false
    } catch (_: Exception) {
        false
    }
}
