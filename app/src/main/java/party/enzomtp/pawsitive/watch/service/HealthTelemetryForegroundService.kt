package party.enzomtp.pawsitive.watch.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import party.enzomtp.pawsitive.watch.data.local.TelemetryBufferDatabase
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.data.remote.TelemetryNetworkClient
import party.enzomtp.pawsitive.watch.model.SamplingFrequency
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import party.enzomtp.pawsitive.watch.sensor.BatteryMonitor
import party.enzomtp.pawsitive.watch.sensor.HeartRateSensorManager
import party.enzomtp.pawsitive.watch.ui.MainActivity

/**
 * Sticky Wear OS Foreground Service (`foregroundServiceType="health"`) that:
 * 1. Holds a partial wake lock for uninterrupted background heart-rate acquisition on Wear OS Smartwatch.
 * 2. Listens to `HeartRateSensorManager` and `BatteryMonitor`.
 * 3. Throttles & dispatches measurements according to the user's selected `SamplingFrequency`
 *    (Realtime / 1s over WebSocket; 2s..60s over HTTP POST).
 * 4. Queues unsent readings in `TelemetryBufferDatabase` during network drops and flushes them
 *    in chronological batches upon reconnect.
 */
class HealthTelemetryForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var prefs: WatchPreferences
    private lateinit var bufferDb: TelemetryBufferDatabase
    private lateinit var networkClient: TelemetryNetworkClient
    private lateinit var batteryMonitor: BatteryMonitor
    private lateinit var hrSensorManager: HeartRateSensorManager

    private var wakeLock: PowerManager.WakeLock? = null
    private var tickerJob: Job? = null
    private var dispatchJob: Job? = null

    private val dispatchLock = Any()
    private val sampleChannel = Channel<TelemetryPoint>(capacity = Channel.CONFLATED)

    @Volatile
    private var lastDispatchedMs: Long = 0L

    @Volatile
    private var lastNotificationUpdateMs: Long = 0L

    @Volatile
    private var isInForeground: Boolean = false

    override fun onCreate() {
        super.onCreate()
        prefs = WatchPreferences(this)
        bufferDb = TelemetryBufferDatabase(this)
        networkClient = TelemetryNetworkClient()
        batteryMonitor = BatteryMonitor(this)
        hrSensorManager = HeartRateSensorManager(this) { sampledBpm ->
            onNewHeartRateSample(sampledBpm)
        }
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // System attempted to recreate a killed sticky service in the background.
            // On Android 12+ (API 31+), calling startForeground() here is often blocked by OS
            // restrictions (ForegroundServiceStartNotAllowedException). Attempt safely and stop
            // gracefully if disallowed instead of crashing the process.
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
                TelemetryRuntimeState.updateFrequency(freq)
                if (TelemetryRuntimeState.isRunning.value && isInForeground) {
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
        TelemetryRuntimeState.updateFrequency(initialFreq)
        TelemetryRuntimeState.updateBufferedCount(bufferDb.countPending())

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
            // Guards against ForegroundServiceStartNotAllowedException (API 31+) and
            // SecurityException (missing BODY_SENSORS / ACTIVITY_RECOGNITION on API 34+).
            isInForeground = false
            TelemetryRuntimeState.setRunning(false)
            stopSelf()
            return false
        }

        TelemetryRuntimeState.setRunning(true)
        acquireWakeLock()
        batteryMonitor.start()
        TelemetryRuntimeState.updateBattery(batteryMonitor.readImmediateBatteryPercent())

        reconfigureTransportForFrequency(initialFreq)

        serviceScope.launch {
            hrSensorManager.start()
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

    private fun reconfigureTransportForFrequency(freq: SamplingFrequency) {
        val serverUrl = prefs.getServerUrl()
        val token = prefs.getApiToken()
        if (freq.useWebSocket && token.isNotBlank()) {
            networkClient.connectWebSocket(serverUrl, token) { connected ->
                TelemetryRuntimeState.updateConnectionState(
                    if (connected) TransportConnectionState.LIVE_WS
                    else TransportConnectionState.BUFFERING_OFFLINE
                )
            }
        } else {
            networkClient.disconnectWebSocket()
        }
    }

    private fun onNewHeartRateSample(bpm: Int) {
        TelemetryRuntimeState.updateBpm(bpm)
        val battery = batteryMonitor.batteryPercent.value ?: batteryMonitor.readImmediateBatteryPercent()
        TelemetryRuntimeState.updateBattery(battery)

        val now = System.currentTimeMillis()
        val freq = prefs.getSamplingFrequency()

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
        sampleChannel.trySend(point)
    }

    private suspend fun runSampleDispatchLoop() {
        for (point in sampleChannel) {
            if (!TelemetryRuntimeState.isRunning.value) continue
            val freq = prefs.getSamplingFrequency()
            dispatchOrBuffer(point, freq)
            updateNotification(force = false)
        }
    }

    private suspend fun dispatchOrBuffer(point: TelemetryPoint, freq: SamplingFrequency) {
        val serverUrl = prefs.getServerUrl()
        val token = prefs.getApiToken()
        if (token.isBlank() || serverUrl.isBlank()) {
            bufferDb.enqueue(point)
            TelemetryRuntimeState.updateBufferedCount(bufferDb.countPending())
            TelemetryRuntimeState.updateConnectionState(TransportConnectionState.BUFFERING_OFFLINE)
            return
        }

        if (freq.useWebSocket) {
            if (!networkClient.isWebSocketOpen && !networkClient.isWebSocketConnecting) {
                networkClient.connectWebSocket(serverUrl, token) { connected ->
                    TelemetryRuntimeState.updateConnectionState(
                        if (connected) TransportConnectionState.LIVE_WS
                        else TransportConnectionState.BUFFERING_OFFLINE
                    )
                }
            }
            val sentWs = networkClient.sendWebSocketFrame(point)
            if (sentWs) {
                TelemetryRuntimeState.markSent(point.measuredAtMs)
                TelemetryRuntimeState.updateConnectionState(TransportConnectionState.LIVE_WS)
                return
            }
        }

        // Fallback or interval mode via HTTP POST
        val sentRest = networkClient.postRestTelemetry(serverUrl, token, point)
        if (sentRest) {
            TelemetryRuntimeState.markSent(point.measuredAtMs)
            TelemetryRuntimeState.updateConnectionState(
                if (freq.useWebSocket && networkClient.isWebSocketOpen) TransportConnectionState.LIVE_WS
                else TransportConnectionState.LIVE_REST
            )
            flushOfflineBuffer(serverUrl, token)
        } else {
            bufferDb.enqueue(point)
            TelemetryRuntimeState.updateBufferedCount(bufferDb.countPending())
            TelemetryRuntimeState.updateConnectionState(TransportConnectionState.BUFFERING_OFFLINE)
        }
    }

    private suspend fun runPeriodicMaintenanceLoop() {
        while (serviceScope.isActive && TelemetryRuntimeState.isRunning.value) {
            val bat = batteryMonitor.readImmediateBatteryPercent()
            if (bat != null) {
                TelemetryRuntimeState.updateBattery(bat)
            }

            val serverUrl = prefs.getServerUrl()
            val token = prefs.getApiToken()
            if (token.isNotBlank() && serverUrl.isNotBlank()) {
                val freq = prefs.getSamplingFrequency()
                if (freq.useWebSocket && !networkClient.isWebSocketOpen && !networkClient.isWebSocketConnecting) {
                    networkClient.connectWebSocket(serverUrl, token) { connected ->
                        TelemetryRuntimeState.updateConnectionState(
                            if (connected) TransportConnectionState.LIVE_WS
                            else TransportConnectionState.BUFFERING_OFFLINE
                        )
                    }
                }
                flushOfflineBuffer(serverUrl, token)
            }

            delay(5_000L)
        }
    }

    private suspend fun flushOfflineBuffer(serverUrl: String, token: String) {
        val pending = bufferDb.peekOldest(25)
        if (pending.isEmpty()) {
            TelemetryRuntimeState.updateBufferedCount(0)
            return
        }
        val sentIds = mutableListOf<Long>()
        for (item in pending) {
            val ok = networkClient.postRestTelemetry(serverUrl, token, item)
            if (ok) {
                sentIds.add(item.id)
            } else {
                break
            }
        }
        if (sentIds.isNotEmpty()) {
            bufferDb.deleteByIds(sentIds)
            TelemetryRuntimeState.updateBufferedCount(bufferDb.countPending())
        }
    }

    private fun stopTelemetryService() {
        isInForeground = false
        TelemetryRuntimeState.setRunning(false)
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

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "PawsitiveWatch::HealthTelemetryWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire()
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

        val bpmText = if (bpm != null && bpm > 0) "$bpm BPM" else "Acquiring HR..."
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
        sampleChannel.close()
        hrSensorManager.stopSync()
        releaseWakeLock()
        batteryMonitor.stop()
        networkClient.disconnectWebSocket()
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
