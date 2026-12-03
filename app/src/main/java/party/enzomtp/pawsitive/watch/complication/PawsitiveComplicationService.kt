package party.enzomtp.pawsitive.watch.complication

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import party.enzomtp.pawsitive.watch.R
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.service.TelemetryRuntimeState
import party.enzomtp.pawsitive.watch.tile.TileDataFormatter
import party.enzomtp.pawsitive.watch.ui.MainActivity

/**
 * Wear OS Watch Face Complication data source supporting `SHORT_TEXT` and `RANGED_VALUE`,
 * showing latest BPM, active/standby status, and today's mood check-in indicator with
 * tap-to-open `MainActivity`.
 */
class PawsitiveComplicationService : SuspendingComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        val preview = TileDataFormatter.formatComplication(
            bpm = 72,
            isRunning = true,
            isOffBody = false,
            todayMoodScore = 4,
        )
        return buildComplicationData(type, preview, tapAction = null)
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val prefs = WatchPreferences.getInstance(applicationContext)
        val bpm = TelemetryRuntimeState.currentBpm.value ?: prefs.getLastBpm()
        val snapshot = TileDataFormatter.formatComplication(
            bpm = bpm,
            isRunning = TelemetryRuntimeState.isRunning.value,
            isOffBody = TelemetryRuntimeState.isOffBody.value,
            todayMoodScore = prefs.getTodayMoodScore(),
        )
        return buildComplicationData(request.complicationType, snapshot, buildTapIntent())
    }

    private fun buildComplicationData(
        type: ComplicationType,
        snapshot: party.enzomtp.pawsitive.watch.tile.ComplicationSnapshot,
        tapAction: PendingIntent?,
    ): ComplicationData? {
        val icon = MonochromaticImage.Builder(
            Icon.createWithResource(applicationContext, R.drawable.ic_notification_heart)
        ).build()

        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(
                text = PlainComplicationText.Builder(snapshot.shortText).build(),
                contentDescription = PlainComplicationText.Builder(snapshot.contentDescription).build(),
            )
                .setTitle(PlainComplicationText.Builder(snapshot.titleText).build())
                .setMonochromaticImage(icon)
                .setTapAction(tapAction)
                .build()

            ComplicationType.RANGED_VALUE -> RangedValueComplicationData.Builder(
                value = snapshot.rangedValue,
                min = snapshot.rangedMin,
                max = snapshot.rangedMax,
                contentDescription = PlainComplicationText.Builder(snapshot.contentDescription).build(),
            )
                .setText(PlainComplicationText.Builder(snapshot.shortText).build())
                .setTitle(PlainComplicationText.Builder(snapshot.titleText).build())
                .setMonochromaticImage(icon)
                .setTapAction(tapAction)
                .build()

            else -> null
        }
    }

    private fun buildTapIntent(): PendingIntent {
        val intent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            applicationContext,
            COMPLICATION_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        private const val COMPLICATION_REQUEST_CODE = 4210

        fun requestUpdate(context: Context) {
            try {
                val requester = ComplicationDataSourceUpdateRequester.create(
                    context.applicationContext,
                    ComponentName(context.applicationContext, PawsitiveComplicationService::class.java),
                )
                requester.requestUpdateAll()
            } catch (_: Throwable) {
            }
        }
    }
}
