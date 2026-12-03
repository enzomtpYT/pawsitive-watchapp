package party.enzomtp.pawsitive.watch.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import party.enzomtp.pawsitive.watch.R
import party.enzomtp.pawsitive.watch.complication.PawsitiveComplicationService
import party.enzomtp.pawsitive.watch.data.companion.PhoneCompanionClient
import party.enzomtp.pawsitive.watch.data.local.TelemetryBufferDatabase
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.data.remote.TelemetryBatchSendResult
import party.enzomtp.pawsitive.watch.data.remote.TelemetryNetworkClient
import party.enzomtp.pawsitive.watch.data.remote.TelemetrySendResult
import party.enzomtp.pawsitive.watch.data.remote.WebSocketEvent
import party.enzomtp.pawsitive.watch.model.AdaptiveBatteryPolicy
import party.enzomtp.pawsitive.watch.model.BatteryAdaptationMode
import party.enzomtp.pawsitive.watch.model.SamplingFrequency
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import party.enzomtp.pawsitive.watch.sensor.BatteryMonitor
import party.enzomtp.pawsitive.watch.sensor.HeartRateSensorManager
import party.enzomtp.pawsitive.watch.tile.TelemetryControlTileService
import party.enzomtp.pawsitive.watch.tile.TileDataFormatter
import party.enzomtp.pawsitive.watch.ui.MainActivity
import kotlin.math.max

/**
 * Battery-optimized Wear OS Foreground Service (`foregroundServiceType="health"`) that:
 * 1. Holds and periodically renews a continuous WakeLock ONLY for Realtime/1s streaming; in
 *    interval modes (>= 5s) uses sensor hardware FIFO batching + a single reused WakeLock strictly
 *    around flush/REST I/O.
 * 2. Applies configurable adaptive battery cadence stepping (<20% -> 30s, <10% -> 60s, <5% -> pause)
 *    when not charging, automatically restoring configured cadence when battery recovers or charges.
 * 3. Gates reconnects & flushes on `ConnectivityManager.NetworkCallback`, halts retries cleanly on
 *    401/403/WS-1008 auth expiry, and resumes automatically when re-paired.
 * 4. Buffers unsent samples in WAL-backed SQLite and drains queued rows in batches of up to 200
 *    via `POST /api/v1/data/batch` (with automatic 404 fallback to `POST /api/v1/data`), deleting
 *    rows ONLY after confirmed HTTP 2xx acknowledgments.
 */
class HealthTelemetryForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var prefs: WatchPreferences
    private lateinit var bufferDb: TelemetryBufferDatabase
    private lateinit var networkClient: TelemetryNetworkClient
    private lateinit var phoneCompanionClient: PhoneCompanionClient
    private lateinit var batteryMonitor: BatteryMonitor
    private lateinit var hrSensorManager: HeartRateSensorManager
    private var connectivityManager: ConnectivityManager? = null

    private val wakeLockLock = Any()
    private var continuousWakeLock: PowerManager.WakeLock? = null
    private var flushWakeLock: PowerManager.WakeLock? = null
    private var lastContinuousWakeLockAcquireMs: Long = 0L

    private var tickerJob: Job? = null
    private var dispatchJob: Job? = null
    private var credentialObserverJob: Job? = null
    private var batteryObserverJob: Job? = null

    private val dispatchLock = Any()
    private val adaptationLock = Any()
    private val hrvLock = Any()
    private val flushMutex = Mutex()
    private val sampleChannel = Channel<TelemetryPoint>(capacity = 64)

    private var pendingRrIntervals: List<Double>? = null
    private var pendingHrvRmssd: Double? = null

    @Volatile
    private var lastDispatchedMs: Long = 0L

    @Volatile
    private var lastNotificationUpdateMs: Long = 0L

    @Volatile
    private var isInForeground: Boolean = false

    @Volatile
    private var isNetworkAvailable: Boolean = true

    @Volatile
    private var isOffBody: Boolean = false

    @Volatile
    private var isAuthExpired: Boolean = false

    @Volatile
    private var isBatteryPaused: Boolean = false

    @Volatile
    private var batchEndpointSupported: Boolean = true

    @Volatile
    private var configuredFreq: SamplingFrequency = SamplingFrequency.ONE_SECOND

    @Volatile
    private var effectiveFreq: SamplingFrequency = SamplingFrequency.ONE_SECOND

    private var networkCallbackRegistered: Boolean = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            isNetworkAvailable = true
            if (isAuthExpired || isBatteryPaused) return
            networkClient.resetBackoff()
            if (TelemetryRuntimeState.isRunning.value) {
                serviceScope.launch {
                    val serverUrl = prefs.serverUrl.value
                    val token = prefs.apiToken.value
                    val allowLan = prefs.allowCleartextLan.value
                    if (token.isNotBlank() && serverUrl.isNotBlank() && !isAuthExpired && !isBatteryPaused) {
                        if (effectiveFreq.useWebSocket) {
                            connectWsIfNeeded(serverUrl, token, allowLan, forceReconnect = true)
                        }
                        flushOfflineBuffer(serverUrl, token, allowLan)
                    }
                }
            }
        }

        override fun onLost(network: Network) {
            isNetworkAvailable = checkActiveNetwork()
            if (!isNetworkAvailable && !isAuthExpired) {
                TelemetryRuntimeState.updateConnectionState(TransportConnectionState.BUFFERING_OFFLINE)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = WatchPreferences.getInstance(this)
        bufferDb = TelemetryBufferDatabase(this)
        networkClient = TelemetryNetworkClient()
        phoneCompanionClient = PhoneCompanionClient(this)
        batteryMonitor = BatteryMonitor(this)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        hrSensorManager = HeartRateSensorManager(
            context = this,
            onHeartRateSampled = { sampledBpm -> onNewHeartRateSample(sampledBpm) },
            onOffBodyChanged = { offBody ->
                isOffBody = offBody
                TelemetryRuntimeState.updateOffBody(offBody)
            },
            onHrvUpdated = { metrics, recentRr ->
                TelemetryRuntimeState.updateHrv(metrics.rmssdMs, metrics.sdnnMs)
                synchronized(hrvLock) {
                    pendingHrvRmssd = metrics.rmssdMs
                    pendingRrIntervals = recentRr
                }
            },
        )
        createNotificationChannel()
        observeCredentialChanges()
        observeBatteryAdaptationChanges()
    }

    private fun observeCredentialChanges() {
        credentialObserverJob?.cancel()
        credentialObserverJob = serviceScope.launch {
            combine(
                prefs.apiToken,
                prefs.serverUrl,
                prefs.allowCleartextLan,
            ) { token, url, allowLan ->
                Triple(token, url, allowLan)
            }
                .drop(1)
                .collect { (token, url, allowLan) ->
                    // Re-probe batch endpoint whenever credentials or server URL change
                    batchEndpointSupported = true
                    if (token.isBlank() || url.isBlank()) {
                        isAuthExpired = false
                        networkClient.disconnectWebSocket()
                        if (TelemetryRuntimeState.isRunning.value) {
                            TelemetryRuntimeState.updateConnectionState(TransportConnectionState.BUFFERING_OFFLINE)
                            updateNotification(force = true)
                        }
                    } else {
                        isAuthExpired = false
                        networkClient.resetBackoff()
                        if (TelemetryRuntimeState.isRunning.value && !isBatteryPaused) {
                            if (effectiveFreq.useWebSocket && isNetworkAvailable) {
                                connectWsIfNeeded(url, token, allowLan, forceReconnect = true)
                            }
                            flushOfflineBuffer(url, token, allowLan)
                            updateNotification(force = true)
                        } else if (TelemetryRuntimeState.connectionState.value == TransportConnectionState.AUTH_EXPIRED) {
                            TelemetryRuntimeState.updateConnectionState(TransportConnectionState.IDLE)
                        }
                    }
                }
        }
    }

    private fun observeBatteryAdaptationChanges() {
        batteryObserverJob?.cancel()
        batteryObserverJob = serviceScope.launch {
            combine(
                batteryMonitor.batteryPercent,
                batteryMonitor.isCharging,
                prefs.adaptiveBatteryEnabled,
            ) { pct, charging, enabled ->
                Triple(pct, charging, enabled)
            }
                .drop(1)
                .collect { (pct, charging, enabled) ->
                    if (pct != null) {
                        TelemetryRuntimeState.updateBattery(pct)
                    }
                    if (TelemetryRuntimeState.isRunning.value && isInForeground) {
                        applyAdaptiveBatteryPolicy(pct, charging, enabled)
                    }
                }
        }
    }

    private fun applyAdaptiveBatteryPolicy(
        batteryPercent: Int? = batteryMonitor.batteryPercent.value,
        isCharging: Boolean = batteryMonitor.isCharging.value,
        adaptiveEnabled: Boolean = prefs.adaptiveBatteryEnabled.value,
        forceSensorReconfigure: Boolean = false,
    ) {
        synchronized(adaptationLock) {
            val decision = AdaptiveBatteryPolicy.evaluate(
                configured = configuredFreq,
                batteryPercent = batteryPercent,
                enabled = adaptiveEnabled,
                isCharging = isCharging,
            )
            val prevPaused = isBatteryPaused
            val prevEffective = effectiveFreq

            isBatteryPaused = decision.shouldPause
            effectiveFreq = decision.effectiveFrequency
            TelemetryRuntimeState.updateBatteryAdaptation(decision.mode, decision.effectiveFrequency)

            if (decision.shouldPause) {
                if (!prevPaused) {
                    hrSensorManager.stopSync()
                    networkClient.disconnectWebSocket()
                    releaseContinuousWakeLock()
                    TelemetryRuntimeState.updateConnectionState(TransportConnectionState.IDLE)
                    updateNotification(force = true)
                }
                return
            }

            if (prevPaused || forceSensorReconfigure || prevEffective != decision.effectiveFrequency) {
                applyWakeLockPolicy(decision.effectiveFrequency)
                if (prevPaused) {
                    hrSensorManager.start(maxReportLatencyMs = decision.effectiveFrequency.intervalMs)
                } else {
                    hrSensorManager.reconfigureLatency(decision.effectiveFrequency.intervalMs)
                }
                reconfigureTransportForFrequency(decision.effectiveFrequency)
                updateNotification(force = true)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            val started = startTelemetryService()
            return if (started) START_STICKY else START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_STOP -> {
                stopTelemetryService()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_FREQUENCY -> {
                val freqId = intent.getStringExtra(EXTRA_FREQUENCY_ID)
                val freq = SamplingFrequency.fromId(freqId)
                prefs.setSamplingFrequency(freq)
                configuredFreq = freq
                TelemetryRuntimeState.updateFrequency(freq)
                if (TelemetryRuntimeState.isRunning.value && isInForeground) {
                    applyAdaptiveBatteryPolicy(forceSensorReconfigure = true)
                    return START_STICKY
                }
                if (!isInForeground) {
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
            else -> {
                val started = startTelemetryService()
                return if (started) START_STICKY else START_NOT_STICKY
            }
        }
    }

    private fun startTelemetryService(): Boolean {
        val initialFreq = prefs.getSamplingFrequency()
        configuredFreq = initialFreq
        effectiveFreq = initialFreq
        isAuthExpired = false
        isBatteryPaused = false
        batchEndpointSupported = true
        networkClient.resetBackoff()
        TelemetryRuntimeState.updateFrequency(initialFreq)

        batteryMonitor.start()
        val initialBattery = batteryMonitor.batteryPercent.value
        val initialCharging = batteryMonitor.isCharging.value
        val initialDecision = AdaptiveBatteryPolicy.evaluate(
            configured = initialFreq,
            batteryPercent = initialBattery,
            enabled = prefs.isAdaptiveBatteryEnabled(),
            isCharging = initialCharging,
        )
        isBatteryPaused = initialDecision.shouldPause
        effectiveFreq = initialDecision.effectiveFrequency
        TelemetryRuntimeState.updateBattery(initialBattery)
        TelemetryRuntimeState.updateBatteryAdaptation(initialDecision.mode, initialDecision.effectiveFrequency)

        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isInForeground = true
            lastNotificationUpdateMs = System.currentTimeMillis()
        } catch (_: Exception) {
            isInForeground = false
            batteryMonitor.stop()
            TelemetryRuntimeState.setRunning(false)
            stopSelf()
            return false
        }

        TelemetryRuntimeState.setRunning(true)
        TelemetryControlTileService.requestUpdate(this)
        PawsitiveComplicationService.requestUpdate(this)
        isNetworkAvailable = checkActiveNetwork()
        registerNetworkCallback()

        serviceScope.launch(Dispatchers.IO) {
            TelemetryRuntimeState.updateBufferedCount(bufferDb.countPending())
        }

        if (!isBatteryPaused) {
            applyWakeLockPolicy(effectiveFreq)
            reconfigureTransportForFrequency(effectiveFreq)
            hrSensorManager.start(maxReportLatencyMs = effectiveFreq.intervalMs)
        }

        if (dispatchJob?.isActive != true) {
            dispatchJob = serviceScope.launch {
                runSampleDispatchLoop()
            }
        }

        if (tickerJob?.isActive != true) {
            tickerJob = serviceScope.launch {
                runPeriodicMaintenanceLoop()
            }
        }
        return true
    }

    private fun checkActiveNetwork(): Boolean {
        val cm = connectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        try {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
        networkCallbackRegistered = false
    }

    private fun handleAuthExpired() {
        isAuthExpired = true
        networkClient.disconnectWebSocket()
        TelemetryRuntimeState.updateConnectionState(TransportConnectionState.AUTH_EXPIRED)
        updateNotification(force = true)
    }

    private fun connectWsIfNeeded(
        serverUrl: String,
        token: String,
        allowCleartextLan: Boolean,
        forceReconnect: Boolean = false,
    ) {
        if (!isNetworkAvailable || isAuthExpired || isBatteryPaused) return
        networkClient.connectWebSocket(
            serverBaseUrl = serverUrl,
            apiToken = token,
            allowCleartextLan = allowCleartextLan,
            forceReconnect = forceReconnect,
        ) { event ->
            when (event) {
                is WebSocketEvent.Connected -> {
                    isAuthExpired = false
                    TelemetryRuntimeState.updateConnectionState(TransportConnectionState.LIVE_WS)
                    serviceScope.launch {
                        flushOfflineBuffer(serverUrl, token, allowCleartextLan)
                    }
                }
                is WebSocketEvent.AuthFailed -> {
                    handleAuthExpired()
                }
                is WebSocketEvent.Disconnected -> {
                    if (!isAuthExpired && !isBatteryPaused) {
                        TelemetryRuntimeState.updateConnectionState(TransportConnectionState.BUFFERING_OFFLINE)
                    }
                }
            }
        }
    }

    private fun reconfigureTransportForFrequency(freq: SamplingFrequency) {
        val serverUrl = prefs.serverUrl.value
        val token = prefs.apiToken.value
        val allowLan = prefs.allowCleartextLan.value
        if (freq.useWebSocket && token.isNotBlank() && serverUrl.isNotBlank() && isNetworkAvailable && !isAuthExpired && !isBatteryPaused) {
            connectWsIfNeeded(serverUrl, token, allowLan)
        } else {
            networkClient.disconnectWebSocket()
        }
    }

    private fun onNewHeartRateSample(bpm: Int) {
        if (isOffBody || isBatteryPaused) return
        TelemetryRuntimeState.updateBpm(bpm)
        prefs.setLastBpm(bpm)
        val battery = batteryMonitor.batteryPercent.value
        if (battery != null) {
            TelemetryRuntimeState.updateBattery(battery)
        }

        val now = System.currentTimeMillis()
        val freq = effectiveFreq

        val shouldSend = synchronized(dispatchLock) {
            if (!shouldDispatchSample(now, lastDispatchedMs, freq)) {
                false
            } else {
                lastDispatchedMs = now
                true
            }
        }
        if (!shouldSend) return

        val (rrToSend, rmssdToSend) = synchronized(hrvLock) {
            val pair = pendingRrIntervals to pendingHrvRmssd
            pendingRrIntervals = null
            pendingHrvRmssd = null
            pair
        }

        val point = TelemetryPoint(
            heartRate = bpm,
            batteryPercent = battery,
            measuredAtMs = now,
            rrIntervalsMs = rrToSend,
            hrvRmssd = rmssdToSend,
        )
        if (!sampleChannel.trySend(point).isSuccess) {
            serviceScope.launch(Dispatchers.IO) {
                val count = bufferDb.enqueue(point)
                TelemetryRuntimeState.updateBufferedCount(count)
            }
        }
    }

    private suspend fun runSampleDispatchLoop() {
        for (point in sampleChannel) {
            if (!TelemetryRuntimeState.isRunning.value || isBatteryPaused) continue
            dispatchOrBuffer(point, effectiveFreq)
            updateNotification(force = false)
        }
    }

    private suspend fun dispatchOrBuffer(point: TelemetryPoint, freq: SamplingFrequency) {
        val serverUrl = prefs.serverUrl.value
        val token = prefs.apiToken.value
        val allowLan = prefs.allowCleartextLan.value

        if (isAuthExpired) {
            val count = bufferDb.enqueue(point)
            TelemetryRuntimeState.updateBufferedCount(count)
            TelemetryRuntimeState.updateConnectionState(TransportConnectionState.AUTH_EXPIRED)
            return
        }

        if (token.isBlank() || serverUrl.isBlank() || !isNetworkAvailable) {
            val count = bufferDb.enqueue(point)
            TelemetryRuntimeState.updateBufferedCount(count)
            TelemetryRuntimeState.updateConnectionState(TransportConnectionState.BUFFERING_OFFLINE)
            return
        }

        // For interval modes (>= 5s), reuse a single WakeLock strictly around network I/O
        val acquiredFlushLock = if (!freq.useWebSocket) acquireReusableFlushWakeLock(10_000L) else false
        try {
            if (freq.useWebSocket) {
                if (!networkClient.isWebSocketOpen && !networkClient.isWebSocketConnecting) {
                    connectWsIfNeeded(serverUrl, token, allowLan)
                }
                if (networkClient.isWebSocketOpen && networkClient.sendWebSocketFrame(point)) {
                    TelemetryRuntimeState.markSent(point.measuredAtMs)
                    TelemetryRuntimeState.updateConnectionState(TransportConnectionState.LIVE_WS)
                    return
                }
                if (networkClient.isWebSocketConnecting) {
                    val count = bufferDb.enqueue(point)
                    TelemetryRuntimeState.updateBufferedCount(count)
                    TelemetryRuntimeState.updateConnectionState(TransportConnectionState.BUFFERING_OFFLINE)
                    return
                }
            }

            // Interval mode or WS-down REST fallback
            when (networkClient.postRestTelemetry(serverUrl, token, point, allowCleartextLan = allowLan)) {
                is TelemetrySendResult.Success -> {
                    TelemetryRuntimeState.markSent(point.measuredAtMs)
                    TelemetryRuntimeState.updateConnectionState(
                        if (freq.useWebSocket && networkClient.isWebSocketOpen) TransportConnectionState.LIVE_WS
                        else TransportConnectionState.LIVE_REST
                    )
                    flushOfflineBuffer(serverUrl, token, allowLan)
                }
                is TelemetrySendResult.AuthError -> {
                    val count = bufferDb.enqueue(point)
                    TelemetryRuntimeState.updateBufferedCount(count)
                    handleAuthExpired()
                }
                is TelemetrySendResult.TransientError -> {
                    val count = bufferDb.enqueue(point)
                    TelemetryRuntimeState.updateBufferedCount(count)
                    TelemetryRuntimeState.updateConnectionState(TransportConnectionState.BUFFERING_OFFLINE)
                }
            }
        } finally {
            if (acquiredFlushLock) {
                releaseReusableFlushWakeLock()
            }
        }
    }

    private suspend fun runPeriodicMaintenanceLoop() {
        while (serviceScope.isActive && TelemetryRuntimeState.isRunning.value) {
            val sleepMs = max(15_000L, effectiveFreq.intervalMs)
            delay(sleepMs)
            if (!TelemetryRuntimeState.isRunning.value) break

            val bat = batteryMonitor.batteryPercent.value
            if (bat != null) {
                TelemetryRuntimeState.updateBattery(bat)
            }
            applyAdaptiveBatteryPolicy()

            if (!isBatteryPaused && effectiveFreq.useWebSocket) {
                renewContinuousWakeLockIfNeeded()
            }

            // Drain any queued wrist mood check-ins whenever the phone companion is reachable
            phoneCompanionClient.flushPendingMoods()
            TelemetryControlTileService.requestUpdate(this)
            PawsitiveComplicationService.requestUpdate(this)

            if (isOffBody || isAuthExpired || isBatteryPaused) continue

            if (!isNetworkAvailable) {
                // Watch lacks direct Wi-Fi/LTE -> try Bluetooth relay via connected phone companion
                val pending = bufferDb.peekOldest(SINGLE_FALLBACK_BATCH_SIZE)
                if (pending.isNotEmpty()) {
                    phoneCompanionClient.relayOfflineTelemetryBatch(pending)
                }
                continue
            }

            val serverUrl = prefs.serverUrl.value
            val token = prefs.apiToken.value
            val allowLan = prefs.allowCleartextLan.value
            if (token.isNotBlank() && serverUrl.isNotBlank()) {
                if (effectiveFreq.useWebSocket && !networkClient.isWebSocketOpen && !networkClient.isWebSocketConnecting) {
                    connectWsIfNeeded(serverUrl, token, allowLan)
                }
                flushOfflineBuffer(serverUrl, token, allowLan)
            }
        }
    }

    private suspend fun flushOfflineBuffer(
        serverUrl: String,
        token: String,
        allowCleartextLan: Boolean,
    ) {
        if (!isNetworkAvailable || isAuthExpired || isBatteryPaused) return
        flushMutex.withLock {
            if (!isNetworkAvailable || isAuthExpired || isBatteryPaused) return
            val acquiredFlushLock = if (!effectiveFreq.useWebSocket) {
                acquireReusableFlushWakeLock(30_000L)
            } else {
                false
            }
            try {
                // Drain queued rows via batched POST /api/v1/data/batch (up to 200 samples/request)
                // with automatic 404 fallback to single POST /api/v1/data; rows are deleted ONLY
                // after confirmed HTTP 2xx acknowledgments.
                val outcome = drainQueueBounded(
                    peekOldest = { limit -> bufferDb.peekOldest(limit) },
                    sendBatch = { batch ->
                        networkClient.postRestTelemetryBatch(
                            serverBaseUrl = serverUrl,
                            apiToken = token,
                            points = batch,
                            allowCleartextLan = allowCleartextLan,
                        )
                    },
                    sendSingle = { item ->
                        networkClient.postRestTelemetry(
                            serverBaseUrl = serverUrl,
                            apiToken = token,
                            point = item,
                            allowCleartextLan = allowCleartextLan,
                        )
                    },
                    deleteIds = { ids -> bufferDb.deleteByIds(ids) },
                    countPending = { bufferDb.countPending() },
                    useBatchInitially = batchEndpointSupported,
                    canContinue = {
                        serviceScope.isActive &&
                            TelemetryRuntimeState.isRunning.value &&
                            isNetworkAvailable &&
                            !isAuthExpired &&
                            !isBatteryPaused
                    },
                )
                if (outcome.fellBackToSingleEndpoint) {
                    batchEndpointSupported = false
                }
                TelemetryRuntimeState.updateBufferedCount(outcome.remainingCount)
                if (outcome.authExpired) {
                    handleAuthExpired()
                }
            } finally {
                if (acquiredFlushLock) {
                    releaseReusableFlushWakeLock()
                }
            }
        }
    }

    private fun stopTelemetryService() {
        isInForeground = false
        isBatteryPaused = false
        TelemetryRuntimeState.setRunning(false)
        TelemetryControlTileService.requestUpdate(this)
        PawsitiveComplicationService.requestUpdate(this)
        unregisterNetworkCallback()
        tickerJob?.cancel()
        dispatchJob?.cancel()
        networkClient.disconnectWebSocket()
        batteryMonitor.stop()
        hrSensorManager.stopSync()
        releaseAllWakeLocks()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun applyWakeLockPolicy(freq: SamplingFrequency) {
        if (freq.useWebSocket) {
            acquireContinuousWakeLock()
        } else {
            releaseContinuousWakeLock()
        }
    }

    private fun acquireContinuousWakeLock() {
        synchronized(wakeLockLock) {
            val existing = continuousWakeLock
            val now = System.currentTimeMillis()
            if (existing != null) {
                try {
                    existing.acquire(CONTINUOUS_WAKELOCK_TIMEOUT_MS)
                    lastContinuousWakeLockAcquireMs = now
                    return
                } catch (_: Exception) {
                    continuousWakeLock = null
                }
            }
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            continuousWakeLock = try {
                pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "PawsitiveWatch::HealthTelemetryWakeLock"
                ).apply {
                    setReferenceCounted(false)
                    acquire(CONTINUOUS_WAKELOCK_TIMEOUT_MS)
                }.also {
                    lastContinuousWakeLockAcquireMs = now
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun renewContinuousWakeLockIfNeeded() {
        val now = System.currentTimeMillis()
        val needsRenew = synchronized(wakeLockLock) {
            val wl = continuousWakeLock
            wl == null || !wl.isHeld || (now - lastContinuousWakeLockAcquireMs) >= CONTINUOUS_WAKELOCK_RENEW_MS
        }
        if (needsRenew) {
            acquireContinuousWakeLock()
        }
    }

    private fun releaseContinuousWakeLock() {
        synchronized(wakeLockLock) {
            try {
                if (continuousWakeLock?.isHeld == true) {
                    continuousWakeLock?.release()
                }
            } catch (_: Exception) {
            }
            continuousWakeLock = null
            lastContinuousWakeLockAcquireMs = 0L
        }
    }

    private fun acquireReusableFlushWakeLock(timeoutMs: Long): Boolean {
        synchronized(wakeLockLock) {
            val wl = flushWakeLock ?: run {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
                try {
                    pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "PawsitiveWatch::FlushWakeLock"
                    ).apply {
                        setReferenceCounted(false)
                    }.also { flushWakeLock = it }
                } catch (_: Exception) {
                    return false
                }
            }
            return try {
                wl.acquire(timeoutMs)
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun releaseReusableFlushWakeLock() {
        synchronized(wakeLockLock) {
            try {
                if (flushWakeLock?.isHeld == true) {
                    flushWakeLock?.release()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseAllWakeLocks() {
        releaseContinuousWakeLock()
        synchronized(wakeLockLock) {
            try {
                if (flushWakeLock?.isHeld == true) {
                    flushWakeLock?.release()
                }
            } catch (_: Exception) {
            }
            flushWakeLock = null
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Heart Rate Telemetry",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Continuous heart rate and battery telemetry streaming"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val bpm = TelemetryRuntimeState.currentBpm.value
        val bat = TelemetryRuntimeState.batteryPercent.value
        val adaptMode = TelemetryRuntimeState.batteryAdaptationMode.value
        val freq = effectiveFreq

        val contentText = when {
            isAuthExpired -> "Auth expired — Re-pair"
            isBatteryPaused -> "Battery low (<5%) — Paused"
            else -> {
                val bpmText = when {
                    isOffBody -> "Off wrist"
                    bpm != null && bpm > 0 -> "$bpm BPM"
                    else -> "Acquiring HR..."
                }
                val batText = if (bat != null) " • $bat%" else ""
                val modePrefix = if (adaptMode == BatteryAdaptationMode.POWER_SAVE_STEP) "Eco " else ""
                "$bpmText$batText ($modePrefix${freq.label})"
            }
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_heart)
            .setContentTitle("Pawsitive Telemetry")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_WORKOUT)
            .setContentIntent(pendingOpen)

        // Attach native Wear OS Ongoing Activity so the active telemetry icon appears on the watch face
        try {
            val statusLabel = TileDataFormatter.formatOngoingActivityStatus(
                bpm = bpm,
                isOffBody = isOffBody,
                isAuthExpired = isAuthExpired,
                isBatteryPaused = isBatteryPaused,
            )
            val ongoingStatus = Status.Builder()
                .addTemplate("#status#")
                .addPart("status", Status.TextPart(statusLabel))
                .build()
            OngoingActivity.Builder(applicationContext, NOTIFICATION_ID, builder)
                .setStaticIcon(R.drawable.ic_notification_heart)
                .setTouchIntent(pendingOpen)
                .setStatus(ongoingStatus)
                .build()
                .apply(applicationContext)
        } catch (_: Throwable) {
        }

        return builder.build()
    }

    private fun updateNotification(force: Boolean = false) {
        if (!TelemetryRuntimeState.isRunning.value || !isInForeground) return
        val now = System.currentTimeMillis()
        if (!force && (now - lastNotificationUpdateMs) < NOTIFICATION_UPDATE_INTERVAL_MS) {
            return
        }
        lastNotificationUpdateMs = now
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        try {
            manager.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: SecurityException) {
        }
    }

    override fun onDestroy() {
        isInForeground = false
        TelemetryRuntimeState.setRunning(false)
        unregisterNetworkCallback()
        credentialObserverJob?.cancel()
        batteryObserverJob?.cancel()
        sampleChannel.close()
        hrSensorManager.stopSync()
        releaseAllWakeLocks()
        batteryMonitor.stop()
        networkClient.disconnectWebSocket()
        try {
            bufferDb.close()
        } catch (_: Exception) {
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    data class QueueDrainOutcome(
        val sentCount: Int,
        val remainingCount: Int,
        val authExpired: Boolean,
        val batchesExecuted: Int,
        val fellBackToSingleEndpoint: Boolean = false,
    )

    companion object {
        private const val CHANNEL_ID = "pawsitive_hr_telemetry_channel"
        private const val NOTIFICATION_ID = 4201
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 15_000L
        private const val CONTINUOUS_WAKELOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
        private const val CONTINUOUS_WAKELOCK_RENEW_MS = 3 * 60 * 60 * 1000L
        const val BATCH_DRAIN_SIZE = 200
        const val SINGLE_FALLBACK_BATCH_SIZE = 50
        const val MAX_DRAIN_BATCHES = 10

        const val ACTION_START = "party.enzomtp.pawsitive.watch.ACTION_START"
        const val ACTION_STOP = "party.enzomtp.pawsitive.watch.ACTION_STOP"
        const val ACTION_UPDATE_FREQUENCY = "party.enzomtp.pawsitive.watch.ACTION_UPDATE_FREQUENCY"
        const val EXTRA_FREQUENCY_ID = "extra_frequency_id"

        /**
         * Pure helper for unit-testing interval throttle logic.
         */
        fun shouldDispatchSample(
            nowMs: Long,
            lastDispatchedMs: Long,
            frequency: SamplingFrequency,
        ): Boolean {
            if (frequency == SamplingFrequency.REALTIME || lastDispatchedMs <= 0L) {
                return true
            }
            return (nowMs - lastDispatchedMs) >= frequency.intervalMs
        }

        /**
         * Drains offline buffered telemetry in a bounded loop using `POST /api/v1/data/batch`
         * (up to 200 samples/request), falling back seamlessly to single `POST /api/v1/data`
         * when an older backend responds with HTTP 404/405. Deletes rows strictly on HTTP 2xx ACK.
         */
        suspend fun drainQueueBounded(
            peekOldest: suspend (Int) -> List<TelemetryPoint>,
            sendBatch: suspend (List<TelemetryPoint>) -> TelemetryBatchSendResult,
            sendSingle: suspend (TelemetryPoint) -> TelemetrySendResult,
            deleteIds: suspend (List<Long>) -> Int,
            countPending: suspend () -> Int,
            useBatchInitially: Boolean = true,
            canContinue: () -> Boolean = { true },
            batchSize: Int = BATCH_DRAIN_SIZE,
            singleBatchSize: Int = SINGLE_FALLBACK_BATCH_SIZE,
            maxBatches: Int = MAX_DRAIN_BATCHES,
        ): QueueDrainOutcome {
            var totalSent = 0
            var batches = 0
            var authExpired = false
            var useBatch = useBatchInitially
            var fellBack = false
            var remaining = countPending()

            while (batches < maxBatches && canContinue()) {
                val limit = if (useBatch) batchSize else singleBatchSize
                val pending = peekOldest(limit)
                if (pending.isEmpty()) {
                    remaining = 0
                    break
                }

                if (useBatch) {
                    when (sendBatch(pending)) {
                        is TelemetryBatchSendResult.Success -> {
                            val ids = pending.map { it.id }
                            remaining = deleteIds(ids)
                            totalSent += ids.size
                            batches++
                            continue
                        }
                        is TelemetryBatchSendResult.EndpointNotFound -> {
                            useBatch = false
                            fellBack = true
                            // Fall through immediately to drain the first single-item slice
                        }
                        is TelemetryBatchSendResult.AuthError -> {
                            authExpired = true
                            batches++
                            break
                        }
                        is TelemetryBatchSendResult.TransientError -> {
                            batches++
                            break
                        }
                    }
                }

                // Single-item POST /api/v1/data fallback path
                val slice = if (pending.size > singleBatchSize) pending.take(singleBatchSize) else pending
                val sentIds = ArrayList<Long>(slice.size)
                var stoppedEarly = false

                for (item in slice) {
                    if (!canContinue()) {
                        stoppedEarly = true
                        break
                    }
                    when (sendSingle(item)) {
                        is TelemetrySendResult.Success -> {
                            sentIds.add(item.id)
                            totalSent++
                        }
                        is TelemetrySendResult.AuthError -> {
                            authExpired = true
                            stoppedEarly = true
                            break
                        }
                        is TelemetrySendResult.TransientError -> {
                            stoppedEarly = true
                            break
                        }
                    }
                }

                if (sentIds.isNotEmpty()) {
                    remaining = deleteIds(sentIds)
                }
                batches++

                if (authExpired || stoppedEarly) {
                    break
                }
            }

            return QueueDrainOutcome(
                sentCount = totalSent,
                remainingCount = remaining,
                authExpired = authExpired,
                batchesExecuted = batches,
                fellBackToSingleEndpoint = fellBack,
            )
        }
    }
}
