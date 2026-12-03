package party.enzomtp.pawsitive.watch.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import party.enzomtp.pawsitive.watch.model.HrvCalculator
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import java.time.Instant
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Classified result for REST telemetry ingestion (`POST /api/v1/data`).
 */
sealed class TelemetrySendResult {
    data object Success : TelemetrySendResult()
    data class AuthError(val statusCode: Int, val message: String = "") : TelemetrySendResult()
    data class TransientError(val statusCode: Int? = null, val message: String = "") : TelemetrySendResult()
}

/**
 * Classified result for batched REST telemetry ingestion (`POST /api/v1/data/batch`).
 */
sealed class TelemetryBatchSendResult {
    data class Success(val accepted: Int, val rejected: Int = 0) : TelemetryBatchSendResult()
    data object EndpointNotFound : TelemetryBatchSendResult()
    data class AuthError(val statusCode: Int, val message: String = "") : TelemetryBatchSendResult()
    data class TransientError(val statusCode: Int? = null, val message: String = "") : TelemetryBatchSendResult()
}

enum class CompatibilityStatus {
    CHECKING,
    OFFLINE,
    COMPATIBLE,
    UPDATE_REQUIRED,
}

data class CompatibilityUiState(
    val status: CompatibilityStatus,
    val label: String,
)

/**
 * Lifecycle events for the live WebSocket telemetry stream.
 */
sealed class WebSocketEvent {
    data object Connected : WebSocketEvent()
    data class Disconnected(val code: Int? = null, val reason: String = "") : WebSocketEvent()
    data class AuthFailed(val code: Int, val reason: String = "") : WebSocketEvent()
}

/**
 * Dual-transport client (OkHttp WebSocket + REST HTTP POST) adhering strictly to the Pawsitive
 * telemetry wire specification:
 * - WebSocket: `ws(s)://<host>/api/v1/data/real_time` (authenticated via `Authorization: Bearer`)
 * - HTTP REST: `POST <host>/api/v1/data`
 * - RFC 8628 Pairing: `POST <host>/api/v1/watch/pair/init` & `POST <host>/api/v1/watch/pair/poll`
 * - Health Handshake: `GET <host>/health`
 * - Token Revocation: `POST <host>/oauth2/revoke`
 */
class TelemetryNetworkClient(
    private val httpClient: OkHttpClient = sharedOkHttpClient,
) {

    private val wsLock = Any()
    private var activeWebSocket: WebSocket? = null
    private var activeWsUrl: String? = null
    private var lastConnectAttemptMs: Long = 0L
    private var consecutiveFailures: Int = 0
    private var authBlocked: Boolean = false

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
            authBlocked = false
        }
    }

    fun connectWebSocket(
        serverBaseUrl: String,
        apiToken: String,
        allowCleartextLan: Boolean = false,
        forceReconnect: Boolean = false,
        onEvent: (WebSocketEvent) -> Unit = {},
    ) {
        val validToken = validateToken(apiToken) ?: return
        val wsUrl = buildWebSocketUrl(serverBaseUrl, allowCleartextLan = allowCleartextLan) ?: return

        synchronized(wsLock) {
            if (authBlocked && !forceReconnect) {
                return
            }
            if (!forceReconnect && activeWsUrl == wsUrl && activeWebSocket != null && (isWebSocketOpen || isWebSocketConnecting)) {
                return
            }
            val now = System.currentTimeMillis()
            val backoffMs = computeBackoffMs(consecutiveFailures)
            if (!forceReconnect && (now - lastConnectAttemptMs) < backoffMs) {
                return
            }
            lastConnectAttemptMs = now
            if (forceReconnect) {
                authBlocked = false
            }
            closeActiveSocketLocked()

            val request = try {
                Request.Builder()
                    .url(wsUrl)
                    .header("Authorization", "Bearer $validToken")
                    .build()
            } catch (_: Exception) {
                return
            }

            activeWsUrl = wsUrl
            isWebSocketConnecting = true
            isWebSocketOpen = false
            activeWebSocket = try {
                httpClient.newWebSocket(
                    request,
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            val isCurrent = synchronized(wsLock) {
                                if (webSocket !== activeWebSocket) return
                                isWebSocketConnecting = false
                                isWebSocketOpen = true
                                consecutiveFailures = 0
                                authBlocked = false
                                true
                            }
                            if (isCurrent) {
                                onEvent(WebSocketEvent.Connected)
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            try {
                                webSocket.close(code, reason)
                            } catch (_: Exception) {
                            }
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            val isAuthClose = isAuthFailureWsCode(code)
                            val isCurrent = synchronized(wsLock) {
                                if (webSocket !== activeWebSocket) return
                                isWebSocketConnecting = false
                                isWebSocketOpen = false
                                activeWebSocket = null
                                if (isAuthClose) {
                                    authBlocked = true
                                }
                                true
                            }
                            if (isCurrent) {
                                if (isAuthClose) {
                                    onEvent(WebSocketEvent.AuthFailed(code, reason))
                                } else {
                                    onEvent(WebSocketEvent.Disconnected(code, reason))
                                }
                            }
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            val httpCode = response?.code
                            val isAuthError = httpCode == 401 || httpCode == 403
                            val isCurrent = synchronized(wsLock) {
                                if (webSocket !== activeWebSocket) return
                                isWebSocketConnecting = false
                                isWebSocketOpen = false
                                activeWebSocket = null
                                if (isAuthError) {
                                    authBlocked = true
                                } else {
                                    consecutiveFailures = min(consecutiveFailures + 1, 6)
                                }
                                true
                            }
                            if (isCurrent) {
                                if (isAuthError) {
                                    onEvent(WebSocketEvent.AuthFailed(httpCode!!, response.message))
                                } else {
                                    onEvent(WebSocketEvent.Disconnected(httpCode, t.message ?: ""))
                                }
                            }
                        }
                    }
                )
            } catch (_: Exception) {
                activeWsUrl = null
                isWebSocketConnecting = false
                isWebSocketOpen = false
                null
            }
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
        allowCleartextLan: Boolean = false,
    ): TelemetrySendResult = withContext(Dispatchers.IO) {
        val validUrl = validateServerUrl(serverBaseUrl, allowCleartextLan = allowCleartextLan)
            ?: return@withContext TelemetrySendResult.TransientError(message = "Invalid server URL")
        val validToken = validateToken(apiToken)
            ?: return@withContext TelemetrySendResult.AuthError(401, "Invalid API token")

        val endpoint = "$validUrl/api/v1/data"
        val bodyJson = buildRestPayloadJson(point)
        val request = try {
            Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $validToken")
                .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: Exception) {
            return@withContext TelemetrySendResult.TransientError(message = e.message ?: "Invalid request")
        }

        try {
            httpClient.newCall(request).execute().use { response ->
                classifyHttpStatus(response.code, response.message)
            }
        } catch (e: Exception) {
            TelemetrySendResult.TransientError(message = e.message ?: "Network error")
        }
    }

    suspend fun postRestTelemetryBatch(
        serverBaseUrl: String,
        apiToken: String,
        points: List<TelemetryPoint>,
        allowCleartextLan: Boolean = false,
    ): TelemetryBatchSendResult = withContext(Dispatchers.IO) {
        if (points.isEmpty()) {
            return@withContext TelemetryBatchSendResult.Success(accepted = 0, rejected = 0)
        }
        val validUrl = validateServerUrl(serverBaseUrl, allowCleartextLan = allowCleartextLan)
            ?: return@withContext TelemetryBatchSendResult.TransientError(message = "Invalid server URL")
        val validToken = validateToken(apiToken)
            ?: return@withContext TelemetryBatchSendResult.AuthError(401, "Invalid API token")

        val endpoint = "$validUrl/api/v1/data/batch"
        val bodyJson = buildBatchPayloadJson(points)
        val request = try {
            Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $validToken")
                .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: Exception) {
            return@withContext TelemetryBatchSendResult.TransientError(message = e.message ?: "Invalid request")
        }

        try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string()
                classifyBatchHttpStatus(
                    statusCode = response.code,
                    rawBody = rawBody,
                    message = response.message,
                    requestedCount = points.size,
                )
            }
        } catch (e: Exception) {
            TelemetryBatchSendResult.TransientError(message = e.message ?: "Network error")
        }
    }

    data class PairingInitResult(
        val code: String,
        val deviceSecret: String,
        val expiresInSec: Int = 600,
    )

    suspend fun requestPairingCode(
        serverBaseUrl: String,
        allowCleartextLan: Boolean = false,
    ): PairingInitResult? = withContext(Dispatchers.IO) {
        val validUrl = validateServerUrl(serverBaseUrl, allowCleartextLan = allowCleartextLan)
            ?: return@withContext null
        val endpoint = "$validUrl/api/v1/watch/pair/init"
        val request = try {
            Request.Builder()
                .url(endpoint)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (_: Exception) {
            return@withContext null
        }

        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val raw = response.body?.string() ?: return@withContext null
                parsePairingInitResponse(raw)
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
        val authRejected: Boolean = false,
        val rateLimited: Boolean = false,
    )

    suspend fun pollPairingCode(
        serverBaseUrl: String,
        code: String,
        deviceSecret: String,
        allowCleartextLan: Boolean = false,
    ): PairingPollResult = withContext(Dispatchers.IO) {
        val validUrl = validateServerUrl(serverBaseUrl, allowCleartextLan = allowCleartextLan)
            ?: return@withContext PairingPollResult(approved = false, expired = true)
        val cleanCode = code.trim()
        val cleanSecret = deviceSecret.trim()
        if (!isValidPairingCode(cleanCode) || cleanSecret.isEmpty()) {
            return@withContext PairingPollResult(approved = false, expired = true)
        }

        val endpoint = "$validUrl/api/v1/watch/pair/poll"
        val payload = JSONObject()
            .put("code", cleanCode)
            .put("device_secret", cleanSecret)
            .toString()

        val request = try {
            Request.Builder()
                .url(endpoint)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (_: Exception) {
            return@withContext PairingPollResult(approved = false)
        }

        try {
            httpClient.newCall(request).execute().use { response ->
                val raw = response.body?.string()
                parsePairingPollResponse(
                    statusCode = response.code,
                    rawJson = raw,
                    requestBaseUrl = validUrl,
                    allowCleartextLan = allowCleartextLan,
                )
            }
        } catch (_: Exception) {
            PairingPollResult(approved = false)
        }
    }

    data class HealthCheckResult(
        val reachable: Boolean,
        val compatible: Boolean,
        val serverVersion: String? = null,
        val protocolVersion: Int? = null,
        val minClientVersion: String? = null,
        val status: String? = null,
    )

    suspend fun checkServerHealth(
        serverBaseUrl: String,
        clientVersion: String,
        clientProtocolVersion: Int = SUPPORTED_PROTOCOL_VERSION,
        allowCleartextLan: Boolean = false,
    ): HealthCheckResult = withContext(Dispatchers.IO) {
        val validUrl = validateServerUrl(serverBaseUrl, allowCleartextLan = allowCleartextLan)
            ?: return@withContext HealthCheckResult(reachable = false, compatible = false)
        val endpoint = "$validUrl/health"
        val request = try {
            Request.Builder()
                .url(endpoint)
                .get()
                .build()
        } catch (_: Exception) {
            return@withContext HealthCheckResult(reachable = false, compatible = false)
        }

        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext HealthCheckResult(reachable = false, compatible = false)
                }
                val raw = response.body?.string()
                    ?: return@withContext HealthCheckResult(reachable = false, compatible = false)
                parseHealthResponse(raw, clientVersion, clientProtocolVersion)
            }
        } catch (_: Exception) {
            HealthCheckResult(reachable = false, compatible = false)
        }
    }

    suspend fun revokeToken(
        serverBaseUrl: String,
        apiToken: String,
        allowCleartextLan: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        val validUrl = validateServerUrl(serverBaseUrl, allowCleartextLan = allowCleartextLan)
            ?: return@withContext false
        val validToken = validateToken(apiToken) ?: return@withContext false
        val endpoint = "$validUrl/oauth2/revoke"
        val body = JSONObject().put("token", validToken).toString()
        val request = try {
            Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $validToken")
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (_: Exception) {
            return@withContext false
        }

        try {
            httpClient.newCall(request).execute().use { response ->
                response.isSuccessful
            }
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        const val SUPPORTED_PROTOCOL_VERSION = 1
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MIN_RECONNECT_INTERVAL_MS = 3_000L
        private const val MAX_RECONNECT_INTERVAL_MS = 60_000L
        private val PAIRING_CODE_REGEX = Regex("^\\d{6}$")
        private val IPV4_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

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

        fun isValidPairingCode(code: String): Boolean = PAIRING_CODE_REGEX.matches(code.trim())

        fun isAuthFailureWsCode(code: Int): Boolean = code == 1008 || code == 4401 || code == 4403

        fun classifyHttpStatus(statusCode: Int, message: String = ""): TelemetrySendResult {
            return when (statusCode) {
                in 200..299 -> TelemetrySendResult.Success
                401, 403 -> TelemetrySendResult.AuthError(statusCode, message)
                else -> TelemetrySendResult.TransientError(statusCode, message)
            }
        }

        fun classifyBatchHttpStatus(
            statusCode: Int,
            rawBody: String?,
            message: String = "",
            requestedCount: Int = 0,
        ): TelemetryBatchSendResult {
            return when (statusCode) {
                in 200..299 -> {
                    val parsed = try {
                        if (!rawBody.isNullOrBlank()) JSONObject(rawBody) else null
                    } catch (_: Exception) {
                        null
                    }
                    val accepted = parsed?.optInt("accepted", requestedCount) ?: requestedCount
                    val rejected = parsed?.optInt("rejected", 0) ?: 0
                    TelemetryBatchSendResult.Success(accepted = accepted, rejected = rejected)
                }
                404, 405 -> TelemetryBatchSendResult.EndpointNotFound
                401, 403 -> TelemetryBatchSendResult.AuthError(statusCode, message)
                else -> TelemetryBatchSendResult.TransientError(statusCode, message)
            }
        }

        fun resolveCompatibilityUiState(
            health: HealthCheckResult?,
            serverUrl: String,
            clientVersion: String,
        ): CompatibilityUiState {
            if (serverUrl.isBlank()) {
                return CompatibilityUiState(
                    status = CompatibilityStatus.OFFLINE,
                    label = "v$clientVersion · Offline",
                )
            }
            if (health == null) {
                return CompatibilityUiState(
                    status = CompatibilityStatus.CHECKING,
                    label = "Checking server...",
                )
            }
            if (!health.reachable) {
                return CompatibilityUiState(
                    status = CompatibilityStatus.OFFLINE,
                    label = "v$clientVersion · Offline",
                )
            }
            if (health.compatible) {
                val srv = health.serverVersion?.let { " / srv v$it" } ?: ""
                return CompatibilityUiState(
                    status = CompatibilityStatus.COMPATIBLE,
                    label = "v$clientVersion$srv · Compatible",
                )
            }
            val minVer = health.minClientVersion ?: "newer"
            return CompatibilityUiState(
                status = CompatibilityStatus.UPDATE_REQUIRED,
                label = "Update required (min v$minVer)",
            )
        }

        /**
         * Validates that a token has no whitespace, CR/LF, or control characters that would throw
         * `IllegalArgumentException` in OkHttp header construction.
         */
        fun validateToken(token: String): String? {
            val clean = token.trim()
            if (clean.isEmpty()) return null
            for (ch in clean) {
                val code = ch.code
                if (code <= 0x20 || code >= 0x7F) {
                    return null
                }
            }
            return clean
        }

        fun isPrivateOrLocalHost(host: String): Boolean {
            val lower = host.trim().trim('[', ']').lowercase(Locale.US)
            if (lower.isEmpty()) return false
            if (lower == "localhost" || lower == "127.0.0.1" || lower == "::1" || lower == "10.0.2.2") {
                return true
            }
            if (lower.endsWith(".local") || lower.endsWith(".lan") || lower.endsWith(".home.arpa")) {
                return true
            }
            val match = IPV4_REGEX.matchEntire(lower) ?: return false
            val o1 = match.groupValues[1].toIntOrNull() ?: return false
            val o2 = match.groupValues[2].toIntOrNull() ?: return false
            val o3 = match.groupValues[3].toIntOrNull() ?: return false
            val o4 = match.groupValues[4].toIntOrNull() ?: return false
            if (o1 !in 0..255 || o2 !in 0..255 || o3 !in 0..255 || o4 !in 0..255) return false
            return when {
                o1 == 10 -> true
                o1 == 127 -> true
                o1 == 192 && o2 == 168 -> true
                o1 == 172 && o2 in 16..31 -> true
                else -> false
            }
        }

        /**
         * Validates and normalizes a server URL via OkHttp's `toHttpUrlOrNull()`.
         * Enforces `https://` by default; allows `http://` ONLY when `allowCleartextLan == true`
         * and the host is loopback or a private RFC1918/LAN hostname.
         */
        fun validateServerUrl(
            serverBaseUrl: String,
            allowCleartextLan: Boolean = false,
        ): String? {
            val raw = serverBaseUrl.trim()
            if (raw.isEmpty()) return null
            for (ch in raw) {
                val code = ch.code
                if (code <= 0x20 || code >= 0x7F) return null
            }
            val parsed = raw.toHttpUrlOrNull() ?: return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
            if (parsed.query != null || parsed.fragment != null) return null
            if (parsed.scheme == "http") {
                if (!allowCleartextLan || !isPrivateOrLocalHost(parsed.host)) {
                    return null
                }
            } else if (parsed.scheme != "https") {
                return null
            }
            return parsed.toString().trimEnd('/')
        }

        /**
         * Builds the WebSocket endpoint URL WITHOUT placing the API token in the query string.
         * Authentication is transmitted exclusively via the `Authorization: Bearer` handshake header.
         */
        fun buildWebSocketUrl(
            serverBaseUrl: String,
            allowCleartextLan: Boolean = false,
        ): String? {
            val validHttp = validateServerUrl(serverBaseUrl, allowCleartextLan = allowCleartextLan)
                ?: return null
            val wsBase = when {
                validHttp.startsWith("https://", ignoreCase = true) ->
                    "wss://" + validHttp.substring("https://".length)
                validHttp.startsWith("http://", ignoreCase = true) ->
                    "ws://" + validHttp.substring("http://".length)
                else -> return null
            }
            return "$wsBase/api/v1/data/real_time"
        }

        fun parsePairingInitResponse(rawJson: String): PairingInitResult? {
            return try {
                val obj = JSONObject(rawJson)
                val code = obj.optString("code").trim()
                val secret = obj.optString("device_secret").trim()
                val expiresIn = obj.optInt("expires_in", 600).coerceAtLeast(30)
                if (!isValidPairingCode(code) || secret.isEmpty()) {
                    null
                } else {
                    PairingInitResult(
                        code = code,
                        deviceSecret = secret,
                        expiresInSec = expiresIn,
                    )
                }
            } catch (_: Exception) {
                null
            }
        }

        fun parsePairingPollResponse(
            statusCode: Int,
            rawJson: String?,
            requestBaseUrl: String,
            allowCleartextLan: Boolean = false,
        ): PairingPollResult {
            if (statusCode == 404 || statusCode == 410) {
                return PairingPollResult(approved = false, expired = true)
            }
            if (statusCode == 403) {
                return PairingPollResult(approved = false, authRejected = true)
            }
            if (statusCode == 429) {
                return PairingPollResult(approved = false, rateLimited = true)
            }
            if (statusCode !in 200..299 || rawJson.isNullOrBlank()) {
                return PairingPollResult(approved = false)
            }
            return try {
                val obj = JSONObject(rawJson)
                val status = obj.optString("status")
                if (status == "approved") {
                    val rawToken = obj.optString("access_token")
                    val token = validateToken(rawToken)
                    val returnedUrl = obj.optString("server_url").takeIf { it.isNotBlank() }
                    val requestWasHttps = requestBaseUrl.startsWith("https://", ignoreCase = true)
                    val safeServerUrl = returnedUrl?.let { candidate ->
                        // Never allow server response to downgrade an HTTPS pairing session to HTTP
                        val allowHttp = allowCleartextLan && !requestWasHttps
                        validateServerUrl(candidate, allowCleartextLan = allowHttp)
                    }
                    PairingPollResult(
                        approved = token != null,
                        accessToken = token,
                        serverUrl = safeServerUrl,
                    )
                } else {
                    PairingPollResult(approved = false)
                }
            } catch (_: Exception) {
                PairingPollResult(approved = false)
            }
        }

        fun parseHealthResponse(
            rawJson: String,
            clientVersion: String,
            clientProtocolVersion: Int = SUPPORTED_PROTOCOL_VERSION,
        ): HealthCheckResult {
            return try {
                val obj = JSONObject(rawJson)
                val version = obj.optString("version").takeIf { it.isNotBlank() }
                val protocol = if (obj.has("protocol_version") && !obj.isNull("protocol_version")) {
                    obj.optInt("protocol_version", -1).takeIf { it > 0 }
                } else {
                    null
                }
                val minClient = obj.optString("min_client_version").takeIf { it.isNotBlank() }
                val status = obj.optString("status").takeIf { it.isNotBlank() }
                val protocolOk = protocol == null || protocol == clientProtocolVersion
                val versionOk = minClient == null || isVersionAtLeast(clientVersion, minClient)
                HealthCheckResult(
                    reachable = true,
                    compatible = protocolOk && versionOk,
                    serverVersion = version,
                    protocolVersion = protocol,
                    minClientVersion = minClient,
                    status = status,
                )
            } catch (_: Exception) {
                HealthCheckResult(reachable = false, compatible = false)
            }
        }

        /**
         * Semver comparison (`major.minor.patch`, stripping any `-pre` or `+build` suffix).
         */
        fun isVersionAtLeast(current: String, minimum: String): Boolean {
            val cur = parseSemverParts(current) ?: return false
            val min = parseSemverParts(minimum) ?: return true
            for (i in 0 until 3) {
                if (cur[i] != min[i]) {
                    return cur[i] > min[i]
                }
            }
            return true
        }

        private fun parseSemverParts(version: String): IntArray? {
            val core = version.trim().removePrefix("v").substringBefore('-').substringBefore('+')
            if (core.isEmpty()) return null
            val parts = core.split('.')
            if (parts.isEmpty()) return null
            val out = IntArray(3)
            for (i in 0 until min(parts.size, 3)) {
                out[i] = parts[i].toIntOrNull() ?: return null
            }
            return out
        }

        private fun appendOptionalHrvFields(sb: StringBuilder, point: TelemetryPoint) {
            val validRr = point.rrIntervalsMs?.let { HrvCalculator.filterValidIntervals(it) }
            if (!validRr.isNullOrEmpty()) {
                sb.append(",\"rr_intervals_ms\":[")
                for (j in validRr.indices) {
                    if (j > 0) sb.append(',')
                    sb.append(validRr[j])
                }
                sb.append(']')
            }
            val safeRmssd = HrvCalculator.sanitizeRmssdForWire(point.hrvRmssd)
            if (safeRmssd != null) {
                sb.append(",\"hrv_rmssd\":")
                sb.append(safeRmssd)
            }
        }

        fun buildWebSocketFrameJson(point: TelemetryPoint): String {
            val sb = StringBuilder(144)
            sb.append("{\"type\":\"heart_rate\",\"data\":{\"heart_rate\":")
            sb.append(point.heartRate)
            if (point.batteryPercent != null) {
                sb.append(",\"battery\":")
                sb.append(point.batteryPercent)
            }
            appendOptionalHrvFields(sb, point)
            sb.append("},\"measured_at\":\"")
            sb.append(Instant.ofEpochMilli(point.measuredAtMs).toString())
            sb.append("\"}")
            return sb.toString()
        }

        fun buildRestPayloadJson(point: TelemetryPoint): String {
            val sb = StringBuilder(144)
            sb.append("{\"measured_at\":")
            sb.append(point.measuredAtMs)
            sb.append(",\"data\":{\"heart_rate\":")
            sb.append(point.heartRate)
            if (point.batteryPercent != null) {
                sb.append(",\"battery_level\":{\"percent\":")
                sb.append(point.batteryPercent)
                sb.append('}')
            }
            appendOptionalHrvFields(sb, point)
            sb.append("}}")
            return sb.toString()
        }

        /**
         * Builds the `POST /api/v1/data/batch` JSON payload matching Backend Sprint 2/4 contract:
         * `{"samples":[{"measured_at":<epoch_ms>,"data":{"heart_rate":78,"battery":85,"rr_intervals_ms":[...],"hrv_rmssd":42.5}},...]}`
         */
        fun buildBatchPayloadJson(points: List<TelemetryPoint>): String {
            val sb = StringBuilder(points.size * 96 + 16)
            sb.append("{\"samples\":[")
            for (i in points.indices) {
                if (i > 0) sb.append(',')
                val pt = points[i]
                sb.append("{\"measured_at\":")
                sb.append(pt.measuredAtMs)
                sb.append(",\"data\":{\"heart_rate\":")
                sb.append(pt.heartRate)
                if (pt.batteryPercent != null) {
                    sb.append(",\"battery\":")
                    sb.append(pt.batteryPercent)
                }
                appendOptionalHrvFields(sb, pt)
                sb.append("}}")
            }
            sb.append("]}")
            return sb.toString()
        }
    }
}
