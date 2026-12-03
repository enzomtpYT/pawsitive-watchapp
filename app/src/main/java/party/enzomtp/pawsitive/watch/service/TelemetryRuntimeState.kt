package party.enzomtp.pawsitive.watch.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import party.enzomtp.pawsitive.watch.model.BatteryAdaptationMode
import party.enzomtp.pawsitive.watch.model.SamplingFrequency

enum class TransportConnectionState {
    IDLE,
    LIVE_WS,
    LIVE_REST,
    BUFFERING_OFFLINE,
    AUTH_EXPIRED,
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

    private val _effectiveFrequency = MutableStateFlow(SamplingFrequency.ONE_SECOND)
    val effectiveFrequency: StateFlow<SamplingFrequency> = _effectiveFrequency.asStateFlow()

    private val _batteryAdaptationMode = MutableStateFlow(BatteryAdaptationMode.NORMAL)
    val batteryAdaptationMode: StateFlow<BatteryAdaptationMode> = _batteryAdaptationMode.asStateFlow()

    private val _connectionState = MutableStateFlow(TransportConnectionState.IDLE)
    val connectionState: StateFlow<TransportConnectionState> = _connectionState.asStateFlow()

    private val _bufferedCount = MutableStateFlow(0)
    val bufferedCount: StateFlow<Int> = _bufferedCount.asStateFlow()

    private val _lastSentAtMs = MutableStateFlow<Long?>(null)
    val lastSentAtMs: StateFlow<Long?> = _lastSentAtMs.asStateFlow()

    private val _isOffBody = MutableStateFlow(false)
    val isOffBody: StateFlow<Boolean> = _isOffBody.asStateFlow()

    private val _currentHrvRmssd = MutableStateFlow<Double?>(null)
    val currentHrvRmssd: StateFlow<Double?> = _currentHrvRmssd.asStateFlow()

    private val _currentHrvSdnn = MutableStateFlow<Double?>(null)
    val currentHrvSdnn: StateFlow<Double?> = _currentHrvSdnn.asStateFlow()

    private val _dailySteps = MutableStateFlow<Long?>(null)
    val dailySteps: StateFlow<Long?> = _dailySteps.asStateFlow()

    private val _isPassiveModeEnabled = MutableStateFlow(false)
    val isPassiveModeEnabled: StateFlow<Boolean> = _isPassiveModeEnabled.asStateFlow()

    fun setRunning(running: Boolean) {
        _isRunning.value = running
        if (!running) {
            if (_connectionState.value != TransportConnectionState.AUTH_EXPIRED) {
                _connectionState.value = TransportConnectionState.IDLE
            }
            _isOffBody.value = false
            _batteryAdaptationMode.value = BatteryAdaptationMode.NORMAL
            _effectiveFrequency.value = _frequency.value
        }
    }

    fun updateOffBody(offBody: Boolean) {
        _isOffBody.value = offBody
    }

    fun updateBpm(bpm: Int) {
        _currentBpm.value = bpm
    }

    fun updateHrv(rmssdMs: Double?, sdnnMs: Double?) {
        _currentHrvRmssd.value = rmssdMs
        _currentHrvSdnn.value = sdnnMs
    }

    fun updateDailySteps(steps: Long?) {
        _dailySteps.value = steps
    }

    fun updatePassiveMode(enabled: Boolean) {
        _isPassiveModeEnabled.value = enabled
    }

    fun updateBattery(percent: Int?) {
        _batteryPercent.value = percent
    }

    fun updateFrequency(freq: SamplingFrequency) {
        _frequency.value = freq
        if (_batteryAdaptationMode.value == BatteryAdaptationMode.NORMAL) {
            _effectiveFrequency.value = freq
        }
    }

    fun updateBatteryAdaptation(mode: BatteryAdaptationMode, effectiveFreq: SamplingFrequency) {
        _batteryAdaptationMode.value = mode
        _effectiveFrequency.value = effectiveFreq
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

    fun resetAfterUnpair() {
        _isRunning.value = false
        _connectionState.value = TransportConnectionState.IDLE
        _bufferedCount.value = 0
        _lastSentAtMs.value = null
        _isOffBody.value = false
        _batteryAdaptationMode.value = BatteryAdaptationMode.NORMAL
        _effectiveFrequency.value = _frequency.value
    }
}
