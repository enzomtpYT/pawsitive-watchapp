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
import kotlin.math.roundToInt

/**
 * Battery-optimized Wear OS optical PPG heart rate manager:
 * - Uses Health Services (`MeasureClient`) as primary source with off-body detection.
 * - Uses direct hardware `TYPE_HEART_RATE` on a background `HandlerThread` ONLY during warm-up
 *   (or with hardware FIFO batching `maxReportLatencyUs` in interval modes), then unregisters
 *   the hardware listener as soon as Health Services emits valid samples so two sensors never
 *   run concurrently or double-dispatch readings.
 */
class HeartRateSensorManager(
    context: Context,
    private val onHeartRateSampled: (Int) -> Unit,
    private val onOffBodyChanged: (Boolean) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val healthClient = HealthServices.getClient(appContext)
    private val measureClient = healthClient.measureClient
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val lock = Any()
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var healthCallbackRegistered = false
    private var hardwareSensorRegistered = false
    private var lastBatchLatencyMs: Long = 0L

    private val measureCallback = object : MeasureCallback {
        override fun onAvailabilityChanged(
            dataType: DeltaDataType<*, *>,
            availability: Availability,
        ) {
            if (availability == DataTypeAvailability.UNAVAILABLE_DEVICE_OFF_BODY) {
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
            // Once MeasureClient warms up and emits real samples, stop duplicate raw hardware sensor
            if (gotValid && hardwareSensorRegistered) {
                synchronized(lock) {
                    stopHardwareSensorLocked()
                }
            }
        }
    }

    private val hardwareSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            val raw = event?.values?.firstOrNull() ?: return
            val bpm = raw.roundToInt()
            if (bpm in 25..250) {
                onHeartRateSampled(bpm)
            }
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
                startHardwareSensorLocked(maxReportLatencyMs)
                return
            }

            // For Realtime / 1s modes: bind MeasureClient + temporary hardware warm-up sensor
            startHardwareSensorLocked(0L)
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
        }
    }

    private fun stopAllLocked() {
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

    private fun startHardwareSensorLocked(maxReportLatencyMs: Long) {
        if (hardwareSensorRegistered) return
        try {
            val hrSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_HEART_RATE) ?: return
            if (sensorThread == null) {
                val thread = HandlerThread("PawsitiveHrSensor").apply { start() }
                sensorThread = thread
                sensorHandler = Handler(thread.looper)
            }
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
                sensorHandler,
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
}
