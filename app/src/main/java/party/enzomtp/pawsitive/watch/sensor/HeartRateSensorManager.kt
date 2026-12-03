package party.enzomtp.pawsitive.watch.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import androidx.health.services.client.HealthServices
import androidx.health.services.client.MeasureCallback
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DataTypeAvailability
import androidx.health.services.client.data.DeltaDataType
import party.enzomtp.pawsitive.watch.model.HrvCalculator
import party.enzomtp.pawsitive.watch.model.HrvMetrics
import party.enzomtp.pawsitive.watch.model.RollingHrvWindow
import kotlin.math.roundToInt

/**
 * Battery-optimized Wear OS optical PPG heart rate & HRV manager:
 * - Uses Health Services (`MeasureClient`) as primary source with off-body detection in `< 5s` modes.
 * - Uses direct hardware `TYPE_HEART_RATE` on a background `HandlerThread` during warm-up or with
 *   hardware FIFO batching `maxReportLatencyUs` in `>= 5s` interval modes.
 * - Captures beat-to-beat RR intervals via `Sensor.TYPE_HEART_BEAT` (when exposed by the device)
 *   to compute rolling HRV RMSSD & SDNN via [RollingHrvWindow], degrading gracefully when absent.
 * - In `>= 5s` hardware FIFO mode, clears stale off-body state and monitors
 *   `Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT` when available so switching modes never permanently
 *   locks out heart rate samples.
 */
class HeartRateSensorManager(
    context: Context,
    private val onHeartRateSampled: (Int) -> Unit,
    private val onOffBodyChanged: (Boolean) -> Unit = {},
    private val onHrvUpdated: (HrvMetrics, List<Double>) -> Unit = { _, _ -> },
) {
    private val appContext = context.applicationContext
    private val healthClient = HealthServices.getClient(appContext)
    private val measureClient = healthClient.measureClient
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val lock = Any()
    private val hrvWindow = RollingHrvWindow(maxIntervals = 60)
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var healthCallbackRegistered = false
    private var hardwareSensorRegistered = false
    private var offBodySensorRegistered = false
    private var heartBeatSensorRegistered = false
    private var lastBatchLatencyMs: Long = 0L

    private val measureCallback = object : MeasureCallback {
        override fun onAvailabilityChanged(
            dataType: DeltaDataType<*, *>,
            availability: Availability,
        ) {
            if (availability == DataTypeAvailability.UNAVAILABLE_DEVICE_OFF_BODY) {
                hrvWindow.clear()
                onOffBodyChanged(true)
            } else if (availability == DataTypeAvailability.AVAILABLE) {
                onOffBodyChanged(false)
            }
        }

        override fun onDataReceived(data: DataPointContainer) {
            val points = data.getData(DataType.HEART_RATE_BPM)
            var gotValid = false
            for (pt in points) {
                val bpm = pt.value.roundToInt()
                if (bpm in 25..250) {
                    gotValid = true
                    onOffBodyChanged(false)
                    onHeartRateSampled(bpm)
                }
            }
            // Once MeasureClient warms up and emits real samples, stop duplicate raw hardware HR sensor
            if (gotValid && hardwareSensorRegistered) {
                synchronized(lock) {
                    stopHardwareSensorLocked()
                }
            }
        }
    }

    private val hardwareSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            val values = event?.values ?: return
            val raw = values.firstOrNull() ?: return
            val bpm = raw.roundToInt()
            if (bpm in 25..250) {
                onOffBodyChanged(false)
                onHeartRateSampled(bpm)
            }
            // Some Wear OS optical drivers emit supplementary RR-interval values after index 0
            if (values.size > 1) {
                val extraRr = values.drop(1).map { it.toDouble() }
                val validExtra = HrvCalculator.filterValidIntervals(extraRr)
                if (validExtra.isNotEmpty()) {
                    val metrics = hrvWindow.addIntervals(validExtra)
                    if (metrics != null) {
                        onHrvUpdated(metrics, hrvWindow.recentIntervals(30))
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val heartBeatSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            val ev = event ?: return
            val confidence = ev.values?.firstOrNull() ?: 1.0f
            if (confidence < 0.5f) return
            val beatMs = ev.timestamp / 1_000_000.0
            val metrics = hrvWindow.addBeatTimestampMs(beatMs)
            if (metrics != null) {
                onHrvUpdated(metrics, hrvWindow.recentIntervals(30))
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val offBodySensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            val state = event?.values?.firstOrNull() ?: return
            val offBody = state == 0.0f
            if (offBody) {
                hrvWindow.clear()
            }
            onOffBodyChanged(offBody)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    fun start(maxReportLatencyMs: Long = 0L) {
        synchronized(lock) {
            lastBatchLatencyMs = maxReportLatencyMs
            // For interval modes (>= 5s), use hardware sensor FIFO batching on a background thread
            // so the SoC can sleep between batches instead of waking every second.
            if (maxReportLatencyMs >= 5_000L) {
                unregisterHealthClientLocked()
                stopHeartBeatSensorLocked()
                // Reset any stale off-body state reported by MeasureClient before entering FIFO mode
                onOffBodyChanged(false)
                startHardwareSensorLocked(maxReportLatencyMs)
                startOffBodySensorLocked()
                return
            }

            // For Realtime / 1s / 2s modes: bind MeasureClient + temporary warm-up + beat-to-beat HRV
            stopOffBodySensorLocked()
            startHardwareSensorLocked(0L)
            startHeartBeatSensorLocked()
            if (!healthCallbackRegistered) {
                try {
                    measureClient.registerMeasureCallback(DataType.HEART_RATE_BPM, measureCallback)
                    healthCallbackRegistered = true
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun reconfigureLatency(maxReportLatencyMs: Long) {
        synchronized(lock) {
            if (lastBatchLatencyMs == maxReportLatencyMs && (healthCallbackRegistered || hardwareSensorRegistered)) {
                return
            }
            stopAllLocked()
        }
        start(maxReportLatencyMs)
    }

    /**
     * Non-suspending teardown for Service.onDestroy() so callbacks and HandlerThread never leak.
     */
    fun stopSync() {
        synchronized(lock) {
            stopAllLocked()
            hrvWindow.clear()
        }
    }

    private fun stopAllLocked() {
        stopHeartBeatSensorLocked()
        stopOffBodySensorLocked()
        stopHardwareSensorLocked()
        unregisterHealthClientLocked()
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
    }

    private fun unregisterHealthClientLocked() {
        if (healthCallbackRegistered) {
            try {
                measureClient.unregisterMeasureCallbackAsync(DataType.HEART_RATE_BPM, measureCallback)
            } catch (_: Throwable) {
            }
            healthCallbackRegistered = false
        }
    }

    private fun ensureSensorHandlerLocked(): Handler {
        val existing = sensorHandler
        if (existing != null) return existing
        val thread = HandlerThread("PawsitiveHrSensor").apply { start() }
        val handler = Handler(thread.looper)
        sensorThread = thread
        sensorHandler = handler
        return handler
    }

    private fun startHardwareSensorLocked(maxReportLatencyMs: Long) {
        if (hardwareSensorRegistered) return
        try {
            val hrSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_HEART_RATE) ?: return
            val handler = ensureSensorHandlerLocked()
            val samplingPeriodUs = if (maxReportLatencyMs >= 5_000L) {
                (maxReportLatencyMs * 1_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            } else {
                SensorManager.SENSOR_DELAY_NORMAL
            }
            val batchLatencyUs = if (maxReportLatencyMs >= 5_000L) {
                (maxReportLatencyMs * 1_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            } else {
                0
            }
            val ok = sensorManager.registerListener(
                hardwareSensorListener,
                hrSensor,
                samplingPeriodUs,
                batchLatencyUs,
                handler,
            )
            hardwareSensorRegistered = ok
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    private fun stopHardwareSensorLocked() {
        if (hardwareSensorRegistered) {
            try {
                sensorManager?.unregisterListener(hardwareSensorListener)
            } catch (_: Exception) {
            }
            hardwareSensorRegistered = false
        }
    }

    private fun startHeartBeatSensorLocked() {
        if (heartBeatSensorRegistered) return
        try {
            val beatSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_HEART_BEAT) ?: return
            val handler = ensureSensorHandlerLocked()
            val ok = sensorManager.registerListener(
                heartBeatSensorListener,
                beatSensor,
                SensorManager.SENSOR_DELAY_NORMAL,
                handler,
            )
            heartBeatSensorRegistered = ok
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    private fun stopHeartBeatSensorLocked() {
        if (heartBeatSensorRegistered) {
            try {
                sensorManager?.unregisterListener(heartBeatSensorListener)
            } catch (_: Exception) {
            }
            heartBeatSensorRegistered = false
        }
    }

    private fun startOffBodySensorLocked() {
        if (offBodySensorRegistered) return
        try {
            val offBodySensor =
                sensorManager?.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT) ?: return
            val handler = ensureSensorHandlerLocked()
            val ok = sensorManager.registerListener(
                offBodySensorListener,
                offBodySensor,
                SensorManager.SENSOR_DELAY_NORMAL,
                handler,
            )
            offBodySensorRegistered = ok
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    private fun stopOffBodySensorLocked() {
        if (offBodySensorRegistered) {
            try {
                sensorManager?.unregisterListener(offBodySensorListener)
            } catch (_: Exception) {
            }
            offBodySensorRegistered = false
        }
    }
}
