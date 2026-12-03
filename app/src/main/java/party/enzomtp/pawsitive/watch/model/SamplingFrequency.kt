package party.enzomtp.pawsitive.watch.model

/**
 * User-configurable measurement & upload cadence options for the Wear OS app.
 *
 * - REALTIME & ONE_SECOND use persistent OkHttp WebSockets (`ws/wss://.../api/v1/data/real_time`).
 * - TWO_SECONDS..SIXTY_SECONDS use throttled HTTP POST (`POST /api/v1/data`) or offline SQLite queue.
 */
enum class SamplingFrequency(
    val id: String,
    val label: String,
    val intervalMs: Long,
    val useWebSocket: Boolean,
) {
    REALTIME("realtime", "Realtime", 0L, true),
    ONE_SECOND("1s", "Every 1s", 1_000L, true),
    TWO_SECONDS("2s", "Every 2s", 2_000L, false),
    FIVE_SECONDS("5s", "Every 5s", 5_000L, false),
    TEN_SECONDS("10s", "Every 10s", 10_000L, false),
    THIRTY_SECONDS("30s", "Every 30s", 30_000L, false),
    SIXTY_SECONDS("60s", "Every 60s", 60_000L, false);

    companion object {
        fun fromId(id: String?): SamplingFrequency {
            return entries.firstOrNull { it.id == id } ?: ONE_SECOND
        }
    }
}

data class TelemetryPoint(
    val id: Long = 0L,
    val heartRate: Int,
    val batteryPercent: Int?,
    val measuredAtMs: Long,
    val rrIntervalsMs: List<Double>? = null,
    val hrvRmssd: Double? = null,
)
