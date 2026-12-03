package party.enzomtp.pawsitive.watch.data.local

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import party.enzomtp.pawsitive.watch.data.remote.TelemetryNetworkClient
import party.enzomtp.pawsitive.watch.model.SamplingFrequency
import java.time.LocalDate

/**
 * Application-scoped preferences store persisting server URL, Android Keystore AES-256-GCM
 * encrypted personal access token (`paw_pat_...`), LAN cleartext opt-in, and sampling cadence.
 *
 * Uses a shared singleton instance + `OnSharedPreferenceChangeListener` so `MainActivity` and
 * `HealthTelemetryForegroundService` stay synchronized immediately after pairing or unpairing.
 */
class WatchPreferences internal constructor(
    private val prefs: SharedPreferences,
    private val tokenCipher: TokenCipher,
) {

    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        tokenCipher = AndroidKeyStoreTokenCipher(),
    )

    private val _allowCleartextLan = MutableStateFlow(false)
    val allowCleartextLan: StateFlow<Boolean> = _allowCleartextLan.asStateFlow()

    private val _serverUrl = MutableStateFlow(DEFAULT_SERVER_URL)
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _apiToken = MutableStateFlow("")
    val apiToken: StateFlow<String> = _apiToken.asStateFlow()

    private val _frequency = MutableStateFlow(SamplingFrequency.ONE_SECOND)
    val frequency: StateFlow<SamplingFrequency> = _frequency.asStateFlow()

    private val _adaptiveBatteryEnabled = MutableStateFlow(true)
    val adaptiveBatteryEnabled: StateFlow<Boolean> = _adaptiveBatteryEnabled.asStateFlow()

    private val _passiveModeEnabled = MutableStateFlow(false)
    val passiveModeEnabled: StateFlow<Boolean> = _passiveModeEnabled.asStateFlow()

    private val _dailySteps = MutableStateFlow<Long?>(null)
    val dailySteps: StateFlow<Long?> = _dailySteps.asStateFlow()

    private val _favoriteTags = MutableStateFlow<List<String>>(emptyList())
    val favoriteTags: StateFlow<List<String>> = _favoriteTags.asStateFlow()

    private val _todayMoodScore = MutableStateFlow<Int?>(null)
    val todayMoodScore: StateFlow<Int?> = _todayMoodScore.asStateFlow()

    private val _companionSyncedAtMs = MutableStateFlow(0L)
    val companionSyncedAtMs: StateFlow<Long> = _companionSyncedAtMs.asStateFlow()

    // Strong reference required because SharedPreferences stores listeners in a WeakHashMap.
    private val preferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                KEY_ALLOW_CLEARTEXT_LAN -> _allowCleartextLan.value = isAllowCleartextLan()
                KEY_SERVER_URL -> _serverUrl.value = getServerUrl()
                KEY_API_TOKEN_ENC, KEY_API_TOKEN -> _apiToken.value = getApiToken()
                KEY_SAMPLING_FREQ -> _frequency.value = getSamplingFrequency()
                KEY_ADAPTIVE_BATTERY -> _adaptiveBatteryEnabled.value = isAdaptiveBatteryEnabled()
                KEY_PASSIVE_MODE -> _passiveModeEnabled.value = isPassiveModeEnabled()
                KEY_DAILY_STEPS, KEY_DAILY_STEPS_DAY -> _dailySteps.value = getDailySteps()
                KEY_FAVORITE_TAGS -> _favoriteTags.value = getFavoriteTags()
                KEY_TODAY_MOOD_SCORE, KEY_TODAY_MOOD_DAY -> _todayMoodScore.value = getTodayMoodScore()
                KEY_COMPANION_SYNCED_AT -> _companionSyncedAtMs.value = getCompanionSyncedAtMs()
            }
        }

    init {
        migrateLegacyPlaintextToken()
        _allowCleartextLan.value = isAllowCleartextLan()
        _serverUrl.value = getServerUrl()
        _apiToken.value = getApiToken()
        _frequency.value = getSamplingFrequency()
        _adaptiveBatteryEnabled.value = isAdaptiveBatteryEnabled()
        _passiveModeEnabled.value = isPassiveModeEnabled()
        _dailySteps.value = getDailySteps()
        _favoriteTags.value = getFavoriteTags()
        _todayMoodScore.value = getTodayMoodScore()
        _companionSyncedAtMs.value = getCompanionSyncedAtMs()
        prefs.registerOnSharedPreferenceChangeListener(preferenceChangeListener)
    }

    private fun migrateLegacyPlaintextToken() {
        if (!prefs.contains(KEY_API_TOKEN)) return
        val legacyPlaintext = prefs.getString(KEY_API_TOKEN, null)?.trim().orEmpty()
        val editor = prefs.edit().remove(KEY_API_TOKEN)
        if (legacyPlaintext.isNotEmpty() && !prefs.contains(KEY_API_TOKEN_ENC)) {
            val valid = TelemetryNetworkClient.validateToken(legacyPlaintext)
            val encrypted = valid?.let { tokenCipher.encrypt(it) }
            if (!encrypted.isNullOrEmpty()) {
                editor.putString(KEY_API_TOKEN_ENC, encrypted)
            }
        }
        editor.apply()
    }

    fun isAllowCleartextLan(): Boolean {
        return prefs.getBoolean(KEY_ALLOW_CLEARTEXT_LAN, false)
    }

    fun setAllowCleartextLan(allowed: Boolean) {
        prefs.edit().putBoolean(KEY_ALLOW_CLEARTEXT_LAN, allowed).apply()
        _allowCleartextLan.value = allowed
    }

    fun getServerUrl(): String {
        val raw = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL)?.trim()?.trimEnd('/')
            ?: DEFAULT_SERVER_URL
        if (raw.isEmpty()) return ""
        return TelemetryNetworkClient.validateServerUrl(raw, allowCleartextLan = isAllowCleartextLan())
            ?: ""
    }

    /**
     * Validates `url` via OkHttp's `toHttpUrlOrNull()` (requiring `https://` unless explicit LAN
     * cleartext opt-in is enabled for a private/local host) before persisting.
     * Passing blank clears the configured server URL.
     */
    fun setServerUrl(
        url: String,
        allowCleartextLan: Boolean = isAllowCleartextLan(),
    ): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().putString(KEY_SERVER_URL, "").apply()
            _serverUrl.value = ""
            return true
        }
        val validated = TelemetryNetworkClient.validateServerUrl(
            trimmed,
            allowCleartextLan = allowCleartextLan,
        ) ?: return false

        prefs.edit().putString(KEY_SERVER_URL, validated).apply()
        _serverUrl.value = validated
        return true
    }

    fun getApiToken(): String {
        if (prefs.contains(KEY_API_TOKEN)) {
            migrateLegacyPlaintextToken()
        }
        val encrypted = prefs.getString(KEY_API_TOKEN_ENC, null)?.trim().orEmpty()
        if (encrypted.isEmpty()) return ""
        return tokenCipher.decrypt(encrypted)?.trim().orEmpty()
    }

    /**
     * Encrypts and stores the PAT using Android Keystore AES-256-GCM AEAD.
     * Never writes plaintext tokens to SharedPreferences.
     */
    fun setApiToken(token: String): Boolean {
        val clean = token.trim()
        if (clean.isEmpty()) {
            prefs.edit()
                .remove(KEY_API_TOKEN_ENC)
                .remove(KEY_API_TOKEN)
                .apply()
            _apiToken.value = ""
            return true
        }
        val validToken = TelemetryNetworkClient.validateToken(clean) ?: return false
        val encrypted = tokenCipher.encrypt(validToken) ?: return false
        prefs.edit()
            .putString(KEY_API_TOKEN_ENC, encrypted)
            .remove(KEY_API_TOKEN)
            .apply()
        _apiToken.value = validToken
        return true
    }

    fun clearApiToken() {
        setApiToken("")
    }

    fun getSamplingFrequency(): SamplingFrequency {
        return SamplingFrequency.fromId(
            prefs.getString(KEY_SAMPLING_FREQ, SamplingFrequency.ONE_SECOND.id)
        )
    }

    fun setSamplingFrequency(freq: SamplingFrequency) {
        prefs.edit().putString(KEY_SAMPLING_FREQ, freq.id).apply()
        _frequency.value = freq
    }

    fun isAdaptiveBatteryEnabled(): Boolean {
        return prefs.getBoolean(KEY_ADAPTIVE_BATTERY, true)
    }

    fun setAdaptiveBatteryEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ADAPTIVE_BATTERY, enabled).apply()
        _adaptiveBatteryEnabled.value = enabled
    }

    fun isPassiveModeEnabled(): Boolean {
        return prefs.getBoolean(KEY_PASSIVE_MODE, false)
    }

    fun setPassiveModeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PASSIVE_MODE, enabled).apply()
        _passiveModeEnabled.value = enabled
    }

    fun getDailySteps(todayEpochDay: Long = LocalDate.now().toEpochDay()): Long? {
        if (!prefs.contains(KEY_DAILY_STEPS)) return null
        val savedDay = prefs.getLong(KEY_DAILY_STEPS_DAY, -1L)
        if (savedDay != todayEpochDay) return null
        val value = prefs.getLong(KEY_DAILY_STEPS, -1L)
        return value.takeIf { it >= 0L }
    }

    fun setDailySteps(steps: Long, todayEpochDay: Long = LocalDate.now().toEpochDay()) {
        val safe = steps.coerceAtLeast(0L)
        prefs.edit()
            .putLong(KEY_DAILY_STEPS, safe)
            .putLong(KEY_DAILY_STEPS_DAY, todayEpochDay)
            .apply()
        _dailySteps.value = safe
    }

    fun getFavoriteTags(): List<String> {
        val raw = prefs.getString(KEY_FAVORITE_TAGS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val result = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val tag = arr.optString(i).trim()
                if (tag.isNotEmpty() && tag !in result) {
                    result.add(tag.take(48))
                }
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun setFavoriteTags(tags: List<String>) {
        val clean = tags.map { it.trim().take(48) }.filter { it.isNotEmpty() }.distinct().take(30)
        val arr = JSONArray()
        for (tag in clean) arr.put(tag)
        prefs.edit().putString(KEY_FAVORITE_TAGS, arr.toString()).apply()
        _favoriteTags.value = clean
    }

    fun getTodayMoodScore(todayEpochDay: Long = LocalDate.now().toEpochDay()): Int? {
        if (!prefs.contains(KEY_TODAY_MOOD_SCORE)) return null
        val savedDay = prefs.getLong(KEY_TODAY_MOOD_DAY, -1L)
        if (savedDay != todayEpochDay) return null
        val score = prefs.getInt(KEY_TODAY_MOOD_SCORE, -1)
        return score.takeIf { it in 1..5 }
    }

    fun setTodayMoodScore(score: Int, todayEpochDay: Long = LocalDate.now().toEpochDay()) {
        if (score !in 1..5) return
        prefs.edit()
            .putInt(KEY_TODAY_MOOD_SCORE, score)
            .putLong(KEY_TODAY_MOOD_DAY, todayEpochDay)
            .apply()
        _todayMoodScore.value = score
    }

    fun getLastBpm(): Int? {
        if (!prefs.contains(KEY_LAST_BPM)) return null
        val bpm = prefs.getInt(KEY_LAST_BPM, -1)
        return bpm.takeIf { it in 25..250 }
    }

    fun setLastBpm(bpm: Int) {
        if (bpm !in 25..250) return
        prefs.edit().putInt(KEY_LAST_BPM, bpm).apply()
    }

    fun getCompanionSyncedAtMs(): Long {
        return prefs.getLong(KEY_COMPANION_SYNCED_AT, 0L)
    }

    fun setCompanionSyncedAtMs(timestampMs: Long) {
        prefs.edit().putLong(KEY_COMPANION_SYNCED_AT, timestampMs.coerceAtLeast(0L)).apply()
        _companionSyncedAtMs.value = timestampMs.coerceAtLeast(0L)
    }

    companion object {
        private const val PREFS_NAME = "pawsitive_watch_prefs"
        internal const val KEY_SERVER_URL = "server_url"
        internal const val KEY_API_TOKEN = "api_token"
        internal const val KEY_API_TOKEN_ENC = "api_token_enc"
        internal const val KEY_SAMPLING_FREQ = "sampling_freq"
        internal const val KEY_ALLOW_CLEARTEXT_LAN = "allow_cleartext_lan"
        internal const val KEY_ADAPTIVE_BATTERY = "adaptive_battery_enabled"
        internal const val KEY_PASSIVE_MODE = "passive_mode_enabled"
        internal const val KEY_DAILY_STEPS = "daily_steps"
        internal const val KEY_DAILY_STEPS_DAY = "daily_steps_day"
        internal const val KEY_FAVORITE_TAGS = "favorite_tags_json"
        internal const val KEY_TODAY_MOOD_SCORE = "today_mood_score"
        internal const val KEY_TODAY_MOOD_DAY = "today_mood_day"
        internal const val KEY_LAST_BPM = "last_bpm"
        internal const val KEY_COMPANION_SYNCED_AT = "companion_synced_at_ms"
        const val DEFAULT_SERVER_URL = ""

        @Volatile
        private var instance: WatchPreferences? = null

        fun getInstance(context: Context): WatchPreferences {
            return instance ?: synchronized(this) {
                instance ?: WatchPreferences(context.applicationContext).also { instance = it }
            }
        }
    }
}
