package party.enzomtp.pawsitive.watch.ui

import android.Manifest
import android.app.Activity
import android.app.RemoteInput
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.ambient.AmbientLifecycleObserver
import androidx.wear.compose.foundation.ExperimentalWearFoundationApi
import androidx.wear.compose.foundation.lazy.AutoCenteringParams
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.RadioButtonDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.SwitchButtonDefaults
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import party.enzomtp.pawsitive.watch.BuildConfig
import party.enzomtp.pawsitive.watch.complication.PawsitiveComplicationService
import party.enzomtp.pawsitive.watch.data.companion.PhoneCompanionClient
import party.enzomtp.pawsitive.watch.data.local.MoodCheckInPayload
import party.enzomtp.pawsitive.watch.data.local.PendingMoodQueue
import party.enzomtp.pawsitive.watch.data.local.TelemetryBufferDatabase
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.data.remote.CompatibilityStatus
import party.enzomtp.pawsitive.watch.data.remote.TelemetryNetworkClient
import party.enzomtp.pawsitive.watch.model.BatteryAdaptationMode
import party.enzomtp.pawsitive.watch.model.SamplingFrequency
import party.enzomtp.pawsitive.watch.sensor.BatteryMonitor
import party.enzomtp.pawsitive.watch.sensor.PassiveMonitoringManager
import party.enzomtp.pawsitive.watch.service.HealthTelemetryForegroundService
import party.enzomtp.pawsitive.watch.service.TelemetryRuntimeState
import party.enzomtp.pawsitive.watch.service.TransportConnectionState
import party.enzomtp.pawsitive.watch.tile.QuickMoodTileService
import party.enzomtp.pawsitive.watch.tile.TelemetryControlTileService
import androidx.lifecycle.lifecycleScope
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

enum class WatchScreen {
    DASHBOARD,
    FREQUENCY_PICKER,
    PAIRING,
    QUICK_MOOD,
}

data class AmbientSnapshot(
    val bpm: Int? = null,
    val isRunning: Boolean = false,
    val isOffBody: Boolean = false,
    val isBatteryPaused: Boolean = false,
)

private val PawsitiveWearColorScheme = ColorScheme(
    primary = WatchColors.ActionPrimaryBg,
    onPrimary = WatchColors.ActionPrimaryContent,
    primaryContainer = WatchColors.SurfaceElevated,
    onPrimaryContainer = WatchColors.TextPrimary,
    secondary = WatchColors.HeartAccent,
    onSecondary = Color(0xFF1A070B),
    secondaryContainer = WatchColors.ActionStopBg,
    onSecondaryContainer = WatchColors.ActionStopContent,
    tertiary = WatchColors.LiveGreen,
    onTertiary = Color(0xFF0A2012),
    background = WatchColors.Background,
    onBackground = WatchColors.TextPrimary,
    surfaceContainerLow = Color(0xFF141518),
    surfaceContainer = WatchColors.Surface,
    surfaceContainerHigh = WatchColors.SurfaceElevated,
    onSurface = WatchColors.TextPrimary,
    onSurfaceVariant = WatchColors.TextSecondary,
    outline = Color(0xFF3A3D45),
    outlineVariant = Color(0xFF26282E),
    error = WatchColors.HeartAccent,
    onError = Color(0xFF1A070B),
    errorContainer = WatchColors.ActionStopBg,
    onErrorContainer = WatchColors.ActionStopContent,
)

class MainActivity : ComponentActivity() {

    private lateinit var prefs: WatchPreferences
    private lateinit var bufferDb: TelemetryBufferDatabase
    private lateinit var passiveManager: PassiveMonitoringManager
    private lateinit var phoneCompanionClient: PhoneCompanionClient
    private val networkClient = TelemetryNetworkClient()
    private val requestedScreenState = mutableStateOf<WatchScreen?>(null)
    private val isAmbientState = mutableStateOf(false)
    private val ambientSnapshotState = mutableStateOf(AmbientSnapshot())
    private var ambientObserver: AmbientLifecycleObserver? = null

    private val ambientCallback = object : AmbientLifecycleObserver.AmbientLifecycleCallback {
        override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
            ambientSnapshotState.value = captureAmbientSnapshot()
            isAmbientState.value = true
        }

        override fun onExitAmbient() {
            isAmbientState.value = false
        }

        override fun onUpdateAmbient() {
            // Re-reads latest BPM snapshot strictly on ambient minute tick (zero 1Hz recomposition)
            ambientSnapshotState.value = captureAmbientSnapshot()
        }
    }

    private fun captureAmbientSnapshot(): AmbientSnapshot {
        return AmbientSnapshot(
            bpm = TelemetryRuntimeState.currentBpm.value,
            isRunning = TelemetryRuntimeState.isRunning.value,
            isOffBody = TelemetryRuntimeState.isOffBody.value,
            isBatteryPaused = TelemetryRuntimeState.batteryAdaptationMode.value == BatteryAdaptationMode.CRITICAL_PAUSED,
        )
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val bodyGranted = grants[Manifest.permission.BODY_SENSORS] == true || hasBodySensorsPermission()
        if (!bodyGranted) {
            Toast.makeText(this, "Body sensors permission required", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasBackgroundSensorPermission()) {
            backgroundSensorLauncher.launch(Manifest.permission.BODY_SENSORS_BACKGROUND)
        } else {
            startTelemetryForegroundService()
        }
    }

    private val backgroundSensorLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        if (hasBodySensorsPermission()) {
            startTelemetryForegroundService()
        }
    }

    private val passivePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val bodyGranted = grants[Manifest.permission.BODY_SENSORS] == true || hasBodySensorsPermission()
        val stepsGranted = grants[Manifest.permission.ACTIVITY_RECOGNITION] == true || hasActivityRecognitionPermission()
        if (!bodyGranted && !stepsGranted) {
            Toast.makeText(this, "Sensor permission required for Passive Mode", Toast.LENGTH_SHORT).show()
            prefs.setPassiveModeEnabled(false)
            TelemetryRuntimeState.updatePassiveMode(false)
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            val ok = passiveManager.enablePassiveMonitoring(includeSteps = stepsGranted)
            if (!ok) {
                Toast.makeText(this@MainActivity, "Passive monitoring unsupported on device", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = WatchPreferences.getInstance(this)
        bufferDb = TelemetryBufferDatabase(this)
        passiveManager = PassiveMonitoringManager(this)
        phoneCompanionClient = PhoneCompanionClient(this)
        TelemetryRuntimeState.updateFrequency(prefs.getSamplingFrequency())
        TelemetryRuntimeState.updateBattery(BatteryMonitor(this).readImmediateBatteryPercent())
        TelemetryRuntimeState.updatePassiveMode(prefs.isPassiveModeEnabled())
        TelemetryRuntimeState.updateDailySteps(prefs.getDailySteps())
        handleLaunchIntent(intent)

        // Pull latest phone-pushed config (if any) & drain queued offline moods on launch
        lifecycleScope.launch {
            phoneCompanionClient.pullLatestConfigFromDataClient()
            phoneCompanionClient.flushPendingMoods()
        }

        ambientObserver = AmbientLifecycleObserver(this, ambientCallback).also {
            lifecycle.addObserver(it)
        }

        setContent {
            MaterialTheme(colorScheme = PawsitiveWearColorScheme) {
                WatchRootApp(
                    prefs = prefs,
                    networkClient = networkClient,
                    phoneCompanionClient = phoneCompanionClient,
                    isAmbient = isAmbientState.value,
                    ambientSnapshot = ambientSnapshotState.value,
                    requestedScreen = requestedScreenState.value,
                    onConsumeRequestedScreen = { requestedScreenState.value = null },
                    onStartRequested = { requestPermissionsAndStart() },
                    onStopRequested = { stopTelemetryForegroundService() },
                    onFrequencyChanged = { freq -> updateSamplingFrequency(freq) },
                    onPassiveModeToggled = { enabled -> togglePassiveMode(enabled) },
                    onSubmitMood = { payload -> phoneCompanionClient.sendMoodCheckInOrQueue(payload) },
                    onUnpairRequested = { unpairAndWipeLocalState() },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent?.getStringExtra(EXTRA_OPEN_SCREEN) == SCREEN_QUICK_MOOD) {
            requestedScreenState.value = WatchScreen.QUICK_MOOD
        }
    }

    override fun onDestroy() {
        try {
            bufferDb.close()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private suspend fun unpairAndWipeLocalState() {
        stopTelemetryForegroundService()
        passiveManager.disablePassiveMonitoring()
        val serverUrl = prefs.getServerUrl()
        val token = prefs.getApiToken()
        val allowLan = prefs.isAllowCleartextLan()
        if (serverUrl.isNotBlank() && token.isNotBlank()) {
            networkClient.revokeToken(serverUrl, token, allowCleartextLan = allowLan)
        }
        prefs.clearApiToken()
        withContext(Dispatchers.IO) {
            try {
                bufferDb.clearAll()
            } catch (_: Exception) {
            }
            val moodQueue = PendingMoodQueue(applicationContext)
            try {
                moodQueue.clearAll()
            } catch (_: Exception) {
            } finally {
                try {
                    moodQueue.close()
                } catch (_: Exception) {
                }
            }
        }
        TelemetryRuntimeState.resetAfterUnpair()
        TelemetryControlTileService.requestUpdate(this)
        QuickMoodTileService.requestUpdate(this)
        PawsitiveComplicationService.requestUpdate(this)
    }

    private fun hasBodySensorsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.BODY_SENSORS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasBackgroundSensorPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.BODY_SENSORS_BACKGROUND
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasActivityRecognitionPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACTIVITY_RECOGNITION
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun togglePassiveMode(enable: Boolean) {
        if (!enable) {
            lifecycleScope.launch {
                passiveManager.disablePassiveMonitoring()
            }
            return
        }
        val missing = mutableListOf<String>()
        if (!hasBodySensorsPermission()) {
            missing.add(Manifest.permission.BODY_SENSORS)
        }
        if (!hasActivityRecognitionPermission()) {
            missing.add(Manifest.permission.ACTIVITY_RECOGNITION)
        }
        if (missing.isNotEmpty()) {
            passivePermissionLauncher.launch(missing.toTypedArray())
        } else {
            lifecycleScope.launch {
                val ok = passiveManager.enablePassiveMonitoring(includeSteps = true)
                if (!ok) {
                    Toast.makeText(this@MainActivity, "Passive monitoring unsupported on device", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun requestPermissionsAndStart() {
        val missingPerms = mutableListOf<String>()
        if (!hasBodySensorsPermission()) {
            missingPerms.add(Manifest.permission.BODY_SENSORS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (missingPerms.isNotEmpty()) {
            permissionLauncher.launch(missingPerms.toTypedArray())
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasBackgroundSensorPermission()) {
            backgroundSensorLauncher.launch(Manifest.permission.BODY_SENSORS_BACKGROUND)
        } else {
            startTelemetryForegroundService()
        }
    }

    private fun startTelemetryForegroundService() {
        val intent = Intent(this, HealthTelemetryForegroundService::class.java).apply {
            action = HealthTelemetryForegroundService.ACTION_START
        }
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Unable to start telemetry service", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopTelemetryForegroundService() {
        val intent = Intent(this, HealthTelemetryForegroundService::class.java).apply {
            action = HealthTelemetryForegroundService.ACTION_STOP
        }
        try {
            startService(intent)
        } catch (_: Exception) {
            stopService(Intent(this, HealthTelemetryForegroundService::class.java))
        }
    }

    private fun updateSamplingFrequency(freq: SamplingFrequency) {
        prefs.setSamplingFrequency(freq)
        TelemetryRuntimeState.updateFrequency(freq)
        if (TelemetryRuntimeState.isRunning.value) {
            val intent = Intent(this, HealthTelemetryForegroundService::class.java).apply {
                action = HealthTelemetryForegroundService.ACTION_UPDATE_FREQUENCY
                putExtra(HealthTelemetryForegroundService.EXTRA_FREQUENCY_ID, freq.id)
            }
            try {
                startService(intent)
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        internal const val ACTION_REMOTE_INPUT = "android.support.wearable.input.action.REMOTE_INPUT"
        internal const val EXTRA_REMOTE_INPUTS = "android.support.wearable.input.extra.REMOTE_INPUTS"
        internal const val EXTRA_TITLE = "android.support.wearable.input.extra.TITLE"
        internal const val REMOTE_INPUT_SERVER_URL = "server_url"
        internal const val REMOTE_INPUT_MOOD_NOTE = "mood_note"
        const val EXTRA_OPEN_SCREEN = "extra_open_screen"
        const val SCREEN_QUICK_MOOD = "quick_mood"
    }
}

@Composable
fun WatchRootApp(
    prefs: WatchPreferences,
    networkClient: TelemetryNetworkClient,
    phoneCompanionClient: PhoneCompanionClient,
    isAmbient: Boolean,
    ambientSnapshot: AmbientSnapshot,
    requestedScreen: WatchScreen?,
    onConsumeRequestedScreen: () -> Unit,
    onStartRequested: () -> Unit,
    onStopRequested: () -> Unit,
    onFrequencyChanged: (SamplingFrequency) -> Unit,
    onPassiveModeToggled: (Boolean) -> Unit,
    onSubmitMood: suspend (MoodCheckInPayload) -> Boolean,
    onUnpairRequested: suspend () -> Unit,
) {
    AppScaffold(
        timeText = { TimeText() },
    ) {
        if (isAmbient) {
            AmbientDashboardScreen(snapshot = ambientSnapshot)
            return@AppScaffold
        }

        var currentScreen by remember { mutableStateOf(WatchScreen.DASHBOARD) }

        LaunchedEffect(requestedScreen) {
            if (requestedScreen != null) {
                currentScreen = requestedScreen
                onConsumeRequestedScreen()
            }
        }

        BackHandler(enabled = currentScreen != WatchScreen.DASHBOARD) {
            currentScreen = WatchScreen.DASHBOARD
        }

        when (currentScreen) {
            WatchScreen.DASHBOARD -> DashboardScreen(
                prefs = prefs,
                onStartRequested = onStartRequested,
                onStopRequested = onStopRequested,
                onOpenFrequencyPicker = { currentScreen = WatchScreen.FREQUENCY_PICKER },
                onOpenPairing = { currentScreen = WatchScreen.PAIRING },
                onOpenQuickMood = { currentScreen = WatchScreen.QUICK_MOOD },
            )
            WatchScreen.FREQUENCY_PICKER -> FrequencyPickerScreen(
                prefs = prefs,
                selected = TelemetryRuntimeState.frequency.collectAsStateWithLifecycle().value,
                onSelect = { freq ->
                    onFrequencyChanged(freq)
                    currentScreen = WatchScreen.DASHBOARD
                },
                onPassiveModeToggled = onPassiveModeToggled,
                onBack = { currentScreen = WatchScreen.DASHBOARD }
            )
            WatchScreen.PAIRING -> PairingScreen(
                prefs = prefs,
                networkClient = networkClient,
                phoneCompanionClient = phoneCompanionClient,
                onUnpairRequested = onUnpairRequested,
                onBack = { currentScreen = WatchScreen.DASHBOARD }
            )
            WatchScreen.QUICK_MOOD -> QuickMoodScreen(
                prefs = prefs,
                onSubmitMood = onSubmitMood,
                onBack = { currentScreen = WatchScreen.DASHBOARD },
            )
        }
    }
}

/**
 * Low-bit, burn-in-safe Always-On Display (Ambient Mode) face driven solely by
 * `AmbientLifecycleCallback.onEnterAmbient` / `onUpdateAmbient` snapshots (zero 1Hz recomposition).
 */
@Composable
private fun AmbientDashboardScreen(snapshot: AmbientSnapshot) {
    val bpm = snapshot.bpm
    val isRunning = snapshot.isRunning
    val isOffBody = snapshot.isOffBody
    val isBatteryPaused = snapshot.isBatteryPaused
    val hasReading = bpm != null && bpm > 0 && !isOffBody && !isBatteryPaused

    ScreenScaffold {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(WatchColors.Background),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    HeartVectorIcon(
                        tint = WatchColors.AmbientText,
                        size = 18.dp,
                        outlined = true,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (hasReading) "$bpm" else "--",
                        color = WatchColors.AmbientText,
                        style = TextStyle(
                            fontSize = 48.sp,
                            fontWeight = FontWeight.Light,
                            lineHeight = 48.sp,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = when {
                        isBatteryPaused -> "Low battery"
                        isOffBody -> "Off wrist"
                        isRunning -> "bpm"
                        else -> "Standby"
                    },
                    color = WatchColors.TextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun BpmReadout(isRunning: Boolean, isBatteryPaused: Boolean) {
    val bpm by TelemetryRuntimeState.currentBpm.collectAsStateWithLifecycle()
    val isOffBody by TelemetryRuntimeState.isOffBody.collectAsStateWithLifecycle()
    val hasReading = bpm != null && bpm!! > 0 && !isOffBody && !isBatteryPaused

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        HeartVectorIcon(
            tint = if (isRunning && !isOffBody && !isBatteryPaused) WatchColors.HeartAccent else WatchColors.TextMuted,
            size = 20.dp,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Row(
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(
                text = if (hasReading) "$bpm" else "--",
                color = if (hasReading) WatchColors.TextPrimary else WatchColors.TextMuted,
                style = TextStyle(
                    fontSize = 52.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 52.sp,
                    fontFeatureSettings = "tnum",
                ),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = "bpm",
                color = WatchColors.TextMuted,
                fontSize = 13.sp,
                fontWeight = FontWeight.Normal,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
    }
}

@Composable
fun DashboardScreen(
    prefs: WatchPreferences,
    onStartRequested: () -> Unit,
    onStopRequested: () -> Unit,
    onOpenFrequencyPicker: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenQuickMood: () -> Unit,
) {
    val isRunning by TelemetryRuntimeState.isRunning.collectAsStateWithLifecycle()
    val isOffBody by TelemetryRuntimeState.isOffBody.collectAsStateWithLifecycle()
    val battery by TelemetryRuntimeState.batteryPercent.collectAsStateWithLifecycle()
    val freq by TelemetryRuntimeState.frequency.collectAsStateWithLifecycle()
    val effectiveFreq by TelemetryRuntimeState.effectiveFrequency.collectAsStateWithLifecycle()
    val batteryMode by TelemetryRuntimeState.batteryAdaptationMode.collectAsStateWithLifecycle()
    val connState by TelemetryRuntimeState.connectionState.collectAsStateWithLifecycle()
    val bufferedCount by TelemetryRuntimeState.bufferedCount.collectAsStateWithLifecycle()
    val hrvRmssd by TelemetryRuntimeState.currentHrvRmssd.collectAsStateWithLifecycle()
    val dailySteps by TelemetryRuntimeState.dailySteps.collectAsStateWithLifecycle()
    val passiveEnabled by prefs.passiveModeEnabled.collectAsStateWithLifecycle()
    val todayMood by prefs.todayMoodScore.collectAsStateWithLifecycle()
    val apiToken by prefs.apiToken.collectAsStateWithLifecycle()
    val serverUrl by prefs.serverUrl.collectAsStateWithLifecycle()

    val isPaired = apiToken.isNotBlank() && serverUrl.isNotBlank()
    val isAuthExpired = connState == TransportConnectionState.AUTH_EXPIRED
    val isBatteryPaused = isRunning && batteryMode == BatteryAdaptationMode.CRITICAL_PAUSED
    val isEcoStepped = isRunning && batteryMode == BatteryAdaptationMode.POWER_SAVE_STEP

    val (statusText, dotColor) = when {
        isAuthExpired -> "Auth expired — Re-pair" to WatchColors.HeartAccent
        isBatteryPaused -> "Battery low — Paused" to WatchColors.WarningAmber
        !isPaired -> "Not paired" to WatchColors.WarningAmber
        !isRunning && passiveEnabled -> "Passive" to WatchColors.LiveGreen
        !isRunning -> "Standby" to WatchColors.TextMuted
        isOffBody -> "Off wrist" to WatchColors.TextMuted
        connState == TransportConnectionState.LIVE_WS -> "Live" to WatchColors.LiveGreen
        connState == TransportConnectionState.LIVE_REST -> "Live" to WatchColors.LiveGreen
        connState == TransportConnectionState.BUFFERING_OFFLINE -> "Queued ($bufferedCount)" to WatchColors.WarningAmber
        else -> "Connecting" to WatchColors.TextSecondary
    }

    val shownFreq = if (isRunning) effectiveFreq else freq
    val cadenceShort = when (shownFreq) {
        SamplingFrequency.REALTIME -> "RT"
        else -> shownFreq.id
    }

    val biometricsStrip = remember(hrvRmssd, dailySteps) {
        val parts = mutableListOf<String>()
        if (hrvRmssd != null && hrvRmssd!! > 0.0) {
            parts.add("HRV ${hrvRmssd!!.roundToInt()}ms")
        }
        if (dailySteps != null && dailySteps!! > 0L) {
            val formattedSteps = NumberFormat.getIntegerInstance(Locale.getDefault()).format(dailySteps)
            parts.add("$formattedSteps steps")
        }
        parts.joinToString(" · ")
    }

    val footerText = when {
        isAuthExpired -> "Tap link to re-pair"
        isBatteryPaused -> "Paused below 5% battery"
        !isPaired -> "Tap link to pair"
        isEcoStepped -> "Eco · ${effectiveFreq.label}"
        isRunning && effectiveFreq.useWebSocket -> "WebSocket · ${effectiveFreq.label}"
        isRunning -> "HTTP · ${effectiveFreq.label}"
        passiveEnabled -> "Passive Health Services"
        else -> freq.label
    }

    ScreenScaffold {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(WatchColors.Background)
                .padding(top = 26.dp, bottom = 14.dp, start = 14.dp, end = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = statusText,
                        color = when {
                            isAuthExpired -> WatchColors.HeartAccent
                            isBatteryPaused -> WatchColors.WarningAmber
                            else -> WatchColors.TextSecondary
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (battery != null && !isAuthExpired) {
                        Text(
                            text = " · $battery%",
                            color = if (isBatteryPaused || isEcoStepped) WatchColors.WarningAmber else WatchColors.TextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal,
                        )
                    }
                }

                // Centerpiece heart-rate readout + subtle HRV/Steps metrics strip + Quick Mood shortcut
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    BpmReadout(isRunning = isRunning, isBatteryPaused = isBatteryPaused)
                    if (biometricsStrip.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = biometricsStrip,
                            color = WatchColors.TextSecondary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    FilledTonalButton(
                        onClick = onOpenQuickMood,
                        modifier = Modifier.height(26.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = WatchColors.Surface,
                            contentColor = WatchColors.TextPrimary,
                        ),
                    ) {
                        Text(
                            text = if (todayMood != null) "Mood $todayMood/5" else "Log mood",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }

                // Bottom ergonomic Wear M3 3-button control dock
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        // Left: Sampling interval
                        FilledTonalIconButton(
                            onClick = onOpenFrequencyPicker,
                            modifier = Modifier.size(44.dp),
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = WatchColors.Surface,
                                contentColor = if (isEcoStepped) WatchColors.WarningAmber else WatchColors.TextPrimary,
                            ),
                        ) {
                            Text(
                                text = cadenceShort,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isEcoStepped) WatchColors.WarningAmber else WatchColors.TextPrimary,
                            )
                        }

                        // Center: Primary Start / Stop toggle
                        FilledIconButton(
                            onClick = {
                                if (isRunning) onStopRequested() else onStartRequested()
                            },
                            modifier = Modifier.size(54.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = if (isRunning) {
                                    WatchColors.ActionStopBg
                                } else {
                                    WatchColors.ActionPrimaryBg
                                },
                                contentColor = if (isRunning) {
                                    WatchColors.ActionStopContent
                                } else {
                                    WatchColors.ActionPrimaryContent
                                },
                            ),
                        ) {
                            if (isRunning) {
                                StopVectorIcon(
                                    tint = WatchColors.ActionStopContent,
                                    size = 20.dp,
                                )
                            } else {
                                PlayVectorIcon(
                                    tint = WatchColors.ActionPrimaryContent,
                                    size = 22.dp,
                                )
                            }
                        }

                        // Right: Server pairing
                        FilledTonalIconButton(
                            onClick = onOpenPairing,
                            modifier = Modifier.size(44.dp),
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = if (isAuthExpired) WatchColors.ActionStopBg else WatchColors.Surface,
                                contentColor = when {
                                    isAuthExpired -> WatchColors.HeartAccent
                                    isPaired -> WatchColors.LiveGreen
                                    else -> WatchColors.WarningAmber
                                },
                            ),
                        ) {
                            LinkVectorIcon(
                                tint = when {
                                    isAuthExpired -> WatchColors.HeartAccent
                                    isPaired -> WatchColors.TextPrimary
                                    else -> WatchColors.WarningAmber
                                },
                                size = 18.dp,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = footerText,
                        color = when {
                            isAuthExpired -> WatchColors.HeartAccent
                            isBatteryPaused || isEcoStepped -> WatchColors.WarningAmber
                            else -> WatchColors.TextMuted
                        },
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalWearFoundationApi::class)
@Composable
fun FrequencyPickerScreen(
    prefs: WatchPreferences,
    selected: SamplingFrequency,
    onSelect: (SamplingFrequency) -> Unit,
    onPassiveModeToggled: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val listState = rememberScalingLazyListState()
    val focusRequester = remember { FocusRequester() }
    val adaptiveBattery by prefs.adaptiveBatteryEnabled.collectAsStateWithLifecycle()
    val passiveMode by prefs.passiveModeEnabled.collectAsStateWithLifecycle()

    ScreenScaffold(
        scrollState = listState,
        scrollIndicator = { ScrollIndicator(state = listState) },
    ) {
        ScalingLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(WatchColors.Background)
                .rotaryScrollable(
                    behavior = RotaryScrollableDefaults.behavior(scrollableState = listState),
                    focusRequester = focusRequester,
                )
                .requestFocusOnHierarchyActive(),
            state = listState,
            contentPadding = PaddingValues(top = 28.dp, bottom = 28.dp, start = 10.dp, end = 10.dp),
            autoCentering = AutoCenteringParams(itemIndex = 1),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item {
                ListHeader {
                    Text(
                        text = "Update rate",
                        color = WatchColors.TextSecondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            items(SamplingFrequency.entries, key = { it.id }) { freq ->
                val isSelected = freq == selected
                RadioButton(
                    selected = isSelected,
                    onSelect = { onSelect(freq) },
                    modifier = Modifier.fillMaxWidth(0.94f),
                    label = {
                        Text(
                            text = freq.label,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            fontSize = 13.sp,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (freq.useWebSocket) "WebSocket" else "HTTP",
                            fontSize = 10.sp,
                        )
                    },
                    colors = RadioButtonDefaults.radioButtonColors(
                        selectedContainerColor = WatchColors.SurfaceElevated,
                        selectedContentColor = WatchColors.TextPrimary,
                        selectedSecondaryContentColor = WatchColors.LiveGreen,
                        selectedControlColor = WatchColors.LiveGreen,
                        unselectedContainerColor = WatchColors.Surface,
                        unselectedContentColor = WatchColors.TextPrimary,
                        unselectedSecondaryContentColor = WatchColors.TextSecondary,
                        unselectedControlColor = WatchColors.TextMuted,
                    ),
                )
            }

            item {
                SwitchButton(
                    checked = adaptiveBattery,
                    onCheckedChange = { prefs.setAdaptiveBatteryEnabled(it) },
                    modifier = Modifier.fillMaxWidth(0.94f),
                    label = {
                        Text(
                            text = "Adaptive battery",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (adaptiveBattery) "Eco <20%, pause <5%" else "Always full rate",
                            fontSize = 10.sp,
                        )
                    },
                    colors = SwitchButtonDefaults.switchButtonColors(
                        checkedContainerColor = WatchColors.SurfaceElevated,
                        checkedContentColor = WatchColors.TextPrimary,
                        checkedSecondaryContentColor = WatchColors.LiveGreen,
                        uncheckedContainerColor = WatchColors.Surface,
                        uncheckedContentColor = WatchColors.TextPrimary,
                        uncheckedSecondaryContentColor = WatchColors.TextMuted,
                    ),
                )
            }

            item {
                SwitchButton(
                    checked = passiveMode,
                    onCheckedChange = { onPassiveModeToggled(it) },
                    modifier = Modifier.fillMaxWidth(0.94f),
                    label = {
                        Text(
                            text = "Passive mode",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (passiveMode) "Low-power HR + Steps" else "Off (active only)",
                            fontSize = 10.sp,
                        )
                    },
                    colors = SwitchButtonDefaults.switchButtonColors(
                        checkedContainerColor = WatchColors.SurfaceElevated,
                        checkedContentColor = WatchColors.TextPrimary,
                        checkedSecondaryContentColor = WatchColors.LiveGreen,
                        uncheckedContainerColor = WatchColors.Surface,
                        uncheckedContentColor = WatchColors.TextPrimary,
                        uncheckedSecondaryContentColor = WatchColors.TextMuted,
                    ),
                )
            }

            item {
                Spacer(modifier = Modifier.height(4.dp))
                FilledTonalButton(
                    onClick = onBack,
                    modifier = Modifier.fillMaxWidth(0.60f),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = WatchColors.SurfaceElevated,
                        contentColor = WatchColors.TextPrimary,
                    )
                ) {
                    Text("Back", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}

@OptIn(ExperimentalWearFoundationApi::class)
@Composable
fun PairingScreen(
    prefs: WatchPreferences,
    networkClient: TelemetryNetworkClient,
    phoneCompanionClient: PhoneCompanionClient,
    onUnpairRequested: suspend () -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val listState = rememberScalingLazyListState()
    val focusRequester = remember { FocusRequester() }
    val serverUrl by prefs.serverUrl.collectAsStateWithLifecycle()
    val apiToken by prefs.apiToken.collectAsStateWithLifecycle()
    val allowCleartextLan by prefs.allowCleartextLan.collectAsStateWithLifecycle()
    val companionSyncedAt by prefs.companionSyncedAtMs.collectAsStateWithLifecycle()

    var pairCode by remember { mutableStateOf<String?>(null) }
    var deviceSecret by remember { mutableStateOf<String?>(null) }
    var healthState by remember { mutableStateOf<TelemetryNetworkClient.HealthCheckResult?>(null) }
    var statusMsg by remember {
        mutableStateOf(
            when {
                serverUrl.isBlank() -> "Set your server URL first"
                apiToken.isNotBlank() -> serverUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')
                else -> "Get a 6-digit code to link"
            }
        )
    }
    var polling by remember { mutableStateOf(false) }

    val serverUrlInputLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val entered = RemoteInput.getResultsFromIntent(result.data)
                ?.getCharSequence(MainActivity.REMOTE_INPUT_SERVER_URL)
                ?.toString()
                ?.trim()
                .orEmpty()
            val candidate = if (entered.isNotEmpty() && !entered.contains("://")) {
                "https://$entered"
            } else {
                entered
            }
            val saved = prefs.setServerUrl(candidate, allowCleartextLan = prefs.isAllowCleartextLan())
            if (saved) {
                polling = false
                pairCode = null
                deviceSecret = null
                statusMsg = if (candidate.isBlank()) "Server URL cleared" else "Server URL saved"
            } else {
                statusMsg = if (prefs.isAllowCleartextLan()) {
                    "Invalid URL (HTTPS or LAN HTTP)"
                } else {
                    "Invalid URL (HTTPS required)"
                }
            }
        }
    }

    LaunchedEffect(serverUrl, allowCleartextLan) {
        if (serverUrl.isBlank()) {
            healthState = null
            // Auto-pull or request server URL from connected phone companion over Bluetooth
            val pulled = phoneCompanionClient.pullLatestConfigFromDataClient()
            if (!pulled) {
                val requested = phoneCompanionClient.requestConfigFromPhone()
                if (requested > 0) {
                    statusMsg = "Syncing server from phone..."
                }
            }
        } else {
            healthState = networkClient.checkServerHealth(
                serverBaseUrl = serverUrl,
                clientVersion = BuildConfig.VERSION_NAME,
                clientProtocolVersion = TelemetryNetworkClient.SUPPORTED_PROTOCOL_VERSION,
                allowCleartextLan = allowCleartextLan,
            )
        }
    }

    LaunchedEffect(pairCode, deviceSecret, polling) {
        val code = pairCode
        val secret = deviceSecret
        if (code != null && !secret.isNullOrBlank() && polling) {
            var attempts = 0
            while (polling && attempts < 240) {
                attempts++
                delay(2_500L)
                val currentServerUrl = prefs.getServerUrl()
                val allowLan = prefs.isAllowCleartextLan()
                val result = networkClient.pollPairingCode(
                    serverBaseUrl = currentServerUrl,
                    code = code,
                    deviceSecret = secret,
                    allowCleartextLan = allowLan,
                )
                if (result.approved && !result.accessToken.isNullOrBlank()) {
                    val stored = prefs.setApiToken(result.accessToken)
                    if (stored) {
                        if (!result.serverUrl.isNullOrBlank()) {
                            prefs.setServerUrl(result.serverUrl, allowCleartextLan = allowLan)
                        }
                        if (TelemetryRuntimeState.connectionState.value == TransportConnectionState.AUTH_EXPIRED) {
                            TelemetryRuntimeState.updateConnectionState(TransportConnectionState.IDLE)
                        }
                        polling = false
                        statusMsg = "Paired"
                    } else {
                        polling = false
                        statusMsg = "Keystore save failed"
                    }
                    break
                } else if (result.authRejected) {
                    polling = false
                    statusMsg = "Pairing rejected"
                    break
                } else if (result.expired) {
                    polling = false
                    statusMsg = "Code expired"
                    break
                } else if (result.rateLimited) {
                    statusMsg = "Waiting..."
                    delay(5_000L)
                }
            }
            if (polling) {
                polling = false
                statusMsg = "Code timed out"
            }
        }
    }

    val serverDisplay = serverUrl
        .removePrefix("https://")
        .removePrefix("http://")
        .trimEnd('/')
        .ifBlank { "Not configured" }

    val compatibility = TelemetryNetworkClient.resolveCompatibilityUiState(
        health = healthState,
        serverUrl = serverUrl,
        clientVersion = BuildConfig.VERSION_NAME,
    )

    ScreenScaffold(
        scrollState = listState,
        scrollIndicator = { ScrollIndicator(state = listState) },
    ) {
        ScalingLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(WatchColors.Background)
                .rotaryScrollable(
                    behavior = RotaryScrollableDefaults.behavior(scrollableState = listState),
                    focusRequester = focusRequester,
                )
                .requestFocusOnHierarchyActive(),
            state = listState,
            contentPadding = PaddingValues(top = 28.dp, bottom = 28.dp, start = 12.dp, end = 12.dp),
            autoCentering = AutoCenteringParams(itemIndex = 1),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                ListHeader {
                    Text(
                        text = if (apiToken.isNotBlank()) "Server" else "Pair watch",
                        color = WatchColors.TextSecondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            // Phone companion Bluetooth sync button (pulls /pawsitive/config & requests live push from phone App)
            item {
                FilledTonalButton(
                    onClick = {
                        scope.launch {
                            statusMsg = "Checking phone..."
                            val synced = phoneCompanionClient.pullLatestConfigFromDataClient()
                            val requested = if (!synced) phoneCompanionClient.requestConfigFromPhone() else 0
                            val flushed = phoneCompanionClient.flushPendingMoods()
                            statusMsg = when {
                                synced -> "Synced from phone"
                                requested > 0 -> "Requested server from phone..."
                                flushed > 0 -> "Sent $flushed queued mood(s)"
                                else -> "Open Pawsitive on phone"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(0.94f),
                    label = {
                        Text(
                            text = "Sync from phone",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (companionSyncedAt > 0L) "Companion linked" else "Bluetooth auto-pair",
                            fontSize = 10.sp,
                            color = if (companionSyncedAt > 0L) WatchColors.LiveGreen else WatchColors.TextSecondary,
                        )
                    },
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = WatchColors.Surface,
                        contentColor = WatchColors.TextPrimary,
                    ),
                )
            }

            // Server URL editor button (Wear OS RemoteInput)
            item {
                FilledTonalButton(
                    onClick = {
                        val remoteInput = RemoteInput.Builder(MainActivity.REMOTE_INPUT_SERVER_URL)
                            .setLabel("https://your-server")
                            .build()
                        val intent = Intent(MainActivity.ACTION_REMOTE_INPUT).apply {
                            putExtra(MainActivity.EXTRA_TITLE, "Server URL")
                            putExtra(MainActivity.EXTRA_REMOTE_INPUTS, arrayOf(remoteInput))
                        }
                        try {
                            serverUrlInputLauncher.launch(intent)
                        } catch (_: Exception) {
                            statusMsg = "Voice/keyboard input unavailable"
                        }
                    },
                    modifier = Modifier.fillMaxWidth(0.94f),
                    label = {
                        Text(
                            text = "Server URL",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = serverDisplay,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (serverUrl.isBlank()) WatchColors.WarningAmber else WatchColors.TextSecondary,
                        )
                    },
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = WatchColors.Surface,
                        contentColor = WatchColors.TextPrimary,
                    ),
                )
            }

            // Pairing code display
            item {
                val formattedCode = pairCode?.let {
                    if (it.length == 6) "${it.substring(0, 3)} ${it.substring(3, 6)}" else it
                } ?: "··· ···"
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth(0.88f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(WatchColors.Surface)
                        .padding(vertical = 10.dp)
                ) {
                    Text(
                        text = formattedCode,
                        color = if (pairCode != null) WatchColors.TextPrimary else WatchColors.TextMuted,
                        style = TextStyle(
                            fontSize = 24.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 2.sp,
                        ),
                        textAlign = TextAlign.Center,
                    )
                }
            }

            item {
                Text(
                    text = statusMsg,
                    color = when (statusMsg) {
                        "Paired" -> WatchColors.LiveGreen
                        "Pairing rejected", "Keystore save failed" -> WatchColors.HeartAccent
                        else -> WatchColors.TextSecondary
                    },
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 10.dp)
                )
            }

            item {
                Button(
                    onClick = {
                        val currentUrl = prefs.getServerUrl()
                        if (currentUrl.isBlank()) {
                            statusMsg = "Set server URL first"
                            return@Button
                        }
                        scope.launch {
                            statusMsg = "Requesting..."
                            val init = networkClient.requestPairingCode(
                                serverBaseUrl = currentUrl,
                                allowCleartextLan = prefs.isAllowCleartextLan(),
                            )
                            if (init != null) {
                                pairCode = init.code
                                deviceSecret = init.deviceSecret
                                polling = true
                                statusMsg = "Enter in web dashboard"
                            } else {
                                polling = false
                                statusMsg = "Server unreachable"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(0.84f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = WatchColors.ActionPrimaryBg,
                        contentColor = WatchColors.ActionPrimaryContent,
                    )
                ) {
                    Text(
                        text = if (pairCode == null) "Get code" else "New code",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            // Explicit opt-in for local LAN HTTP self-hosted setups
            item {
                SwitchButton(
                    checked = allowCleartextLan,
                    onCheckedChange = { prefs.setAllowCleartextLan(it) },
                    modifier = Modifier.fillMaxWidth(0.94f),
                    label = {
                        Text(
                            text = "Allow LAN HTTP",
                            fontSize = 11.sp,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (allowCleartextLan) "Enabled (local only)" else "HTTPS only",
                            fontSize = 10.sp,
                        )
                    },
                    colors = SwitchButtonDefaults.switchButtonColors(
                        checkedContainerColor = WatchColors.SurfaceElevated,
                        checkedContentColor = WatchColors.TextPrimary,
                        checkedSecondaryContentColor = WatchColors.WarningAmber,
                        uncheckedContainerColor = WatchColors.Surface,
                        uncheckedContentColor = WatchColors.TextPrimary,
                        uncheckedSecondaryContentColor = WatchColors.TextMuted,
                    ),
                )
            }

            // Unpair / Sign Out action (revokes token via /oauth2/revoke & wipes local credentials + queue)
            if (apiToken.isNotBlank()) {
                item {
                    Button(
                        onClick = {
                            polling = false
                            pairCode = null
                            deviceSecret = null
                            scope.launch {
                                statusMsg = "Unpairing..."
                                onUnpairRequested()
                                statusMsg = "Unpaired"
                            }
                        },
                        modifier = Modifier.fillMaxWidth(0.84f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = WatchColors.ActionStopBg,
                            contentColor = WatchColors.ActionStopContent,
                        )
                    ) {
                        Text("Unpair", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            // Protocol & version compatibility footer
            item {
                Text(
                    text = compatibility.label,
                    color = when (compatibility.status) {
                        CompatibilityStatus.COMPATIBLE -> WatchColors.LiveGreen
                        CompatibilityStatus.UPDATE_REQUIRED -> WatchColors.WarningAmber
                        CompatibilityStatus.CHECKING, CompatibilityStatus.OFFLINE -> WatchColors.TextMuted
                    },
                    fontSize = 10.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }

            item {
                FilledTonalButton(
                    onClick = {
                        polling = false
                        onBack()
                    },
                    modifier = Modifier.fillMaxWidth(0.60f),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = WatchColors.SurfaceElevated,
                        contentColor = WatchColors.TextPrimary,
                    )
                ) {
                    Text("Done", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}
