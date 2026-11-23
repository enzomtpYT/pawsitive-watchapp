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
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Dual-transport client (OkHttp WebSocket + REST HTTP POST) adhering strictly to the Pawsitive
 * telemetry wire specification:
 * - WebSocket: `ws(s)://<host>/api/v1/data/real_time?access_token=<token>`
 * - HTTP REST: `POST <host>/api/v1/data`
 * - Token Validation: `GET <host>/api/v1/token/validate`
 * - Pairing Handshake: `POST <host>/api/v1/watch/pair/init` & `GET <host>/api/v1/watch/pair/poll/{code}`
 */
class TelemetryNetworkClient(
    private val httpClient: OkHttpClient = defaultOkHttpClient(),
) {

    private val wsLock = Any()
    private var activeWebSocket: WebSocket? = null
    private var activeWsUrl: String? = null
    private var lastConnectAttemptMs: Long = 0L

    @Volatile
    var isWebSocketOpen: Boolean = false
        private set

    @Volatile
    var isWebSocketConnecting: Boolean = false
        private set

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
            if (!forceReconnect && (now - lastConnectAttemptMs) < MIN_RECONNECT_INTERVAL_MS) {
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
            .header("Content-Type", "application/json")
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

    suspend fun validateToken(
        serverBaseUrl: String,
        apiToken: String,
    ): Boolean = withContext(Dispatchers.IO) {
        if (apiToken.isBlank() || serverBaseUrl.isBlank()) return@withContext false
        val endpoint = "${serverBaseUrl.trimEnd('/')}/api/v1/token/validate"
        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $apiToken")
            .get()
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

        fun defaultOkHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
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
            return "$wsBase/api/v1/data/real_time?access_token=$apiToken"
        }

        fun buildWebSocketFrameJson(point: TelemetryPoint): String {
            val dataObj = JSONObject().apply {
                put("heart_rate", point.heartRate)
                if (point.batteryPercent != null) {
                    put("battery", point.batteryPercent)
                }
            }
            val root = JSONObject().apply {
                put("type", "heart_rate")
                put("data", dataObj)
                put("measured_at", Instant.ofEpochMilli(point.measuredAtMs).toString())
            }
            return root.toString()
        }

        fun buildRestPayloadJson(point: TelemetryPoint): String {
            val dataObj = JSONObject().apply {
                put("heart_rate", point.heartRate)
                if (point.batteryPercent != null) {
                    put("battery_level", JSONObject().put("percent", point.batteryPercent))
                }
            }
            val root = JSONObject().apply {
                put("measured_at", point.measuredAtMs)
                put("data", dataObj)
            }
            return root.toString()
        }
    }
}
