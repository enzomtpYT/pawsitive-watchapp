package party.enzomtp.pawsitive.watch

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import party.enzomtp.pawsitive.watch.data.companion.CompanionConfigPayload
import party.enzomtp.pawsitive.watch.data.companion.CompanionDataCodec
import party.enzomtp.pawsitive.watch.data.local.MoodCheckInPayload
import party.enzomtp.pawsitive.watch.data.local.PendingMoodQueue
import party.enzomtp.pawsitive.watch.model.BatteryAdaptationMode
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import party.enzomtp.pawsitive.watch.service.TransportConnectionState
import party.enzomtp.pawsitive.watch.tile.TileDataFormatter

class CompanionTilesAndComplicationsTest {

    @Test
    fun `companion config json codec roundtrips and sanitizes tags`() {
        val original = CompanionConfigPayload(
            serverUrl = "https://journal.example.com",
            accessToken = "paw_pat_companion123",
            allowCleartextLan = false,
            favoriteTags = listOf(" Calm ", "Exercise", "", "Calm", "Focus"),
            updatedAtMs = 1733260000000L,
        )
        val raw = CompanionDataCodec.encodeConfigJson(original)
        val parsed = CompanionDataCodec.parseConfigJson(raw)
        assertNotNull(parsed)
        assertEquals("https://journal.example.com", parsed!!.serverUrl)
        assertEquals("paw_pat_companion123", parsed.accessToken)
        assertEquals(false, parsed.allowCleartextLan)
        assertEquals(listOf("Calm", "Exercise", "Focus"), parsed.favoriteTags)
        assertEquals(1733260000000L, parsed.updatedAtMs)

        assertNull(CompanionDataCodec.parseConfigJson("not-json"))
        assertNull(CompanionDataCodec.parseConfigJson(""))
    }

    @Test
    fun `mood checkin and telemetry relay json codecs match app data layer contract`() {
        val checkin = MoodCheckInPayload(
            id = "mood-uuid-1",
            score = 5,
            timestampMs = 1733260123000L,
            tags = listOf("Calm", "Exercise"),
            note = "Great walk outside",
        )
        val encodedMood = CompanionDataCodec.encodeMoodCheckInJson(checkin)
        val parsedMood = CompanionDataCodec.parseMoodCheckInJson(encodedMood)
        assertNotNull(parsedMood)
        assertEquals("mood-uuid-1", parsedMood!!.id)
        assertEquals(5, parsedMood.score)
        assertEquals(1733260123000L, parsedMood.timestampMs)
        assertEquals(listOf("Calm", "Exercise"), parsedMood.tags)
        assertEquals("Great walk outside", parsedMood.note)

        // Reject out-of-range score
        assertNull(CompanionDataCodec.parseMoodCheckInJson("""{"id":"x","score":9,"timestamp_ms":1000}"""))
        assertEquals("mood-uuid-1", CompanionDataCodec.parseMoodAckId("""{"id":"mood-uuid-1"}"""))

        // Telemetry relay matches POST /api/v1/data/batch with both battery and battery_level.percent
        val points = listOf(
            TelemetryPoint(
                id = 1L,
                heartRate = 76,
                batteryPercent = 84,
                measuredAtMs = 1733260200000L,
                rrIntervalsMs = listOf(810.0, 790.0),
                hrvRmssd = 20.0,
            )
        )
        val relayRoot = JSONObject(CompanionDataCodec.encodeTelemetryRelayJson(points))
        val samples = relayRoot.getJSONArray("samples")
        assertEquals(1, samples.length())
        val s0 = samples.getJSONObject(0)
        assertEquals(1733260200000L, s0.getLong("measured_at"))
        val data = s0.getJSONObject("data")
        assertEquals(76, data.getInt("heart_rate"))
        assertEquals(84, data.getInt("battery"))
        assertEquals(84, data.getJSONObject("battery_level").getInt("percent"))
        assertEquals(20.0, data.getDouble("hrv_rmssd"), 0.01)
        assertEquals(2, data.getJSONArray("rr_intervals_ms").length())

        val ack = CompanionDataCodec.parseTelemetryRelayAck("""{"accepted":5,"max_measured_at":1733260200000}""")
        assertNotNull(ack)
        assertEquals(5, ack!!.accepted)
        assertEquals(1733260200000L, ack.maxMeasuredAtMs)
        assertNull(CompanionDataCodec.parseTelemetryRelayAck("""{"accepted":5}"""))
    }

    @Test
    fun `pending mood queue drains fifo on reconnect and preserves undelivered items`() = runTest {
        assertEquals(1, PendingMoodQueue.DB_VERSION)
        assertTrue(PendingMoodQueue.CREATE_TABLE_SQL.contains("pending_moods"))

        val deletePlan = PendingMoodQueue.buildDeleteBatchPlan(listOf("a", "b", "c"), chunkSize = 2)
        assertEquals(2, deletePlan.size)
        assertEquals("id IN (?,?)", deletePlan[0].first)
        assertEquals("id IN (?)", deletePlan[1].first)

        val queue = mutableListOf(
            MoodCheckInPayload("m1", 4, 1000L, listOf("Calm")),
            MoodCheckInPayload("m2", 2, 2000L, listOf("Tired")),
            MoodCheckInPayload("m3", 5, 3000L, listOf("Happy")),
        )

        // Fail delivery on m2 -> only m1 deleted, m2 & m3 preserved
        val partial = PendingMoodQueue.drainMoodQueue(
            peekOldest = { limit -> queue.take(limit) },
            sendToPhone = { item -> item.id != "m2" },
            deleteIds = { ids ->
                queue.removeAll { it.id in ids.toSet() }
                queue.size
            },
            countPending = { queue.size },
        )
        assertEquals(1, partial.sentCount)
        assertEquals(2, partial.remainingCount)
        assertEquals(listOf("m2", "m3"), queue.map { it.id })

        // Phone reconnects -> remaining m2 & m3 flush cleanly
        val full = PendingMoodQueue.drainMoodQueue(
            peekOldest = { limit -> queue.take(limit) },
            sendToPhone = { true },
            deleteIds = { ids ->
                queue.removeAll { it.id in ids.toSet() }
                queue.size
            },
            countPending = { queue.size },
        )
        assertEquals(2, full.sentCount)
        assertEquals(0, full.remainingCount)
        assertTrue(queue.isEmpty())
    }

    @Test
    fun `tile, complication, and ongoing activity formatters produce expected wear states`() {
        val liveTile = TileDataFormatter.formatTelemetryTile(
            bpm = 78,
            isRunning = true,
            isOffBody = false,
            connectionState = TransportConnectionState.LIVE_WS,
            batteryPercent = 65,
            batteryMode = BatteryAdaptationMode.NORMAL,
            bufferedCount = 0,
            isPaired = true,
        )
        assertEquals("78 BPM", liveTile.bpmDisplay)
        assertEquals("Live · WS", liveTile.statusBadge)
        assertEquals("65%", liveTile.subtitle)
        assertEquals("Stop", liveTile.actionLabel)
        assertTrue(liveTile.isRunning)

        val queuedTile = TileDataFormatter.formatTelemetryTile(
            bpm = null,
            isRunning = false,
            isOffBody = false,
            connectionState = TransportConnectionState.IDLE,
            batteryPercent = 40,
            batteryMode = BatteryAdaptationMode.NORMAL,
            bufferedCount = 12,
            isPaired = true,
        )
        assertEquals("-- BPM", queuedTile.bpmDisplay)
        assertEquals("Standby", queuedTile.statusBadge)
        assertEquals("40% · 12 queued", queuedTile.subtitle)
        assertEquals("Start", queuedTile.actionLabel)
        assertFalse(queuedTile.isRunning)

        val liveComp = TileDataFormatter.formatComplication(
            bpm = 82,
            isRunning = true,
            isOffBody = false,
            todayMoodScore = 4,
        )
        assertEquals("82", liveComp.shortText)
        assertEquals("Live", liveComp.titleText)
        assertEquals(82f, liveComp.rangedValue, 0.01f)

        val standbyMoodComp = TileDataFormatter.formatComplication(
            bpm = 64,
            isRunning = false,
            isOffBody = false,
            todayMoodScore = 5,
        )
        assertEquals("64", standbyMoodComp.shortText)
        assertEquals("M5/5", standbyMoodComp.titleText)

        assertEquals(
            "74 BPM",
            TileDataFormatter.formatOngoingActivityStatus(74, isOffBody = false, isAuthExpired = false, isBatteryPaused = false),
        )
        assertEquals(
            "Re-pair",
            TileDataFormatter.formatOngoingActivityStatus(74, isOffBody = false, isAuthExpired = true, isBatteryPaused = false),
        )
        assertEquals(
            "Low batt",
            TileDataFormatter.formatOngoingActivityStatus(74, isOffBody = false, isAuthExpired = false, isBatteryPaused = true),
        )

        assertEquals(3, TileDataFormatter.parseQuickMoodClickableId("mood_3"))
        assertNull(TileDataFormatter.parseQuickMoodClickableId("mood_9"))
        assertNull(TileDataFormatter.parseQuickMoodClickableId("other"))
    }
}
