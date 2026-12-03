package party.enzomtp.pawsitive.watch

import android.content.SharedPreferences
import androidx.health.services.client.data.DataType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import party.enzomtp.pawsitive.watch.data.local.AesGcmTokenCipher
import party.enzomtp.pawsitive.watch.data.local.TelemetryBufferDatabase
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.data.remote.TelemetryNetworkClient
import party.enzomtp.pawsitive.watch.model.HrvCalculator
import party.enzomtp.pawsitive.watch.model.RollingHrvWindow
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import party.enzomtp.pawsitive.watch.sensor.PassiveMonitoringManager
import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec

class HrvAndPassiveModeTest {

    @Test
    fun `hrv calculator computes analytical rmssd and sdnn and filters artifacts`() {
        // Successive diffs: +10, -20, +30 -> mean sq = (100+400+900)/3 = 466.6667 -> RMSSD = 21.6
        // Mean = 805.0, devs = -5, +5, -15, +15 -> sample var = 500/3 = 166.6667 -> SDNN = 12.9
        val sample = listOf(800.0, 810.0, 790.0, 820.0)
        val metrics = HrvCalculator.computeMetrics(sample)
        assertNotNull(metrics)
        assertEquals(21.6, metrics!!.rmssdMs, 0.01)
        assertEquals(12.9, metrics.sdnnMs, 0.01)
        assertEquals(4, metrics.validIntervalCount)

        // Artifacts (<250ms, >2500ms, NaN, Infinity) must be stripped before computation
        val noisy = listOf(100.0, Double.NaN, 800.0, 3200.0, Double.POSITIVE_INFINITY, 810.0, 790.0, 820.0, 50.0)
        val cleanedMetrics = HrvCalculator.computeMetrics(noisy)
        assertNotNull(cleanedMetrics)
        assertEquals(21.6, cleanedMetrics!!.rmssdMs, 0.01)
        assertEquals(4, cleanedMetrics.validIntervalCount)

        // Fewer than 2 valid intervals -> null
        assertNull(HrvCalculator.computeRmssd(listOf(100.0, 800.0, 4000.0)))
        assertNull(HrvCalculator.computeSdnn(emptyList()))

        // Max cap at 120 intervals retains newest
        val many = (1..150).map { 700.0 + it }
        val filtered = HrvCalculator.filterValidIntervals(many)
        assertEquals(120, filtered.size)
        assertEquals(731.0, filtered.first(), 0.01)
        assertEquals(850.0, filtered.last(), 0.01)

        // Wire RMSSD validation enforces 1.0..300.0
        assertNull(HrvCalculator.sanitizeRmssdForWire(0.0))
        assertNull(HrvCalculator.sanitizeRmssdForWire(350.0))
        assertEquals(42.5, HrvCalculator.sanitizeRmssdForWire(42.54)!!, 0.01)
    }

    @Test
    fun `rolling hrv window derives rr intervals from beat timestamps and clears cleanly`() {
        val window = RollingHrvWindow(maxIntervals = 5)
        assertNull(window.addBeatTimestampMs(1000.0))
        assertNull(window.addBeatTimestampMs(1800.0)) // 1st interval: 800ms
        val m1 = window.addBeatTimestampMs(2620.0) // 2nd interval: 820ms -> diff = 20ms -> RMSSD 20.0
        assertNotNull(m1)
        assertEquals(20.0, m1!!.rmssdMs, 0.01)

        // Implausible gap (5000ms) is rejected without polluting rolling intervals
        assertNull(window.addBeatTimestampMs(7620.0))
        assertEquals(2, window.recentIntervals().size)

        window.clear()
        assertNull(window.currentMetrics())
        assertTrue(window.recentIntervals().isEmpty())
    }

    @Test
    fun `telemetry buffer database v3 schema and rr interval json helpers roundtrip cleanly`() {
        assertEquals(3, TelemetryBufferDatabase.DB_VERSION)
        assertTrue(TelemetryBufferDatabase.CREATE_TABLE_V3_SQL.contains("rr_intervals_json TEXT"))
        assertTrue(TelemetryBufferDatabase.CREATE_TABLE_V3_SQL.contains("hrv_rmssd REAL"))
        assertEquals(2, TelemetryBufferDatabase.V2_TO_V3_MIGRATION_STATEMENTS.size)
        assertTrue(TelemetryBufferDatabase.V2_TO_V3_MIGRATION_STATEMENTS[0].contains("rr_intervals_json"))
        assertTrue(TelemetryBufferDatabase.V2_TO_V3_MIGRATION_STATEMENTS[1].contains("hrv_rmssd"))

        val encoded = TelemetryBufferDatabase.encodeRrIntervalsJson(listOf(100.0, 812.0, 795.0, 9999.0))
        assertNotNull(encoded)
        val decoded = TelemetryBufferDatabase.decodeRrIntervalsJson(encoded)
        assertEquals(listOf(812.0, 795.0), decoded)

        assertNull(TelemetryBufferDatabase.encodeRrIntervalsJson(emptyList()))
        assertNull(TelemetryBufferDatabase.decodeRrIntervalsJson("not-json"))
    }

    @Test
    fun `batch, rest, and websocket json serialization include optional hrv_rmssd and rr_intervals_ms`() {
        val withHrv = TelemetryPoint(
            id = 10L,
            heartRate = 68,
            batteryPercent = 82,
            measuredAtMs = 1729537200000L,
            rrIntervalsMs = listOf(880.0, 910.0, 875.0),
            hrvRmssd = 32.6,
        )
        val withoutHrv = TelemetryPoint(
            id = 11L,
            heartRate = 72,
            batteryPercent = 81,
            measuredAtMs = 1729537205000L,
        )

        // Batch payload
        val batchJson = JSONObject(TelemetryNetworkClient.buildBatchPayloadJson(listOf(withHrv, withoutHrv)))
        val samples = batchJson.getJSONArray("samples")
        assertEquals(2, samples.length())

        val d0 = samples.getJSONObject(0).getJSONObject("data")
        assertEquals(68, d0.getInt("heart_rate"))
        assertEquals(82, d0.getInt("battery"))
        assertEquals(32.6, d0.getDouble("hrv_rmssd"), 0.01)
        val rr0 = d0.getJSONArray("rr_intervals_ms")
        assertEquals(3, rr0.length())
        assertEquals(880.0, rr0.getDouble(0), 0.01)

        val d1 = samples.getJSONObject(1).getJSONObject("data")
        assertFalse(d1.has("hrv_rmssd"))
        assertFalse(d1.has("rr_intervals_ms"))

        // Single REST payload
        val restData = JSONObject(TelemetryNetworkClient.buildRestPayloadJson(withHrv)).getJSONObject("data")
        assertEquals(32.6, restData.getDouble("hrv_rmssd"), 0.01)
        assertEquals(3, restData.getJSONArray("rr_intervals_ms").length())

        // WebSocket frame
        val wsData = JSONObject(TelemetryNetworkClient.buildWebSocketFrameJson(withHrv)).getJSONObject("data")
        assertEquals(32.6, wsData.getDouble("hrv_rmssd"), 0.01)
        assertEquals(3, wsData.getJSONArray("rr_intervals_ms").length())
    }

    @Test
    fun `passive mode capability filter and watch preferences toggle behave deterministically`() {
        val fullCaps = setOf<DataType<*, *>>(DataType.HEART_RATE_BPM, DataType.STEPS_DAILY)
        assertEquals(
            setOf<DataType<*, *>>(DataType.HEART_RATE_BPM, DataType.STEPS_DAILY),
            PassiveMonitoringManager.buildPassiveDataTypes(fullCaps, includeSteps = true),
        )
        assertEquals(
            setOf<DataType<*, *>>(DataType.HEART_RATE_BPM),
            PassiveMonitoringManager.buildPassiveDataTypes(fullCaps, includeSteps = false),
        )

        val hrOnlyCaps = setOf<DataType<*, *>>(DataType.HEART_RATE_BPM)
        assertEquals(
            setOf<DataType<*, *>>(DataType.HEART_RATE_BPM),
            PassiveMonitoringManager.buildPassiveDataTypes(hrOnlyCaps, includeSteps = true),
        )

        // WatchPreferences passive mode & daily step rollover
        val rawKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val cipher = AesGcmTokenCipher(keyProvider = { SecretKeySpec(rawKey, "AES") }, keystoreGeneratesIv = false)
        val store = SimplePrefs()
        val prefs = WatchPreferences(store, cipher)

        assertFalse(prefs.isPassiveModeEnabled())
        assertFalse(prefs.passiveModeEnabled.value)

        prefs.setPassiveModeEnabled(true)
        assertTrue(prefs.isPassiveModeEnabled())
        assertTrue(prefs.passiveModeEnabled.value)

        prefs.setDailySteps(4321L, todayEpochDay = 20_000L)
        assertEquals(4321L, prefs.getDailySteps(todayEpochDay = 20_000L))
        // Next calendar day resets stale step count to null
        assertNull(prefs.getDailySteps(todayEpochDay = 20_001L))
    }

    private class SimplePrefs : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()
        private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (l != null) listeners.add(l)
        }
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (l != null) listeners.remove(l)
        }
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = linkedMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            override fun putString(k: String?, v: String?) = apply { if (k != null) updates[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { if (k != null) updates[k] = v }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) updates[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) updates[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) updates[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) updates[k] = v }
            override fun remove(k: String?) = apply { if (k != null) removals.add(k) }
            override fun clear() = apply { map.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                removals.forEach { map.remove(it) }
                updates.forEach { (k, v) -> map[k] = v }
                (removals + updates.keys).forEach { key ->
                    listeners.toList().forEach { it.onSharedPreferenceChanged(this@SimplePrefs, key) }
                }
            }
        }
    }
}
