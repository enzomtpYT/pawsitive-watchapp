package party.enzomtp.pawsitive.watch.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.health.services.client.HealthServices
import androidx.health.services.client.MeasureCallback
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DeltaDataType
import kotlinx.coroutines.guava.await
import kotlin.math.roundToInt

/**
 * Acquires live optical PPG heart rate readings on Wear OS Smartwatch (Wear OS).
 *
 * Uses Android Health Services (`MeasureClient`) as primary source, and also binds a direct
 * `SensorManager` `TYPE_HEART_RATE` listener so real-time pulses arrive immediately even during
 * Health Services warm-up.
 */
class HeartRateSensorManager(
    context: Context,
    private val onHeartRateSampled: (Int) -> Unit,
) {
    private val appContext = context.applicationContext
    private val healthClient = HealthServices.getClient(appContext)
    private val measureClient = healthClient.measureClient
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private var healthCallbackRegistered = false
    private var hardwareSensorRegistered = false

    private val measureCallback = object : MeasureCallback {
        override fun onAvailabilityChanged(
            dataType: DeltaDataType<*, *>,
            availability: Availability,
        ) {
            // Availability state changes (ACQUIRING, AVAILABLE, etc.)
        }

        override fun onDataReceived(data: DataPointContainer) {
            val points = data.getData(DataType.HEART_RATE_BPM)
            for (pt in points) {
                val bpm = pt.value.roundToInt()
                if (bpm in 25..250) {
                    onHeartRateSampled(bpm)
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

    suspend fun start() {
        // 1. Register direct hardware TYPE_HEART_RATE sensor for immediate real-time responsiveness
        if (!hardwareSensorRegistered) {
            try {
                val hrSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_HEART_RATE)
                if (hrSensor != null) {
                    sensorManager?.registerListener(
                        hardwareSensorListener,
                        hrSensor,
                        SensorManager.SENSOR_DELAY_NORMAL
                    )
                    hardwareSensorRegistered = true
                }
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }

        // 2. Register Android Health Services MeasureClient callback
        if (!healthCallbackRegistered) {
            try {
                measureClient.registerMeasureCallback(DataType.HEART_RATE_BPM, measureCallback)
                healthCallbackRegistered = true
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun stop() {
        stopHardwareSensor()

        if (healthCallbackRegistered) {
            try {
                measureClient.unregisterMeasureCallbackAsync(DataType.HEART_RATE_BPM, measureCallback).await()
            } catch (_: Throwable) {
            }
            healthCallbackRegistered = false
        }
    }

    /**
     * Non-suspending teardown for Service.onDestroy() so callbacks are never leaked even after
     * the service coroutine scope is cancelled.
     */
    fun stopSync() {
        stopHardwareSensor()

        if (healthCallbackRegistered) {
            try {
                measureClient.unregisterMeasureCallbackAsync(DataType.HEART_RATE_BPM, measureCallback)
            } catch (_: Throwable) {
            }
            healthCallbackRegistered = false
        }
    }

    private fun stopHardwareSensor() {
        if (hardwareSensorRegistered) {
            try {
                sensorManager?.unregisterListener(hardwareSensorListener)
            } catch (_: Exception) {
            }
            hardwareSensorRegistered = false
        }
    }
}
