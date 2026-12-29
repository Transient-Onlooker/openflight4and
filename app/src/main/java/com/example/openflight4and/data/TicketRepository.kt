package com.example.openflight4and.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.example.openflight4and.R
import com.example.openflight4and.model.FlightTicketHistoryEntry
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal class TicketRepository(
    private val context: Context,
    private val getIdToken: suspend (expectedUid: String?) -> String?,
    private val reportDataError: (String, Throwable) -> Unit,
    private val preferencesStore: DataStore<Preferences> = context.dataStore,
    private val api: TicketApi = HttpTicketApi
) {
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        private val syncLock = Mutex()
        private const val SIGNED_OUT_WALLET = "signed_out_local"
    }

    val flightTickets: Flow<Int> = preferencesStore.data.map { preferences ->
        preferences[AppPreferenceKeys.walletBalance(preferences.walletOwner())]
            ?: 0
    }
    val hasCheckedInToday: Flow<Boolean> = preferencesStore.data.map { preferences ->
        preferences[AppPreferenceKeys.KEY_LAST_DAILY_TICKET_DATE] == LocalDate.now().toString()
    }
    val ticketHistory: Flow<List<FlightTicketHistoryEntry>> = preferencesStore.data.map { preferences ->
        val owner = preferences.walletOwner()
        decodeTicketHistory(
            preferences[AppPreferenceKeys.walletHistory(owner)]
        ).sortedByDescending { it.timestamp }
    }

    suspend fun claimDailyCheckIn(): DailyCheckInResult {
        var result: DailyCheckInResult = DailyCheckInResult.Error(context.getString(R.string.repo_daily_check_in_already_done))
        val today = LocalDate.now().toString()

        preferencesStore.edit { preferences ->
            val owner = preferences.walletOwner()
            val balanceKey = AppPreferenceKeys.walletBalance(owner)
            val historyKey = AppPreferenceKeys.walletHistory(owner)
            if (preferences[AppPreferenceKeys.KEY_LAST_DAILY_TICKET_DATE] == today) {
                result = DailyCheckInResult.Error(context.getString(R.string.repo_daily_check_in_already_done))
                return@edit
            }

            val currentBalance = preferences[balanceKey] ?: 0
            val updatedBalance = currentBalance + 1
            preferences[balanceKey] = updatedBalance
            preferences[AppPreferenceKeys.KEY_LAST_DAILY_TICKET_DATE] = today
            preferences[historyKey] = appendHistoryEntry(
                preferences[historyKey],
                FlightTicketHistoryEntry(
                    amount = 1,
                    balanceAfter = updatedBalance,
                    title = context.getString(R.string.repo_daily_check_in_title),
                    detail = context.getString(R.string.repo_daily_check_in_detail)
                )
            )
            result = DailyCheckInResult.Success(1)
            preferences.enqueueTicketEvent(
                eventCode = TicketEventCode.DAILY_CHECK_IN,
                delta = 1,
                title = context.getString(R.string.repo_daily_check_in_title),
                detail = context.getString(R.string.repo_daily_check_in_detail)
            )
        }
        if (result is DailyCheckInResult.Success) syncPendingTicketEvents()
        return result
    }

    suspend fun canStartFlight(): TicketSpendResult {
        val snapshot = preferencesStore.data.first()
        val owner = snapshot.walletOwner()
        val balance = snapshot[AppPreferenceKeys.walletBalance(owner)] ?: 0
        return if (balance > 0) {
            TicketSpendResult(success = true, spent = 0, walletOwner = owner)
        } else {
            TicketSpendResult(
                success = false,
                spent = 0,
                message = context.getString(R.string.repo_ticket_insufficient)
            )
        }
    }

    suspend fun consumeTicketForLongFlight(): TicketSpendResult =
        consumeTicketForLongFlight(UUID.randomUUID().toString())

    suspend fun consumeTicketForLongFlight(flightId: String): TicketSpendResult {
        require(flightId.isNotBlank()) { "flightId must not be blank" }
        syncPendingTicketEvents()
        val result = consumeTicketForLongFlightLocally(flightId)
        if (result.spent > 0) syncPendingTicketEvents()
        return result
    }

    suspend fun consumeTicketForLongFlightLocally(flightId: String): TicketSpendResult {
        val owner = preferencesStore.data.first().walletOwner()
        return consumeTicketForLongFlightLocally(flightId, owner)
    }

    suspend fun consumeTicketForLongFlightLocally(flightId: String, walletOwner: String): TicketSpendResult {
        require(flightId.isNotBlank()) { "flightId must not be blank" }
        require(walletOwner == SIGNED_OUT_WALLET || walletOwner.startsWith("uid_") && walletOwner.length > 4) {
            "walletOwner must be signed_out_local or a uid_* wallet key"
        }
        var result = TicketSpendResult(success = false, spent = 0, message = context.getString(R.string.repo_ticket_insufficient))

        preferencesStore.edit { preferences ->
            val chargedFlightIds = decodeChargedFlightIds(preferences[AppPreferenceKeys.KEY_CHARGED_FLIGHT_IDS])
            if (chargedFlightIds == null) {
                result = TicketSpendResult(
                    success = false,
                    spent = 0,
                    message = context.getString(R.string.repo_ticket_charge_unavailable)
                )
                return@edit
            }
            if (flightId in chargedFlightIds) {
                result = TicketSpendResult(success = true, spent = 0, walletOwner = walletOwner)
                return@edit
            }
            val balanceKey = AppPreferenceKeys.walletBalance(walletOwner)
            val historyKey = AppPreferenceKeys.walletHistory(walletOwner)
            val currentBalance = preferences[balanceKey] ?: 0
            if (currentBalance <= 0) {
                result = TicketSpendResult(
                    success = false,
                    spent = 0,
                    message = context.getString(R.string.repo_ticket_insufficient)
                )
                return@edit
            }

            val updatedBalance = currentBalance - 1
            preferences[balanceKey] = updatedBalance
            preferences[AppPreferenceKeys.KEY_CHARGED_FLIGHT_IDS] = json.encodeToString(chargedFlightIds + flightId)
            preferences[historyKey] = appendHistoryEntry(
                preferences[historyKey],
                FlightTicketHistoryEntry(
                    amount = -1,
                    balanceAfter = updatedBalance,
                    title = context.getString(R.string.repo_ticket_use_title),
                    detail = context.getString(R.string.repo_ticket_use_detail)
                )
            )
            result = TicketSpendResult(success = true, spent = 1, walletOwner = walletOwner)
            preferences.enqueueTicketEvent(
                eventCode = TicketEventCode.FLIGHT_USE,
                delta = -1,
                title = context.getString(R.string.repo_ticket_use_title),
                detail = context.getString(R.string.repo_ticket_use_detail),
                clientEventId = flightChargeEventId(flightId),
                ownerUid = walletOwner.removePrefix("uid_").takeUnless { walletOwner == SIGNED_OUT_WALLET }
            )
        }
        return result
    }

    suspend fun rewardTicketsFromAd(): AdTicketRewardResult {
        return rewardTicketFromAdInternal(R.string.repo_ad_reward_detail_format)
    }

    suspend fun rewardSingleTicketFromInFlightAd(): AdTicketRewardResult {
        return rewardTicketFromAdInternal(R.string.repo_inflight_ad_reward_detail_format)
    }

    suspend fun getAdRewardTierWarningMessage(): String? {
        val today = LocalDate.now().toString()
        val preferences = preferencesStore.data.first()
        val adDate = preferences[AppPreferenceKeys.KEY_AD_REWARD_DATE]
        val watchedToday = if (adDate == today) {
            preferences[AppPreferenceKeys.KEY_AD_WATCH_COUNT_TODAY] ?: 0
        } else {
            0
        }
        val nextWatchCount = watchedToday + 1
        return when (nextWatchCount) {
            3 -> context.getString(R.string.tickets_toast_ad_reward_tier_two_notice)
            7 -> context.getString(R.string.tickets_toast_ad_reward_tier_three_notice)
            else -> null
        }
    }

    suspend fun redeemCode(code: String): RedeemCodeResult {
        val normalized = code.trim().lowercase()
        if (normalized.isBlank()) {
            return RedeemCodeResult.Error(context.getString(R.string.repo_redeem_enter_code))
        }

        return syncLock.withLock {
            syncPendingTicketEventsLocked()
            val requestUid = preferencesStore.data.first().linkedAccountUid()
            val requestOwner = requestUid?.let(::walletOwnerKey) ?: SIGNED_OUT_WALLET
            if (requestUid != null) {
                val pending = decodePendingEvents(
                    preferencesStore.data.first()[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS]
                )
                if (pending.any { it.ownerUid == requestUid }) {
                    return@withLock RedeemCodeResult.Error(context.getString(R.string.repo_redeem_network_error))
                }
            }
            val requestToken = if (requestUid == null) null else getIdToken(requestUid)
            if (requestUid != null && requestToken == null) {
                return@withLock RedeemCodeResult.Error(context.getString(R.string.repo_redeem_network_error))
            }

            val response = try {
                redeemCodeRemote(normalized, getOrCreateInstallationId(), requestToken)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportDataError("Failed to redeem code from remote API", e)
                return@withLock RedeemCodeResult.Error(context.getString(R.string.repo_redeem_network_error))
            }

            if (!response.ok || response.rewardAmount == null) {
                return@withLock RedeemCodeResult.Error(mapRedeemError(response.error))
            }

            val rewardAmount = response.rewardAmount
            if (requestUid != null && response.ticketCount == null) {
                return@withLock RedeemCodeResult.Error(context.getString(R.string.repo_redeem_network_error))
            }
            val codeKey = normalized.uppercase()
            var applied = false
            preferencesStore.edit { preferences ->
                if (requestUid != null && preferences.walletOwner() != requestOwner) return@edit
                val balanceKey = AppPreferenceKeys.walletBalance(requestOwner)
                val historyKey = AppPreferenceKeys.walletHistory(requestOwner)
                val redeemedCodesKey = AppPreferenceKeys.walletRedeemedCodes(requestOwner)
                val redeemedCodes = decodeRedeemedCodes(preferences[redeemedCodesKey])
                val redeemDetail = context.getString(
                    R.string.repo_redeem_detail_format,
                    codeKey,
                    rewardAmount
                )
                val alreadyRecorded = requestUid != null && codeKey in redeemedCodes
                val pendingDelta = if (requestUid == null) 0 else decodePendingEvents(
                    preferences[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS]
                ).filter { it.ownerUid == requestUid }.sumOf { it.delta }
                val updatedBalance = if (requestUid == null) {
                    (preferences[balanceKey] ?: 0) + rewardAmount
                } else {
                    requireNotNull(response.ticketCount) + pendingDelta
                }
                preferences[balanceKey] = updatedBalance
                if (!alreadyRecorded) {
                    preferences[historyKey] = appendHistoryEntry(
                        preferences[historyKey],
                        FlightTicketHistoryEntry(
                            amount = rewardAmount,
                            balanceAfter = updatedBalance,
                            title = context.getString(R.string.repo_redeem_title),
                            detail = redeemDetail
                        )
                    )
                }
                if (requestUid != null && codeKey !in redeemedCodes) {
                    preferences[redeemedCodesKey] = json.encodeToString(redeemedCodes + codeKey)
                }
                applied = true
            }

            if (applied) RedeemCodeResult.Success(rewardAmount)
            else RedeemCodeResult.Error(context.getString(R.string.repo_redeem_network_error))
        }
    }

    private fun decodeRedeemedCodes(value: String?): List<String> = try {
        if (value.isNullOrBlank()) emptyList() else json.decodeFromString(value)
    } catch (e: Exception) {
        reportDataError("Failed to decode redeemed ticket codes", e)
        emptyList()
    }

    private fun appendHistoryEntry(existingJson: String?, entry: FlightTicketHistoryEntry): String {
        val updated = decodeTicketHistory(existingJson).toMutableList().apply {
            add(entry)
            sortByDescending { it.timestamp }
            if (size > 100) {
                subList(100, size).clear()
            }
        }
        return Json.encodeToString(updated)
    }

    private fun decodeTicketHistory(json: String?): List<FlightTicketHistoryEntry> {
        return try {
            if (json.isNullOrBlank()) emptyList() else Json.decodeFromString(json)
        } catch (e: Exception) {
            reportDataError("Failed to decode ticket history", e)
            emptyList()
        }
    }

    private suspend fun rewardTicketFromAdInternal(detailResId: Int): AdTicketRewardResult {
        val today = LocalDate.now().toString()
        var result = AdTicketRewardResult(
            grantedAmount = 0,
            remainingAdsUntilNextTicket = 1,
            currentTierAdsRequired = 1
        )

        preferencesStore.edit { preferences ->
            val owner = preferences.walletOwner()
            val balanceKey = AppPreferenceKeys.walletBalance(owner)
            val historyKey = AppPreferenceKeys.walletHistory(owner)
            val isSameDay = preferences[AppPreferenceKeys.KEY_AD_REWARD_DATE] == today
            val watchedToday = if (isSameDay) {
                preferences[AppPreferenceKeys.KEY_AD_WATCH_COUNT_TODAY] ?: 0
            } else {
                0
            }
            val progress = if (isSameDay) {
                preferences[AppPreferenceKeys.KEY_AD_REWARD_PROGRESS] ?: 0
            } else {
                0
            }
            val updatedWatchCount = watchedToday + 1
            val adsRequired = adsRequiredFor(updatedWatchCount)
            val updatedProgress = progress + 1

            preferences[AppPreferenceKeys.KEY_AD_REWARD_DATE] = today
            preferences[AppPreferenceKeys.KEY_AD_WATCH_COUNT_TODAY] = updatedWatchCount

            if (updatedProgress >= adsRequired) {
                val rewardAmount = 1
                val currentBalance = preferences[balanceKey] ?: 0
                val updatedBalance = currentBalance + rewardAmount
                preferences[balanceKey] = updatedBalance
                preferences[AppPreferenceKeys.KEY_AD_REWARD_PROGRESS] = 0
                preferences[historyKey] = appendHistoryEntry(
                    preferences[historyKey],
                    FlightTicketHistoryEntry(
                        amount = rewardAmount,
                        balanceAfter = updatedBalance,
                        title = context.getString(R.string.repo_ad_reward_title),
                        detail = context.getString(detailResId, adsRequired)
                    )
                )
                val nextRequired = adsRequiredFor(updatedWatchCount + 1)
                result = AdTicketRewardResult(
                    grantedAmount = rewardAmount,
                    remainingAdsUntilNextTicket = nextRequired,
                    currentTierAdsRequired = adsRequired
                )
                preferences.enqueueTicketEvent(
                    eventCode = TicketEventCode.AD_REWARD,
                    delta = rewardAmount,
                    title = context.getString(R.string.repo_ad_reward_title),
                    detail = context.getString(detailResId, adsRequired)
                )
            } else {
                preferences[AppPreferenceKeys.KEY_AD_REWARD_PROGRESS] = updatedProgress
                result = AdTicketRewardResult(
                    grantedAmount = 0,
                    remainingAdsUntilNextTicket = adsRequired - updatedProgress,
                    currentTierAdsRequired = adsRequired
                )
            }
        }

        if (result.grantedAmount > 0) syncPendingTicketEvents()
        return result
    }

    private fun adsRequiredFor(watchCountToday: Int): Int {
        return when {
            watchCountToday >= 7 -> 3
            watchCountToday >= 3 -> 2
            else -> 1
        }
    }

    private suspend fun redeemCodeRemote(code: String, installationId: String, idToken: String?): RedeemApiResponse =
        json.decodeFromString(
            api.post("/redeem", idToken, json.encodeToString(RedeemApiRequest(code.uppercase(), installationId)))
        )

    private fun mapRedeemError(error: String?): String {
        return when (error) {
            "Already redeemed by this device" -> context.getString(R.string.repo_redeem_already_used)
            "Code already fully used" -> context.getString(R.string.repo_redeem_already_used)
            "Code expired" -> context.getString(R.string.repo_redeem_expired)
            "Code is disabled" -> context.getString(R.string.repo_redeem_invalid)
            "Code is required" -> context.getString(R.string.repo_redeem_enter_code)
            "Invalid code" -> context.getString(R.string.repo_redeem_invalid)
            else -> context.getString(R.string.repo_redeem_unavailable)
        }
    }

    private suspend fun getOrCreateInstallationId(): String {
        var installationId = ""
        preferencesStore.edit { preferences ->
            installationId = preferences[AppPreferenceKeys.KEY_INSTALLATION_ID]
                ?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString().also {
                    preferences[AppPreferenceKeys.KEY_INSTALLATION_ID] = it
                }
        }
        return installationId
    }

    suspend fun resetTicketData() {
        preferencesStore.edit { preferences ->
            preferences.asMap().keys.filter { it.name.startsWith("wallet_") }.forEach { preferences.remove(it) }
            preferences.remove(AppPreferenceKeys.KEY_LAST_DAILY_TICKET_DATE)
            preferences.remove(AppPreferenceKeys.KEY_AD_REWARD_DATE)
            preferences.remove(AppPreferenceKeys.KEY_AD_WATCH_COUNT_TODAY)
            preferences.remove(AppPreferenceKeys.KEY_AD_REWARD_PROGRESS)
            preferences.remove(AppPreferenceKeys.KEY_INSTALLATION_ID)
            preferences.remove(AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS)
            preferences.remove(AppPreferenceKeys.KEY_CHARGED_FLIGHT_IDS)
        }
    }

    suspend fun syncPendingTicketEvents() = syncLock.withLock {
        syncPendingTicketEventsLocked()
    }

    private suspend fun syncPendingTicketEventsLocked() {
        val snapshot = preferencesStore.data.first()
        val ownerUid = snapshot.linkedAccountUid() ?: return
        val events = decodePendingEvents(snapshot[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
            .filter { it.ownerUid == ownerUid }
        if (events.isEmpty()) return
        val idToken = getIdToken(ownerUid) ?: return

        for (event in events) {
            if (preferencesStore.data.first().linkedAccountUid() != ownerUid) break
            val response = try {
                postTicketEvent(idToken, event)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportDataError("Failed to sync pending ticket event", e)
                break
            }
            val confirmed = response.ticketCount ?: break
            if (!response.ok) break

            preferencesStore.edit { preferences ->
                val current = decodePendingEvents(preferences[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
                val remaining = current.filterNot { it.ownerUid == ownerUid && it.clientEventId == event.clientEventId }
                if (remaining.size == current.size) return@edit
                if (remaining.isEmpty()) {
                    preferences.remove(AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS)
                } else {
                    preferences[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS] = json.encodeToString(remaining)
                }
                val pendingDelta = remaining.filter { it.ownerUid == ownerUid }.sumOf { it.delta }
                preferences[AppPreferenceKeys.walletBalance(walletOwnerKey(ownerUid))] =
                    (confirmed + pendingDelta).coerceAtLeast(0)
            }
        }
    }

    suspend fun mergeLocalTicketsWithAccount(ownerUid: String, serverTicketCount: Int): Int = syncLock.withLock {
        val snapshot = preferencesStore.data.first()
        if (snapshot.linkedAccountUid() != ownerUid) return@withLock serverTicketCount
        val pending = decodePendingEvents(snapshot[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
            .filter { it.ownerUid == ownerUid }
        if (pending.isNotEmpty()) {
            val balanceKey = AppPreferenceKeys.walletBalance(walletOwnerKey(ownerUid))
            if (snapshot[balanceKey] == null) {
                preferencesStore.edit { preferences ->
                    if (preferences.linkedAccountUid() == ownerUid && preferences[balanceKey] == null) {
                        // Reserve unconfirmed spends without granting unconfirmed rewards.
                        val reserved = pending.sumOf { it.delta.coerceAtMost(0) }
                        preferences[balanceKey] = (serverTicketCount + reserved).coerceAtLeast(0)
                    }
                }
            }
            syncPendingTicketEventsLocked()
            val afterSync = preferencesStore.data.first()
            return@withLock if (afterSync.linkedAccountUid() == ownerUid) {
                afterSync[balanceKey] ?: serverTicketCount
            } else serverTicketCount
        }
        val localTicketCount = snapshot[AppPreferenceKeys.walletBalance(walletOwnerKey(ownerUid))]
        val idToken = getIdToken(ownerUid) ?: return@withLock serverTicketCount
        val confirmedTicketCount = try {
            mergeTicketsRemote(idToken, 0).ticketCount ?: serverTicketCount
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportDataError("Failed to merge local tickets with account", e)
            localTicketCount ?: serverTicketCount
        }
        val updated = preferencesStore.edit { preferences ->
            if (preferences.linkedAccountUid() == ownerUid) {
                val current = decodePendingEvents(preferences[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
                val delta = current.filter { it.ownerUid == ownerUid }.sumOf { it.delta }
                preferences[AppPreferenceKeys.walletBalance(walletOwnerKey(ownerUid))] =
                    (confirmedTicketCount + delta).coerceAtLeast(0)
            }
        }
        if (updated.linkedAccountUid() != ownerUid) return@withLock serverTicketCount
        syncPendingTicketEventsLocked()
        val afterSync = preferencesStore.data.first()
        if (afterSync.linkedAccountUid() == ownerUid) {
            afterSync[AppPreferenceKeys.walletBalance(walletOwnerKey(ownerUid))] ?: confirmedTicketCount
        } else serverTicketCount
    }

    private fun MutablePreferences.enqueueTicketEvent(
        eventCode: String,
        delta: Int,
        title: String,
        detail: String,
        clientEventId: String = UUID.randomUUID().toString(),
        ownerUid: String? = linkedAccountUid()
    ) {
        if (ownerUid == null) return
        val event = PendingTicketEvent(
            clientEventId = clientEventId,
            eventCode = eventCode,
            delta = delta,
            title = title,
            detail = detail,
            createdAt = System.currentTimeMillis(),
            ownerUid = ownerUid
        )
        val current = decodePendingEvents(this[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS])
        this[AppPreferenceKeys.KEY_PENDING_TICKET_EVENTS] = json.encodeToString(current + event)
    }

    private fun decodeChargedFlightIds(value: String?): Set<String>? = try {
        if (value == null) emptySet() else json.decodeFromString(value)
    } catch (e: Exception) {
        reportDataError("Failed to decode charged flight IDs", e)
        null
    }

    private fun flightChargeEventId(flightId: String): String =
        UUID.nameUUIDFromBytes("openflight:flight-ticket-charge:$flightId".toByteArray(Charsets.UTF_8)).toString()

    private fun Preferences.linkedAccountUid(): String? =
        this[AppPreferenceKeys.KEY_ACCOUNT_FIREBASE_UID]?.takeIf {
            it.isNotBlank() && !this[AppPreferenceKeys.KEY_ACCOUNT_USER_CODE].isNullOrBlank()
        }

    private fun Preferences.walletOwner(): String = linkedAccountUid()?.let(::walletOwnerKey) ?: SIGNED_OUT_WALLET

    private fun walletOwnerKey(uid: String): String = "uid_$uid"

    private fun decodePendingEvents(value: String?): List<PendingTicketEvent> {
        return try {
            if (value.isNullOrBlank()) emptyList() else json.decodeFromString(value)
        } catch (e: Exception) {
            reportDataError("Failed to decode pending ticket events", e)
            emptyList()
        }
    }

    private suspend fun postTicketEvent(idToken: String, event: PendingTicketEvent): TicketEventApiResponse =
        json.decodeFromString(api.post("/tickets/events", idToken, json.encodeToString(event.copy(ownerUid = null))))

    private suspend fun mergeTicketsRemote(idToken: String, localTicketCount: Int): TicketEventApiResponse =
        json.decodeFromString(
            api.post("/tickets/merge", idToken, json.encodeToString(TicketMergeRequest(localTicketCount, "max")))
        )
}

@Serializable
private data class RedeemApiRequest(
    val code: String,
    val deviceId: String
)

@Serializable
private data class RedeemApiResponse(
    val ok: Boolean,
    val error: String? = null,
    val rewardAmount: Int? = null,
    val ticketCount: Int? = null
)

private object TicketEventCode {
    const val FLIGHT_USE = "A"
    const val TRANSFER_SENT = "B1"
    const val TRANSFER_RECEIVED = "B2"
    const val REDEEM = "C"
    const val DAILY_CHECK_IN = "D"
    const val AD_REWARD = "E"
    const val CORRECTION = "G"
    const val LOGIN_MERGE = "I"
}

@Serializable
private data class PendingTicketEvent(
    val clientEventId: String,
    val eventCode: String,
    val delta: Int,
    val title: String,
    val detail: String,
    val createdAt: Long,
    val ownerUid: String? = null
)

@Serializable
private data class TicketMergeRequest(
    val localTicketCount: Int,
    val strategy: String
)

@Serializable
private data class TicketEventApiResponse(
    val ok: Boolean,
    val error: String? = null,
    val ticketCount: Int? = null
)
