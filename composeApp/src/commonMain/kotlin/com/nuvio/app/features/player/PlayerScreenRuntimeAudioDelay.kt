package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect

/**
 * Restores the audio delay saved for the output media plays on, when the player remembers it per
 * device, and keeps the engine on the current delay. Without that setting the delay lasts until
 * the player closes.
 */
@Composable
internal fun PlayerScreenRuntime.BindAudioDelayEffects() {
    val outputKey = rememberAudioOutputKey(enabled = playerSettingsUiState.rememberAudioDelayPerDevice)

    LaunchedEffect(outputKey) {
        audioOutputKey = outputKey
        if (outputKey != null) {
            audioDelayMs = PlayerTrackPreferenceStorage.loadAudioDelayMs(outputKey) ?: 0
        }
    }

    LaunchedEffect(playerController, audioDelayMs) {
        playerController?.setAudioDelayMs(audioDelayMs)
    }

    LaunchedEffect(playerSettingsUiState.audioSourceAutoSyncEnabled) {
        if (!playerSettingsUiState.audioSourceAutoSyncEnabled) {
            resetAutoSyncedAudioDelay()
        }
    }
}

internal fun PlayerScreenRuntime.setAudioDelay(delayMs: Int) {
    audioAutoSyncJob?.cancel()
    audioAutoSyncJob = null
    audioAutoSyncAppliedDelayMs = null
    audioAutoSyncPreviousDelayMs = null
    val clamped = delayMs.coerceIn(AUDIO_DELAY_MIN_MS, AUDIO_DELAY_MAX_MS)
    audioDelayMs = clamped
    audioOutputKey?.let { PlayerTrackPreferenceStorage.saveAudioDelayMs(it, clamped) }
    playerController?.setAudioDelayMs(clamped)
}

/** Applies the delay found by audio source sync without saving it as the device delay. */
internal fun PlayerScreenRuntime.applyAutoSyncedAudioDelay(delayMs: Int) {
    val clamped = delayMs.coerceIn(AUDIO_DELAY_MIN_MS, AUDIO_DELAY_MAX_MS)
    if (audioAutoSyncAppliedDelayMs == null) {
        audioAutoSyncPreviousDelayMs = audioDelayMs
    }
    audioAutoSyncAppliedDelayMs = clamped
    audioDelayMs = clamped
    playerController?.setAudioDelayMs(clamped)
}

/** Cancels a pending audio source sync and restores the delay that was set before it. */
internal fun PlayerScreenRuntime.resetAutoSyncedAudioDelay() {
    audioAutoSyncJob?.cancel()
    audioAutoSyncJob = null
    val applied = audioAutoSyncAppliedDelayMs ?: return
    val previous = audioAutoSyncPreviousDelayMs ?: 0
    audioAutoSyncAppliedDelayMs = null
    audioAutoSyncPreviousDelayMs = null
    if (audioDelayMs == applied) {
        audioDelayMs = previous
        playerController?.setAudioDelayMs(previous)
    }
}
