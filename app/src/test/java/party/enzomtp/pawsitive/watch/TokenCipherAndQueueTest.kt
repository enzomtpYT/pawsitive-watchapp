package party.enzomtp.pawsitive.watch

import android.content.SharedPreferences
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import party.enzomtp.pawsitive.watch.data.local.AesGcmTokenCipher
import party.enzomtp.pawsitive.watch.data.local.TelemetryBufferDatabase
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.data.remote.TelemetryBatchSendResult
import party.enzomtp.pawsitive.watch.data.remote.TelemetrySendResult
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import party.enzomtp.pawsitive.watch.service.HealthTelemetryForegroundService
import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec

class TokenCipherAndQueueTest {

    private fun testAesCipher(): AesGcmTokenCipher {
        val rawKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val key = SecretKeySpec(rawKey, "AES")
        return AesGcmTokenCipher(keyProvider = { key }, keystoreGeneratesIv = false)
    }

    @Test
    fun `aes gcm token cipher round trips, randomizes ivs, and rejects tampering`() {
        val cipher = testAesCipher()
        val token = "paw_pat_1234567890ab_secretbody"

        val enc1 = cipher.encrypt(token)
        val enc2 = cipher.encrypt(token)
        assertNotNull(enc1)
        assertNotNull(enc2)
        assertNotEquals(enc1, enc2)
        assertTrue(enc1!!.startsWith("v1:"))
        assertFalse(enc1.contains(token))
        assertEquals(token, cipher.decrypt(enc1))
        assertEquals(token, cipher.decrypt(enc2!!))

        // Flip a character in the ciphertext payload -> AEAD tag check must fail
        val parts = enc1.split(':')
        val tamperedPayload = parts[2].dropLast(2) + if (parts[2].endsWith("AA")) "BB" else "AA"
        assertNull(cipher.decrypt("${parts[0]}:${parts[1]}:$tamperedPayload"))
        assertNull(cipher.decrypt("v0:invalid:format"))
        assertNull(cipher.decrypt("plaintext_token"))
    }

    @Test
    fun `watch preferences migrates legacy plaintext token, syncs listeners, and validates urls`() {
        val store = InMemorySharedPreferences()
        store.edit().putString(WatchPreferences.KEY_API_TOKEN, "paw_pat_legacy_secret").commit()

        val cipher = testAesCipher()
        val prefsA = WatchPreferences(store, cipher)
        val prefsB = WatchPreferences(store, cipher)

        // Legacy plaintext key must be wiped and encrypted key populated
        assertFalse(store.contains(WatchPreferences.KEY_API_TOKEN))
        val rawEncrypted = store.getString(WatchPreferences.KEY_API_TOKEN_ENC, null)
        assertNotNull(rawEncrypted)
        assertFalse(rawEncrypted!!.contains("paw_pat_legacy_secret"))
        assertEquals("paw_pat_legacy_secret", prefsA.getApiToken())
        assertEquals("paw_pat_legacy_secret", prefsB.apiToken.value)

        // Default server URL must be blank (zero hardcoded personal domain)
        assertEquals("", WatchPreferences.DEFAULT_SERVER_URL)
        assertEquals("", prefsA.serverUrl.value)

        // Updating prefsA must immediately update prefsB via OnSharedPreferenceChangeListener
        assertTrue(prefsA.setApiToken("paw_pat_rotated_token"))
        assertFalse(store.contains(WatchPreferences.KEY_API_TOKEN))
        assertEquals("paw_pat_rotated_token", prefsB.apiToken.value)

        // URL validation rejects public cleartext HTTP and accepts HTTPS
        assertFalse(prefsA.setServerUrl("http://public.example.com"))
        assertEquals("", prefsA.serverUrl.value)
        assertTrue(prefsA.setServerUrl("https://selfhosted.example.com/"))
        assertEquals("https://selfhosted.example.com", prefsB.serverUrl.value)

        // Clearing token wipes encrypted storage
        prefsA.clearApiToken()
        assertFalse(store.contains(WatchPreferences.KEY_API_TOKEN_ENC))
        assertEquals("", prefsB.apiToken.value)

        // Adaptive battery defaults to enabled and propagates across listeners
        assertTrue(prefsA.isAdaptiveBatteryEnabled())
        assertTrue(prefsB.adaptiveBatteryEnabled.value)
        prefsA.setAdaptiveBatteryEnabled(false)
        assertFalse(prefsB.adaptiveBatteryEnabled.value)
    }

    @Test
    fun `parameterized delete batch plan chunks ids cleanly without raw sql interpolation`() {
        val ids = (1L..1250L).toList()
        val plan = TelemetryBufferDatabase.buildDeleteBatchPlan(ids, chunkSize = 500)

        assertEquals(3, plan.size)
        assertEquals(500, plan[0].second.size)
        assertEquals(500, plan[1].second.size)
        assertEquals(250, plan[2].second.size)

        for ((whereClause, args) in plan) {
            assertTrue(whereClause.startsWith("id IN ("))
            assertTrue(whereClause.endsWith(")"))
            assertEquals(args.size, whereClause.count { it == '?' })
            // No literal numeric IDs interpolated into SQL clause
            assertFalse(whereClause.any { it.isDigit() })
        }
        assertEquals("1", plan[0].second.first())
        assertEquals("1250", plan[2].second.last())

        assertTrue(TelemetryBufferDatabase.buildDeleteBatchPlan(emptyList()).isEmpty())
    }

    @Test
    fun `bounded offline queue drain uses batch endpoint, falls back on 404, and only deletes acked rows`() = runTest {
        // 1. Batch drain of 450 items in 3 requests (200 + 200 + 50)
        val batchQueue = (1L..450L).map { id ->
            TelemetryPoint(id = id, heartRate = 70 + (id % 20).toInt(), batteryPercent = 80, measuredAtMs = 1000L * id)
        }.toMutableList()
        val batchSizesSeen = mutableListOf<Int>()
        var singleCallsDuringBatch = 0

        val batchOutcome = HealthTelemetryForegroundService.drainQueueBounded(
            peekOldest = { limit -> batchQueue.take(limit) },
            sendBatch = { items ->
                batchSizesSeen.add(items.size)
                TelemetryBatchSendResult.Success(accepted = items.size, rejected = 0)
            },
            sendSingle = {
                singleCallsDuringBatch++
                TelemetrySendResult.Success
            },
            deleteIds = { ids ->
                val idSet = ids.toSet()
                batchQueue.removeAll { it.id in idSet }
                batchQueue.size
            },
            countPending = { batchQueue.size },
            batchSize = 200,
            maxBatches = 10,
        )
        assertEquals(450, batchOutcome.sentCount)
        assertEquals(0, batchOutcome.remainingCount)
        assertFalse(batchOutcome.authExpired)
        assertFalse(batchOutcome.fellBackToSingleEndpoint)
        assertEquals(3, batchOutcome.batchesExecuted)
        assertEquals(listOf(200, 200, 50), batchSizesSeen)
        assertEquals(0, singleCallsDuringBatch)
        assertTrue(batchQueue.isEmpty())

        // 2. HTTP 404 on /data/batch seamlessly falls back to single POST /data
        val fallbackQueue = (1L..65L).map { id ->
            TelemetryPoint(id = id, heartRate = 75, batteryPercent = 85, measuredAtMs = 1000L * id)
        }.toMutableList()
        var batchAttempts = 0
        var singleAttempts = 0

        val fallbackOutcome = HealthTelemetryForegroundService.drainQueueBounded(
            peekOldest = { limit -> fallbackQueue.take(limit) },
            sendBatch = {
                batchAttempts++
                TelemetryBatchSendResult.EndpointNotFound
            },
            sendSingle = {
                singleAttempts++
                TelemetrySendResult.Success
            },
            deleteIds = { ids ->
                val idSet = ids.toSet()
                fallbackQueue.removeAll { it.id in idSet }
                fallbackQueue.size
            },
            countPending = { fallbackQueue.size },
            batchSize = 200,
            singleBatchSize = 50,
            maxBatches = 10,
        )
        assertTrue(fallbackOutcome.fellBackToSingleEndpoint)
        assertEquals(1, batchAttempts)
        assertEquals(65, singleAttempts)
        assertEquals(65, fallbackOutcome.sentCount)
        assertEquals(0, fallbackOutcome.remainingCount)
        assertTrue(fallbackQueue.isEmpty())

        // 3. Batch transient error must NOT delete any queued rows
        val transientBatchQueue = (1L..10L).map { id ->
            TelemetryPoint(id = id, heartRate = 75, batteryPercent = 90, measuredAtMs = 1000L * id)
        }.toMutableList()
        val batchErrOutcome = HealthTelemetryForegroundService.drainQueueBounded(
            peekOldest = { limit -> transientBatchQueue.take(limit) },
            sendBatch = { TelemetryBatchSendResult.TransientError(503) },
            sendSingle = { TelemetrySendResult.Success },
            deleteIds = { ids ->
                val idSet = ids.toSet()
                transientBatchQueue.removeAll { it.id in idSet }
                transientBatchQueue.size
            },
            countPending = { transientBatchQueue.size },
        )
        assertEquals(0, batchErrOutcome.sentCount)
        assertEquals(10, batchErrOutcome.remainingCount)
        assertFalse(batchErrOutcome.authExpired)
        assertEquals(10, transientBatchQueue.size)

        // 4. Single-item fallback transient error on item #3 deletes ONLY #1 and #2
        val partialQueue = (1L..5L).map { id ->
            TelemetryPoint(id = id, heartRate = 75, batteryPercent = 90, measuredAtMs = 1000L * id)
        }.toMutableList()
        val transientOutcome = HealthTelemetryForegroundService.drainQueueBounded(
            peekOldest = { limit -> partialQueue.take(limit) },
            sendBatch = { TelemetryBatchSendResult.EndpointNotFound },
            sendSingle = { pt ->
                if (pt.id == 3L) TelemetrySendResult.TransientError(503) else TelemetrySendResult.Success
            },
            deleteIds = { ids ->
                val idSet = ids.toSet()
                partialQueue.removeAll { it.id in idSet }
                partialQueue.size
            },
            countPending = { partialQueue.size },
            useBatchInitially = false,
        )
        assertEquals(2, transientOutcome.sentCount)
        assertEquals(3, transientOutcome.remainingCount)
        assertFalse(transientOutcome.authExpired)
        assertEquals(listOf(3L, 4L, 5L), partialQueue.map { it.id })

        // 5. Batch AuthError (401) halts immediately, preserves rows, and flags authExpired
        val authOutcome = HealthTelemetryForegroundService.drainQueueBounded(
            peekOldest = { limit -> partialQueue.take(limit) },
            sendBatch = { TelemetryBatchSendResult.AuthError(401) },
            sendSingle = { TelemetrySendResult.AuthError(401) },
            deleteIds = { ids ->
                val idSet = ids.toSet()
                partialQueue.removeAll { it.id in idSet }
                partialQueue.size
            },
            countPending = { partialQueue.size },
        )
        assertEquals(0, authOutcome.sentCount)
        assertEquals(3, authOutcome.remainingCount)
        assertTrue(authOutcome.authExpired)
        assertEquals(listOf(3L, 4L, 5L), partialQueue.map { it.id })
    }

    /**
     * Minimal pure-JVM `SharedPreferences` fake supporting `OnSharedPreferenceChangeListener`.
     */
    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()
        private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {
            if (listener != null) listeners.remove(listener)
        }

        override fun edit(): SharedPreferences.Editor = EditorImpl()

        private inner class EditorImpl : SharedPreferences.Editor {
            private val updates = linkedMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (value == null) removals.add(key) else updates[key] = value
                }
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (values == null) removals.add(key) else updates[key] = values.toSet()
                }
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.add(key)
                    updates.remove(key)
                }
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                val changedKeys = linkedSetOf<String>()
                if (clearAll) {
                    changedKeys.addAll(data.keys)
                    data.clear()
                }
                for (key in removals) {
                    if (data.containsKey(key)) {
                        data.remove(key)
                        changedKeys.add(key)
                    }
                }
                for ((key, value) in updates) {
                    data[key] = value
                    changedKeys.add(key)
                }
                for (key in changedKeys) {
                    for (listener in listeners.toList()) {
                        listener.onSharedPreferenceChanged(this@InMemorySharedPreferences, key)
                    }
                }
            }
        }
    }
}
