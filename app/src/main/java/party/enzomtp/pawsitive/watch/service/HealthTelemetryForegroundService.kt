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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import party.enzomtp.pawsitive.watch.data.local.TelemetryBufferDatabase
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.data.remote.TelemetryNetworkClient
import party.enzomtp.pawsitive.watch.model.SamplingFrequency
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import party.enzomtp.pawsitive.watch.sensor.BatteryMonitor
import party.enzomtp.pawsitive.watch.sensor.HeartRateSensorManager
import party.enzomtp.pawsitive.watch.ui.MainActivity
import kotlin.math.max

/**
 * Battery-optimized Wear OS Foreground Service (`foregroundServiceType="health"`) that:
 * 1. Holds a continuous WakeLock ONLY for Realtime/1s streaming; in interval modes (>= 5s)
 *    uses sensor hardware FIFO batching + short timed WakeLocks strictly during flush I/O.
 * 2. Gates reconnects & flushes on `ConnectivityManager.NetworkCallback` with exponential backoff
 *    and off-wrist auto-pause.
 * 3. Buffers unsent samples in WAL-backed SQLite without conflating drops and drains queued
 *    samples over the active WebSocket (or REST fallback) under a `Mutex`.
 */
class HealthTelemetryForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var prefs: WatchPreferences
    private lateinit var bufferDb: TelemetryBufferDatabase
    private lateinit var networkClient: TelemetryNetworkClient
    private lateinit var batteryMonitor: BatteryMonitor
    private lateinit var hrSensorManager: HeartRateSensorManager
    private var connectivityManager: ConnectivityManager? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var tickerJob: Job? = null
    private var dispatchJob: Job? = null

    private val dispatchLock = Any()
    private val flushMutex = Mutex()
    private val sampleChannel = Channel<TelemetryPoint>(capacity = 64)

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
    private var cachedFreq: SamplingFrequency = SamplingFrequency.ONE_SECOND

    private var networkCallbackRegistered: Boolean = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            isNetworkAvailable = true
            networkClient.resetBackoff()
            if (TelemetryRuntimeState.isRunning.value) {
                serviceScope.launch {
                    val serverUrl = prefs.serverUrl.value
                    val token = prefs.apiToken.value
                    if (token.isNotBlank() && serverUrl.isNotBlank()) {
                        if (cachedFreq.useWebSocket) {
                            connectWsIfNeeded(serverUrl, token, forceReconnect = true)
                        }
                        flushOfflineBuffer(serverUrl, token)
                    }
                }
            }
        }

        override fun onLost(network: Network) {
            isNetworkAvailable = checkActiveNetwork()
            if (!isNetworkAvailable) {
                TelemetryRuntimeState.updateConnectionState(TransportConnectionState.BUFFERING_OFFLINE)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = WatchPreferences(this)
        bufferDb = TelemetryBufferDatabase(this)
        networkClient = TelemetryNetworkClient()
        batteryMonitor = BatteryMonitor(this)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        hrSensorManager = HeartRateSensorManager(
            context = this,
            onHeartRateSampled = { sampledBpm -> onNewHeartRateSample(sampledBpm) },
            onOffBodyChanged = { offBody ->
                isOffBody = offBody
                TelemetryRuntimeState.updateOffBody(offBody)
            },
        )
        createNotificationChannel()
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
                cachedFreq = freq
                TelemetryRuntimeState.updateFrequency(freq)
                if (TelemetryRuntimeState.isRunning.value && isInForeground) {
                    applyWakeLockPolicy(freq)
                    hrSensorManager.reconfigureLatency(freq.intervalMs)
                    reconfigureTransportForFrequency(freq)
                    updateNotification(force = true)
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
        cachedFreq = initialFreq
        TelemetryRuntimeState.updateFrequency(initialFreq)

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
            TelemetryRuntimeState.setRunning(false)
            stopSelf()
            return false
        }

        TelemetryRuntimeState.setRunning(true)
        isNetworkAvailable = checkActiveNetwork()
        registerNetworkCallback()
        applyWakeLockPolicy(initialFreq)
        batteryMonitor.start()
        TelemetryRuntimeState.updateBattery(batteryMonitor.batteryPercent.value)

        // Move initial SQLite count off the main thread
        serviceScope.launch(Dispatchers.IO) {
            TelemetryRuntimeState.updateBufferedCount(bufferDb.countPending())
        }

        reconfigureTransportForFrequency(initialFreq)
        hrSensorManager.start(maxReportLatencyMs = initialFreq.intervalMs)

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

    private fun connectWsIfNeeded(
        serverUrl: String,
        token: String,
        forceReconnect: Boolean = false,
    ) {
        if (!isNetworkAvailable) return
        networkClient.connectWebSocket(serverUrl, token, forceReconnect = forceReconnect) { connected ->
            TelemetryRuntimeState.updateConnectionState(
                if (connected) TransportConnectionState.LIVE_WS
                else TransportConnectionState.BUFFERING_OFFLINE
            )
            if (connected) {
                serviceScope.launch {
                    flushOfflineBuffer(serverUrl, token)
                }
            }
        }
    }

    private fun reconfigureTransportForFrequency(freq: SamplingFrequency) {
        val serverUrl = prefs.serverUrl.value
        val token = prefs.apiToken.value
        if (freq.useWebSocket && token.isNotBlank() && isNetworkAvailable) {
            connectWsIfNeeded(serverUrl, token)
        } else {
            networkClient.disconnectWebSocket()
        }
    }

    private fun onNewHeartRateSample(bpm: Int) {
        if (isOffBody) return
        TelemetryRuntimeState.updateBpm(bpm)
        val battery = batteryMonitor.batteryPercent.value
        if (battery != null) {
            TelemetryRuntimeState.updateBattery(battery)
        }

        val now = System.currentTimeMillis()
        val freq = cachedFreq

        val shouldSend = synchronized(dispatchLock) {
            if (!shouldDispatchSample(now, lastDispatchedMs, freq)) {
                false
            } else {
                lastDispatchedMs = now
                true
            }
        }
        if (!shouldSend) return

        val point = TelemetryPoint(
            heartRate = bpm,
            batteryPercent = battery,
            measuredAtMs = now,
        )
        if (!sampleChannel.trySend(point).isSuccess) {
            // Channel saturated during a prolonged stall -> persist directly to SQLite on IO
            serviceScope.launch(Dispatchers.IO) {
                val count = bufferDb.enqueue(point)
                TelemetryRuntimeState.updateBufferedCount(count)
            }
        }
    }

    private suspend fun runSampleDispatchLoop() {
        for (point in sampleChannel) {
            if (!TelemetryRuntimeState.isRunning.value) continue
            dispatchOrBuffer(point, cachedFreq)
            updateNotification(force = false)
        }
    }

    private suspend fun dispatchOrBuffer(point: TelemetryPoint, freq: SamplingFrequency) {
        val serverUrl = prefs.serverUrl.value
        val token = prefs.apiToken.value
        if (token.isBlank() || serverUrl.isBlank() || !isNetworkAvailable) {
            val count = bufferDb.enqueue(point)
            TelemetryRuntimeState.updateBufferedCount(count)
            TelemetryRuntimeState.updateConnectionState(TransportConnectionState.BUFFERING_OFFLINE)
            return
        }

        // For interval modes (>= 5s), hold a brief timed WakeLock strictly around network I/O
        val briefWakeLock = if (!freq.useWebSocket) acquireTimedWakeLock(10_000L) else null
        try {
            if (freq.useWebSocket) {
                if (!networkClient.isWebSocketOpen && !networkClient.isWebSocketConnecting) {
                    connectWsIfNeeded(serverUrl, token)
                }
                if (networkClient.isWebSocketOpen && networkClient.sendWebSocketFrame(point)) {
                    TelemetryRuntimeState.markSent(point.measuredAtMs)
                    TelemetryRuntimeState.updateConnectionState(TransportConnectionState.LIVE_WS)
                    return
                }
                // Avoid blocking 15s REST calls while WS handshake is already in progress
                if (networkClient.isWebSocketConnecting) {
                    val count = bufferDb.enqueue(point)
                    TelemetryRuntimeState.updateBufferedCount(count)
                    TelemetryRuntimeState.updateConnectionState(TransportConnectionState.BUFFERING_OFFLINE)
                    return
                }
            }

            // Interval mode or WS-down REST fallback
            val sentRest = networkClient.postRestTelemetry(serverUrl, token, point)
            if (sentRest) {
                TelemetryRuntimeState.markSent(point.measuredAtMs)
                TelemetryRuntimeState.updateConnectionState(
                    if (freq.useWebSocket && networkClient.isWebSocketOpen) TransportConnectionState.LIVE_WS
                    else TransportConnectionState.LIVE_REST
                )
                flushOfflineBuffer(serverUrl, token)
            } else {
                val count = bufferDb.enqueue(point)
                TelemetryRuntimeState.updateBufferedCount(count)
                TelemetryRuntimeState.updateConnectionState(TransportConnectionState.BUFFERING_OFFLINE)
            }
        } finally {
            try {
                if (briefWakeLock?.isHeld == true) briefWakeLock.release()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun runPeriodicMaintenanceLoop() {
        while (serviceScope.isActive && TelemetryRuntimeState.isRunning.value) {
            val sleepMs = max(15_000L, cachedFreq.intervalMs)
            delay(sleepMs)
            if (!TelemetryRuntimeState.isRunning.value) break

            val bat = batteryMonitor.batteryPercent.value
            if (bat != null) {
                TelemetryRuntimeState.updateBattery(bat)
            }

            if (!isNetworkAvailable || isOffBody) continue

            val serverUrl = prefs.serverUrl.value
            val token = prefs.apiToken.value
            if (token.isNotBlank() && serverUrl.isNotBlank()) {
                if (cachedFreq.useWebSocket && !networkClient.isWebSocketOpen && !networkClient.isWebSocketConnecting) {
                    connectWsIfNeeded(serverUrl, token)
                }
                flushOfflineBuffer(serverUrl, token)
            }
        }
    }

    private suspend fun flushOfflineBuffer(serverUrl: String, token: String) {
        if (!isNetworkAvailable) return
        flushMutex.withLock {
            val pending = bufferDb.peekOldest(50)
            if (pending.isEmpty()) {
                TelemetryRuntimeState.updateBufferedCount(0)
                return
            }

            val sentIds = mutableListOf<Long>()
            val useWsDrain = networkClient.isWebSocketOpen
            for (item in pending) {
                val ok = if (useWsDrain && networkClient.isWebSocketOpen) {
                    networkClient.sendWebSocketFrame(item)
                } else {
                    networkClient.postRestTelemetry(serverUrl, token, item)
                }
                if (ok) {
                    sentIds.add(item.id)
                } else {
                    break
                }
            }
            if (sentIds.isNotEmpty()) {
                val remaining = bufferDb.deleteByIds(sentIds)
                TelemetryRuntimeState.updateBufferedCount(remaining)
            }
        }
    }

    private fun stopTelemetryService() {
        isInForeground = false
        TelemetryRuntimeState.setRunning(false)
        unregisterNetworkCallback()
        tickerJob?.cancel()
        dispatchJob?.cancel()
        networkClient.disconnectWebSocket()
        batteryMonitor.stop()
        hrSensorManager.stopSync()
        releaseWakeLock()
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
            // Allow Wear OS SoC deep sleep between interval batches
            releaseWakeLock()
        }
    }

    private fun acquireContinuousWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "PawsitiveWatch::HealthTelemetryWakeLock"
        ).apply {
            setReferenceCounted(false)
            // Safety cap (4h) renewed if needed; released immediately on stop or mode switch
            acquire(4 * 60 * 60 * 1000L)
        }
    }

    private fun acquireTimedWakeLock(timeoutMs: Long): PowerManager.WakeLock? {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
        return try {
            pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "PawsitiveWatch::FlushWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        wakeLock = null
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
        val freq = TelemetryRuntimeState.frequency.value

        val bpmText = when {
            isOffBody -> "Off wrist"
            bpm != null && bpm > 0 -> "$bpm BPM"
            else -> "Acquiring HR..."
        }
        val batText = if (bat != null) " • $bat%" else ""
        val contentText = "$bpmText$batText (${freq.label})"

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Pawsitive Telemetry")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_WORKOUT)
            .setContentIntent(pendingOpen)
            .build()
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
        sampleChannel.close()
        hrSensorManager.stopSync()
        releaseWakeLock()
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

    companion object {
        private const val CHANNEL_ID = "pawsitive_hr_telemetry_channel"
        private const val NOTIFICATION_ID = 4201
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 15_000L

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
    }
}
