package party.enzomtp.pawsitive.watch.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Dual-transport client (OkHttp WebSocket + REST HTTP POST) adhering strictly to the Pawsitive
 * telemetry wire specification:
 * - WebSocket: `ws(s)://<host>/api/v1/data/real_time?access_token=<token>`
 * - HTTP REST: `POST <host>/api/v1/data`
 * - Pairing Handshake: `POST <host>/api/v1/watch/pair/init` & `GET <host>/api/v1/watch/pair/poll/{code}`
 */
class TelemetryNetworkClient(
    private val httpClient: OkHttpClient = sharedOkHttpClient,
) {

    private val wsLock = Any()
    private var activeWebSocket: WebSocket? = null
    private var activeWsUrl: String? = null
    private var lastConnectAttemptMs: Long = 0L
    private var consecutiveFailures: Int = 0

    @Volatile
    var isWebSocketOpen: Boolean = false
        private set

    @Volatile
    var isWebSocketConnecting: Boolean = false
        private set

    fun resetBackoff() {
        synchronized(wsLock) {
            consecutiveFailures = 0
            lastConnectAttemptMs = 0L
        }
    }

    fun connectWebSocket(
        serverBaseUrl: String,
        apiToken: String,
        forceReconnect: Boolean = false,
        onStateChanged: (Boolean) -> Unit = {},
    ) {
        if (apiToken.isBlank() || serverBaseUrl.isBlank()) return
        val wsUrl = buildWebSocketUrl(serverBaseUrl, apiToken)
        synchronized(wsLock) {
            if (!forceReconnect && activeWsUrl == wsUrl && activeWebSocket != null && (isWebSocketOpen || isWebSocketConnecting)) {
                return
            }
            val now = System.currentTimeMillis()
            val backoffMs = computeBackoffMs(consecutiveFailures)
            if (!forceReconnect && (now - lastConnectAttemptMs) < backoffMs) {
                return
            }
            lastConnectAttemptMs = now
            closeActiveSocketLocked()

            val request = Request.Builder()
                .url(wsUrl)
                .header("Authorization", "Bearer $apiToken")
                .build()

            activeWsUrl = wsUrl
            isWebSocketConnecting = true
            isWebSocketOpen = false
            activeWebSocket = httpClient.newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val isCurrent = synchronized(wsLock) {
                            if (webSocket !== activeWebSocket) return
                            isWebSocketConnecting = false
                            isWebSocketOpen = true
                            consecutiveFailures = 0
                            true
                        }
                        if (isCurrent) {
                            onStateChanged(true)
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        val isCurrent = synchronized(wsLock) {
                            if (webSocket !== activeWebSocket) return
                            isWebSocketConnecting = false
                            isWebSocketOpen = false
                            activeWebSocket = null
                            true
                        }
                        if (isCurrent) {
                            onStateChanged(false)
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val isCurrent = synchronized(wsLock) {
                            if (webSocket !== activeWebSocket) return
                            isWebSocketConnecting = false
                            isWebSocketOpen = false
                            activeWebSocket = null
                            consecutiveFailures = min(consecutiveFailures + 1, 6)
                            true
                        }
                        if (isCurrent) {
                            onStateChanged(false)
                        }
                    }
                }
            )
        }
    }

    fun disconnectWebSocket() {
        synchronized(wsLock) {
            closeActiveSocketLocked()
            consecutiveFailures = 0
        }
    }

    private fun closeActiveSocketLocked() {
        val oldSocket = activeWebSocket
        activeWebSocket = null
        activeWsUrl = null
        isWebSocketOpen = false
        isWebSocketConnecting = false
        if (oldSocket != null) {
            try {
                oldSocket.close(1000, "Client closing")
            } catch (_: Exception) {
            }
        }
    }

    fun sendWebSocketFrame(point: TelemetryPoint): Boolean {
        val ws = synchronized(wsLock) {
            if (!isWebSocketOpen) return false
            activeWebSocket
        } ?: return false
        val json = buildWebSocketFrameJson(point)
        return try {
            ws.send(json)
        } catch (_: Exception) {
            synchronized(wsLock) {
                if (activeWebSocket === ws) {
                    isWebSocketOpen = false
                    isWebSocketConnecting = false
                }
            }
            false
        }
    }

    suspend fun postRestTelemetry(
        serverBaseUrl: String,
        apiToken: String,
        point: TelemetryPoint,
    ): Boolean = withContext(Dispatchers.IO) {
        if (apiToken.isBlank() || serverBaseUrl.isBlank()) return@withContext false
        val endpoint = "${serverBaseUrl.trimEnd('/')}/api/v1/data"
        val bodyJson = buildRestPayloadJson(point)
        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $apiToken")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                response.isSuccessful
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun requestPairingCode(serverBaseUrl: String): String? = withContext(Dispatchers.IO) {
        if (serverBaseUrl.isBlank()) return@withContext null
        val endpoint = "${serverBaseUrl.trimEnd('/')}/api/v1/watch/pair/init"
        val request = Request.Builder()
            .url(endpoint)
            .post("{}".toRequestBody(JSON_MEDIA_TYPE))
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val raw = response.body?.string() ?: return@withContext null
                val obj = JSONObject(raw)
                obj.optString("code").takeIf { it.length == 6 }
            }
        } catch (_: Exception) {
            null
        }
    }

    data class PairingPollResult(
        val approved: Boolean,
        val accessToken: String? = null,
        val serverUrl: String? = null,
        val expired: Boolean = false,
    )

    suspend fun pollPairingCode(
        serverBaseUrl: String,
        code: String,
    ): PairingPollResult = withContext(Dispatchers.IO) {
        if (serverBaseUrl.isBlank() || code.isBlank()) {
            return@withContext PairingPollResult(approved = false, expired = true)
        }
        val endpoint = "${serverBaseUrl.trimEnd('/')}/api/v1/watch/pair/poll/${code.trim()}"
        val request = Request.Builder()
            .url(endpoint)
            .get()
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return@withContext PairingPollResult(approved = false, expired = true)
                }
                if (!response.isSuccessful) {
                    return@withContext PairingPollResult(approved = false)
                }
                val raw = response.body?.string() ?: return@withContext PairingPollResult(approved = false)
                val obj = JSONObject(raw)
                val status = obj.optString("status")
                if (status == "approved") {
                    val token = obj.optString("access_token").takeIf { it.isNotBlank() }
                    val srv = obj.optString("server_url").takeIf { it.isNotBlank() }
                    return@withContext PairingPollResult(
                        approved = token != null,
                        accessToken = token,
                        serverUrl = srv,
                    )
                }
                PairingPollResult(approved = false)
            }
        } catch (_: Exception) {
            PairingPollResult(approved = false)
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MIN_RECONNECT_INTERVAL_MS = 3_000L
        private const val MAX_RECONNECT_INTERVAL_MS = 60_000L

        /** Application-wide OkHttpClient shared across Activity and Foreground Service. */
        val sharedOkHttpClient: OkHttpClient by lazy { defaultOkHttpClient() }

        fun computeBackoffMs(failures: Int): Long {
            if (failures <= 0) return MIN_RECONNECT_INTERVAL_MS
            val shifted = MIN_RECONNECT_INTERVAL_MS shl min(failures, 5)
            return min(shifted, MAX_RECONNECT_INTERVAL_MS)
        }

        fun defaultOkHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .pingInterval(45, TimeUnit.SECONDS)
                .build()
        }

        fun buildWebSocketUrl(serverBaseUrl: String, apiToken: String): String {
            val clean = serverBaseUrl.trim().trimEnd('/')
            val wsBase = when {
                clean.startsWith("https://", ignoreCase = true) ->
                    "wss://" + clean.substring("https://".length)
                clean.startsWith("http://", ignoreCase = true) ->
                    "ws://" + clean.substring("http://".length)
                clean.startsWith("wss://", ignoreCase = true) || clean.startsWith("ws://", ignoreCase = true) ->
                    clean
                else -> "wss://$clean"
            }
            val encodedToken = URLEncoder.encode(apiToken.trim(), StandardCharsets.UTF_8.name())
            return "$wsBase/api/v1/data/real_time?access_token=$encodedToken"
        }

        fun buildWebSocketFrameJson(point: TelemetryPoint): String {
            val sb = StringBuilder(96)
            sb.append("{\"type\":\"heart_rate\",\"data\":{\"heart_rate\":")
            sb.append(point.heartRate)
            if (point.batteryPercent != null) {
                sb.append(",\"battery\":")
                sb.append(point.batteryPercent)
            }
            sb.append("},\"measured_at\":\"")
            sb.append(Instant.ofEpochMilli(point.measuredAtMs).toString())
            sb.append("\"}")
            return sb.toString()
        }

        fun buildRestPayloadJson(point: TelemetryPoint): String {
            val sb = StringBuilder(96)
            sb.append("{\"measured_at\":")
            sb.append(point.measuredAtMs)
            sb.append(",\"data\":{\"heart_rate\":")
            sb.append(point.heartRate)
            if (point.batteryPercent != null) {
                sb.append(",\"battery_level\":{\"percent\":")
                sb.append(point.batteryPercent)
                sb.append('}')
            }
            sb.append("}}")
            return sb.toString()
        }
    }
}
