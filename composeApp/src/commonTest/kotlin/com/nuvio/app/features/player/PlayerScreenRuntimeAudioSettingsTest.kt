package com.nuvio.app.features.player

import androidx.compose.ui.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayerScreenRuntimeAudioSettingsTest {
    @Test
    fun runtimeClampsAndForwardsAmplificationAndCenterMix() {
        val controller = RecordingAudioController()
        val runtime = PlayerScreenRuntime(runtimeArgs()).apply {
            playerSettingsUiState = PlayerSettingsUiState(persistAudioAmplification = false)
            playerController = controller
        }

        runtime.setAudioAmplification(99)
        assertEquals(AUDIO_AMPLIFICATION_MAX_DB, runtime.audioAmplificationDb)
        runtime.setAudioAmplification(-4)
        assertEquals(AUDIO_AMPLIFICATION_MIN_DB, runtime.audioAmplificationDb)
        runtime.setCenterMixLevel(99)
        assertEquals(CENTER_MIX_LEVEL_MAX_DB, runtime.centerMixLevelDb)
        runtime.setCenterMixLevel(-99)
        assertEquals(CENTER_MIX_LEVEL_MIN_DB, runtime.centerMixLevelDb)

        assertEquals(
            listOf(AUDIO_AMPLIFICATION_MAX_DB, AUDIO_AMPLIFICATION_MIN_DB),
            controller.amplificationCalls,
        )
        assertEquals(
            listOf(CENTER_MIX_LEVEL_MAX_DB, CENTER_MIX_LEVEL_MIN_DB),
            controller.centerMixCalls,
        )
    }

    @Test
    fun keepingAudioLevelsSavesCurrentLevelsForTheNextSessions() {
        PlayerSettingsRepository.ensureLoaded()
        val original = PlayerSettingsRepository.uiState.value
        try {
            PlayerSettingsRepository.setPersistAudioAmplification(false)
            val runtime = PlayerScreenRuntime(runtimeArgs()).apply {
                playerSettingsUiState = PlayerSettingsUiState(persistAudioAmplification = false)
            }
            runtime.audioAmplificationDb = 6
            runtime.centerMixLevelDb = 14

            runtime.setKeepAudioAmplification(true)

            val saved = PlayerSettingsRepository.uiState.value
            assertEquals(true, saved.persistAudioAmplification)
            assertEquals(6, saved.audioAmplificationDb)
            assertEquals(14, saved.centerMixLevelDb)
        } finally {
            PlayerSettingsRepository.setPersistAudioAmplification(original.persistAudioAmplification)
            PlayerSettingsRepository.setAudioAmplificationDb(original.audioAmplificationDb)
            PlayerSettingsRepository.setCenterMixLevelDb(original.centerMixLevelDb)
        }
    }

    @Test
    fun dubTogglesFromTheDesktopAudioPanelFlipTheirSettings() {
        PlayerSettingsRepository.ensureLoaded()
        val original = PlayerSettingsRepository.uiState.value
        try {
            PlayerSettingsRepository.setAutoDubLanguage(null)
            PlayerSettingsRepository.setAudioSourceAutoSyncEnabled(true)
            val runtime = PlayerScreenRuntime(runtimeArgs()).apply {
                playerSettingsUiState = original.copy(
                    autoDubLanguage = null,
                    subtitleTranslationLanguage = "tr",
                    audioSourceAutoSyncEnabled = true,
                )
            }

            assertTrue(runtime.handlePlayerControlsEvent("audioDubSearchToggle", 0.0))
            val dubLanguage = runtime.playerSettingsUiState.autoDubLanguage
            assertNotNull(dubLanguage)
            assertEquals(dubLanguage, PlayerSettingsRepository.uiState.value.autoDubLanguage)

            assertTrue(runtime.handlePlayerControlsEvent("audioDubSearchToggle", 0.0))
            assertNull(runtime.playerSettingsUiState.autoDubLanguage)
            assertNull(PlayerSettingsRepository.uiState.value.autoDubLanguage)

            assertTrue(runtime.handlePlayerControlsEvent("audioDubAutoSyncToggle", 0.0))
            assertEquals(false, runtime.playerSettingsUiState.audioSourceAutoSyncEnabled)
            assertEquals(false, PlayerSettingsRepository.uiState.value.audioSourceAutoSyncEnabled)

            assertTrue(runtime.handlePlayerControlsEvent("audioDubAutoSyncToggle", 0.0))
            assertEquals(true, runtime.playerSettingsUiState.audioSourceAutoSyncEnabled)
            assertEquals(true, PlayerSettingsRepository.uiState.value.audioSourceAutoSyncEnabled)
        } finally {
            PlayerSettingsRepository.setAutoDubLanguage(original.autoDubLanguage)
            PlayerSettingsRepository.setAudioSourceAutoSyncEnabled(original.audioSourceAutoSyncEnabled)
        }
    }
}

private class RecordingAudioController : PlayerEngineController {
    val amplificationCalls = mutableListOf<Int>()
    val centerMixCalls = mutableListOf<Int>()

    override fun play() = Unit
    override fun pause() = Unit
    override fun seekTo(positionMs: Long) = Unit
    override fun seekBy(offsetMs: Long) = Unit
    override fun retry() = Unit
    override fun setPlaybackSpeed(speed: Float) = Unit
    override fun getAudioTracks(): List<AudioTrack> = emptyList()
    override fun getSubtitleTracks(): List<SubtitleTrack> = emptyList()
    override fun applyAudioLanguagePreferences(languages: List<String>) = Unit
    override fun selectAudioTrack(index: Int) = Unit
    override fun selectSubtitleTrack(index: Int) = Unit
    override fun setSubtitleUri(url: String) = Unit
    override fun clearExternalSubtitle() = Unit
    override fun clearExternalSubtitleAndSelect(trackIndex: Int) = Unit
    override fun setAudioAmplificationDb(db: Int) {
        amplificationCalls += db
    }
    override fun setCenterMixLevelDb(db: Int) {
        centerMixCalls += db
    }
}

private fun runtimeArgs() = PlayerScreenArgs(
    profileId = 1,
    title = "Title",
    sourceUrl = "https://example.com/video.mp4",
    sourceAudioUrl = null,
    sourceHeaders = emptyMap(),
    sourceResponseHeaders = emptyMap(),
    streamType = null,
    providerName = "Provider",
    streamTitle = "Source",
    streamSubtitle = null,
    initialBingeGroup = null,
    pauseDescription = null,
    onBack = {},
    onOpenInExternalPlayer = null,
    onOpenExternalUrl = null,
    modifier = Modifier,
    logo = null,
    poster = null,
    background = null,
    seasonNumber = null,
    episodeNumber = null,
    episodeTitle = null,
    episodeThumbnail = null,
    contentType = "movie",
    videoId = "tt1234567",
    parentMetaId = "tt1234567",
    parentMetaType = "movie",
    providerAddonId = null,
    torrentInfoHash = null,
    torrentFileIdx = null,
    torrentFilename = null,
    torrentTrackers = emptyList(),
    initialPositionMs = 0L,
    initialProgressFraction = null,
)
