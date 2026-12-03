package party.enzomtp.pawsitive.watch

import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import party.enzomtp.pawsitive.watch.data.remote.TelemetryNetworkClient
import party.enzomtp.pawsitive.watch.data.remote.TelemetrySendResult
import party.enzomtp.pawsitive.watch.model.SamplingFrequency
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import party.enzomtp.pawsitive.watch.service.HealthTelemetryForegroundService
import java.io.IOException

class TelemetryProtocolAndRateTest {

    private fun mockHttpClient(handler: (Interceptor.Chain) -> Response): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor { chain -> handler(chain) }
            .build()
    }

    private fun jsonResponse(
        chain: Interceptor.Chain,
        code: Int,
        body: String = "{}",
        message: String = "OK",
    ): Response {
        return Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(message)
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()
    }

    @Test
    fun `sampling frequencies resolve by id and transport type`() {
        assertEquals(SamplingFrequency.REALTIME, SamplingFrequency.fromId("realtime"))
        assertTrue(SamplingFrequency.REALTIME.useWebSocket)

        assertEquals(SamplingFrequency.ONE_SECOND, SamplingFrequency.fromId("1s"))
        assertTrue(SamplingFrequency.ONE_SECOND.useWebSocket)

        assertEquals(SamplingFrequency.FIVE_SECONDS, SamplingFrequency.fromId("5s"))
        assertFalse(SamplingFrequency.FIVE_SECONDS.useWebSocket)

        assertEquals(SamplingFrequency.TEN_SECONDS, SamplingFrequency.fromId("10s"))
        assertFalse(SamplingFrequency.TEN_SECONDS.useWebSocket)

        assertEquals(SamplingFrequency.ONE_SECOND, SamplingFrequency.fromId("unknown"))
    }

    @Test
    fun `interval throttle controller honors configured sampling cadence`() {
        assertTrue(
            HealthTelemetryForegroundService.shouldDispatchSample(
                nowMs = 1005L,
                lastDispatchedMs = 1000L,
                frequency = SamplingFrequency.REALTIME
            )
        )
        assertFalse(
            HealthTelemetryForegroundService.shouldDispatchSample(
                nowMs = 4500L,
                lastDispatchedMs = 1000L,
                frequency = SamplingFrequency.FIVE_SECONDS
            )
        )
        assertTrue(
            HealthTelemetryForegroundService.shouldDispatchSample(
                nowMs = 6000L,
                lastDispatchedMs = 1000L,
                frequency = SamplingFrequency.FIVE_SECONDS
            )
        )
    }

    @Test
    fun `websocket url builder omits access_token query parameter and enforces scheme policy`() {
        val wssUrl = TelemetryNetworkClient.buildWebSocketUrl("https://pawsitive.example.com/")
        assertEquals("wss://pawsitive.example.com/api/v1/data/real_time", wssUrl)
        assertFalse(wssUrl!!.contains("access_token"))
        assertFalse(wssUrl.contains("?"))

        // Cleartext LAN rejected by default
        assertNull(TelemetryNetworkClient.buildWebSocketUrl("http://192.168.1.10:8080"))

        // Cleartext LAN permitted ONLY with explicit opt-in
        val wsUrl = TelemetryNetworkClient.buildWebSocketUrl(
            "http://192.168.1.10:8080",
            allowCleartextLan = true,
        )
        assertEquals("ws://192.168.1.10:8080/api/v1/data/real_time", wsUrl)

        // Cleartext public domain ALWAYS rejected even with LAN opt-in
        assertNull(
            TelemetryNetworkClient.buildWebSocketUrl(
                "http://public.example.com",
                allowCleartextLan = true,
            )
        )
    }

    @Test
    fun `server url and token validators reject malformed or dangerous inputs`() {
        assertEquals(
            "https://journal.example.org",
            TelemetryNetworkClient.validateServerUrl("https://journal.example.org/"),
        )
        assertNull(TelemetryNetworkClient.validateServerUrl("http://journal.example.org"))
        assertNull(TelemetryNetworkClient.validateServerUrl("ftp://journal.example.org"))
        assertNull(TelemetryNetworkClient.validateServerUrl("https://user:pass@journal.example.org"))
        assertNull(TelemetryNetworkClient.validateServerUrl("https://journal.example.org?foo=bar"))
        assertNull(TelemetryNetworkClient.validateServerUrl("https://journal.example.org\r\nX-Injected: 1"))
        assertNull(TelemetryNetworkClient.validateServerUrl("not a url"))

        assertEquals(
            "http://192.168.1.42:8080",
            TelemetryNetworkClient.validateServerUrl("http://192.168.1.42:8080/", allowCleartextLan = true),
        )
        assertEquals(
            "http://pawsitive.local:8080",
            TelemetryNetworkClient.validateServerUrl("http://pawsitive.local:8080", allowCleartextLan = true),
        )
        assertNull(TelemetryNetworkClient.validateServerUrl("http://8.8.8.8:8080", allowCleartextLan = true))

        assertEquals("paw_pat_abc123_XYZ", TelemetryNetworkClient.validateToken("  paw_pat_abc123_XYZ  "))
        assertNull(TelemetryNetworkClient.validateToken(""))
        assertNull(TelemetryNetworkClient.validateToken("paw_pat_bad\r\ntoken"))
        assertNull(TelemetryNetworkClient.validateToken("paw_pat_bad token"))
        assertNull(TelemetryNetworkClient.validateToken("paw_pat_bad\u0000token"))
    }

    @Test
    fun `postRestTelemetry classifies 2xx, 401-403 AuthError, and 5xx-IO TransientError`() = runTest {
        val sample = TelemetryPoint(id = 1L, heartRate = 76, batteryPercent = 88, measuredAtMs = 1729537200000L)

        var capturedAuth: String? = null
        val okClient = TelemetryNetworkClient(
            mockHttpClient { chain ->
                capturedAuth = chain.request().header("Authorization")
                jsonResponse(chain, 200, """{"status":"ok"}""")
            }
        )
        val okRes = okClient.postRestTelemetry("https://pawsitive.example.com", "paw_pat_good", sample)
        assertTrue(okRes is TelemetrySendResult.Success)
        assertEquals("Bearer paw_pat_good", capturedAuth)

        val unauthClient = TelemetryNetworkClient(
            mockHttpClient { chain -> jsonResponse(chain, 401, """{"detail":"revoked"}""", "Unauthorized") }
        )
        val res401 = unauthClient.postRestTelemetry("https://pawsitive.example.com", "paw_pat_expired", sample)
        assertTrue(res401 is TelemetrySendResult.AuthError)
        assertEquals(401, (res401 as TelemetrySendResult.AuthError).statusCode)

        val forbiddenClient = TelemetryNetworkClient(
            mockHttpClient { chain -> jsonResponse(chain, 403, """{"detail":"insufficient scope"}""", "Forbidden") }
        )
        val res403 = forbiddenClient.postRestTelemetry("https://pawsitive.example.com", "paw_pat_limited", sample)
        assertTrue(res403 is TelemetrySendResult.AuthError)
        assertEquals(403, (res403 as TelemetrySendResult.AuthError).statusCode)

        val serverErrClient = TelemetryNetworkClient(
            mockHttpClient { chain -> jsonResponse(chain, 503, """{"detail":"busy"}""", "Service Unavailable") }
        )
        val res503 = serverErrClient.postRestTelemetry("https://pawsitive.example.com", "paw_pat_good", sample)
        assertTrue(res503 is TelemetrySendResult.TransientError)

        val ioErrClient = TelemetryNetworkClient(
            mockHttpClient { throw IOException("Network unreachable") }
        )
        val resIo = ioErrClient.postRestTelemetry("https://pawsitive.example.com", "paw_pat_good", sample)
        assertTrue(resIo is TelemetrySendResult.TransientError)
    }

    @Test
    fun `malformed url and illegal token characters never throw uncaught exceptions`() = runTest {
        val client = TelemetryNetworkClient(mockHttpClient { chain -> jsonResponse(chain, 200) })
        val sample = TelemetryPoint(id = 1L, heartRate = 70, batteryPercent = 50, measuredAtMs = 1729537200000L)

        // None of these should throw IllegalArgumentException
        client.connectWebSocket("ht!tp://bad url", "bad\r\ntoken")
        val postBadUrl = client.postRestTelemetry("ht!tp://bad url", "paw_pat_ok", sample)
        assertTrue(postBadUrl is TelemetrySendResult.TransientError)

        val postBadToken = client.postRestTelemetry("https://pawsitive.example.com", "bad\ntoken", sample)
        assertTrue(postBadToken is TelemetrySendResult.AuthError)

        assertNull(client.requestPairingCode("not-a-url"))
        val pollBad = client.pollPairingCode("not-a-url", "123456", "sec")
        assertTrue(pollBad.expired)

        val healthBad = client.checkServerHealth("not-a-url", "1.2.0")
        assertFalse(healthBad.reachable)

        assertFalse(client.revokeToken("not-a-url", "bad\ntoken"))
    }

    @Test
    fun `rfc 8628 pairing init and poll validate code, send device_secret via POST, and block downgrade`() = runTest {
        var capturedMethod: String? = null
        var capturedPath: String? = null
        var capturedBody: String? = null

        val client = TelemetryNetworkClient(
            mockHttpClient { chain ->
                val req = chain.request()
                capturedMethod = req.method
                capturedPath = req.url.encodedPath
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedBody = buf.readUtf8()

                when (capturedPath) {
                    "/api/v1/watch/pair/init" -> jsonResponse(
                        chain,
                        200,
                        """{"code":"482910","device_secret":"sec_abcXYZ123","expires_in":600}""",
                    )
                    "/api/v1/watch/pair/poll" -> jsonResponse(
                        chain,
                        200,
                        """{"status":"approved","access_token":"paw_pat_newtoken123","server_url":"https://pawsitive.example.com"}""",
                    )
                    else -> jsonResponse(chain, 404)
                }
            }
        )

        val init = client.requestPairingCode("https://pawsitive.example.com")
        assertNotNull(init)
        assertEquals("482910", init!!.code)
        assertEquals("sec_abcXYZ123", init.deviceSecret)
        assertEquals(600, init.expiresInSec)

        val poll = client.pollPairingCode("https://pawsitive.example.com", init.code, init.deviceSecret)
        assertEquals("POST", capturedMethod)
        assertEquals("/api/v1/watch/pair/poll", capturedPath)
        val sentJson = JSONObject(capturedBody!!)
        assertEquals("482910", sentJson.getString("code"))
        assertEquals("sec_abcXYZ123", sentJson.getString("device_secret"))
        assertTrue(poll.approved)
        assertEquals("paw_pat_newtoken123", poll.accessToken)
        assertEquals("https://pawsitive.example.com", poll.serverUrl)

        // Reject invalid codes or missing device_secret
        assertNull(TelemetryNetworkClient.parsePairingInitResponse("""{"code":"12345","device_secret":"abc"}"""))
        assertNull(TelemetryNetworkClient.parsePairingInitResponse("""{"code":"12345a","device_secret":"abc"}"""))
        assertNull(TelemetryNetworkClient.parsePairingInitResponse("""{"code":"123456"}"""))

        // Status classifications
        assertTrue(
            TelemetryNetworkClient.parsePairingPollResponse(403, null, "https://pawsitive.example.com").authRejected
        )
        assertTrue(
            TelemetryNetworkClient.parsePairingPollResponse(404, null, "https://pawsitive.example.com").expired
        )
        assertTrue(
            TelemetryNetworkClient.parsePairingPollResponse(429, null, "https://pawsitive.example.com").rateLimited
        )

        // Block HTTPS -> HTTP downgrade in returned server_url even if allowCleartextLan is true
        val downgraded = TelemetryNetworkClient.parsePairingPollResponse(
            statusCode = 200,
            rawJson = """{"status":"approved","access_token":"paw_pat_valid","server_url":"http://192.168.1.50:8080"}""",
            requestBaseUrl = "https://pawsitive.example.com",
            allowCleartextLan = true,
        )
        assertTrue(downgraded.approved)
        assertNull(downgraded.serverUrl)
    }

    @Test
    fun `health check semver comparison and token revocation match backend contract`() = runTest {
        assertTrue(TelemetryNetworkClient.isVersionAtLeast("1.2.0", "1.0.0"))
        assertTrue(TelemetryNetworkClient.isVersionAtLeast("1.2.0", "1.2.0"))
        assertFalse(TelemetryNetworkClient.isVersionAtLeast("1.2.0", "1.2.1"))
        assertFalse(TelemetryNetworkClient.isVersionAtLeast("1.2.0", "2.0.0"))
        assertTrue(TelemetryNetworkClient.isVersionAtLeast("1.2.1-rc1", "1.2.1"))

        val compat = TelemetryNetworkClient.parseHealthResponse(
            """{"status":"healthy","version":"1.2.0","protocol_version":1,"min_client_version":"1.0.0"}""",
            clientVersion = "1.2.0",
        )
        assertTrue(compat.reachable)
        assertTrue(compat.compatible)
        assertEquals("1.2.0", compat.serverVersion)

        val outdated = TelemetryNetworkClient.parseHealthResponse(
            """{"status":"healthy","version":"2.0.0","protocol_version":1,"min_client_version":"1.5.0"}""",
            clientVersion = "1.2.0",
        )
        assertTrue(outdated.reachable)
        assertFalse(outdated.compatible)

        val protoMismatch = TelemetryNetworkClient.parseHealthResponse(
            """{"status":"healthy","version":"2.0.0","protocol_version":2,"min_client_version":"1.0.0"}""",
            clientVersion = "1.2.0",
        )
        assertTrue(protoMismatch.reachable)
        assertFalse(protoMismatch.compatible)

        var revokePath: String? = null
        var revokeAuth: String? = null
        var revokeBody: String? = null
        val client = TelemetryNetworkClient(
            mockHttpClient { chain ->
                val req = chain.request()
                revokePath = req.url.encodedPath
                revokeAuth = req.header("Authorization")
                val buf = Buffer()
                req.body?.writeTo(buf)
                revokeBody = buf.readUtf8()
                jsonResponse(chain, 200, """{"status":"ok"}""")
            }
        )
        assertTrue(client.revokeToken("https://pawsitive.example.com", "paw_pat_revoke_me"))
        assertEquals("/oauth2/revoke", revokePath)
        assertEquals("Bearer paw_pat_revoke_me", revokeAuth)
        assertEquals("paw_pat_revoke_me", JSONObject(revokeBody!!).getString("token"))
    }

    @Test
    fun `websocket frame and rest payloads match wire specification`() {
        val pt = TelemetryPoint(
            id = 1L,
            heartRate = 84,
            batteryPercent = 91,
            measuredAtMs = 1729537200000L
        )

        val wsRaw = TelemetryNetworkClient.buildWebSocketFrameJson(pt)
        val wsJson = JSONObject(wsRaw)
        assertEquals("heart_rate", wsJson.getString("type"))
        val wsData = wsJson.getJSONObject("data")
        assertEquals(84, wsData.getInt("heart_rate"))
        assertEquals(91, wsData.getInt("battery"))
        assertTrue(wsJson.getString("measured_at").endsWith("Z"))

        val restRaw = TelemetryNetworkClient.buildRestPayloadJson(pt)
        val restJson = JSONObject(restRaw)
        assertEquals(1729537200000L, restJson.getLong("measured_at"))
        val restData = restJson.getJSONObject("data")
        assertEquals(84, restData.getInt("heart_rate"))
        assertEquals(91, restData.getJSONObject("battery_level").getInt("percent"))
    }
}
