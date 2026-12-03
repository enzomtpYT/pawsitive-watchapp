package party.enzomtp.pawsitive.watch.tile

import android.content.Context
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import party.enzomtp.pawsitive.watch.data.companion.PhoneCompanionClient
import party.enzomtp.pawsitive.watch.data.local.MoodCheckInPayload
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.ui.MainActivity
import java.util.UUID

/**
 * Wear OS 5-button Quick Mood Check-In Tile allowing 1-tap mood logging directly from the
 * watch tile carousel, sending over Bluetooth to the phone companion app (or queuing offline).
 */
class QuickMoodTileService : TileService() {

    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest,
    ): ListenableFuture<TileBuilders.Tile> = CallbackToFutureAdapter.getFuture { completer ->
        val clickableId = requestParams.currentState.lastClickableId
        val tappedScore = TileDataFormatter.parseQuickMoodClickableId(clickableId)
        val prefs = WatchPreferences.getInstance(applicationContext)

        if (tappedScore != null) {
            val payload = MoodCheckInPayload(
                id = UUID.randomUUID().toString(),
                score = tappedScore,
                timestampMs = System.currentTimeMillis(),
            )
            prefs.setTodayMoodScore(tappedScore)
            tileScope.launch {
                PhoneCompanionClient(applicationContext).sendMoodCheckInOrQueue(payload)
            }
        }

        val todayScore = tappedScore ?: prefs.getTodayMoodScore()
        val subtitle = when {
            tappedScore != null -> "Logged $tappedScore/5 · ${TileDataFormatter.moodLabel(tappedScore)}"
            todayScore != null -> "Today: $todayScore/5 · ${TileDataFormatter.moodLabel(todayScore)}"
            else -> "Tap 1–5 to log mood"
        }

        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setTileTimeline(
                TimelineBuilders.Timeline.fromLayoutElement(buildLayout(todayScore, subtitle))
            )
            .build()

        completer.set(tile)
        "QuickMoodTileRequest"
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest,
    ): ListenableFuture<ResourceBuilders.Resources> = CallbackToFutureAdapter.getFuture { completer ->
        completer.set(
            ResourceBuilders.Resources.Builder()
                .setVersion(RESOURCES_VERSION)
                .build()
        )
        "QuickMoodTileResources"
    }

    override fun onDestroy() {
        tileScope.cancel()
        super.onDestroy()
    }

    private fun buildLayout(selectedScore: Int?, subtitle: String): LayoutElementBuilders.LayoutElement {
        val openMoodScreen = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(packageName)
                    .setClassName(MainActivity::class.java.name)
                    .addKeyToExtraMapping(
                        MainActivity.EXTRA_OPEN_SCREEN,
                        ActionBuilders.AndroidStringExtra.Builder()
                            .setValue(MainActivity.SCREEN_QUICK_MOOD)
                            .build()
                    )
                    .build()
            )
            .build()

        val rowTop = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(buildMoodButton(1, 0xFFEF5350.toInt(), selectedScore == 1))
            .addContent(LayoutElementBuilders.Spacer.Builder().setWidth(dp(8f)).build())
            .addContent(buildMoodButton(2, 0xFFFF9800.toInt(), selectedScore == 2))
            .addContent(LayoutElementBuilders.Spacer.Builder().setWidth(dp(8f)).build())
            .addContent(buildMoodButton(3, 0xFFF6C15C.toInt(), selectedScore == 3))
            .build()

        val rowBottom = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(buildMoodButton(4, 0xFF81C784.toInt(), selectedScore == 4))
            .addContent(LayoutElementBuilders.Spacer.Builder().setWidth(dp(8f)).build())
            .addContent(buildMoodButton(5, 0xFF4CAF50.toInt(), selectedScore == 5))
            .build()

        val morePill = LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setWidth(dp(106f))
            .setHeight(dp(28f))
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(0xFF1C1D20.toInt()))
                            .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(14f)).build())
                            .build()
                    )
                    .setClickable(
                        ModifiersBuilders.Clickable.Builder()
                            .setId(CLICK_OPEN_TAGS)
                            .setOnClick(openMoodScreen)
                            .build()
                    )
                    .build()
            )
            .addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText("Tags / Note")
                    .setFontStyle(
                        LayoutElementBuilders.FontStyle.Builder()
                            .setSize(sp(11f))
                            .setColor(argb(0xFFF3F4F6.toInt()))
                            .build()
                    )
                    .build()
            )
            .build()

        val column = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText("Quick Mood")
                    .setFontStyle(
                        LayoutElementBuilders.FontStyle.Builder()
                            .setSize(sp(13f))
                            .setWeight(LayoutElementBuilders.FONT_WEIGHT_BOLD)
                            .setColor(argb(0xFFF3F4F6.toInt()))
                            .build()
                    )
                    .build()
            )
            .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(2f)).build())
            .addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText(subtitle)
                    .setFontStyle(
                        LayoutElementBuilders.FontStyle.Builder()
                            .setSize(sp(10f))
                            .setColor(argb(0xFFA0A4AB.toInt()))
                            .build()
                    )
                    .build()
            )
            .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(8f)).build())
            .addContent(rowTop)
            .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(8f)).build())
            .addContent(rowBottom)
            .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(10f)).build())
            .addContent(morePill)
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
                    .build()
            )
            .addContent(column)
            .build()
    }

    private fun buildMoodButton(
        score: Int,
        accentColor: Int,
        isSelected: Boolean,
    ): LayoutElementBuilders.LayoutElement {
        val bg = if (isSelected) accentColor else 0xFF1C1D20.toInt()
        val fg = if (isSelected) 0xFF111214.toInt() else accentColor
        return LayoutElementBuilders.Box.Builder()
            .setWidth(dp(38f))
            .setHeight(dp(38f))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(bg))
                            .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(19f)).build())
                            .build()
                    )
                    .setClickable(
                        ModifiersBuilders.Clickable.Builder()
                            .setId("mood_$score")
                            .setOnClick(ActionBuilders.LoadAction.Builder().build())
                            .build()
                    )
                    .build()
            )
            .addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText(score.toString())
                    .setFontStyle(
                        LayoutElementBuilders.FontStyle.Builder()
                            .setSize(sp(15f))
                            .setWeight(LayoutElementBuilders.FONT_WEIGHT_BOLD)
                            .setColor(argb(fg))
                            .build()
                    )
                    .build()
            )
            .build()
    }

    companion object {
        private const val RESOURCES_VERSION = "1"
        private const val CLICK_OPEN_TAGS = "open_quick_mood_tags"

        fun requestUpdate(context: Context) {
            try {
                getUpdater(context.applicationContext)
                    .requestUpdate(QuickMoodTileService::class.java)
            } catch (_: Throwable) {
            }
        }
    }
}
