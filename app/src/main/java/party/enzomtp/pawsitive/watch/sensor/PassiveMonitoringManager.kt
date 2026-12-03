package party.enzomtp.pawsitive.watch.sensor

import android.content.Context
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.PassiveListenerConfig
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.suspendCancellableCoroutine
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.service.PassiveTelemetryReceiver
import party.enzomtp.pawsitive.watch.service.TelemetryRuntimeState
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Manages Wear OS Health Services `PassiveMonitoringClient` for ultra-low-power background
 * heart rate (`HEART_RATE_BPM`) and daily step count (`STEPS_DAILY`) capture alongside active
 * foreground streaming.
 */
class PassiveMonitoringManager(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val passiveClient = HealthServices.getClient(appContext).passiveMonitoringClient
    private val prefs = WatchPreferences.getInstance(appContext)
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    suspend fun enablePassiveMonitoring(includeSteps: Boolean): Boolean {
        return try {
            val capabilities = passiveClient.getCapabilitiesAsync().awaitResult()
            val requestedTypes = buildPassiveDataTypes(
                supportedTypes = capabilities.supportedDataTypesPassiveMonitoring,
                includeSteps = includeSteps,
            )
            if (requestedTypes.isEmpty()) {
                prefs.setPassiveModeEnabled(false)
                TelemetryRuntimeState.updatePassiveMode(false)
                return false
            }

            val config = PassiveListenerConfig.builder()
                .setDataTypes(requestedTypes)
                .build()

            passiveClient.setPassiveListenerServiceAsync(
                PassiveTelemetryReceiver::class.java,
                config,
            ).awaitResult()

            prefs.setPassiveModeEnabled(true)
            TelemetryRuntimeState.updatePassiveMode(true)
            true
        } catch (_: Throwable) {
            prefs.setPassiveModeEnabled(false)
            TelemetryRuntimeState.updatePassiveMode(false)
            false
        }
    }

    suspend fun disablePassiveMonitoring(): Boolean {
        return try {
            passiveClient.clearPassiveListenerServiceAsync().awaitResult()
            prefs.setPassiveModeEnabled(false)
            TelemetryRuntimeState.updatePassiveMode(false)
            true
        } catch (_: Throwable) {
            prefs.setPassiveModeEnabled(false)
            TelemetryRuntimeState.updatePassiveMode(false)
            false
        }
    }

    private suspend fun <T> ListenableFuture<T>.awaitResult(): T {
        return suspendCancellableCoroutine { cont ->
            addListener(
                {
                    try {
                        cont.resume(get())
                    } catch (e: Throwable) {
                        cont.resumeWithException(e)
                    }
                },
                callbackExecutor,
            )
            cont.invokeOnCancellation {
                cancel(false)
            }
        }
    }

    companion object {
        /**
         * Selects supported passive monitoring `DataType`s based on device capabilities and
         * whether `ACTIVITY_RECOGNITION` (required for `STEPS_DAILY`) has been granted.
         */
        fun buildPassiveDataTypes(
            supportedTypes: Set<DataType<*, *>>,
            includeSteps: Boolean,
        ): Set<DataType<*, *>> {
            val desired = linkedSetOf<DataType<*, *>>()
            if (DataType.HEART_RATE_BPM in supportedTypes) {
                desired.add(DataType.HEART_RATE_BPM)
            }
            if (includeSteps && DataType.STEPS_DAILY in supportedTypes) {
                desired.add(DataType.STEPS_DAILY)
            }
            return desired
        }
    }
}
