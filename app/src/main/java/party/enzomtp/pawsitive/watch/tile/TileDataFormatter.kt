package party.enzomtp.pawsitive.watch.tile

import party.enzomtp.pawsitive.watch.model.BatteryAdaptationMode
import party.enzomtp.pawsitive.watch.service.TransportConnectionState

data class TelemetryTileState(
    val bpmDisplay: String,
    val statusBadge: String,
    val subtitle: String,
    val actionLabel: String,
    val isRunning: Boolean,
)

data class ComplicationSnapshot(
    val shortText: String,
    val titleText: String,
    val contentDescription: String,
    val rangedValue: Float,
    val rangedMin: Float = 40f,
    val rangedMax: Float = 200f,
)

/**
 * Pure formatting helpers for Wear OS Tiles, Watch Face Complications, and Ongoing Activity status.
 */
object TileDataFormatter {

    fun formatTelemetryTile(
        bpm: Int?,
        isRunning: Boolean,
        isOffBody: Boolean,
        connectionState: TransportConnectionState,
        batteryPercent: Int?,
        batteryMode: BatteryAdaptationMode,
        bufferedCount: Int,
        isPaired: Boolean,
    ): TelemetryTileState {
        val hasBpm = bpm != null && bpm in 25..250 && !isOffBody
        val bpmDisplay = if (hasBpm) "$bpm BPM" else "-- BPM"

        val statusBadge = when {
            connectionState == TransportConnectionState.AUTH_EXPIRED -> "Auth expired"
            isRunning && batteryMode == BatteryAdaptationMode.CRITICAL_PAUSED -> "Battery low"
            !isPaired -> "Not paired"
            !isRunning -> "Standby"
            isOffBody -> "Off wrist"
            connectionState == TransportConnectionState.LIVE_WS -> "Live · WS"
            connectionState == TransportConnectionState.LIVE_REST -> "Live · HTTP"
            connectionState == TransportConnectionState.BUFFERING_OFFLINE -> "Queued ($bufferedCount)"
            else -> "Connecting"
        }

        val parts = mutableListOf<String>()
        if (batteryPercent != null) parts.add("$batteryPercent%")
        if (bufferedCount > 0) parts.add("$bufferedCount queued")
        else if (isRunning && batteryMode == BatteryAdaptationMode.POWER_SAVE_STEP) parts.add("Eco")
        val subtitle = parts.joinToString(" · ").ifEmpty { if (isRunning) "Streaming" else "Ready" }

        return TelemetryTileState(
            bpmDisplay = bpmDisplay,
            statusBadge = statusBadge,
            subtitle = subtitle,
            actionLabel = if (isRunning) "Stop" else "Start",
            isRunning = isRunning,
        )
    }

    fun formatComplication(
        bpm: Int?,
        isRunning: Boolean,
        isOffBody: Boolean,
        todayMoodScore: Int?,
    ): ComplicationSnapshot {
        val validBpm = bpm?.takeIf { it in 25..250 && !isOffBody }
        val shortText = validBpm?.toString() ?: "--"
        val titleText = when {
            isRunning && isOffBody -> "Off"
            isRunning -> "Live"
            todayMoodScore != null && todayMoodScore in 1..5 -> "M$todayMoodScore/5"
            else -> "HR"
        }
        val descParts = mutableListOf<String>()
        descParts.add(if (validBpm != null) "$validBpm beats per minute" else "Heart rate standby")
        if (isRunning) descParts.add("active")
        if (todayMoodScore != null && todayMoodScore in 1..5) descParts.add("today mood $todayMoodScore of 5")

        val clampedRanged = (validBpm ?: 40).coerceIn(40, 200).toFloat()
        return ComplicationSnapshot(
            shortText = shortText,
            titleText = titleText,
            contentDescription = descParts.joinToString(", "),
            rangedValue = clampedRanged,
        )
    }

    fun formatOngoingActivityStatus(
        bpm: Int?,
        isOffBody: Boolean,
        isAuthExpired: Boolean,
        isBatteryPaused: Boolean,
    ): String {
        return when {
            isAuthExpired -> "Re-pair"
            isBatteryPaused -> "Low batt"
            isOffBody -> "Off wrist"
            bpm != null && bpm in 25..250 -> "$bpm BPM"
            else -> "HR active"
        }
    }

    fun moodLabel(score: Int): String = when (score) {
        1 -> "Awful"
        2 -> "Low"
        3 -> "Okay"
        4 -> "Good"
        5 -> "Great"
        else -> "Mood"
    }

    fun parseQuickMoodClickableId(clickableId: String?): Int? {
        if (clickableId.isNullOrBlank() || !clickableId.startsWith("mood_")) return null
        return clickableId.removePrefix("mood_").toIntOrNull()?.takeIf { it in 1..5 }
    }
}
