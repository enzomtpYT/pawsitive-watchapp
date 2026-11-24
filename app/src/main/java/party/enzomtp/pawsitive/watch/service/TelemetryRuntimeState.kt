package party.enzomtp.pawsitive.watch.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import party.enzomtp.pawsitive.watch.model.SamplingFrequency

enum class TransportConnectionState {
    IDLE,
    LIVE_WS,
    LIVE_REST,
    BUFFERING_OFFLINE,
}

/**
 * Shared reactive state holder so the Wear OS Compose UI stays in lockstep with
 * `HealthTelemetryForegroundService`.
 */
object TelemetryRuntimeState {

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _currentBpm = MutableStateFlow<Int?>(null)
    val currentBpm: StateFlow<Int?> = _currentBpm.asStateFlow()

    private val _batteryPercent = MutableStateFlow<Int?>(null)
    val batteryPercent: StateFlow<Int?> = _batteryPercent.asStateFlow()

    private val _frequency = MutableStateFlow(SamplingFrequency.ONE_SECOND)
    val frequency: StateFlow<SamplingFrequency> = _frequency.asStateFlow()

    private val _connectionState = MutableStateFlow(TransportConnectionState.IDLE)
    val connectionState: StateFlow<TransportConnectionState> = _connectionState.asStateFlow()

    private val _bufferedCount = MutableStateFlow(0)
    val bufferedCount: StateFlow<Int> = _bufferedCount.asStateFlow()

    private val _lastSentAtMs = MutableStateFlow<Long?>(null)
    val lastSentAtMs: StateFlow<Long?> = _lastSentAtMs.asStateFlow()

    private val _isOffBody = MutableStateFlow(false)
    val isOffBody: StateFlow<Boolean> = _isOffBody.asStateFlow()

    fun setRunning(running: Boolean) {
        _isRunning.value = running
        if (!running) {
            _connectionState.value = TransportConnectionState.IDLE
            _isOffBody.value = false
        }
    }

    fun updateOffBody(offBody: Boolean) {
        _isOffBody.value = offBody
    }

    fun updateBpm(bpm: Int) {
        _currentBpm.value = bpm
    }

    fun updateBattery(percent: Int?) {
        _batteryPercent.value = percent
    }

    fun updateFrequency(freq: SamplingFrequency) {
        _frequency.value = freq
    }

    fun updateConnectionState(state: TransportConnectionState) {
        _connectionState.value = state
    }

    fun updateBufferedCount(count: Int) {
        _bufferedCount.value = count
    }

    fun markSent(timestampMs: Long) {
        _lastSentAtMs.value = timestampMs
    }
}
