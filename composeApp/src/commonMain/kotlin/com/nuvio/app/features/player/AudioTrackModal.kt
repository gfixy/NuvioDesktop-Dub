package com.nuvio.app.features.player

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.nuvio
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.compose_action_off
import nuvio.composeapp.generated.resources.compose_action_on
import nuvio.composeapp.generated.resources.compose_player_audio
import nuvio.composeapp.generated.resources.compose_player_audio_amplification
import nuvio.composeapp.generated.resources.compose_player_audio_delay
import nuvio.composeapp.generated.resources.compose_player_center_mix
import nuvio.composeapp.generated.resources.compose_player_no_audio_tracks_available
import nuvio.composeapp.generated.resources.compose_player_reset
import nuvio.composeapp.generated.resources.player_audio_center_mix_unavailable
import nuvio.composeapp.generated.resources.player_audio_delay_range_hint
import nuvio.composeapp.generated.resources.player_audio_downmix_center_mix
import nuvio.composeapp.generated.resources.player_audio_dub_auto_sync
import nuvio.composeapp.generated.resources.player_audio_dub_label
import nuvio.composeapp.generated.resources.player_audio_keep_between_sessions
import nuvio.composeapp.generated.resources.player_audio_night_mode_state
import nuvio.composeapp.generated.resources.player_audio_range_hint
import nuvio.composeapp.generated.resources.player_audio_search_dub
import nuvio.composeapp.generated.resources.settings_playback_night_mode_light
import nuvio.composeapp.generated.resources.settings_playback_night_mode_medium
import nuvio.composeapp.generated.resources.settings_playback_night_mode_off
import nuvio.composeapp.generated.resources.settings_playback_night_mode_strong
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs

private const val AUDIO_DELAY_HOLD_STEP_MS = 50
private const val AUDIO_DELAY_HOLD_FAST_STEP_MS = 100
private const val AUDIO_DELAY_HOLD_FAST_AFTER_MS = 2_000L
private const val AUDIO_STEP_HOLD_START_MS = 450L
private const val AUDIO_STEP_HOLD_REPEAT_MS = 80L
private val AUDIO_PANEL_SIDE_BY_SIDE_MIN_WIDTH = 760.dp

@Composable
fun AudioTrackModal(
    visible: Boolean,
    audioTracks: List<AudioTrack>,
    selectedIndex: Int,
    onTrackSelected: (Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    showAudioDelay: Boolean = false,
    audioDelayMs: Int = 0,
    onAudioDelayChanged: (Int) -> Unit = {},
    showAudioAmplification: Boolean = false,
    audioAmplificationDb: Int = 0,
    keepAudioAmplification: Boolean = false,
    onAudioAmplificationChanged: (Int) -> Unit = {},
    onKeepAudioAmplificationChanged: (Boolean) -> Unit = {},
    showCenterMix: Boolean = false,
    centerMixAvailable: Boolean = false,
    centerMixLevelDb: Int = 0,
    onCenterMixLevelChanged: (Int) -> Unit = {},
    showNightMode: Boolean = false,
    nightMode: NightMode = NightMode.OFF,
    onNightModeChanged: (NightMode) -> Unit = {},
    showDubControls: Boolean = false,
    dubLanguageLabel: String? = null,
    dubSearchEnabled: Boolean = false,
    onDubSearchChanged: (Boolean) -> Unit = {},
    dubSearching: Boolean = false,
    dubSearchingLabel: String = "",
    canRejectDub: Boolean = false,
    dubRejectLabel: String = "",
    onDubReject: () -> Unit = {},
    dubAutoSyncEnabled: Boolean = false,
    onDubAutoSyncChanged: (Boolean) -> Unit = {},
    externalAudioLanguage: String? = null,
) {
    PlayerOverlayScaffold(
        visible = visible,
        onDismiss = onDismiss,
        modifier = modifier,
        contentPadding = PaddingValues(start = 44.dp, end = 44.dp, top = 28.dp, bottom = 64.dp),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val railWidth = minOf(maxWidth, 444.dp)
            val railMaxHeight = (maxHeight - 64.dp).coerceAtLeast(120.dp).coerceAtMost(620.dp)
            val panelMaxHeight = maxHeight
            val hasAdjustments = showAudioDelay || showAudioAmplification || showCenterMix || showNightMode
            val adjustments: @Composable () -> Unit = {
                if (showAudioDelay) {
                    AudioDelaySection(
                        delayMs = audioDelayMs,
                        onDelayChanged = onAudioDelayChanged,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }

                if (showAudioAmplification) {
                    AudioAmplificationSection(
                        gainDb = audioAmplificationDb,
                        onGainChanged = onAudioAmplificationChanged,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }

                if (showCenterMix) {
                    CenterMixSection(
                        levelDb = centerMixLevelDb,
                        enabled = centerMixAvailable,
                        onLevelChanged = onCenterMixLevelChanged,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }

                if (showNightMode) {
                    NightModeSection(
                        mode = nightMode,
                        onModeChanged = onNightModeChanged,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }

                if (showAudioAmplification) {
                    KeepBetweenSessionsRow(
                        keep = keepAudioAmplification,
                        onKeepChanged = onKeepAudioAmplificationChanged,
                        modifier = Modifier.padding(top = 14.dp),
                    )
                }
            }

            val dubControls: @Composable () -> Unit = {
                if (showDubControls) {
                    DubControlsSection(
                        dubLanguageLabel = dubLanguageLabel,
                        dubSearchEnabled = dubSearchEnabled,
                        onDubSearchChanged = onDubSearchChanged,
                        dubSearching = dubSearching,
                        dubSearchingLabel = dubSearchingLabel,
                        canRejectDub = canRejectDub,
                        dubRejectLabel = dubRejectLabel,
                        onDubReject = onDubReject,
                        dubAutoSyncEnabled = dubAutoSyncEnabled,
                        onDubAutoSyncChanged = onDubAutoSyncChanged,
                    )
                }
            }

            val tracksColumn: @Composable (Modifier) -> Unit = { columnModifier ->
                Column(
                    modifier = columnModifier,
                    verticalArrangement = Arrangement.Bottom,
                ) {
                    AudioTracksHeader()
                    if (audioTracks.isEmpty()) {
                        NoAudioTracksText()
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .heightIn(max = railMaxHeight),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            contentPadding = PaddingValues(vertical = 8.dp),
                        ) {
                            items(audioTracks, key = { "${it.index}:${it.id}" }) { track ->
                                AudioTrackRow(
                                    track = track,
                                    isSelected = track.index == selectedIndex,
                                    onClick = { onTrackSelected(track.index) },
                                    externalAudioLanguage = externalAudioLanguage,
                                )
                            }
                        }
                    }
                    dubControls()
                }
            }

            if (!hasAdjustments) {
                tracksColumn(
                    Modifier
                        .width(railWidth)
                        .fillMaxHeight()
                        .align(Alignment.BottomStart),
                )
            } else if (maxWidth >= AUDIO_PANEL_SIDE_BY_SIDE_MIN_WIDTH) {
                // Wide enough: tracks on the left and adjustments on the right, so neither squeezes the other.
                val columnWidth = minOf((maxWidth - 32.dp) / 2, 444.dp)
                Row(
                    modifier = Modifier.align(Alignment.BottomStart),
                    horizontalArrangement = Arrangement.spacedBy(32.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    tracksColumn(
                        Modifier
                            .width(columnWidth)
                            .heightIn(max = panelMaxHeight),
                    )
                    Column(
                        modifier = Modifier
                            .width(columnWidth)
                            .heightIn(max = panelMaxHeight)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        adjustments()
                    }
                }
            } else {
                // One rail that scrolls as a whole, so the tracks keep their size next to the adjustments.
                Column(
                    modifier = Modifier
                        .width(railWidth)
                        .heightIn(max = panelMaxHeight)
                        .align(Alignment.BottomStart)
                        .verticalScroll(rememberScrollState()),
                ) {
                    AudioTracksHeader()
                    if (audioTracks.isEmpty()) {
                        NoAudioTracksText()
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            audioTracks.forEach { track ->
                                key("${track.index}:${track.id}") {
                                    AudioTrackRow(
                                        track = track,
                                        isSelected = track.index == selectedIndex,
                                        onClick = { onTrackSelected(track.index) },
                                        externalAudioLanguage = externalAudioLanguage,
                                    )
                                }
                            }
                        }
                    }
                    dubControls()
                    adjustments()
                }
            }
        }
    }
}

@Composable
private fun AudioTracksHeader() {
    Text(
        text = stringResource(Res.string.compose_player_audio),
        color = Color.White,
        style = MaterialTheme.typography.headlineMedium,
        modifier = Modifier.padding(bottom = 8.dp),
    )
}

@Composable
private fun NoAudioTracksText() {
    Text(
        text = stringResource(Res.string.compose_player_no_audio_tracks_available),
        color = Color.White.copy(alpha = 0.7f),
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
    )
}

@Composable
private fun CenterMixSection(
    levelDb: Int,
    enabled: Boolean,
    onLevelChanged: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentDb = levelDb.coerceIn(CENTER_MIX_LEVEL_MIN_DB, CENTER_MIX_LEVEL_MAX_DB)
    AudioAdjustmentSection(
        title = stringResource(
            Res.string.player_audio_downmix_center_mix,
            stringResource(Res.string.compose_player_center_mix),
        ),
        value = formatSignedDb(currentDb),
        hint = if (enabled) {
            stringResource(
                Res.string.player_audio_range_hint,
                "$CENTER_MIX_LEVEL_MIN_DB dB",
                "$CENTER_MIX_LEVEL_MAX_DB dB",
            )
        } else {
            stringResource(Res.string.player_audio_center_mix_unavailable)
        },
        enabled = enabled,
        onDecrease = { onLevelChanged(currentDb - 1) },
        onIncrease = { onLevelChanged(currentDb + 1) },
        actionLabel = if (enabled && currentDb != 0) stringResource(Res.string.compose_player_reset) else null,
        onAction = { onLevelChanged(0) },
        modifier = modifier,
    )
}

@Composable
private fun NightModeSection(
    mode: NightMode,
    onModeChanged: (NightMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val nextMode = NightMode.entries[(NightMode.entries.indexOf(mode) + 1) % NightMode.entries.size]
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(12.dp))
            .clickable { onModeChanged(nextMode) }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            text = stringResource(
                Res.string.player_audio_night_mode_state,
                nightModeLevelLabel(mode),
            ),
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
internal fun nightModeLevelLabel(mode: NightMode): String = when (mode) {
    NightMode.OFF -> stringResource(Res.string.settings_playback_night_mode_off)
    NightMode.LIGHT -> stringResource(Res.string.settings_playback_night_mode_light)
    NightMode.MEDIUM -> stringResource(Res.string.settings_playback_night_mode_medium)
    NightMode.STRONG -> stringResource(Res.string.settings_playback_night_mode_strong)
}

@Composable
private fun AudioAmplificationSection(
    gainDb: Int,
    onGainChanged: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentDb = gainDb.coerceIn(AUDIO_AMPLIFICATION_MIN_DB, AUDIO_AMPLIFICATION_MAX_DB)
    AudioAdjustmentSection(
        title = stringResource(Res.string.compose_player_audio_amplification),
        value = formatSignedDb(currentDb),
        hint = stringResource(
            Res.string.player_audio_range_hint,
            "$AUDIO_AMPLIFICATION_MIN_DB dB",
            "$AUDIO_AMPLIFICATION_MAX_DB dB",
        ),
        onDecrease = { onGainChanged(currentDb - 1) },
        onIncrease = { onGainChanged(currentDb + 1) },
        actionLabel = if (currentDb != AUDIO_AMPLIFICATION_MIN_DB) stringResource(Res.string.compose_player_reset) else null,
        onAction = { onGainChanged(AUDIO_AMPLIFICATION_MIN_DB) },
        modifier = modifier,
    )
}

/** Text row that turns keeping the amplification and center mix levels between sessions on or off. */
@Composable
private fun KeepBetweenSessionsRow(
    keep: Boolean,
    onKeepChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .toggleable(value = keep, role = Role.Switch, onValueChange = onKeepChanged)
            .padding(horizontal = 4.dp, vertical = 6.dp),
    ) {
        Text(
            text = stringResource(
                Res.string.player_audio_keep_between_sessions,
                stringResource(if (keep) Res.string.compose_action_on else Res.string.compose_action_off),
            ),
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun AudioDelaySection(
    delayMs: Int,
    onDelayChanged: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentDelayMs = delayMs.coerceIn(AUDIO_DELAY_MIN_MS, AUDIO_DELAY_MAX_MS)
    // Holding a button steps faster the longer it is held.
    fun holdStepMs(heldMs: Long): Int =
        if (heldMs >= AUDIO_DELAY_HOLD_FAST_AFTER_MS) AUDIO_DELAY_HOLD_FAST_STEP_MS else AUDIO_DELAY_HOLD_STEP_MS
    AudioAdjustmentSection(
        title = stringResource(Res.string.compose_player_audio_delay),
        value = formatAudioDelay(currentDelayMs),
        hint = stringResource(
            Res.string.player_audio_delay_range_hint,
            formatAudioRangeSeconds(AUDIO_DELAY_MIN_MS),
            formatAudioRangeSeconds(AUDIO_DELAY_MAX_MS),
        ),
        onDecrease = { onDelayChanged(currentDelayMs - AUDIO_DELAY_STEP_MS) },
        onIncrease = { onDelayChanged(currentDelayMs + AUDIO_DELAY_STEP_MS) },
        onDecreaseHold = { heldMs -> onDelayChanged(currentDelayMs - holdStepMs(heldMs)) },
        onIncreaseHold = { heldMs -> onDelayChanged(currentDelayMs + holdStepMs(heldMs)) },
        actionLabel = if (currentDelayMs != 0) stringResource(Res.string.compose_player_reset) else null,
        onAction = { onDelayChanged(0) },
        modifier = modifier,
    )
}

@Composable
private fun AudioAdjustmentSection(
    title: String,
    value: String,
    hint: String,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onDecreaseHold: ((Long) -> Unit)? = null,
    onIncreaseHold: ((Long) -> Unit)? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = title,
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text = value,
            color = Color.White.copy(alpha = if (enabled) 1f else 0.5f),
            style = MaterialTheme.typography.titleMedium,
        )
        Row(
            modifier = Modifier.alpha(if (enabled) 1f else 0.42f),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AudioStepButton(
                icon = Icons.Rounded.Remove,
                enabled = enabled,
                onClick = onDecrease,
                onHold = onDecreaseHold,
            )
            AudioStepButton(
                icon = Icons.Rounded.Add,
                enabled = enabled,
                onClick = onIncrease,
                onHold = onIncreaseHold,
            )
            if (actionLabel != null && onAction != null) {
                SubtitleTextAction(label = actionLabel, enabled = enabled, onClick = onAction)
            }
        }
        Text(
            text = hint,
            color = Color.White.copy(alpha = 0.64f),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun AudioStepButton(
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
    onHold: ((heldMs: Long) -> Unit)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    // True while a hold is repeating, so the release that ends it is not also counted as a tap.
    val holdRepeated = remember { BooleanArray(1) }
    if (onHold != null) {
        val isPressed by interactionSource.collectIsPressedAsState()
        val latestOnHold by rememberUpdatedState(onHold)
        LaunchedEffect(isPressed, enabled) {
            if (!isPressed || !enabled) return@LaunchedEffect
            try {
                delay(AUDIO_STEP_HOLD_START_MS)
                var heldMs = AUDIO_STEP_HOLD_START_MS
                while (isActive) {
                    holdRepeated[0] = true
                    latestOnHold(heldMs)
                    delay(AUDIO_STEP_HOLD_REPEAT_MS)
                    heldMs += AUDIO_STEP_HOLD_REPEAT_MS
                }
            } finally {
                holdRepeated[0] = false
            }
        }
    }

    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.08f))
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
            ) {
                if (holdRepeated[0]) holdRepeated[0] = false else onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

private fun formatSignedDb(db: Int): String = if (db > 0) "+$db dB" else "$db dB"

internal fun formatAudioRangeSeconds(ms: Int): String {
    val sign = if (ms < 0) "-" else ""
    val absoluteMs = abs(ms)
    val whole = absoluteMs / 1000
    val fraction = (absoluteMs % 1000) / 10
    return "$sign$whole.${fraction.toString().padStart(2, '0')}s"
}

private fun formatAudioDelay(delayMs: Int): String {
    val sign = when {
        delayMs > 0 -> "+"
        delayMs < 0 -> "-"
        else -> ""
    }
    val absoluteMs = abs(delayMs)
    return "$sign${absoluteMs / 1000}.${(absoluteMs % 1000).toString().padStart(3, '0')}s"
}

@Composable
private fun DubControlsSection(
    dubLanguageLabel: String?,
    dubSearchEnabled: Boolean,
    onDubSearchChanged: (Boolean) -> Unit,
    dubSearching: Boolean,
    dubSearchingLabel: String,
    canRejectDub: Boolean,
    dubRejectLabel: String,
    onDubReject: () -> Unit,
    dubAutoSyncEnabled: Boolean,
    onDubAutoSyncChanged: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (!dubLanguageLabel.isNullOrBlank()) {
            DubSwitchRow(
                icon = Icons.Rounded.Search,
                label = stringResource(Res.string.player_audio_search_dub, dubLanguageLabel),
                checked = dubSearchEnabled,
                onCheckedChange = onDubSearchChanged,
            )
        }
        if (dubSearching && dubSearchingLabel.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.78f),
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = dubSearchingLabel,
                    color = Color.White.copy(alpha = 0.86f),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        if (canRejectDub && dubRejectLabel.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
                    .clickable(onClick = onDubReject)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = dubRejectLabel,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        DubSwitchRow(
            icon = Icons.Rounded.Refresh,
            label = stringResource(Res.string.player_audio_dub_auto_sync),
            checked = dubAutoSyncEnabled,
            onCheckedChange = onDubAutoSyncChanged,
        )
    }
}

@Composable
private fun DubSwitchRow(
    icon: ImageVector,
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = label,
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = stringResource(if (checked) Res.string.compose_action_on else Res.string.compose_action_off),
            color = Color.White.copy(alpha = 0.72f),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
        )
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = Color.White.copy(alpha = 0.36f),
                checkedBorderColor = Color.Transparent,
                uncheckedThumbColor = Color.White.copy(alpha = 0.78f),
                uncheckedTrackColor = Color.White.copy(alpha = 0.12f),
                uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}

@Composable
private fun audioTrackRowHeading(
    track: AudioTrack,
    languageLabel: String?,
): String {
    val formatSummary = audioTrackFormatSummary(track)
    if (track.isExternal) {
        // Name the dub by its language, not by the addon that supplied it.
        val dubTitle = languageLabel
            ?.let { stringResource(Res.string.player_audio_dub_label, it) }
            ?: track.label
        return formatSummary?.let { "$dubTitle ($it)" } ?: dubTitle
    }
    val labelBase = track.label.substringBefore(" (").trim()
    val looksLikeLanguage = languageLabel != null && (
        labelBase.isEmpty() ||
            labelBase.equals(track.language, ignoreCase = true) ||
            normalizeLanguageCode(labelBase) == normalizeLanguageCode(track.language) ||
            (labelBase.length <= 3 && labelBase.all { it.isLetter() })
        )
    if (!looksLikeLanguage) return track.label
    val base = languageLabel ?: track.label
    return formatSummary?.let { "$base ($it)" } ?: base
}

@Composable
private fun AudioTrackRow(
    track: AudioTrack,
    isSelected: Boolean,
    onClick: () -> Unit,
    externalAudioLanguage: String? = null,
) {
    val tokens = MaterialTheme.nuvio
    val primaryColor = if (isSelected) tokens.colors.onAccent else Color.White
    val secondaryColor = if (isSelected) {
        tokens.colors.onAccent.copy(alpha = 0.82f)
    } else {
        Color.White.copy(alpha = 0.72f)
    }
    val detailColor = if (isSelected) {
        tokens.colors.onAccent.copy(alpha = 0.68f)
    } else {
        Color.White.copy(alpha = 0.56f)
    }
    val languageCode = track.language?.takeIf { it.isNotBlank() && it != "und" }
        ?: externalAudioLanguage?.takeIf { it.isNotBlank() && track.isExternal }
    val languageLabel = languageCode?.let { languageLabelForCode(it) }
    val heading = audioTrackRowHeading(track, languageLabel)
    val secondaryLanguageLabel = languageLabel
    val details = audioTrackDetailsLine(track)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (isSelected) tokens.colors.accent else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = heading,
                color = primaryColor,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            secondaryLanguageLabel?.let { language ->
                Text(
                    text = language,
                    color = secondaryColor,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            details?.let { line ->
                Text(
                    text = line,
                    color = detailColor,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (isSelected) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = tokens.colors.onAccent,
                modifier = Modifier
                    .padding(start = 8.dp)
                    .size(20.dp),
            )
        }
    }
}
