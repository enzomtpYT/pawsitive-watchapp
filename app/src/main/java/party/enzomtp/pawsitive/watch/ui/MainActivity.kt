package party.enzomtp.pawsitive.watch.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val bodyGranted = grants[Manifest.permission.BODY_SENSORS] == true
        if (bodyGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            backgroundSensorLauncher.launch(Manifest.permission.BODY_SENSORS_BACKGROUND)
        }
        startTelemetryForegroundService()
    }

    private val backgroundSensorLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Proceed with foreground service even if background sensor grant is deferred
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = WatchPreferences(this)
        TelemetryRuntimeState.updateFrequency(prefs.getSamplingFrequency())
        TelemetryRuntimeState.updateBattery(BatteryMonitor(this).readImmediateBatteryPercent())

        setContent {
            MaterialTheme {
                WatchRootApp(
                    prefs = prefs,
                    networkClient = networkClient,
                    onStartRequested = { requestPermissionsAndStart() },
                    onStopRequested = { stopTelemetryForegroundService() },
                    onFrequencyChanged = { freq -> updateSamplingFrequency(freq) }
                )
            }
        }
    }

    private fun requestPermissionsAndStart() {
        val perms = mutableListOf(
            Manifest.permission.BODY_SENSORS,
            Manifest.permission.ACTIVITY_RECOGNITION,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun startTelemetryForegroundService() {
        val intent = Intent(this, HealthTelemetryForegroundService::class.java).apply {
            action = HealthTelemetryForegroundService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopTelemetryForegroundService() {
        val intent = Intent(this, HealthTelemetryForegroundService::class.java).apply {
            action = HealthTelemetryForegroundService.ACTION_STOP
        }
        startService(intent)
    }

    private fun updateSamplingFrequency(freq: SamplingFrequency) {
        prefs.setSamplingFrequency(freq)
        TelemetryRuntimeState.updateFrequency(freq)
        if (TelemetryRuntimeState.isRunning.value) {
            val intent = Intent(this, HealthTelemetryForegroundService::class.java).apply {
                action = HealthTelemetryForegroundService.ACTION_UPDATE_FREQUENCY
                putExtra(HealthTelemetryForegroundService.EXTRA_FREQUENCY_ID, freq.id)
            }
            startService(intent)
        }
    }
}

@Composable
fun WatchRootApp(
    prefs: WatchPreferences,
    networkClient: TelemetryNetworkClient,
    onStartRequested: () -> Unit,
    onStopRequested: () -> Unit,
    onFrequencyChanged: (SamplingFrequency) -> Unit,
) {
    var currentScreen by remember { mutableStateOf(WatchScreen.DASHBOARD) }

    when (currentScreen) {
        WatchScreen.DASHBOARD -> DashboardScreen(
            prefs = prefs,
            onStartRequested = onStartRequested,
            onStopRequested = onStopRequested,
            onOpenFrequencyPicker = { currentScreen = WatchScreen.FREQUENCY_PICKER },
            onOpenPairing = { currentScreen = WatchScreen.PAIRING },
        )
        WatchScreen.FREQUENCY_PICKER -> FrequencyPickerScreen(
            selected = TelemetryRuntimeState.frequency.collectAsState().value,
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

@Composable
fun DashboardScreen(
    prefs: WatchPreferences,
    onStartRequested: () -> Unit,
    onStopRequested: () -> Unit,
    onOpenFrequencyPicker: () -> Unit,
    onOpenPairing: () -> Unit,
) {
    val isRunning by TelemetryRuntimeState.isRunning.collectAsState()
    val bpm by TelemetryRuntimeState.currentBpm.collectAsState()
    val battery by TelemetryRuntimeState.batteryPercent.collectAsState()
    val freq by TelemetryRuntimeState.frequency.collectAsState()
    val connState by TelemetryRuntimeState.connectionState.collectAsState()
    val bufferedCount by TelemetryRuntimeState.bufferedCount.collectAsState()
    val apiToken by prefs.apiToken.collectAsState()

    val listState = rememberScalingLazyListState()

    val infiniteTransition = rememberInfiniteTransition(label = "heartPulse")
    val currentBpmVal = bpm ?: 0
    val beatDurationMs = if (currentBpmVal in 40..220) {
        (60_000 / currentBpmVal)
    } else {
        850
    }
    val heartScale by if (isRunning) {
        infiniteTransition.animateFloat(
            initialValue = 1.0f,
            targetValue = 1.18f,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = (beatDurationMs / 2).coerceIn(220, 550),
                    easing = FastOutSlowInEasing
                ),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pulse"
        )
    } else {
        remember { mutableStateOf(1.0f) }
    }

    val (statusLabel, statusColor, statusBg) = when {
        apiToken.isBlank() -> Triple("UNPAIRED", Color(0xFFFBBF24), Color(0x33FBBF24))
        !isRunning -> Triple("STANDBY", Color(0xFF94A3B8), Color(0x22FFFFFF))
        connState == TransportConnectionState.LIVE_WS -> Triple("LIVE • WS", Color(0xFF34D399), Color(0x3310B981))
        connState == TransportConnectionState.LIVE_REST -> Triple("LIVE • HTTP", Color(0xFF34D399), Color(0x3310B981))
        connState == TransportConnectionState.BUFFERING_OFFLINE -> Triple("QUEUE ($bufferedCount)", Color(0xFFF59E0B), Color(0x33F59E0B))
        else -> Triple("ACTIVE", Color(0xFF38BDF8), Color(0x330284C7))
    }

    Scaffold(
        timeText = { TimeText() },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) }
    ) {
        ScalingLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
            state = listState,
            autoCentering = AutoCenteringParams(itemIndex = 1),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Status & Battery Pill
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(statusBg)
                        .padding(horizontal = 10.dp, vertical = 3.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = statusLabel,
                        color = statusColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.5.sp
                    )
                    if (battery != null) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "•",
                            color = Color(0xFF64748B),
                            fontSize = 10.sp
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "⚡ $battery%",
                            color = Color(0xFFE2E8F0),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // Main Metric Centerpiece (Centered on Circular Screen)
            item {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.padding(vertical = 2.dp)
                ) {
                    Text(
                        text = "❤️",
                        fontSize = 26.sp,
                        modifier = Modifier.scale(heartScale)
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (bpm != null && bpm!! > 0) "${bpm}" else "--",
                        color = if (bpm != null && bpm!! > 0) Color.White else Color(0xFF94A3B8),
                        fontSize = 44.sp,
                        fontWeight = FontWeight.Black,
                        textAlign = TextAlign.Center,
                        lineHeight = 44.sp
                    )
                    Text(
                        text = "BEATS / MIN",
                        color = Color(0xFF64748B),
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                }
            }

            // Start / Stop Action Button
            item {
                Button(
                    onClick = {
                        if (isRunning) onStopRequested() else onStartRequested()
                    },
                    modifier = Modifier
                        .fillMaxWidth(0.82f)
                        .height(42.dp),
                    shape = RoundedCornerShape(21.dp),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (isRunning) Color(0xFFEF4444) else Color(0xFF059669)
                    )
                ) {
                    Text(
                        text = if (isRunning) "■  STOP STREAM" else "▶  START STREAM",
                        color = Color.White,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 12.sp,
                        letterSpacing = 0.5.sp
                    )
                }
            }

            // Cadence Chip
            item {
                Chip(
                    onClick = onOpenFrequencyPicker,
                    modifier = Modifier.fillMaxWidth(0.88f),
                    label = {
                        Text(
                            text = "Cadence: ${freq.label}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (freq.useWebSocket) "Real-Time WebSocket" else "HTTP Batch Interval",
                            fontSize = 10.sp,
                            color = Color(0xFF94A3B8)
                        )
                    },
                    colors = ChipDefaults.secondaryChipColors(
                        backgroundColor = Color(0xFF1E293B)
                    )
                )
            }

            // Pairing Chip
            item {
                Chip(
                    onClick = onOpenPairing,
                    modifier = Modifier.fillMaxWidth(0.88f),
                    label = {
                        Text(
                            text = if (apiToken.isNotBlank()) "Server Linked" else "Pair Watch",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    },
                    secondaryLabel = {
                        val host = prefs.getServerUrl()
                            .removePrefix("https://")
                            .removePrefix("http://")
                            .trimEnd('/')
                        Text(
                            text = if (apiToken.isNotBlank()) host else "Tap to pair 6-digit code",
                            fontSize = 10.sp,
                            color = if (apiToken.isNotBlank()) Color(0xFF34D399) else Color(0xFFFBBF24)
                        )
                    },
                    colors = ChipDefaults.secondaryChipColors(
                        backgroundColor = Color(0xFF1E293B)
                    )
                )
            }

            // Bottom clearance for round screen
            item {
                Spacer(modifier = Modifier.height(18.dp))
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
                .background(Color.Black),
            state = listState,
            autoCentering = AutoCenteringParams(itemIndex = 1),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item {
                Text(
                    text = "Sampling Cadence",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
                )
            }

            items(SamplingFrequency.entries) { freq ->
                val isSelected = freq == selected
                Chip(
                    onClick = { onSelect(freq) },
                    modifier = Modifier.fillMaxWidth(0.88f),
                    label = {
                        Text(
                            text = if (isSelected) "✓  ${freq.label}" else freq.label,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            fontSize = 13.sp
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (freq.useWebSocket) "Real-time WebSocket (1s)" else "Battery-saving HTTP (${freq.intervalMs / 1000}s)",
                            fontSize = 9.sp,
                            color = if (isSelected) Color(0xFFCCFBF1) else Color(0xFF94A3B8)
                        )
                    },
                    colors = if (isSelected) {
                        ChipDefaults.primaryChipColors(
                            backgroundColor = Color(0xFF0D9488),
                            contentColor = Color.White
                        )
                    } else {
                        ChipDefaults.secondaryChipColors(
                            backgroundColor = Color(0xFF1E293B)
                        )
                    }
                )
            }

            item {
                Button(
                    onClick = onBack,
                    modifier = Modifier
                        .fillMaxWidth(0.6f)
                        .height(36.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.secondaryButtonColors(
                        backgroundColor = Color(0xFF334155)
                    )
                ) {
                    Text("Back", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            item {
                Spacer(modifier = Modifier.height(14.dp))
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

    var pairCode by remember { mutableStateOf<String?>(null) }
    var statusMsg by remember { mutableStateOf("Tap 'Generate Code' to link with web app") }
    var polling by remember { mutableStateOf(false) }

    LaunchedEffect(pairCode, polling) {
        val code = pairCode
        if (code != null && polling) {
            while (polling) {
                delay(2_500L)
                val result = networkClient.pollPairingCode(prefs.getServerUrl(), code)
                if (result.approved && !result.accessToken.isNullOrBlank()) {
                    prefs.setApiToken(result.accessToken)
                    if (!result.serverUrl.isNullOrBlank()) {
                        prefs.setServerUrl(result.serverUrl)
                    }
                    polling = false
                    statusMsg = "Paired successfully!"
                    break
                } else if (result.expired) {
                    polling = false
                    statusMsg = "Code expired. Generate again."
                    break
                }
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
                .background(Color.Black),
            state = listState,
            autoCentering = AutoCenteringParams(itemIndex = 1),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item {
                Text(
                    text = "Pair Watch",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            item {
                val formattedCode = pairCode?.let {
                    if (it.length == 6) "${it.substring(0, 3)}  ${it.substring(3, 6)}" else it
                } ?: "---  ---"
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth(0.85f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF1E293B))
                        .padding(vertical = 10.dp)
                ) {
                    Text(
                        text = formattedCode,
                        color = Color(0xFF34D399),
                        fontSize = 24.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace,
                        textAlign = TextAlign.Center
                    )
                }
            }

            item {
                Text(
                    text = statusMsg,
                    color = Color(0xFF94A3B8),
                    fontSize = 10.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }

            item {
                Button(
                    onClick = {
                        scope.launch {
                            statusMsg = "Requesting code..."
                            val newCode = networkClient.requestPairingCode(prefs.getServerUrl())
                            if (newCode != null) {
                                pairCode = newCode
                                polling = true
                                statusMsg = "Enter code in WebUI > Heart Rate tab"
                            } else {
                                polling = false
                                statusMsg = "Cannot reach server"
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth(0.82f)
                        .height(38.dp),
                    shape = RoundedCornerShape(19.dp),
                    colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF0D9488))
                ) {
                    Text(
                        text = if (pairCode == null) "Generate Code" else "New Code",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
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
                        .fillMaxWidth(0.6f)
                        .height(34.dp),
                    shape = RoundedCornerShape(17.dp),
                    colors = ButtonDefaults.secondaryButtonColors(
                        backgroundColor = Color(0xFF334155)
                    )
                ) {
                    Text("Done", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            item {
                Spacer(modifier = Modifier.height(14.dp))
            }
        }
    }
}
