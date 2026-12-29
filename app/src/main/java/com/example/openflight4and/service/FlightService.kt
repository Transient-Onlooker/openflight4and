package com.example.openflight4and.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.example.openflight4and.BuildConfig
import com.example.openflight4and.MainActivity
import com.example.openflight4and.R
import com.example.openflight4and.data.AppRepository
import com.example.openflight4and.data.FlightSoundSettings
import com.example.openflight4and.data.TicketSpendResult
import com.example.openflight4and.focus.FocusLockUtils
import com.example.openflight4and.model.FlightSession
import com.example.openflight4and.model.FocusLockAllowedAppEntry
import com.example.openflight4and.model.FlightTimeDisplayMode
import com.example.openflight4and.utils.FlightUtils
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.util.UUID
import kotlin.math.ceil

class FlightService : Service() {

    internal interface Repository {
        val focusLockEnabled: Flow<Boolean>
        val advancedLockEnabled: Flow<Boolean>
        val focusLockAllowedAppEntries: Flow<List<FocusLockAllowedAppEntry>>
        val focusLockTemporaryAllowedApps: Flow<Set<String>>
        val focusLockTemporaryAllowedUntilMillis: Flow<Long>
        val notificationUpdateSeconds: Flow<Int>
        val emergencyUnlockActiveUntilMillis: Flow<Long>
        val flightSoundSettings: Flow<FlightSoundSettings>
        val flightTimeDisplayMode: Flow<String>
        suspend fun saveSession(session: com.example.openflight4and.model.FlightSession)
        suspend fun clearEmergencyUnlockActive()
        suspend fun consumeTicketForLongFlightLocally(flightId: String, walletOwner: String): TicketSpendResult
        suspend fun syncPendingTicketEvents()
        suspend fun saveDestinationAsCurrentLocation(destinationIata: String)
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var timerJob: Job? = null
    private var ticketChargeJob: Job? = null
    private var ticketChargeRetryAtMillis = 0L
    private var flightClock: FlightClock? = null
    private var terminalDecision = FlightTerminalDecision()
    private lateinit var activeStore: ActiveFlightStore
    private var activeFlight: ActiveFlight? = null
    private var bootCount = -1
    private var terminalJob: Job? = null
    private val deferredCommands = ArrayDeque<DeferredFlightCommand>()
    private lateinit var repository: Repository
    private lateinit var focusLockOverlayController: FocusLockOverlayController
    private lateinit var backgroundNoisePlayer: FlightBackgroundNoisePlayer
    private var focusLockSettingsJob: Job? = null
    private var focusLockMonitorJob: Job? = null
    private var focusLockEnabled = false
    private var advancedLockEnabled = false
    private var focusLockAllowedPackages = defaultFocusLockAllowedPackages
    private var focusLockAllowedAppEntries: List<FocusLockAllowedAppEntry> = emptyList()
    private var temporaryFocusLockAllowedPackages = emptySet<String>()
    private var temporaryFocusLockAllowedUntilMillis = 0L
    private var emergencyUnlockUntilMillis = 0L
    private var currentDurationMinutes: Int = 0
    private var currentFlightId: String = ""
    private var currentNotificationUpdateSeconds: Int = 10
    private var soundSettings: FlightSoundSettings? = null
    private var flightTimeDisplayMode = FlightTimeDisplayMode.REMAINING

    companion object {
        const val CHANNEL_ID = "flight_service_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_RECOVER = "recover_flight"
        const val ACTION_STOP = "stop_flight"
        const val ACTION_PAUSE = "pause_flight"
        const val ACTION_RESUME = "resume_flight"
        private const val TAG = "FlightService"
        private const val MIN_SESSION_HISTORY_MINUTES = 10
        @Volatile internal var storeFactoryForTests: ((Context) -> ActiveFlightStore)? = null
        @Volatile internal var repositoryFactoryForTests: ((Context) -> Repository)? = null
        @Volatile private var pendingTicketCharge: Job? = null

        internal suspend fun awaitPendingTicketChargeForTests() {
            pendingTicketCharge?.join()
        }

        private val defaultFocusLockAllowedPackages = setOf(
        BuildConfig.APPLICATION_ID,
        "com.android.settings",
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller"
        )

        data class RuntimeState(
            val isRunning: Boolean = false,
            val isPaused: Boolean = false,
            val secondsElapsed: Long = 0L,
            val totalSeconds: Long = 0L,
            val ticketCharged: Boolean = false,
            val originIata: String = "N/A",
            val destinationIata: String = "N/A",
            val flightId: String? = null
        )

        // UI ?먯꽌 ?쒕퉬???곹깭瑜??쎄린 ?꾪븳 怨듦컻 蹂??
        @Volatile private var instance: FlightService? = null
        @Volatile private var _secondsElapsed = 0L
        @Volatile private var _totalSeconds = 0L
        @Volatile private var _isRunning = false
        @Volatile private var _isPaused = false
        @Volatile private var _ticketCharged = false
        @Volatile private var _pendingJumpSeconds: Long? = null
        @Volatile private var _isInFlightScreenVisible = false
        private val _runtimeState = MutableStateFlow(RuntimeState())
        val runtimeState: StateFlow<RuntimeState> = _runtimeState.asStateFlow()

        fun isServiceRunning(): Boolean = _isRunning
        fun isPaused(): Boolean = _isPaused
        fun getSecondsElapsed(): Long = _secondsElapsed
        fun getTotalSeconds(): Long = _totalSeconds
        fun getServiceInstance(): FlightService? = instance
        fun isTicketCharged(): Boolean = _ticketCharged
        fun markTicketCharged() {
            _ticketCharged = true
            publishRuntimeState()
        }
        fun jumpToElapsedSeconds(seconds: Long) {
            _pendingJumpSeconds = seconds
        }
        fun setInFlightScreenVisible(isVisible: Boolean) {
            _isInFlightScreenVisible = isVisible
            instance?.handleInFlightScreenVisibilityChanged(isVisible)
        }

        private fun publishRuntimeState() {
            _runtimeState.value = RuntimeState(
                isRunning = _isRunning,
                isPaused = _isPaused,
                secondsElapsed = _secondsElapsed,
                totalSeconds = _totalSeconds,
                ticketCharged = _ticketCharged,
                originIata = instance?.currentOriginIata ?: "N/A",
                destinationIata = instance?.currentDestinationIata ?: "N/A",
                flightId = instance?.currentFlightId?.takeIf { it.isNotBlank() }
            )
        }
    }

    private var currentOriginIata: String = "N/A"
    private var currentDestinationIata: String = "N/A"

    override fun onCreate() {
        super.onCreate()
        debugLog("Service onCreate()")
        instance = this
        activeStore = storeFactoryForTests?.invoke(applicationContext) ?: ActiveFlightStore(applicationContext)
        bootCount = ActiveFlightStore.bootCount(applicationContext)
        repository = repositoryFactoryForTests?.invoke(applicationContext)
            ?: AppRepository(applicationContext).let { appRepository ->
                object : Repository {
                    override val focusLockEnabled = appRepository.focusLockEnabled
                    override val advancedLockEnabled = appRepository.advancedLockEnabled
                    override val focusLockAllowedAppEntries = appRepository.focusLockAllowedAppEntries
                    override val focusLockTemporaryAllowedApps = appRepository.focusLockTemporaryAllowedApps
                    override val focusLockTemporaryAllowedUntilMillis = appRepository.focusLockTemporaryAllowedUntilMillis
                    override val notificationUpdateSeconds = appRepository.notificationUpdateSeconds
                    override val emergencyUnlockActiveUntilMillis = appRepository.emergencyUnlockActiveUntilMillis
                    override val flightSoundSettings = appRepository.flightSoundSettings
                    override val flightTimeDisplayMode = appRepository.flightTimeDisplayMode
                    override suspend fun saveSession(session: FlightSession) = appRepository.saveSession(session)
                    override suspend fun clearEmergencyUnlockActive() = appRepository.clearEmergencyUnlockActive()
                    override suspend fun consumeTicketForLongFlightLocally(flightId: String, walletOwner: String) =
                        appRepository.consumeTicketForLongFlightLocally(flightId, walletOwner)
                    override suspend fun syncPendingTicketEvents() = appRepository.syncPendingTicketEvents()
                    override suspend fun saveDestinationAsCurrentLocation(destinationIata: String) =
                        appRepository.saveDestinationAsCurrentLocation(destinationIata)
                }
            }
        focusLockOverlayController = FocusLockOverlayController(applicationContext)
        backgroundNoisePlayer = FlightBackgroundNoisePlayer(applicationContext)
        createNotificationChannel()
        observeFocusLockSettings()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = try {
        handleStartCommand(intent, startId)
    } catch (error: IOException) {
        stopAfterJournalFailure(error)
        START_NOT_STICKY
    }

    private fun stopAfterJournalFailure(error: IOException) {
        Log.e(TAG, "Cannot persist flight journal", error)
        Toast.makeText(this, R.string.flight_save_failed, Toast.LENGTH_LONG).show()
        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun handleStartCommand(intent: Intent?, startId: Int): Int {
        if (activeFlight == null) {
            activeStore.readForRecovery(this).getOrElse {
                stopSelf(startId)
                return START_NOT_STICKY
            }?.let { journal ->
                deferredCommands.addAll(journal.deferred)
                if (journal.flight.finished) {
                    activeFlight = journal.flight
                    drainDeferredCommands()
                } else {
                    restoreFlight(journal.flight)
                }
            }
        }
        val current = activeFlight
        if (intent == null || intent.action == ACTION_RECOVER) {
            if (current != null && !current.finished) return START_STICKY
            if (current != null && current.pendingCharges.isNotEmpty()) {
                retryOutstandingCharges(current)
                return START_STICKY
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val action = intent.action
        val command = when (action) {
            ACTION_STOP, ACTION_PAUSE, ACTION_RESUME -> DeferredFlightCommand(action = action)
            else -> DeferredFlightCommand(start = newFlight(intent))
        }
        val id = command.start?.flightId
        if (id != null && (id == current?.flightId || deferredCommands.any { it.start?.flightId == id })) {
            if (current?.finished == true) stopSelf(startId)
            return if (current?.finished == true) START_NOT_STICKY else START_STICKY
        }
        if (current != null && !current.finished && (current.terminal != null || command.start != null)) {
            if (command.start != null || deferredCommands.isNotEmpty()) {
                deferredCommands.addLast(command)
                if (current.terminal == null) beginTerminal(completed = false) else persist(current)
            }
            return START_STICKY
        }
        if (command.start == null && !_isRunning) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        applyCommand(command)
        return START_STICKY
    }

    private fun applyCommand(command: DeferredFlightCommand) {
        val start = command.start
        if (start != null) {
            terminalJob?.cancel()
            terminalJob = null
            restoreFlight(start.copy(
                startedAtMillis = System.currentTimeMillis(),
                checkpoint = FlightCheckpoint(bootCount, SystemClock.elapsedRealtime()),
                pendingCharges = activeFlight?.pendingCharges.orEmpty(),
                outstandingCharges = activeFlight?.outstandingCharges.orEmpty()
            ), recovering = false)
        } else if (command.action == ACTION_STOP) {
            beginTerminal(completed = false)
        } else {
            checkNotNull(flightClock).setPaused(command.action == ACTION_PAUSE)
            checkpointFlight()
            syncBackgroundNoisePlayback()
            refreshOngoingNotification(force = true)
        }
    }

    private fun drainDeferredCommands() {
        while (deferredCommands.isNotEmpty()) {
            val flight = checkNotNull(activeFlight)
            if (flight.terminal != null && !flight.finished) return
            val command = deferredCommands.first()
            if (command.start != null && !flight.finished) {
                beginTerminal(completed = false)
                return
            }
            deferredCommands.removeFirst()
            if (flight.finished && command.start == null) {
                persist(flight)
                continue
            }
            applyCommand(command)
        }
    }

    private fun newFlight(intent: Intent): ActiveFlight {
        val duration = intent.getIntExtra("duration_minutes", 0).coerceAtLeast(0)
        val speed = intent.getFloatExtra("time_scale", 1f).takeIf { it.isFinite() } ?: 1f
        return ActiveFlight(
            flightId = intent.getStringExtra("flight_id")?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
            walletOwner = intent.getStringExtra("wallet_owner"),
            durationMinutes = duration,
            originIata = intent.getStringExtra("origin_iata") ?: "N/A",
            destinationIata = intent.getStringExtra("destination_iata") ?: "N/A",
            originName = intent.getStringExtra("origin_name") ?: "",
            destinationName = intent.getStringExtra("destination_name") ?: "",
            flightNumber = intent.getStringExtra("flight_number") ?: "",
            seatNumber = intent.getStringExtra("seat_number"),
            focusCategory = intent.getStringExtra("focus_category"),
            distanceKm = intent.getIntExtra("distance_km", 0),
            startedAtMillis = 0L,
            timeScale = speed,
            notificationUpdateSeconds = intent.getIntExtra("notification_update_seconds", 10).coerceIn(1, 30),
            checkpoint = FlightCheckpoint(bootCount, 0L)
        )
    }

    private fun persist(flight: ActiveFlight) {
        activeStore.save(flight, deferredCommands.toList())
        activeFlight = flight
    }

    private fun restoreFlight(saved: ActiveFlight, recovering: Boolean = true) {
        timerJob?.cancel()
        terminalDecision = FlightTerminalDecision()
        ticketChargeRetryAtMillis = 0L
        _pendingJumpSeconds = null
        _isInFlightScreenVisible = false
        currentFlightId = saved.flightId
        currentDurationMinutes = saved.durationMinutes
        currentOriginIata = saved.originIata
        currentDestinationIata = saved.destinationIata
        currentNotificationUpdateSeconds = saved.notificationUpdateSeconds
        _totalSeconds = saved.durationMinutes * 60L
        _ticketCharged = saved.ticketCharged
        val checkpoint = if (recovering && saved.terminal == null) {
            saved.checkpoint.recover(bootCount, SystemClock.elapsedRealtime(),
                FlightClock.normalizedSpeed(saved.timeScale), _totalSeconds * 1000.0)
        } else saved.checkpoint
        persist(withChargeObligation(saved.copy(checkpoint = checkpoint)))
        _secondsElapsed = (checkpoint.progressMillis / 1000).toLong()
        _isPaused = checkpoint.paused
        _isRunning = saved.terminal == null || saved.terminal.completed
        val content = "$currentOriginIata -> $currentDestinationIata | ${formatDisplayedFlightTime()}"
        startForeground(NOTIFICATION_ID, createNotification(content, currentOriginIata, currentDestinationIata))
        publishRuntimeState()
        if (saved.ticketCharged) syncPendingChargeEvents(saved.flightId)
        requestTicketChargeIfEligible()
        if (saved.terminal != null) {
            if (saved.terminal.completed) terminalDecision.tryComplete() else terminalDecision.tryStop()
            finishTerminal()
            return
        }
        flightClock = FlightClock(_totalSeconds, saved.timeScale, SystemClock::elapsedRealtime).apply {
            restore(checkpoint)
        }
        if (focusLockEnabled) startFocusLockMonitor()
        syncBackgroundNoisePlayback()
        refreshOngoingNotification(force = true)
        startTimer()
        if (recovering) drainDeferredCommands()
    }

    private fun withChargeObligation(flight: ActiveFlight): ActiveFlight =
        if (flight.walletOwner != null && !flight.ticketCharged && (flight.chargePending ||
            (flight.durationMinutes >= 10 && flight.checkpoint.progressMillis >= 600_000))
        ) {
            flight.copy(chargePending = true, pendingCharges = flight.pendingCharges + (flight.flightId to flight.walletOwner))
        } else flight

    private fun checkpointFlight(ending: FlightEnding? = null) {
        val checkpoint = checkNotNull(flightClock).checkpoint(bootCount)
        persist(withChargeObligation(checkNotNull(activeFlight).copy(checkpoint = checkpoint, terminal = ending)))
        _secondsElapsed = (checkpoint.progressMillis / 1000).toLong()
        _isPaused = checkpoint.paused
        publishRuntimeState()
        requestTicketChargeIfEligible()
    }

    private fun beginTerminal(completed: Boolean) {
        if (!terminalDecision.isOpen()) return
        checkpointFlight(FlightEnding(completed, System.currentTimeMillis()))
        if (completed) terminalDecision.tryComplete() else terminalDecision.tryStop()
        timerJob?.cancel()
        flightClock = null
        finishTerminal()
    }

    private fun finishTerminal() {
        if (terminalJob?.isActive == true) return
        val flight = checkNotNull(activeFlight)
        val ending = checkNotNull(flight.terminal)
        backgroundNoisePlayer.stop()
        stopFocusLockMonitor()
        _isPaused = false
        if (!ending.completed) _isRunning = false
        publishRuntimeState()
        if (ending.completed) {
            val text = "$currentOriginIata -> $currentDestinationIata | ${getString(R.string.flight_notification_completed)}"
            updateNotification(createNotification(text, currentOriginIata, currentDestinationIata, true))
        }
        terminalJob = serviceScope.launch {
            while (true) {
                try {
                    requestTicketChargeIfEligible()
                    ticketChargeJob?.join()
                    val latest = checkNotNull(activeFlight)
                    createFlightSession(latest)?.let { repository.saveSession(it) }
                    if (ending.completed) repository.saveDestinationAsCurrentLocation(flight.destinationIata)
                    repository.clearEmergencyUnlockActive()
                    persist(checkNotNull(activeFlight).copy(finished = true))
                    break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(TAG, "Terminal recovery failed for ${flight.flightId}; retrying", error)
                    delay(1000)
                }
            }
            _isRunning = false
            publishRuntimeState()
            if (ending.completed && deferredCommands.isEmpty()) delay(5000)
            if (activeFlight?.flightId != flight.flightId) return@launch
            terminalJob = null
            try {
                drainDeferredCommands()
            } catch (error: IOException) {
                stopAfterJournalFailure(error)
                return@launch
            }
            activeFlight?.takeIf { it.finished }?.let(::retryOutstandingCharges)
        }
    }

    private fun observeFocusLockSettings() {
        focusLockSettingsJob?.cancel()
        focusLockSettingsJob = serviceScope.launch {
            launch {
                repository.focusLockEnabled.collect { enabled ->
                    focusLockEnabled = enabled
                    if (_isRunning && activeFlight?.terminal == null && enabled) {
                        startFocusLockMonitor()
                    } else {
                        stopFocusLockMonitor()
                    }
                }
            }
            launch {
                repository.advancedLockEnabled.collect { enabled ->
                    advancedLockEnabled = enabled
                }
            }
            launch {
                repository.focusLockAllowedAppEntries.collect { entries ->
                    focusLockAllowedAppEntries = entries
                    focusLockAllowedPackages = defaultFocusLockAllowedPackages + entries.map { it.packageName }
                }
            }
            launch {
                repository.focusLockTemporaryAllowedApps.collect { packages ->
                    temporaryFocusLockAllowedPackages = packages
                }
            }
            launch {
                repository.focusLockTemporaryAllowedUntilMillis.collect { activeUntil ->
                    temporaryFocusLockAllowedUntilMillis = activeUntil
                }
            }
            launch {
                repository.notificationUpdateSeconds.collect { seconds ->
                    currentNotificationUpdateSeconds = seconds.coerceIn(1, 30)
                    refreshOngoingNotification(force = !_isInFlightScreenVisible)
                }
            }
            launch {
                repository.emergencyUnlockActiveUntilMillis.collect { activeUntil ->
                    emergencyUnlockUntilMillis = activeUntil
                    if (activeUntil > System.currentTimeMillis()) {
                        withContext(Dispatchers.Main) {
                            focusLockOverlayController.hide()
                        }
                    }
                    refreshOngoingNotification(force = true)
                }
            }
            launch {
                repository.flightSoundSettings.collect { settings ->
                    soundSettings = settings
                    syncBackgroundNoisePlayback()
                }
            }
            launch {
                repository.flightTimeDisplayMode.collect { mode ->
                    flightTimeDisplayMode = mode
                    refreshOngoingNotification(force = true)
                }
            }
        }
    }

    private fun syncBackgroundNoisePlayback() {
        val settings = soundSettings ?: return
        backgroundNoisePlayer.setSource(settings.sound, settings.customUri)
        if (_isRunning && activeFlight?.terminal == null && !_isPaused && _totalSeconds > 0L && settings.enabled) {
            backgroundNoisePlayer.resume()
        } else {
            backgroundNoisePlayer.pause()
        }
    }

    private fun startFocusLockMonitor() {
        if (focusLockMonitorJob?.isActive == true) {
            return
        }

        focusLockMonitorJob = serviceScope.launch(Dispatchers.Default) {
            while (isActive && _isRunning && focusLockEnabled) {
                val hasPermissions =
                    FocusLockUtils.hasUsageAccess(applicationContext) &&
                    FocusLockUtils.canDrawOverlays(applicationContext)

                if (!hasPermissions) {
                    withContext(Dispatchers.Main) {
                        focusLockOverlayController.hide()
                    }
                    delay(1000)
                    continue
                }

                val foregroundPackage = FocusLockUtils.getForegroundPackage(applicationContext)
                val nowMillis = System.currentTimeMillis()
                val isEmergencyUnlockActive = emergencyUnlockUntilMillis > nowMillis
                val isTemporaryAllowed =
                    foregroundPackage in temporaryFocusLockAllowedPackages &&
                        temporaryFocusLockAllowedUntilMillis > nowMillis
                val shouldBlock = when {
                    _isInFlightScreenVisible -> false
                    isEmergencyUnlockActive -> false
                    isTemporaryAllowed -> false
                    foregroundPackage == null -> focusLockOverlayController.isShowing()
                    foregroundPackage in focusLockAllowedPackages -> false
                    else -> true
                }

                withContext(Dispatchers.Main) {
                    if (shouldBlock) {
                        focusLockOverlayController.show(
                            originIata = currentOriginIata,
                            destinationIata = currentDestinationIata,
                            durationMinutes = currentDurationMinutes,
                            elapsedSeconds = _secondsElapsed,
                            remainingSeconds = (_totalSeconds - _secondsElapsed).coerceAtLeast(0L),
                            timeDisplayMode = flightTimeDisplayMode,
                            allowedAppEntries = focusLockAllowedAppEntries,
                            allowedPackages = focusLockAllowedPackages,
                            allowAllowedAppsLaunch = !advancedLockEnabled
                        )
                    } else {
                        focusLockOverlayController.hide()
                    }
                }

                delay(750)
            }
        }
    }

    private fun stopFocusLockMonitor() {
        focusLockMonitorJob?.cancel()
        focusLockMonitorJob = null
        focusLockOverlayController.hide()
    }

    private fun startTimer() {
        val clock = flightClock ?: return
        timerJob?.cancel()
        timerJob = serviceScope.launch {
            try {
                runTimer(clock)
            } catch (error: IOException) {
                stopAfterJournalFailure(error)
            }
        }
    }

    private suspend fun runTimer(clock: FlightClock) {
        var lastNotificationTime = SystemClock.elapsedRealtime()
        while (currentCoroutineContext().isActive) {
            val jump = _pendingJumpSeconds
            _pendingJumpSeconds = null
            if (jump != null) clock.seekTo(jump)
            val elapsed = clock.elapsedSeconds()
            val now = SystemClock.elapsedRealtime()
            if (clock.isComplete(elapsed)) {
                beginTerminal(completed = true)
                break
            }
            val previous = checkNotNull(activeFlight).checkpoint
            if (jump != null || elapsed != _secondsElapsed || (!_isPaused && now - previous.realtimeMillis >= 1000L)) {
                checkpointFlight()
            }
            requestTicketChargeIfEligible()
            if (!_isPaused && !_isInFlightScreenVisible &&
                now - lastNotificationTime >= currentNotificationUpdateSeconds * 1000L
            ) {
                refreshOngoingNotification(force = true)
                lastNotificationTime = now
            }
            delay(if (_isPaused) 200L else clock.sampleIntervalMillis)
        }
    }

    private fun retryOutstandingCharges(flight: ActiveFlight) {
        if (terminalJob?.isActive == true) return
        if (flight.pendingCharges.isNotEmpty()) {
            val content = "${flight.originIata} -> ${flight.destinationIata}"
            startForeground(NOTIFICATION_ID, createNotification(content, flight.originIata, flight.destinationIata))
        }
        terminalJob = serviceScope.launch {
            // Bound retries when the wallet is empty. The journal survives until the next recovery.
            for (attempt in 1..2) {
                if (activeFlight?.pendingCharges.isNullOrEmpty()) break
                delay((ticketChargeRetryAtMillis - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                requestTicketChargeIfEligible()
                ticketChargeJob?.join()
            }
            if (activeFlight?.finished == true) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun requestTicketChargeIfEligible() {
        val flight = activeFlight ?: return
        if (flight.pendingCharges.isEmpty() || ticketChargeJob?.isActive == true ||
            SystemClock.elapsedRealtime() < ticketChargeRetryAtMillis
        ) return
        ticketChargeJob = serviceScope.launch {
            for ((id, owner) in flight.pendingCharges) {
                try {
                    val result = withContext(Dispatchers.IO) {
                        repository.consumeTicketForLongFlightLocally(id, owner)
                    }
                    if (instance !== this@FlightService) return@launch
                    if (!result.success) {
                        Log.w(TAG, "Ticket charge pending for $id: ${result.message}")
                        ticketChargeRetryAtMillis = SystemClock.elapsedRealtime() + 1000L
                        continue
                    }
                    val latest = checkNotNull(activeFlight)
                    val charged = latest.flightId == id
                    persist(latest.copy(
                        pendingCharges = latest.pendingCharges - id,
                        chargePending = latest.chargePending && !charged,
                        ticketCharged = latest.ticketCharged || charged
                    ))
                    if (charged) {
                        _ticketCharged = true
                        publishRuntimeState()
                    }
                    syncPendingChargeEvents(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(TAG, "Failed to commit ticket charge for $id", error)
                    ticketChargeRetryAtMillis = SystemClock.elapsedRealtime() + 1000L
                }
            }
        }
        pendingTicketCharge = ticketChargeJob
    }

    private fun syncPendingChargeEvents(flightId: String) {
        serviceScope.launch(Dispatchers.IO) {
            try {
                repository.syncPendingTicketEvents()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Failed to sync ticket charge for $flightId", error)
            }
        }
    }

    private fun handleInFlightScreenVisibilityChanged(isVisible: Boolean) {
        if (_isRunning && !isVisible) {
            refreshOngoingNotification(force = true)
        }

        if (isVisible || !_isRunning || _totalSeconds <= 0L) {
            return
        }
    }

    private fun refreshOngoingNotification(force: Boolean = false) {
        if (!_isRunning || activeFlight?.terminal != null || _totalSeconds <= 0L) {
            return
        }
        if (!force && _isInFlightScreenVisible) {
            return
        }

        val emergencyUnlockSuffix = getEmergencyUnlockNotificationSuffix()
        val contentText = if (_isPaused) {
            "$currentOriginIata -> $currentDestinationIata | ${getString(R.string.inflight_paused_title)}$emergencyUnlockSuffix"
        } else {
            "$currentOriginIata -> $currentDestinationIata | ${formatDisplayedFlightTime()}$emergencyUnlockSuffix"
        }

        updateNotification(
            createNotification(
                content = contentText,
                originIata = currentOriginIata,
                destinationIata = currentDestinationIata
            )
        )
    }

    private fun formatDisplayedFlightTime(): String {
        val seconds = if (flightTimeDisplayMode == FlightTimeDisplayMode.ELAPSED) {
            _secondsElapsed
        } else {
            (_totalSeconds - _secondsElapsed).coerceAtLeast(0L)
        }
        return FlightUtils.formatTimer(seconds)
    }

    private fun getEmergencyUnlockNotificationSuffix(nowMillis: Long = System.currentTimeMillis()): String {
        val remainingMinutes = getEmergencyUnlockRemainingMinutes(nowMillis)
        if (remainingMinutes <= 0) {
            return ""
        }
        return " | " + getString(R.string.flight_notification_emergency_unlock_remaining, remainingMinutes)
    }

    private fun getEmergencyUnlockRemainingMinutes(nowMillis: Long = System.currentTimeMillis()): Int {
        if (emergencyUnlockUntilMillis <= nowMillis) {
            return 0
        }
        return ceil((emergencyUnlockUntilMillis - nowMillis) / 60_000.0).toInt()
    }

    private fun createFlightSession(flight: ActiveFlight): FlightSession? {
        val ending = checkNotNull(flight.terminal)
        val elapsedMinutes = (flight.checkpoint.observedMillis / 60_000).toInt()
        if (flight.flightNumber.isBlank() || elapsedMinutes < MIN_SESSION_HISTORY_MINUTES) return null
        val totalMillis = flight.durationMinutes * 60_000.0
        val progress = if (totalMillis > 0) (flight.checkpoint.progressMillis / totalMillis).coerceIn(0.0, 1.0) else 0.0
        return FlightSession(
            flightNumber = flight.flightNumber,
            originIata = flight.originIata,
            originName = flight.originName,
            destinationIata = flight.destinationIata,
            destinationName = flight.destinationName,
            seatNumber = flight.seatNumber,
            focusCategory = flight.focusCategory,
            distanceKm = (flight.distanceKm * progress).toInt(),
            durationMinutes = elapsedMinutes,
            startTime = flight.startedAtMillis,
            endTime = ending.endTime,
            isCompleted = ending.completed,
            flightId = flight.flightId
        )
    }

    private fun createNotification(
        content: String,
        originIata: String,
        destinationIata: String,
        isCompleted: Boolean = false
    ): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_INFLIGHT, true)
            putExtra(MainActivity.EXTRA_ORIGIN_IATA, originIata)
            putExtra(MainActivity.EXTRA_DESTINATION_IATA, destinationIata)
            putExtra(MainActivity.EXTRA_DURATION_MINUTES, (_totalSeconds / 60L).toInt())
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(
                if (isCompleted) getString(R.string.flight_notification_title_completed)
                else getString(R.string.flight_notification_title_active)
            )
            .setContentText(content)
            .setSubText("$originIata -> $destinationIata")
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentIntent(pendingIntent)
            .setOngoing(!isCompleted)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
    }

    private fun updateNotification(notification: Notification) {
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.flight_notification_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            )
            channel.description = getString(R.string.flight_notification_channel_description)
            channel.enableLights(true)
            channel.enableVibration(false)
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        debugLog("Service onDestroy()")
        _isRunning = false
        _isPaused = false
        _ticketCharged = false
        _pendingJumpSeconds = null
        _isInFlightScreenVisible = false
        emergencyUnlockUntilMillis = 0L
        publishRuntimeState()
        instance = null
        stopFocusLockMonitor()
        focusLockSettingsJob?.cancel()
        timerJob?.cancel()
        flightClock = null
        backgroundNoisePlayer.stop()
        serviceScope.cancel()
        focusLockOverlayController.destroy()
        super.onDestroy()
    }

    private fun debugLog(message: String) {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, message)
        }
    }
}

