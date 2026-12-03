package party.enzomtp.pawsitive.watch.data.companion

import org.json.JSONArray
import org.json.JSONObject
import party.enzomtp.pawsitive.watch.data.local.MoodCheckInPayload
import party.enzomtp.pawsitive.watch.data.local.PendingMoodQueue
import party.enzomtp.pawsitive.watch.model.HrvCalculator
import party.enzomtp.pawsitive.watch.model.TelemetryPoint

data class CompanionConfigPayload(
    val serverUrl: String? = null,
    val accessToken: String? = null,
    val allowCleartextLan: Boolean? = null,
    val favoriteTags: List<String>? = null,
    val updatedAtMs: Long = 0L,
)

data class TelemetryRelayAck(
    val accepted: Int,
    val maxMeasuredAtMs: Long,
)

/**
 * Pure JSON codecs and Data Layer path constants shared between Wear OS `WatchApp` and phone `App`.
 */
object CompanionDataCodec {
    const val PATH_PREFIX = "/pawsitive"
    const val PATH_CONFIG = "/pawsitive/config"
    const val PATH_REQUEST_CONFIG = "/pawsitive/request_config"
    const val PATH_MOOD_CHECKIN = "/pawsitive/mood_checkin"
    const val PATH_MOOD_ACK = "/pawsitive/mood_ack"
    const val PATH_TELEMETRY_RELAY = "/pawsitive/telemetry_relay"
    const val PATH_TELEMETRY_RELAY_ACK = "/pawsitive/telemetry_relay_ack"
    const val DATA_MAP_PAYLOAD_KEY = "payload"

    fun parseConfigJson(rawJson: String): CompanionConfigPayload? {
        if (rawJson.isBlank()) return null
        return try {
            val obj = JSONObject(rawJson)
            val serverUrl = obj.optString("server_url").trim().takeIf { it.isNotEmpty() }
            val accessToken = obj.optString("access_token").trim().takeIf { it.isNotEmpty() }
            val allowLan = if (obj.has("allow_cleartext_lan") && !obj.isNull("allow_cleartext_lan")) {
                obj.optBoolean("allow_cleartext_lan", false)
            } else {
                null
            }
            val tags = if (obj.has("favorite_tags") && !obj.isNull("favorite_tags")) {
                val arr = obj.optJSONArray("favorite_tags")
                val parsed = mutableListOf<String>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val t = arr.optString(i).trim().take(48)
                        if (t.isNotEmpty() && t !in parsed) parsed.add(t)
                    }
                }
                parsed.take(30)
            } else {
                null
            }
            val updatedAt = obj.optLong("updated_at_ms", 0L).coerceAtLeast(0L)
            CompanionConfigPayload(
                serverUrl = serverUrl,
                accessToken = accessToken,
                allowCleartextLan = allowLan,
                favoriteTags = tags,
                updatedAtMs = updatedAt,
            )
        } catch (_: Exception) {
            null
        }
    }

    fun encodeConfigJson(config: CompanionConfigPayload): String {
        val obj = JSONObject()
        if (!config.serverUrl.isNullOrBlank()) obj.put("server_url", config.serverUrl.trim())
        if (!config.accessToken.isNullOrBlank()) obj.put("access_token", config.accessToken.trim())
        if (config.allowCleartextLan != null) obj.put("allow_cleartext_lan", config.allowCleartextLan)
        if (config.favoriteTags != null) {
            val arr = JSONArray()
            config.favoriteTags.map { it.trim().take(48) }.filter { it.isNotEmpty() }.distinct().take(30)
                .forEach { arr.put(it) }
            obj.put("favorite_tags", arr)
        }
        obj.put("updated_at_ms", config.updatedAtMs)
        return obj.toString()
    }

    fun encodeMoodCheckInJson(payload: MoodCheckInPayload): String {
        val obj = JSONObject()
        obj.put("id", payload.id.trim())
        obj.put("score", payload.score.coerceIn(1, 5))
        obj.put("timestamp_ms", payload.timestampMs)
        val tagsArr = JSONArray()
        for (tag in payload.tags.map { it.trim().take(48) }.filter { it.isNotEmpty() }.distinct().take(20)) {
            tagsArr.put(tag)
        }
        obj.put("tags", tagsArr)
        val cleanNote = payload.note.trim().take(PendingMoodQueue.MAX_NOTE_LENGTH)
        if (cleanNote.isNotEmpty()) {
            obj.put("note", cleanNote)
        }
        return obj.toString()
    }

    fun parseMoodCheckInJson(rawJson: String): MoodCheckInPayload? {
        if (rawJson.isBlank()) return null
        return try {
            val obj = JSONObject(rawJson)
            val id = obj.optString("id").trim()
            val score = obj.optInt("score", -1)
            val ts = obj.optLong("timestamp_ms", 0L)
            if (id.isEmpty() || score !in 1..5 || ts <= 0L) return null
            val tagsArr = obj.optJSONArray("tags")
            val tags = mutableListOf<String>()
            if (tagsArr != null) {
                for (i in 0 until tagsArr.length()) {
                    val t = tagsArr.optString(i).trim().take(48)
                    if (t.isNotEmpty() && t !in tags) tags.add(t)
                }
            }
            val note = obj.optString("note", "").trim().take(PendingMoodQueue.MAX_NOTE_LENGTH)
            MoodCheckInPayload(id = id, score = score, timestampMs = ts, tags = tags, note = note)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Encodes offline telemetry samples for phone Bluetooth relay (`/pawsitive/telemetry_relay`),
     * matching `POST /api/v1/data/batch` verbatim so the phone can forward directly.
     */
    fun encodeTelemetryRelayJson(points: List<TelemetryPoint>): String {
        val samples = JSONArray()
        for (pt in points) {
            val data = JSONObject()
            data.put("heart_rate", pt.heartRate)
            if (pt.batteryPercent != null) {
                data.put("battery", pt.batteryPercent)
                data.put("battery_level", JSONObject().put("percent", pt.batteryPercent))
            }
            val validRr = pt.rrIntervalsMs?.let { HrvCalculator.filterValidIntervals(it) }
            if (!validRr.isNullOrEmpty()) {
                val rrArr = JSONArray()
                for (rr in validRr) rrArr.put(rr)
                data.put("rr_intervals_ms", rrArr)
            }
            val safeRmssd = HrvCalculator.sanitizeRmssdForWire(pt.hrvRmssd)
            if (safeRmssd != null) {
                data.put("hrv_rmssd", safeRmssd)
            }
            samples.put(
                JSONObject()
                    .put("measured_at", pt.measuredAtMs)
                    .put("data", data)
            )
        }
        return JSONObject().put("samples", samples).toString()
    }

    fun parseMoodAckId(rawJson: String): String? {
        return try {
            JSONObject(rawJson).optString("id").trim().takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    fun parseTelemetryRelayAck(rawJson: String): TelemetryRelayAck? {
        if (rawJson.isBlank()) return null
        return try {
            val obj = JSONObject(rawJson)
            val accepted = obj.optInt("accepted", -1)
            val maxMeasuredAt = obj.optLong("max_measured_at", 0L)
            if (accepted < 0 || maxMeasuredAt <= 0L) return null
            TelemetryRelayAck(accepted = accepted, maxMeasuredAtMs = maxMeasuredAt)
        } catch (_: Exception) {
            null
        }
    }
}
