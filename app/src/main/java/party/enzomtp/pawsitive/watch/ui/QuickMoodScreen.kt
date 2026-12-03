package party.enzomtp.pawsitive.watch.ui

import android.app.Activity
import android.app.RemoteInput
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.ExperimentalWearFoundationApi
import androidx.wear.compose.foundation.lazy.AutoCenteringParams
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.SwitchButtonDefaults
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.launch
import party.enzomtp.pawsitive.watch.data.local.MoodCheckInPayload
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.tile.TileDataFormatter
import java.util.UUID

private val DefaultWatchFavoriteTags = listOf("Calm", "Happy", "Tired", "Focus", "Exercise")

private fun moodColorForScore(score: Int): Color = when (score) {
    1 -> Color(0xFFEF5350)
    2 -> Color(0xFFFF9800)
    3 -> Color(0xFFF6C15C)
    4 -> Color(0xFF81C784)
    5 -> Color(0xFF4CAF50)
    else -> WatchColors.TextPrimary
}

/**
 * Wear Compose Material 3 Wrist Quick Mood & Tag Logging Screen:
 * - 5-button mood picker (1–5)
 * - Synced favorite tag chips (or default presets before first companion sync)
 * - Optional `RemoteInput` voice-to-text / keyboard quick note
 * - Relays check-ins over Bluetooth to the phone `App` (which handles E2EE encryption & sync),
 *   queuing locally in `PendingMoodQueue` if the phone is out of range.
 */
@OptIn(ExperimentalWearFoundationApi::class)
@Composable
fun QuickMoodScreen(
    prefs: WatchPreferences,
    initialScore: Int? = null,
    onSubmitMood: suspend (MoodCheckInPayload) -> Boolean,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val listState = rememberScalingLazyListState()
    val focusRequester = remember { FocusRequester() }
    val syncedTags by prefs.favoriteTags.collectAsStateWithLifecycle()
    val availableTags = remember(syncedTags) {
        if (syncedTags.isNotEmpty()) syncedTags else DefaultWatchFavoriteTags
    }

    var selectedScore by remember { mutableStateOf(initialScore?.takeIf { it in 1..5 } ?: 4) }
    var selectedTags by remember { mutableStateOf(setOf<String>()) }
    var noteText by remember { mutableStateOf("") }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    val noteInputLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val entered = RemoteInput.getResultsFromIntent(result.data)
                ?.getCharSequence(MainActivity.REMOTE_INPUT_MOOD_NOTE)
                ?.toString()
                ?.trim()
                .orEmpty()
            noteText = entered
        }
    }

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
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                ListHeader {
                    Text(
                        text = "Quick mood · ${TileDataFormatter.moodLabel(selectedScore)}",
                        color = moodColorForScore(selectedScore),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            // 5-button mood selector arranged cleanly for round Wear OS displays (1-3, 4-5)
            item {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (score in 1..3) {
                        val isSelected = selectedScore == score
                        val accent = moodColorForScore(score)
                        FilledIconButton(
                            onClick = { selectedScore = score },
                            modifier = Modifier.size(40.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = if (isSelected) accent else WatchColors.Surface,
                                contentColor = if (isSelected) WatchColors.ActionPrimaryContent else accent,
                            ),
                        ) {
                            Text(
                                text = score.toString(),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
            }

            item {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (score in 4..5) {
                        val isSelected = selectedScore == score
                        val accent = moodColorForScore(score)
                        FilledIconButton(
                            onClick = { selectedScore = score },
                            modifier = Modifier.size(40.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = if (isSelected) accent else WatchColors.Surface,
                                contentColor = if (isSelected) WatchColors.ActionPrimaryContent else accent,
                            ),
                        ) {
                            Text(
                                text = score.toString(),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
            }

            // Optional voice-to-text / keyboard quick note
            item {
                FilledTonalButton(
                    onClick = {
                        val remoteInput = RemoteInput.Builder(MainActivity.REMOTE_INPUT_MOOD_NOTE)
                            .setLabel("Quick note")
                            .build()
                        val intent = Intent(MainActivity.ACTION_REMOTE_INPUT).apply {
                            putExtra(MainActivity.EXTRA_TITLE, "Mood note")
                            putExtra(MainActivity.EXTRA_REMOTE_INPUTS, arrayOf(remoteInput))
                        }
                        try {
                            noteInputLauncher.launch(intent)
                        } catch (_: Exception) {
                            statusMsg = "Voice/keyboard input unavailable"
                        }
                    },
                    modifier = Modifier.fillMaxWidth(0.94f),
                    label = {
                        Text(
                            text = if (noteText.isBlank()) "Add note" else "Edit note",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    },
                    secondaryLabel = if (noteText.isNotBlank()) {
                        {
                            Text(
                                text = noteText,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else null,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = WatchColors.Surface,
                        contentColor = WatchColors.TextPrimary,
                    ),
                )
            }

            // Synced favorite tag chips
            items(availableTags, key = { it }) { tag ->
                val checked = tag in selectedTags
                SwitchButton(
                    checked = checked,
                    onCheckedChange = { isChecked ->
                        selectedTags = if (isChecked) selectedTags + tag else selectedTags - tag
                    },
                    modifier = Modifier.fillMaxWidth(0.94f),
                    label = {
                        Text(
                            text = tag,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = SwitchButtonDefaults.switchButtonColors(
                        checkedContainerColor = WatchColors.SurfaceElevated,
                        checkedContentColor = WatchColors.TextPrimary,
                        uncheckedContainerColor = WatchColors.Surface,
                        uncheckedContentColor = WatchColors.TextSecondary,
                    ),
                )
            }

            if (statusMsg != null) {
                item {
                    Text(
                        text = statusMsg!!,
                        color = WatchColors.LiveGreen,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }
            }

            item {
                Button(
                    enabled = !saving,
                    onClick = {
                        saving = true
                        scope.launch {
                            val payload = MoodCheckInPayload(
                                id = UUID.randomUUID().toString(),
                                score = selectedScore,
                                timestampMs = System.currentTimeMillis(),
                                tags = selectedTags.toList(),
                                note = noteText,
                            )
                            val delivered = onSubmitMood(payload)
                            statusMsg = if (delivered) "Sent to phone" else "Queued for phone"
                            saving = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth(0.84f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = WatchColors.ActionPrimaryBg,
                        contentColor = WatchColors.ActionPrimaryContent,
                    ),
                ) {
                    Text(
                        text = if (saving) "Saving..." else "Save mood",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(2.dp))
                FilledTonalButton(
                    onClick = onBack,
                    modifier = Modifier.fillMaxWidth(0.60f),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = WatchColors.SurfaceElevated,
                        contentColor = WatchColors.TextPrimary,
                    ),
                ) {
                    Text("Done", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}
