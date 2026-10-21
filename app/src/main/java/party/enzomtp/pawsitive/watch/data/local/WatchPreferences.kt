package party.enzomtp.pawsitive.watch.data.local

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import party.enzomtp.pawsitive.watch.model.SamplingFrequency

/**
 * Persists server URL, scoped personal access token (`paw_pat_...`), and selected sampling cadence.
 */
class WatchPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _serverUrl = MutableStateFlow(getServerUrl())
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _apiToken = MutableStateFlow(getApiToken())
    val apiToken: StateFlow<String> = _apiToken.asStateFlow()

    private val _frequency = MutableStateFlow(getSamplingFrequency())
    val frequency: StateFlow<SamplingFrequency> = _frequency.asStateFlow()

    fun getServerUrl(): String {
        return prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL)?.trim()?.trimEnd('/')
            ?: DEFAULT_SERVER_URL
    }

    fun setServerUrl(url: String) {
        val clean = url.trim().trimEnd('/')
        prefs.edit().putString(KEY_SERVER_URL, clean).apply()
        _serverUrl.value = clean
    }

    fun getApiToken(): String {
        return prefs.getString(KEY_API_TOKEN, "")?.trim() ?: ""
    }

    fun setApiToken(token: String) {
        val clean = token.trim()
        prefs.edit().putString(KEY_API_TOKEN, clean).apply()
        _apiToken.value = clean
    }

    fun getSamplingFrequency(): SamplingFrequency {
        return SamplingFrequency.fromId(prefs.getString(KEY_SAMPLING_FREQ, SamplingFrequency.ONE_SECOND.id))
    }

    fun setSamplingFrequency(freq: SamplingFrequency) {
        prefs.edit().putString(KEY_SAMPLING_FREQ, freq.id).apply()
        _frequency.value = freq
    }

    companion object {
        private const val PREFS_NAME = "pawsitive_watch_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_API_TOKEN = "api_token"
        private const val KEY_SAMPLING_FREQ = "sampling_freq"
        const val DEFAULT_SERVER_URL = "https://pawsitive.enzomtp.party"
    }
}
