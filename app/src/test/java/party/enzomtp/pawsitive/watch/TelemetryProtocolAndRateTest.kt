package party.enzomtp.pawsitive.watch

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import party.enzomtp.pawsitive.watch.data.remote.TelemetryNetworkClient
import party.enzomtp.pawsitive.watch.model.SamplingFrequency
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import party.enzomtp.pawsitive.watch.service.HealthTelemetryForegroundService

class TelemetryProtocolAndRateTest {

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
        // Realtime always dispatches immediately
        assertTrue(
            HealthTelemetryForegroundService.shouldDispatchSample(
                nowMs = 1005L,
                lastDispatchedMs = 1000L,
                frequency = SamplingFrequency.REALTIME
            )
        )

        // 5s interval blocks early sample and permits sample after 5000ms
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
    fun `websocket url builder converts http and https to ws and wss`() {
        val wssUrl = TelemetryNetworkClient.buildWebSocketUrl(
            "https://pawsitive.enzomtp.party/",
            "paw_pat_test123"
        )
        assertEquals(
            "wss://pawsitive.enzomtp.party/api/v1/data/real_time?access_token=paw_pat_test123",
            wssUrl
        )

        val wsUrl = TelemetryNetworkClient.buildWebSocketUrl(
            "http://192.168.1.10:8080",
            "paw_pat_local"
        )
        assertEquals(
            "ws://192.168.1.10:8080/api/v1/data/real_time?access_token=paw_pat_local",
            wsUrl
        )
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
