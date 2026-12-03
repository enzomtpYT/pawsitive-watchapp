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
import org.junit.Assert.assertTrue
import org.junit.Test
import party.enzomtp.pawsitive.watch.data.remote.CompatibilityStatus
import party.enzomtp.pawsitive.watch.data.remote.TelemetryBatchSendResult
import party.enzomtp.pawsitive.watch.data.remote.TelemetryNetworkClient
import party.enzomtp.pawsitive.watch.model.AdaptiveBatteryPolicy
import party.enzomtp.pawsitive.watch.model.BatteryAdaptationMode
import party.enzomtp.pawsitive.watch.model.SamplingFrequency
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import java.io.IOException

class AdaptiveBatteryAndBatchTest {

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
    fun `batch payload json matches backend sprint 2 schema`() {
        val points = listOf(
            TelemetryPoint(id = 1L, heartRate = 78, batteryPercent = 85, measuredAtMs = 1729537200000L),
            TelemetryPoint(id = 2L, heartRate = 82, batteryPercent = null, measuredAtMs = 1729537205000L),
        )
        val raw = TelemetryNetworkClient.buildBatchPayloadJson(points)
        val root = JSONObject(raw)
        val samples = root.getJSONArray("samples")
        assertEquals(2, samples.length())

        val s0 = samples.getJSONObject(0)
        assertEquals(1729537200000L, s0.getLong("measured_at"))
        assertEquals(78, s0.getJSONObject("data").getInt("heart_rate"))
        assertEquals(85, s0.getJSONObject("data").getInt("battery"))

        val s1 = samples.getJSONObject(1)
        assertEquals(1729537205000L, s1.getLong("measured_at"))
        assertEquals(82, s1.getJSONObject("data").getInt("heart_rate"))
        assertFalse(s1.getJSONObject("data").has("battery"))
    }

    @Test
    fun `postRestTelemetryBatch classifies 200, 404 fallback, 401-403 auth, and 5xx-IO errors`() = runTest {
        val points = listOf(
            TelemetryPoint(id = 1L, heartRate = 72, batteryPercent = 90, measuredAtMs = 1729537200000L),
            TelemetryPoint(id = 2L, heartRate = 74, batteryPercent = 90, measuredAtMs = 1729537201000L),
        )

        var capturedPath: String? = null
        var capturedAuth: String? = null
        var capturedBody: String? = null
        val okClient = TelemetryNetworkClient(
            mockHttpClient { chain ->
                val req = chain.request()
                capturedPath = req.url.encodedPath
                capturedAuth = req.header("Authorization")
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedBody = buf.readUtf8()
                jsonResponse(chain, 200, """{"status":"ok","accepted":2,"rejected":0}""")
            }
        )
        val okRes = okClient.postRestTelemetryBatch("https://pawsitive.example.com", "paw_pat_batch", points)
        assertTrue(okRes is TelemetryBatchSendResult.Success)
        assertEquals(2, (okRes as TelemetryBatchSendResult.Success).accepted)
        assertEquals(0, okRes.rejected)
        assertEquals("/api/v1/data/batch", capturedPath)
        assertEquals("Bearer paw_pat_batch", capturedAuth)
        assertEquals(2, JSONObject(capturedBody!!).getJSONArray("samples").length())

        val notFoundClient = TelemetryNetworkClient(
            mockHttpClient { chain -> jsonResponse(chain, 404, """{"detail":"Not Found"}""", "Not Found") }
        )
        assertTrue(
            notFoundClient.postRestTelemetryBatch("https://pawsitive.example.com", "paw_pat_batch", points)
                is TelemetryBatchSendResult.EndpointNotFound
        )

        val authClient = TelemetryNetworkClient(
            mockHttpClient { chain -> jsonResponse(chain, 401, """{"detail":"Unauthorized"}""", "Unauthorized") }
        )
        val authRes = authClient.postRestTelemetryBatch("https://pawsitive.example.com", "paw_pat_batch", points)
        assertTrue(authRes is TelemetryBatchSendResult.AuthError)
        assertEquals(401, (authRes as TelemetryBatchSendResult.AuthError).statusCode)

        val ioClient = TelemetryNetworkClient(mockHttpClient { throw IOException("Timeout") })
        assertTrue(
            ioClient.postRestTelemetryBatch("https://pawsitive.example.com", "paw_pat_batch", points)
                is TelemetryBatchSendResult.TransientError
        )
    }

    @Test
    fun `adaptive battery policy steps down below 20 percent, steps to 60s below 10, and pauses below 5`() {
        // Normal >= 20%
        val healthy = AdaptiveBatteryPolicy.evaluate(
            configured = SamplingFrequency.ONE_SECOND,
            batteryPercent = 45,
            enabled = true,
        )
        assertEquals(SamplingFrequency.ONE_SECOND, healthy.effectiveFrequency)
        assertEquals(BatteryAdaptationMode.NORMAL, healthy.mode)
        assertFalse(healthy.shouldPause)

        // Low battery (10..19%) steps down fast cadences to 30s
        val low15 = AdaptiveBatteryPolicy.evaluate(
            configured = SamplingFrequency.REALTIME,
            batteryPercent = 15,
            enabled = true,
        )
        assertEquals(SamplingFrequency.THIRTY_SECONDS, low15.effectiveFrequency)
        assertEquals(BatteryAdaptationMode.POWER_SAVE_STEP, low15.mode)
        assertFalse(low15.shouldPause)

        // Never speeds up an already-slower cadence (60s stays 60s at 15%)
        val lowAlreadySlow = AdaptiveBatteryPolicy.evaluate(
            configured = SamplingFrequency.SIXTY_SECONDS,
            batteryPercent = 15,
            enabled = true,
        )
        assertEquals(SamplingFrequency.SIXTY_SECONDS, lowAlreadySlow.effectiveFrequency)
        assertEquals(BatteryAdaptationMode.NORMAL, lowAlreadySlow.mode)
        assertFalse(lowAlreadySlow.shouldPause)

        // Ultra-low battery (5..9%) steps down to 60s
        val ultraLow7 = AdaptiveBatteryPolicy.evaluate(
            configured = SamplingFrequency.FIVE_SECONDS,
            batteryPercent = 7,
            enabled = true,
        )
        assertEquals(SamplingFrequency.SIXTY_SECONDS, ultraLow7.effectiveFrequency)
        assertEquals(BatteryAdaptationMode.POWER_SAVE_STEP, ultraLow7.mode)
        assertFalse(ultraLow7.shouldPause)

        // Critical battery (< 5%) auto-pauses telemetry
        val critical4 = AdaptiveBatteryPolicy.evaluate(
            configured = SamplingFrequency.ONE_SECOND,
            batteryPercent = 4,
            enabled = true,
        )
        assertEquals(BatteryAdaptationMode.CRITICAL_PAUSED, critical4.mode)
        assertTrue(critical4.shouldPause)

        // Charging bypasses throttling & pause even at 3%
        val charging3 = AdaptiveBatteryPolicy.evaluate(
            configured = SamplingFrequency.ONE_SECOND,
            batteryPercent = 3,
            enabled = true,
            isCharging = true,
        )
        assertEquals(SamplingFrequency.ONE_SECOND, charging3.effectiveFrequency)
        assertEquals(BatteryAdaptationMode.NORMAL, charging3.mode)
        assertFalse(charging3.shouldPause)

        // Disabled adaptive mode honors user cadence even at 3%
        val disabled3 = AdaptiveBatteryPolicy.evaluate(
            configured = SamplingFrequency.TWO_SECONDS,
            batteryPercent = 3,
            enabled = false,
        )
        assertEquals(SamplingFrequency.TWO_SECONDS, disabled3.effectiveFrequency)
        assertEquals(BatteryAdaptationMode.NORMAL, disabled3.mode)
        assertFalse(disabled3.shouldPause)
    }

    @Test
    fun `health compatibility ui states map blank, checking, offline, compatible, and update required`() {
        val unconfigured = TelemetryNetworkClient.resolveCompatibilityUiState(
            health = null,
            serverUrl = "",
            clientVersion = "1.2.0",
        )
        assertEquals(CompatibilityStatus.OFFLINE, unconfigured.status)
        assertEquals("v1.2.0 · Offline", unconfigured.label)

        val checking = TelemetryNetworkClient.resolveCompatibilityUiState(
            health = null,
            serverUrl = "https://pawsitive.example.com",
            clientVersion = "1.2.0",
        )
        assertEquals(CompatibilityStatus.CHECKING, checking.status)

        val offline = TelemetryNetworkClient.resolveCompatibilityUiState(
            health = TelemetryNetworkClient.HealthCheckResult(reachable = false, compatible = false),
            serverUrl = "https://pawsitive.example.com",
            clientVersion = "1.2.0",
        )
        assertEquals(CompatibilityStatus.OFFLINE, offline.status)

        val compatible = TelemetryNetworkClient.resolveCompatibilityUiState(
            health = TelemetryNetworkClient.HealthCheckResult(
                reachable = true,
                compatible = true,
                serverVersion = "1.2.0",
                protocolVersion = 1,
                minClientVersion = "1.0.0",
            ),
            serverUrl = "https://pawsitive.example.com",
            clientVersion = "1.2.0",
        )
        assertEquals(CompatibilityStatus.COMPATIBLE, compatible.status)
        assertEquals("v1.2.0 / srv v1.2.0 · Compatible", compatible.label)

        val updateRequired = TelemetryNetworkClient.resolveCompatibilityUiState(
            health = TelemetryNetworkClient.HealthCheckResult(
                reachable = true,
                compatible = false,
                serverVersion = "2.0.0",
                protocolVersion = 1,
                minClientVersion = "1.5.0",
            ),
            serverUrl = "https://pawsitive.example.com",
            clientVersion = "1.2.0",
        )
        assertEquals(CompatibilityStatus.UPDATE_REQUIRED, updateRequired.status)
        assertEquals("Update required (min v1.5.0)", updateRequired.label)
    }
}
