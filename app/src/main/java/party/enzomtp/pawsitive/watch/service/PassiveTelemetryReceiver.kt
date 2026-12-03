package party.enzomtp.pawsitive.watch.service

import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import party.enzomtp.pawsitive.watch.data.local.TelemetryBufferDatabase
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.data.remote.TelemetryBatchSendResult
import party.enzomtp.pawsitive.watch.data.remote.TelemetryNetworkClient
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import party.enzomtp.pawsitive.watch.sensor.BatteryMonitor
import kotlin.math.roundToInt

/**
 * Wear OS Health Services `PassiveListenerService` receiving batched low-power background
 * `HEART_RATE_BPM` and `STEPS_DAILY` updates from the SoC sensor hub without keeping a foreground
 * service or WakeLock alive.
 */
class PassiveTelemetryReceiver : PassiveListenerService() {

    private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewDataPointsReceived(dataPoints: DataPointContainer) {
        val prefs = WatchPreferences.getInstance(this)
        val battery = BatteryMonitor(this).readImmediateBatteryPercent()
        if (battery != null) {
            TelemetryRuntimeState.updateBattery(battery)
        }

        // 1. Daily steps (`DataType.STEPS_DAILY`)
        val stepPoints = dataPoints.getData(DataType.STEPS_DAILY)
        val latestSteps = stepPoints.lastOrNull()?.value
        if (latestSteps != null && latestSteps >= 0L) {
            prefs.setDailySteps(latestSteps)
            TelemetryRuntimeState.updateDailySteps(latestSteps)
        }

        // 2. Passive heart rate samples (`DataType.HEART_RATE_BPM`)
        val hrPoints = dataPoints.getData(DataType.HEART_RATE_BPM)
        val nowMs = System.currentTimeMillis()
        val captured = mutableListOf<TelemetryPoint>()
        for (pt in hrPoints) {
            val bpm = pt.value.roundToInt()
            if (bpm in 25..250) {
                TelemetryRuntimeState.updateBpm(bpm)
                captured.add(
                    TelemetryPoint(
                        heartRate = bpm,
                        batteryPercent = battery,
                        measuredAtMs = nowMs,
                    )
                )
            }
        }

        if (captured.isEmpty()) return

        receiverScope.launch {
            val bufferDb = TelemetryBufferDatabase(applicationContext)
            try {
                var pendingCount = 0
                for (sample in captured) {
                    pendingCount = bufferDb.enqueue(sample)
                }
                TelemetryRuntimeState.updateBufferedCount(pendingCount)

                // Best-effort immediate batch flush when paired
                val serverUrl = prefs.getServerUrl()
                val token = prefs.getApiToken()
                val allowLan = prefs.isAllowCleartextLan()
                if (serverUrl.isNotBlank() && token.isNotBlank()) {
                    val client = TelemetryNetworkClient()
                    val pending = bufferDb.peekOldest(HealthTelemetryForegroundService.BATCH_DRAIN_SIZE)
                    if (pending.isNotEmpty()) {
                        when (client.postRestTelemetryBatch(serverUrl, token, pending, allowLan)) {
                            is TelemetryBatchSendResult.Success -> {
                                val remaining = bufferDb.deleteByIds(pending.map { it.id })
                                TelemetryRuntimeState.updateBufferedCount(remaining)
                                TelemetryRuntimeState.markSent(System.currentTimeMillis())
                            }
                            is TelemetryBatchSendResult.AuthError -> {
                                TelemetryRuntimeState.updateConnectionState(TransportConnectionState.AUTH_EXPIRED)
                            }
                            else -> {
                                // Keep buffered in SQLite for next sync window
                            }
                        }
                    }
                }
            } finally {
                try {
                    bufferDb.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onPermissionLost() {
        val prefs = WatchPreferences.getInstance(this)
        prefs.setPassiveModeEnabled(false)
        TelemetryRuntimeState.updatePassiveMode(false)
    }

    override fun onDestroy() {
        receiverScope.cancel()
        super.onDestroy()
    }
}
