package com.example.openflight4and.service

import android.content.Context
import android.provider.Settings
import android.util.AtomicFile
import android.util.Log
import android.widget.Toast
import com.example.openflight4and.R
import java.io.File
import java.io.FileNotFoundException
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class ActiveFlight(
    val flightId: String,
    val durationMinutes: Int,
    val originIata: String,
    val destinationIata: String,
    val originName: String,
    val destinationName: String,
    val flightNumber: String,
    val seatNumber: String?,
    val focusCategory: String?,
    val distanceKm: Int,
    val startedAtMillis: Long,
    val timeScale: Float,
    val notificationUpdateSeconds: Int,
    val checkpoint: FlightCheckpoint,
    val chargePending: Boolean = false,
    val ticketCharged: Boolean = false,
    val terminal: FlightEnding? = null,
    val finished: Boolean = false,
    val walletOwner: String? = null,
    val pendingCharges: Map<String, String> = emptyMap(),
    // Pre-integration journals have no owner. Never bill the current account for those IDs.
    val outstandingCharges: Set<String> = emptySet()
)

@Serializable
internal data class FlightCheckpoint(
    val bootCount: Int,
    val realtimeMillis: Long,
    val progressMillis: Double = 0.0,
    val observedMillis: Long = 0,
    val paused: Boolean = false
) {
    fun recover(boot: Int, now: Long, speed: Double, limit: Double): FlightCheckpoint {
        val sameBoot = boot >= 0 && boot == bootCount && now >= realtimeMillis
        val delta = if (sameBoot) now - realtimeMillis else 0
        return copy(
            bootCount = boot,
            realtimeMillis = now,
            progressMillis = (progressMillis + if (paused) 0.0 else delta * speed).coerceIn(0.0, limit),
            observedMillis = observedMillis + FlightClock.observedDelta(delta, paused, progressMillis, limit, speed),
            paused = paused || !sameBoot
        )
    }
}

@Serializable
internal data class FlightEnding(val completed: Boolean, val endTime: Long)

@Serializable
internal data class DeferredFlightCommand(val start: ActiveFlight? = null, val action: String? = null)

@Serializable
internal data class FlightJournal(
    val flight: ActiveFlight,
    val deferred: List<DeferredFlightCommand> = emptyList()
)

internal open class ActiveFlightStore(context: Context, fileName: String = "active-flight.json") {
    private val file = AtomicFile(File(context.noBackupFilesDir, fileName))

    fun load(): ActiveFlight? = loadJournal()?.flight

    fun readForRecovery(context: Context): Result<FlightJournal?> = try {
        Result.success(loadJournal())
    } catch (error: Exception) {
        Log.e("ActiveFlightStore", "Cannot read flight journal", error)
        Toast.makeText(context, R.string.flight_recovery_failed, Toast.LENGTH_LONG).show()
        Result.failure(error)
    }

    fun loadJournal(): FlightJournal? {
        val bytes = try {
            file.readFully()
        } catch (missing: FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            return null
        }
        return Json.decodeFromString<FlightJournal?>(bytes.decodeToString())
    }

    open fun save(flight: ActiveFlight?, deferred: List<DeferredFlightCommand> = emptyList()) {
        val journal = flight?.let { FlightJournal(it, deferred) }
        val bytes = Json.encodeToString(journal).encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    companion object {
        fun bootCount(context: Context): Int = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (denied: SecurityException) {
            -1
        }
    }
}
