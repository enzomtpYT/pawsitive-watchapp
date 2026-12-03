package party.enzomtp.pawsitive.watch.tile

import android.content.Context
import android.content.Intent
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.core.content.ContextCompat
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.DimensionBuilders.wrap
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.sensor.BatteryMonitor
import party.enzomtp.pawsitive.watch.service.HealthTelemetryForegroundService
import party.enzomtp.pawsitive.watch.service.TelemetryRuntimeState
import party.enzomtp.pawsitive.watch.ui.MainActivity

/**
 * Wear OS Tile displaying latest BPM, live/standby/battery badge, queued sample count,
 * and a 1-tap Start / Stop toggle action.
 */
class TelemetryControlTileService : TileService() {

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest,
    ): ListenableFuture<TileBuilders.Tile> = CallbackToFutureAdapter.getFuture { completer ->
        val clickableId = requestParams.currentState.lastClickableId
        if (clickableId == CLICK_TOGGLE_TELEMETRY) {
            toggleTelemetryFromTile()
        }

        val prefs = WatchPreferences.getInstance(applicationContext)
        val bpm = TelemetryRuntimeState.currentBpm.value ?: prefs.getLastBpm()
        val battery = TelemetryRuntimeState.batteryPercent.value
            ?: BatteryMonitor(applicationContext).readImmediateBatteryPercent()
        val isRunning = TelemetryRuntimeState.isRunning.value
        val state = TileDataFormatter.formatTelemetryTile(
            bpm = bpm,
            isRunning = isRunning,
            isOffBody = TelemetryRuntimeState.isOffBody.value,
            connectionState = TelemetryRuntimeState.connectionState.value,
            batteryPercent = battery,
            batteryMode = TelemetryRuntimeState.batteryAdaptationMode.value,
            bufferedCount = TelemetryRuntimeState.bufferedCount.value,
            isPaired = prefs.getApiToken().isNotBlank() && prefs.getServerUrl().isNotBlank(),
        )

        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setFreshnessIntervalMillis(60_000L)
            .setTileTimeline(
                TimelineBuilders.Timeline.fromLayoutElement(buildLayout(state))
            )
            .build()

        completer.set(tile)
        "TelemetryControlTileRequest"
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest,
    ): ListenableFuture<ResourceBuilders.Resources> = CallbackToFutureAdapter.getFuture { completer ->
        completer.set(
            ResourceBuilders.Resources.Builder()
                .setVersion(RESOURCES_VERSION)
                .build()
        )
        "TelemetryControlTileResources"
    }

    private fun toggleTelemetryFromTile() {
        val running = TelemetryRuntimeState.isRunning.value
        val intent = Intent(applicationContext, HealthTelemetryForegroundService::class.java).apply {
            action = if (running) {
                HealthTelemetryForegroundService.ACTION_STOP
            } else {
                HealthTelemetryForegroundService.ACTION_START
            }
        }
        try {
            if (running) {
                startService(intent)
            } else {
                ContextCompat.startForegroundService(applicationContext, intent)
            }
        } catch (_: Exception) {
            // If permissions or FGS restrictions prevent background start, open MainActivity
            val openIntent = Intent(applicationContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            try {
                startActivity(openIntent)
            } catch (_: Exception) {
            }
        }
    }

    private fun buildLayout(state: TelemetryTileState): LayoutElementBuilders.LayoutElement {
        val openAppAction = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(packageName)
                    .setClassName(MainActivity::class.java.name)
                    .build()
            )
            .build()

        val toggleAction = ActionBuilders.LoadAction.Builder().build()

        val actionBgColor = if (state.isRunning) 0xFF3A1D22.toInt() else 0xFFE8EAED.toInt()
        val actionFgColor = if (state.isRunning) 0xFFFF9AA8.toInt() else 0xFF111214.toInt()
        val statusColor = if (state.isRunning) 0xFF6DD58C.toInt() else 0xFFA0A4AB.toInt()

        val togglePill = LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setWidth(dp(116f))
            .setHeight(dp(38f))
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(actionBgColor))
                            .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(19f)).build())
                            .build()
                    )
                    .setClickable(
                        ModifiersBuilders.Clickable.Builder()
                            .setId(CLICK_TOGGLE_TELEMETRY)
                            .setOnClick(toggleAction)
                            .build()
                    )
                    .build()
            )
            .addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText(state.actionLabel)
                    .setFontStyle(
                        LayoutElementBuilders.FontStyle.Builder()
                            .setSize(sp(14f))
                            .setWeight(LayoutElementBuilders.FONT_WEIGHT_BOLD)
                            .setColor(argb(actionFgColor))
                            .build()
                    )
                    .build()
            )
            .build()

        val column = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText(state.statusBadge)
                    .setFontStyle(
                        LayoutElementBuilders.FontStyle.Builder()
                            .setSize(sp(12f))
                            .setWeight(LayoutElementBuilders.FONT_WEIGHT_BOLD)
                            .setColor(argb(statusColor))
                            .build()
                    )
                    .build()
            )
            .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(6f)).build())
            .addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText(state.bpmDisplay)
                    .setFontStyle(
                        LayoutElementBuilders.FontStyle.Builder()
                            .setSize(sp(28f))
                            .setWeight(LayoutElementBuilders.FONT_WEIGHT_BOLD)
                            .setColor(argb(0xFFF3F4F6.toInt()))
                            .build()
                    )
                    .build()
            )
            .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(4f)).build())
            .addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText(state.subtitle)
                    .setFontStyle(
                        LayoutElementBuilders.FontStyle.Builder()
                            .setSize(sp(11f))
                            .setColor(argb(0xFFA0A4AB.toInt()))
                            .build()
                    )
                    .build()
            )
            .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(12f)).build())
            .addContent(togglePill)
            .build()

        return LayoutElementBuilders.Box.Builder()
            .setWidth(expand())
            .setHeight(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(0xFF000000.toInt()))
                            .build()
                    )
                    .setClickable(
                        ModifiersBuilders.Clickable.Builder()
                            .setId(CLICK_OPEN_APP)
                            .setOnClick(openAppAction)
                            .build()
                    )
                    .build()
            )
            .addContent(column)
            .build()
    }

    companion object {
        private const val RESOURCES_VERSION = "1"
        const val CLICK_TOGGLE_TELEMETRY = "toggle_telemetry"
        private const val CLICK_OPEN_APP = "open_telemetry_app"

        fun requestUpdate(context: Context) {
            try {
                getUpdater(context.applicationContext)
                    .requestUpdate(TelemetryControlTileService::class.java)
            } catch (_: Throwable) {
            }
        }
    }
}
