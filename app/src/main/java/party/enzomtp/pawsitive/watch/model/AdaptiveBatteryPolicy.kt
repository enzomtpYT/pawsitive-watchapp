package party.enzomtp.pawsitive.watch.model

enum class BatteryAdaptationMode {
    NORMAL,
    POWER_SAVE_STEP,
    CRITICAL_PAUSED,
}

data class AdaptiveCadenceDecision(
    val effectiveFrequency: SamplingFrequency,
    val mode: BatteryAdaptationMode,
    val shouldPause: Boolean,
)

/**
 * Pure battery-aware cadence stepping policy:
 * - Below `criticalBatteryThreshold` (default 5%) and not charging -> auto-pause telemetry.
 * - Below `ultraLowBatteryThreshold` (default 10%) and not charging -> step down to at least 60s.
 * - Below `lowBatteryThreshold` (default 20%) and not charging -> step down to at least 30s.
 * - Never speeds up a cadence that is already slower than the stepped-down target.
 * - Charging or disabled adaptive mode always honors the user's configured frequency.
 */
object AdaptiveBatteryPolicy {
    const val DEFAULT_LOW_BATTERY_THRESHOLD = 20
    const val DEFAULT_ULTRA_LOW_BATTERY_THRESHOLD = 10
    const val DEFAULT_CRITICAL_BATTERY_THRESHOLD = 5

    fun evaluate(
        configured: SamplingFrequency,
        batteryPercent: Int?,
        enabled: Boolean,
        isCharging: Boolean = false,
        lowBatteryThreshold: Int = DEFAULT_LOW_BATTERY_THRESHOLD,
        ultraLowBatteryThreshold: Int = DEFAULT_ULTRA_LOW_BATTERY_THRESHOLD,
        criticalBatteryThreshold: Int = DEFAULT_CRITICAL_BATTERY_THRESHOLD,
    ): AdaptiveCadenceDecision {
        if (!enabled || isCharging || batteryPercent == null) {
            return AdaptiveCadenceDecision(
                effectiveFrequency = configured,
                mode = BatteryAdaptationMode.NORMAL,
                shouldPause = false,
            )
        }

        if (batteryPercent < criticalBatteryThreshold) {
            return AdaptiveCadenceDecision(
                effectiveFrequency = SamplingFrequency.SIXTY_SECONDS,
                mode = BatteryAdaptationMode.CRITICAL_PAUSED,
                shouldPause = true,
            )
        }

        if (batteryPercent < ultraLowBatteryThreshold) {
            val target = slowerOf(configured, SamplingFrequency.SIXTY_SECONDS)
            return AdaptiveCadenceDecision(
                effectiveFrequency = target,
                mode = if (target != configured) {
                    BatteryAdaptationMode.POWER_SAVE_STEP
                } else {
                    BatteryAdaptationMode.NORMAL
                },
                shouldPause = false,
            )
        }

        if (batteryPercent < lowBatteryThreshold) {
            val target = slowerOf(configured, SamplingFrequency.THIRTY_SECONDS)
            return AdaptiveCadenceDecision(
                effectiveFrequency = target,
                mode = if (target != configured) {
                    BatteryAdaptationMode.POWER_SAVE_STEP
                } else {
                    BatteryAdaptationMode.NORMAL
                },
                shouldPause = false,
            )
        }

        return AdaptiveCadenceDecision(
            effectiveFrequency = configured,
            mode = BatteryAdaptationMode.NORMAL,
            shouldPause = false,
        )
    }

    private fun slowerOf(a: SamplingFrequency, b: SamplingFrequency): SamplingFrequency {
        return if (a.intervalMs >= b.intervalMs) a else b
    }
}
