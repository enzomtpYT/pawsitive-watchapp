package party.enzomtp.pawsitive.watch.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.ambient.AmbientLifecycleObserver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.wear.compose.foundation.lazy.AutoCenteringParams
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.data.remote.TelemetryNetworkClient
import party.enzomtp.pawsitive.watch.model.SamplingFrequency
import party.enzomtp.pawsitive.watch.sensor.BatteryMonitor
import party.enzomtp.pawsitive.watch.service.HealthTelemetryForegroundService
import party.enzomtp.pawsitive.watch.service.TelemetryRuntimeState
import party.enzomtp.pawsitive.watch.service.TransportConnectionState

enum class WatchScreen {
    DASHBOARD,
    FREQUENCY_PICKER,
    PAIRING,
}

class MainActivity : ComponentActivity() {

    private lateinit var prefs: WatchPreferences
    private val networkClient = TelemetryNetworkClient()
    private val isAmbientState = mutableStateOf(false)
    private var ambientObserver: AmbientLifecycleObserver? = null

    private val ambientCallback = object : AmbientLifecycleObserver.AmbientLifecycleCallback {
        override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
            isAmbientState.value = true
        }

        override fun onExitAmbient() {
            isAmbientState.value = false
        }

        override fun onUpdateAmbient() {
            // Re-reads latest BPM snapshot on ambient minute tick
        }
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = WatchPreferences(this)
        TelemetryRuntimeState.updateFrequency(prefs.getSamplingFrequency())
        TelemetryRuntimeState.updateBattery(BatteryMonitor(this).readImmediateBatteryPercent())

        ambientObserver = AmbientLifecycleObserver(this, ambientCallback).also {
            lifecycle.addObserver(it)
        }

        setContent {
            MaterialTheme {
                WatchRootApp(
                    prefs = prefs,
                    networkClient = networkClient,
                    isAmbient = isAmbientState.value,
                    onStartRequested = { requestPermissionsAndStart() },
                    onStopRequested = { stopTelemetryForegroundService() },
                    onFrequencyChanged = { freq -> updateSamplingFrequency(freq) }
                )
            }
        }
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

    private fun requestPermissionsAndStart() {
        val missingPerms = mutableListOf<String>()
        if (!hasBodySensorsPermission()) {
            missingPerms.add(Manifest.permission.BODY_SENSORS)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) {
            missingPerms.add(Manifest.permission.ACTIVITY_RECOGNITION)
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
}

@Composable
fun WatchRootApp(
    prefs: WatchPreferences,
    networkClient: TelemetryNetworkClient,
    isAmbient: Boolean,
    onStartRequested: () -> Unit,
    onStopRequested: () -> Unit,
    onFrequencyChanged: (SamplingFrequency) -> Unit,
) {
    if (isAmbient) {
        AmbientDashboardScreen()
        return
    }

    var currentScreen by remember { mutableStateOf(WatchScreen.DASHBOARD) }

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
        )
        WatchScreen.FREQUENCY_PICKER -> FrequencyPickerScreen(
            selected = TelemetryRuntimeState.frequency.collectAsStateWithLifecycle().value,
            onSelect = { freq ->
                onFrequencyChanged(freq)
                currentScreen = WatchScreen.DASHBOARD
            },
            onBack = { currentScreen = WatchScreen.DASHBOARD }
        )
        WatchScreen.PAIRING -> PairingScreen(
            prefs = prefs,
            networkClient = networkClient,
            onBack = { currentScreen = WatchScreen.DASHBOARD }
        )
    }
}

/**
 * Low-bit, burn-in-safe Always-On Display (Ambient Mode) face:
 * pure OLED black canvas, outline-only heart icon, dimmed tabular BPM readout, zero bright fills.
 */
@Composable
private fun AmbientDashboardScreen() {
    val bpm by TelemetryRuntimeState.currentBpm.collectAsStateWithLifecycle()
    val isRunning by TelemetryRuntimeState.isRunning.collectAsStateWithLifecycle()
    val isOffBody by TelemetryRuntimeState.isOffBody.collectAsStateWithLifecycle()
    val hasReading = bpm != null && bpm!! > 0 && !isOffBody

    Scaffold(
        timeText = { TimeText() },
    ) {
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
private fun BpmReadout(isRunning: Boolean) {
    val bpm by TelemetryRuntimeState.currentBpm.collectAsStateWithLifecycle()
    val isOffBody by TelemetryRuntimeState.isOffBody.collectAsStateWithLifecycle()
    val hasReading = bpm != null && bpm!! > 0 && !isOffBody

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        HeartVectorIcon(
            tint = if (isRunning && !isOffBody) WatchColors.HeartAccent else WatchColors.TextMuted,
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
) {
    val isRunning by TelemetryRuntimeState.isRunning.collectAsStateWithLifecycle()
    val isOffBody by TelemetryRuntimeState.isOffBody.collectAsStateWithLifecycle()
    val battery by TelemetryRuntimeState.batteryPercent.collectAsStateWithLifecycle()
    val freq by TelemetryRuntimeState.frequency.collectAsStateWithLifecycle()
    val connState by TelemetryRuntimeState.connectionState.collectAsStateWithLifecycle()
    val bufferedCount by TelemetryRuntimeState.bufferedCount.collectAsStateWithLifecycle()
    val apiToken by prefs.apiToken.collectAsStateWithLifecycle()

    val isPaired = apiToken.isNotBlank()

    val (statusText, dotColor) = when {
        !isPaired -> "Not paired" to WatchColors.WarningAmber
        !isRunning -> "Standby" to WatchColors.TextMuted
        isOffBody -> "Off wrist" to WatchColors.TextMuted
        connState == TransportConnectionState.LIVE_WS -> "Live" to WatchColors.LiveGreen
        connState == TransportConnectionState.LIVE_REST -> "Live" to WatchColors.LiveGreen
        connState == TransportConnectionState.BUFFERING_OFFLINE -> "Queued ($bufferedCount)" to WatchColors.WarningAmber
        else -> "Connecting" to WatchColors.TextSecondary
    }

    val cadenceShort = when (freq) {
        SamplingFrequency.REALTIME -> "RT"
        else -> freq.id
    }

    val footerText = when {
        !isPaired -> "Tap link to pair"
        isRunning && freq.useWebSocket -> "WebSocket · ${freq.label}"
        isRunning -> "HTTP · ${freq.label}"
        else -> freq.label
    }

    Scaffold(
        timeText = { TimeText() },
    ) {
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
                // Subtle single-line status (no neon pill)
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
                        color = WatchColors.TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    if (battery != null) {
                        Text(
                            text = " · $battery%",
                            color = WatchColors.TextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal,
                        )
                    }
                }

                // Centerpiece heart-rate readout isolated in its own composable to scope 1Hz recompositions
                BpmReadout(isRunning = isRunning)

                // Bottom ergonomic 3-button control dock (fits round bezel naturally)
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        // Left: Sampling interval
                        Button(
                            onClick = onOpenFrequencyPicker,
                            modifier = Modifier.size(44.dp),
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                backgroundColor = WatchColors.Surface,
                                contentColor = WatchColors.TextPrimary,
                            ),
                        ) {
                            Text(
                                text = cadenceShort,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = WatchColors.TextPrimary,
                            )
                        }

                        // Center: Primary Start / Stop toggle
                        Button(
                            onClick = {
                                if (isRunning) onStopRequested() else onStartRequested()
                            },
                            modifier = Modifier.size(54.dp),
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                backgroundColor = if (isRunning) {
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
                        Button(
                            onClick = onOpenPairing,
                            modifier = Modifier.size(44.dp),
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                backgroundColor = WatchColors.Surface,
                                contentColor = if (isPaired) WatchColors.LiveGreen else WatchColors.WarningAmber,
                            ),
                        ) {
                            LinkVectorIcon(
                                tint = if (isPaired) WatchColors.TextPrimary else WatchColors.WarningAmber,
                                size = 18.dp,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = footerText,
                        color = WatchColors.TextMuted,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
fun FrequencyPickerScreen(
    selected: SamplingFrequency,
    onSelect: (SamplingFrequency) -> Unit,
    onBack: () -> Unit,
) {
    val listState = rememberScalingLazyListState()

    Scaffold(
        timeText = { TimeText() },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) }
    ) {
        ScalingLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(WatchColors.Background),
            state = listState,
            contentPadding = PaddingValues(top = 28.dp, bottom = 28.dp, start = 10.dp, end = 10.dp),
            autoCentering = AutoCenteringParams(itemIndex = 1),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item {
                Text(
                    text = "Update rate",
                    color = WatchColors.TextSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }

            items(SamplingFrequency.entries, key = { it.id }) { freq ->
                val isSelected = freq == selected
                Chip(
                    onClick = { onSelect(freq) },
                    modifier = Modifier.fillMaxWidth(0.92f),
                    label = {
                        Text(
                            text = freq.label,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            fontSize = 13.sp,
                            color = if (isSelected) WatchColors.ActionPrimaryContent else WatchColors.TextPrimary,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (freq.useWebSocket) "WebSocket" else "HTTP",
                            fontSize = 10.sp,
                            color = if (isSelected) Color(0xFF4B5563) else WatchColors.TextSecondary,
                        )
                    },
                    icon = if (isSelected) {
                        {
                            CheckVectorIcon(
                                tint = WatchColors.ActionPrimaryContent,
                                size = 15.dp,
                            )
                        }
                    } else null,
                    colors = if (isSelected) {
                        ChipDefaults.primaryChipColors(
                            backgroundColor = WatchColors.ActionPrimaryBg,
                            contentColor = WatchColors.ActionPrimaryContent,
                        )
                    } else {
                        ChipDefaults.secondaryChipColors(
                            backgroundColor = WatchColors.Surface,
                            contentColor = WatchColors.TextPrimary,
                        )
                    }
                )
            }

            item {
                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = onBack,
                    modifier = Modifier
                        .fillMaxWidth(0.55f)
                        .height(34.dp),
                    shape = RoundedCornerShape(17.dp),
                    colors = ButtonDefaults.secondaryButtonColors(
                        backgroundColor = WatchColors.SurfaceElevated,
                        contentColor = WatchColors.TextPrimary,
                    )
                ) {
                    Text("Back", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}

@Composable
fun PairingScreen(
    prefs: WatchPreferences,
    networkClient: TelemetryNetworkClient,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val listState = rememberScalingLazyListState()
    val serverUrl by prefs.serverUrl.collectAsStateWithLifecycle()
    val apiToken by prefs.apiToken.collectAsStateWithLifecycle()

    var pairCode by remember { mutableStateOf<String?>(null) }
    var statusMsg by remember {
        mutableStateOf(
            if (apiToken.isNotBlank()) {
                serverUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')
            } else {
                "Get a 6-digit code to link"
            }
        )
    }
    var polling by remember { mutableStateOf(false) }

    LaunchedEffect(pairCode, polling) {
        val code = pairCode
        if (code != null && polling) {
            var attempts = 0
            while (polling && attempts < 240) {
                attempts++
                delay(2_500L)
                val result = networkClient.pollPairingCode(prefs.getServerUrl(), code)
                if (result.approved && !result.accessToken.isNullOrBlank()) {
                    prefs.setApiToken(result.accessToken)
                    if (!result.serverUrl.isNullOrBlank()) {
                        prefs.setServerUrl(result.serverUrl)
                    }
                    polling = false
                    statusMsg = "Paired"
                    break
                } else if (result.expired) {
                    polling = false
                    statusMsg = "Code expired"
                    break
                }
            }
            if (polling) {
                polling = false
                statusMsg = "Code timed out"
            }
        }
    }

    Scaffold(
        timeText = { TimeText() },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) }
    ) {
        ScalingLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(WatchColors.Background),
            state = listState,
            contentPadding = PaddingValues(top = 28.dp, bottom = 28.dp, start = 12.dp, end = 12.dp),
            autoCentering = AutoCenteringParams(itemIndex = 1),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                Text(
                    text = if (apiToken.isNotBlank()) "Server" else "Pair watch",
                    color = WatchColors.TextSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            item {
                val formattedCode = pairCode?.let {
                    if (it.length == 6) "${it.substring(0, 3)} ${it.substring(3, 6)}" else it
                } ?: "··· ···"
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth(0.86f)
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
                    color = if (statusMsg == "Paired") WatchColors.LiveGreen else WatchColors.TextSecondary,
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
                        scope.launch {
                            statusMsg = "Requesting..."
                            val newCode = networkClient.requestPairingCode(prefs.getServerUrl())
                            if (newCode != null) {
                                pairCode = newCode
                                polling = true
                                statusMsg = "Enter in web dashboard"
                            } else {
                                polling = false
                                statusMsg = "Server unreachable"
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth(0.82f)
                        .height(38.dp),
                    shape = RoundedCornerShape(19.dp),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = WatchColors.ActionPrimaryBg,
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

            item {
                Button(
                    onClick = {
                        polling = false
                        onBack()
                    },
                    modifier = Modifier
                        .fillMaxWidth(0.55f)
                        .height(34.dp),
                    shape = RoundedCornerShape(17.dp),
                    colors = ButtonDefaults.secondaryButtonColors(
                        backgroundColor = WatchColors.SurfaceElevated,
                        contentColor = WatchColors.TextPrimary,
                    )
                ) {
                    Text("Done", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}
