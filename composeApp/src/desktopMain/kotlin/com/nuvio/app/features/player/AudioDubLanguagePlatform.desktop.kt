package com.nuvio.app.features.player

import com.nuvio.app.features.audiosync.DesktopDubLanguageModel
import com.nuvio.app.features.audiosync.DesktopDubLanguageVerifier

internal actual fun ensureAutoDubLanguageModel() {
    DesktopDubLanguageModel.ensureDownloaded()
}

internal actual fun createAudioDubLanguageVerifier(): AudioDubLanguageVerifier? =
    DesktopDubLanguageVerifier
