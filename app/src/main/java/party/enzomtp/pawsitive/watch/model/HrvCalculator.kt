package party.enzomtp.pawsitive.watch.model

import kotlin.math.round
import kotlin.math.sqrt

data class HrvMetrics(
    val rmssdMs: Double,
    val sdnnMs: Double,
    val validIntervalCount: Int,
)

/**
 * Pure HRV (RMSSD / SDNN) calculator with physiological RR-interval artifact filtering (`250..2500` ms).
 */
object HrvCalculator {
    const val MIN_RR_MS = 250.0
    const val MAX_RR_MS = 2500.0
    const val MAX_RR_COUNT = 120
    const val MIN_WIRE_RMSSD_MS = 1.0
    const val MAX_WIRE_RMSSD_MS = 300.0

    /**
     * Keeps finite intervals within physiological bounds `[250.0, 2500.0]` ms,
     * retaining at most the newest [maxCount] intervals.
     */
    fun filterValidIntervals(
        intervalsMs: List<Double>,
        maxCount: Int = MAX_RR_COUNT,
    ): List<Double> {
        val valid = intervalsMs.filter { it.isFinite() && it in MIN_RR_MS..MAX_RR_MS }
        val limit = maxCount.coerceAtLeast(1)
        return if (valid.size > limit) valid.takeLast(limit) else valid
    }

    /**
     * Root Mean Square of Successive Differences (RMSSD) in milliseconds.
     * Requires at least 2 valid RR intervals.
     */
    fun computeRmssd(intervalsMs: List<Double>): Double? {
        val valid = filterValidIntervals(intervalsMs)
        if (valid.size < 2) return null
        var sumSqDiff = 0.0
        for (i in 1 until valid.size) {
            val diff = valid[i] - valid[i - 1]
            sumSqDiff += diff * diff
        }
        val rmssd = sqrt(sumSqDiff / (valid.size - 1))
        return roundToOneDecimal(rmssd)
    }

    /**
     * Sample Standard Deviation of NN intervals (SDNN) in milliseconds.
     * Requires at least 2 valid RR intervals.
     */
    fun computeSdnn(intervalsMs: List<Double>): Double? {
        val valid = filterValidIntervals(intervalsMs)
        if (valid.size < 2) return null
        val mean = valid.sum() / valid.size
        var sumSqDev = 0.0
        for (value in valid) {
            val dev = value - mean
            sumSqDev += dev * dev
        }
        val sdnn = sqrt(sumSqDev / (valid.size - 1))
        return roundToOneDecimal(sdnn)
    }

    fun computeMetrics(intervalsMs: List<Double>): HrvMetrics? {
        val valid = filterValidIntervals(intervalsMs)
        if (valid.size < 2) return null
        val rmssd = computeRmssd(valid) ?: return null
        val sdnn = computeSdnn(valid) ?: return null
        return HrvMetrics(
            rmssdMs = rmssd,
            sdnnMs = sdnn,
            validIntervalCount = valid.size,
        )
    }

    /**
     * Validates an RMSSD value against the backend wire range `[1.0, 300.0]` ms.
     */
    fun sanitizeRmssdForWire(rmssdMs: Double?): Double? {
        if (rmssdMs == null || !rmssdMs.isFinite()) return null
        if (rmssdMs !in MIN_WIRE_RMSSD_MS..MAX_WIRE_RMSSD_MS) return null
        return roundToOneDecimal(rmssdMs)
    }

    private fun roundToOneDecimal(value: Double): Double = round(value * 10.0) / 10.0
}

/**
 * Thread-safe rolling RR-interval accumulator for live Watch PPG / beat-to-beat sensors.
 */
class RollingHrvWindow(
    private val maxIntervals: Int = 60,
) {
    private val lock = Any()
    private val intervals = ArrayDeque<Double>(maxIntervals)
    private var lastBeatTimestampMs: Double? = null

    fun addBeatTimestampMs(timestampMs: Double): HrvMetrics? {
        synchronized(lock) {
            val prev = lastBeatTimestampMs
            lastBeatTimestampMs = timestampMs
            if (prev == null) return null
            val delta = timestampMs - prev
            if (!delta.isFinite() || delta !in HrvCalculator.MIN_RR_MS..HrvCalculator.MAX_RR_MS) {
                return null
            }
            appendLocked(delta)
            return HrvCalculator.computeMetrics(intervals.toList())
        }
    }

    fun addIntervals(rawIntervalsMs: List<Double>): HrvMetrics? {
        val valid = HrvCalculator.filterValidIntervals(rawIntervalsMs, maxIntervals)
        if (valid.isEmpty()) return null
        synchronized(lock) {
            for (rr in valid) {
                appendLocked(rr)
            }
            return HrvCalculator.computeMetrics(intervals.toList())
        }
    }

    fun recentIntervals(limit: Int = 30): List<Double> {
        synchronized(lock) {
            val list = intervals.toList()
            val safeLimit = limit.coerceIn(1, HrvCalculator.MAX_RR_COUNT)
            return if (list.size > safeLimit) list.takeLast(safeLimit) else list
        }
    }

    fun currentMetrics(): HrvMetrics? {
        synchronized(lock) {
            return HrvCalculator.computeMetrics(intervals.toList())
        }
    }

    fun clear() {
        synchronized(lock) {
            intervals.clear()
            lastBeatTimestampMs = null
        }
    }

    private fun appendLocked(rrMs: Double) {
        while (intervals.size >= maxIntervals) {
            intervals.removeFirst()
        }
        intervals.addLast(rrMs)
    }
}
