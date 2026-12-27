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
        suspend fun consumeTicketForLongFlightLocally(flightId: String): TicketSpendResult
        suspend fun syncPendingTicketEvents()
        suspend fun saveDestinationAsCurrentLocation(destinationIata: String)
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val terminalFinalizer = FlightTerminalFinalizer(serviceScope)
    private val terminalWrites = FlightTerminalWrites<Triple<Intent?, Int, Int>>(serviceScope)
    private var timerJob: Job? = null
    private var ticketChargeJob: Job? = null
    private var ticketChargeFlightId: String? = null
    private var ticketChargeRetryAtMillis = 0L
    private var flightClock: FlightClock? = null
    private var terminalDecision = FlightTerminalDecision()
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
    private var currentFlightNumber: String = ""
    private var currentOriginName: String = ""
    private var currentDestinationName: String = ""
    private var currentSeatNumber: String? = null
    private var currentFocusCategory: String? = null
    private var currentDistanceKm: Int = 0
    private var currentFlightId: String = ""
    private var flightStartedAtMillis: Long = 0L
    private var currentNotificationUpdateSeconds: Int = 10
    private var soundSettings: FlightSoundSettings? = null
    private var flightTimeDisplayMode = FlightTimeDisplayMode.REMAINING

    companion object {
        const val CHANNEL_ID = "flight_service_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "stop_flight"
        const val ACTION_PAUSE = "pause_flight"
        const val ACTION_RESUME = "resume_flight"
        private const val TAG = "FlightService"
        private const val MIN_SESSION_HISTORY_MINUTES = 10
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
                    override suspend fun consumeTicketForLongFlightLocally(flightId: String) =
                        appRepository.consumeTicketForLongFlightLocally(flightId)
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            if (_isRunning) return START_STICKY
            debugLog("Stopping after null start command without a recoverable flight")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val isFlightStart = intent?.action !in setOf(ACTION_STOP, ACTION_PAUSE, ACTION_RESUME)
        if (terminalWrites.deferCommand(
                command = Triple(intent, flags, startId),
                isFlightStart = isFlightStart,
                onDeferredStart = {
                    timerJob?.cancel()
                    terminalDecision = FlightTerminalDecision()
                    _isRunning = false
                    _isPaused = false
                    publishRuntimeState()
                },
                handleCommand = { (pendingIntent, pendingFlags, pendingStartId) ->
                    handleStartCommand(pendingIntent, pendingFlags, pendingStartId)
                }
            )
        ) {
            return if (isFlightStart) START_STICKY else START_NOT_STICKY
        }
        return handleStartCommand(intent, flags, startId)
    }

    private fun handleStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        debugLog("Service onStartCommand()")

        if (intent?.action == ACTION_STOP) {
            debugLog("Service stop requested")
            val decision = terminalDecision
            if (!decision.tryStop()) {
                debugLog("Ignoring stop because flight already completed")
                return START_NOT_STICKY
            }
            flightClock?.let { _secondsElapsed = it.elapsedSeconds() }
            requestTicketChargeIfEligible(_secondsElapsed, decision)
            timerJob?.cancel()
            flightClock = null
            backgroundNoisePlayer.stop()
            _isRunning = false
            _isPaused = false
            publishRuntimeState()
            val session = createFlightSession(isCompleted = false)
            terminalFinalizer.launch(
                session = session,
                saveSession = repository::saveSession,
                isCurrent = { terminalDecision === decision }
            ) {
                terminalWrites.start { repository.clearEmergencyUnlockActive() }.await()
                if (terminalDecision !== decision) return@launch
                stopFocusLockMonitor()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_PAUSE) {
            if (!terminalDecision.isOpen()) return START_NOT_STICKY
            if (!_isRunning) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            debugLog("Service pause requested")
            _isPaused = true
            flightClock?.let { _secondsElapsed = it.setPaused(true) }
            syncBackgroundNoisePlayback()
            publishRuntimeState()
            refreshOngoingNotification(force = true)
            return START_STICKY
        }

        if (intent?.action == ACTION_RESUME) {
            if (!terminalDecision.isOpen()) return START_NOT_STICKY
            if (!_isRunning) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            debugLog("Service resume requested")
            _isPaused = false
            flightClock?.let { _secondsElapsed = it.setPaused(false) }
            syncBackgroundNoisePlayback()
            publishRuntimeState()
            refreshOngoingNotification(force = true)
            return START_STICKY
        }

        val durationMinutes = intent?.getIntExtra("duration_minutes", 0) ?: 0
        val totalSeconds = durationMinutes.coerceAtLeast(0) * 60L
        val originIata = intent?.getStringExtra("origin_iata") ?: "N/A"
        val destinationIata = intent?.getStringExtra("destination_iata") ?: "N/A"
        val originName = intent?.getStringExtra("origin_name") ?: ""
        val destinationName = intent?.getStringExtra("destination_name") ?: ""
        val flightNumber = intent?.getStringExtra("flight_number") ?: ""
        val seatNumber = intent?.getStringExtra("seat_number")
        val focusCategory = intent?.getStringExtra("focus_category")
        val distanceKm = intent?.getIntExtra("distance_km", 0) ?: 0
        val flightId = intent?.getStringExtra("flight_id")?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        val timeScale = intent?.getFloatExtra("time_scale", 1f) ?: 1f
        val notificationUpdateSeconds =
            (intent?.getIntExtra("notification_update_seconds", 10) ?: 10).coerceIn(1, 30)
        currentNotificationUpdateSeconds = notificationUpdateSeconds

        debugLog("Starting flight: $originIata -> $destinationIata, Duration: $durationMinutes min, TimeScale: $timeScale, NotificationUpdateSeconds: $notificationUpdateSeconds")

        // ?쒕퉬???곹깭 珥덇린??
        timerJob?.cancel()
        terminalDecision = FlightTerminalDecision()
        _isRunning = true
        _isPaused = false
        _totalSeconds = totalSeconds
        _secondsElapsed = 0L
        _ticketCharged = false
        ticketChargeRetryAtMillis = 0L
        _pendingJumpSeconds = null
        _isInFlightScreenVisible = false
        currentOriginIata = originIata
        currentDestinationIata = destinationIata
        currentDurationMinutes = durationMinutes
        currentFlightNumber = flightNumber
        currentOriginName = originName
        currentDestinationName = destinationName
        currentSeatNumber = seatNumber
        currentFocusCategory = focusCategory
        currentDistanceKm = distanceKm
        currentFlightId = flightId
        flightStartedAtMillis = System.currentTimeMillis()
        publishRuntimeState()
        if (focusLockEnabled) {
            startFocusLockMonitor()
        }

        // 珥덇린 ?뚮┝怨??④퍡 ?ш렇?쇱슫???쒖옉
        val initialContent = "$originIata -> $destinationIata | ${getString(R.string.flight_notification_preparing)}"
        startForeground(NOTIFICATION_ID, createNotification(initialContent, originIata, destinationIata))
        debugLog("Foreground service started with notification ID: $NOTIFICATION_ID")
        updateNotification(
            createNotification(
                "$originIata -> $destinationIata | ${formatDisplayedFlightTime()}",
                originIata,
                destinationIata
            )
        )
        syncBackgroundNoisePlayback()

        flightClock = FlightClock(totalSeconds, timeScale, SystemClock::elapsedRealtime)
        startTimer()
        return START_STICKY
    }

    private fun observeFocusLockSettings() {
        focusLockSettingsJob?.cancel()
        focusLockSettingsJob = serviceScope.launch {
            launch {
                repository.focusLockEnabled.collect { enabled ->
                    focusLockEnabled = enabled
                    if (_isRunning && enabled) {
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
        if (_isRunning && !_isPaused && _totalSeconds > 0L && settings.enabled) {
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
        val decision = terminalDecision
        timerJob?.cancel()
        timerJob = serviceScope.launch {
            var lastNotificationTime = SystemClock.elapsedRealtime()
            while (true) {
                val jumpTarget = _pendingJumpSeconds
                _pendingJumpSeconds = null
                val elapsed = if (jumpTarget == null) clock.elapsedSeconds() else clock.seekTo(jumpTarget)
                if (_secondsElapsed != elapsed) {
                    _secondsElapsed = elapsed
                    publishRuntimeState()
                }
                requestTicketChargeIfEligible(elapsed, decision)
                if (clock.isComplete(elapsed)) break

                val now = SystemClock.elapsedRealtime()
                if (!_isPaused && !_isInFlightScreenVisible &&
                    now - lastNotificationTime >= currentNotificationUpdateSeconds * 1000L
                ) {
                    refreshOngoingNotification(force = true)
                    lastNotificationTime = now
                }
                delay(if (_isPaused) 200L else clock.sampleIntervalMillis)
            }

            if (!decision.tryComplete()) {
                return@launch
            }
            val session = createFlightSession(isCompleted = true)
            val originIata = currentOriginIata
            val destinationIata = currentDestinationIata
            val completedText = "$originIata -> $destinationIata | ${getString(R.string.flight_notification_completed)}"
            updateNotification(createNotification(completedText, originIata, destinationIata, true))
            terminalFinalizer.launch(
                session = session,
                saveSession = repository::saveSession,
                isCurrent = { terminalDecision === decision }
            ) {
                terminalWrites.start {
                    saveDestinationAsCurrentLocation(destinationIata)
                    if (terminalDecision === decision) repository.clearEmergencyUnlockActive()
                }.await()
                if (terminalDecision !== decision) return@launch
                _isRunning = false
                _isPaused = false
                publishRuntimeState()
                backgroundNoisePlayer.stop()
                stopFocusLockMonitor()

                delay(5000)
                if (terminalDecision === decision) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun requestTicketChargeIfEligible(elapsedSeconds: Long, decision: FlightTerminalDecision) {
        if (_totalSeconds < 600L || elapsedSeconds < 600L || _ticketCharged ||
            (ticketChargeJob?.isActive == true && ticketChargeFlightId == currentFlightId) ||
            SystemClock.elapsedRealtime() < ticketChargeRetryAtMillis
        ) {
            return
        }

        val flightId = currentFlightId
        ticketChargeFlightId = flightId
        ticketChargeJob = serviceScope.launch(Dispatchers.IO) {
            try {
                val result = repository.consumeTicketForLongFlightLocally(flightId)
                if (result.success) {
                    try {
                        repository.syncPendingTicketEvents()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.e(TAG, "Failed to sync ticket charge for flight $flightId", error)
                    }
                }
                withContext(Dispatchers.Main) {
                    if (instance === this@FlightService && terminalDecision === decision && currentFlightId == flightId) {
                        if (result.success) {
                            _ticketCharged = true
                            publishRuntimeState()
                        } else {
                            Log.w(TAG, "Ticket charge not committed for flight $flightId: ${result.message}")
                            ticketChargeRetryAtMillis = SystemClock.elapsedRealtime() + 1000L
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    if (instance === this@FlightService && terminalDecision === decision && currentFlightId == flightId) {
                        Log.e(TAG, "Failed to commit ticket charge for flight $flightId", error)
                        ticketChargeRetryAtMillis = SystemClock.elapsedRealtime() + 1000L
                    }
                }
            }
        }
        pendingTicketCharge = ticketChargeJob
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
        if (!_isRunning || _totalSeconds <= 0L) {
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

    private fun createFlightSession(isCompleted: Boolean): FlightSession? {
        if (currentFlightNumber.isBlank()) {
            return null
        }

        val elapsedMinutes = ((System.currentTimeMillis() - flightStartedAtMillis) / 1000 / 60).toInt()
        if (elapsedMinutes < MIN_SESSION_HISTORY_MINUTES) {
            debugLog("Skipping session history save because duration is under $MIN_SESSION_HISTORY_MINUTES minutes")
            return null
        }
        val progress = if (_totalSeconds > 0L) {
            (_secondsElapsed.toFloat() / _totalSeconds.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

        return FlightSession(
                flightNumber = currentFlightNumber,
                originIata = currentOriginIata,
                originName = currentOriginName,
                destinationIata = currentDestinationIata,
                destinationName = currentDestinationName,
                seatNumber = currentSeatNumber,
                focusCategory = currentFocusCategory,
                distanceKm = (currentDistanceKm * progress).toInt(),
                durationMinutes = elapsedMinutes,
                startTime = flightStartedAtMillis,
                endTime = System.currentTimeMillis(),
                isCompleted = isCompleted,
                flightId = currentFlightId
        )
    }

    /**
     * ?꾩갑吏瑜??꾩옱 ?꾩튂濡????(DataStore)
     */
    private suspend fun saveDestinationAsCurrentLocation(destinationIata: String) {
        try {
            repository.saveDestinationAsCurrentLocation(destinationIata)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save current location", e)
        }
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
        val chargeJob = ticketChargeJob
        if (chargeJob?.isActive == true) chargeJob.invokeOnCompletion {
            serviceScope.cancel()
            if (pendingTicketCharge === chargeJob) pendingTicketCharge = null
        }
        else serviceScope.cancel()
        focusLockOverlayController.destroy()
        super.onDestroy()
    }

    private fun debugLog(message: String) {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, message)
        }
    }
}

