package party.enzomtp.pawsitive.watch.sensor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Monitors Wear OS battery level via `Intent.ACTION_BATTERY_CHANGED`.
 */
class BatteryMonitor(context: Context) {

    private val appContext = context.applicationContext
    private var registered = false

    private val _batteryPercent = MutableStateFlow<Int?>(readImmediateBatteryPercent())
    val batteryPercent: StateFlow<Int?> = _batteryPercent.asStateFlow()

    private val _isCharging = MutableStateFlow(readImmediateCharging())
    val isCharging: StateFlow<Boolean> = _isCharging.asStateFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val pct = extractPercentage(intent)
            if (pct != null) {
                _batteryPercent.value = pct
            }
            _isCharging.value = extractCharging(intent)
        }
    }

    fun start() {
        if (registered) return
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val sticky = ContextCompat.registerReceiver(
            appContext,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        if (sticky != null) {
            extractPercentage(sticky)?.let { _batteryPercent.value = it }
            _isCharging.value = extractCharging(sticky)
        }
        registered = true
    }

    fun stop() {
        if (!registered) return
        try {
            appContext.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        registered = false
    }

    fun readImmediateBatteryPercent(): Int? {
        return try {
            val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val prop = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (prop != null && prop in 0..100) {
                prop
            } else {
                val sticky = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                sticky?.let { extractPercentage(it) }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readImmediateCharging(): Boolean {
        return try {
            val sticky = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            sticky?.let { extractCharging(it) } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun extractCharging(intent: Intent): Boolean {
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun extractPercentage(intent: Intent): Int? {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) {
            ((level * 100f) / scale).toInt().coerceIn(0, 100)
        } else {
            null
        }
    }
}
