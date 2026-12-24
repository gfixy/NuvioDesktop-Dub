package com.nuvio.app.features.player

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.core.storage.ProfileScopedKey
import com.nuvio.app.core.sync.decodeSyncString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class PlayerSubtitleTranslationSettingsTest {

    @Test
    fun persistsNormalizesAndSyncsSubtitleTranslationLanguage() {
        val store = DesktopStorage.store("nuvio_player_settings")
        val key = ProfileScopedKey.of("subtitle_translation_language")
        val original = store.getString(key)
        try {
            PlayerSettingsRepository.onProfileChanged()
            PlayerSettingsRepository.setSubtitleTranslationLanguage(" de ")
            assertEquals("de", PlayerSettingsRepository.uiState.value.subtitleTranslationLanguage)
            assertEquals("de", PlayerSettingsStorage.loadSubtitleTranslationLanguage())

            val payload = PlayerSettingsStorage.exportToSyncPayload()
            assertEquals("de", payload.decodeSyncString("subtitle_translation_language"))

            PlayerSettingsRepository.setSubtitleTranslationLanguage("none")
            PlayerSettingsRepository.setSubtitleTranslationLanguage("__off__")
            assertEquals("de", PlayerSettingsRepository.uiState.value.subtitleTranslationLanguage)
            assertEquals("de", PlayerSettingsStorage.loadSubtitleTranslationLanguage())

            store.clearInMemory()
            PlayerSettingsRepository.onProfileChanged()
            assertEquals("de", PlayerSettingsRepository.uiState.value.subtitleTranslationLanguage)

            PlayerSettingsRepository.setSubtitleTranslationLanguage("fr")
            assertEquals("fr", PlayerSettingsStorage.loadSubtitleTranslationLanguage())

            PlayerSettingsStorage.replaceFromSyncPayload(payload)
            PlayerSettingsRepository.onProfileChanged()
            assertEquals("de", PlayerSettingsRepository.uiState.value.subtitleTranslationLanguage)
            assertEquals("de", PlayerSettingsStorage.loadSubtitleTranslationLanguage())

            PlayerSettingsStorage.replaceFromSyncPayload(
                JsonObject(payload + ("subtitle_translation_language" to buildJsonObject {
                    put("type", "string")
                    put("value", "Turkish")
                })),
            )
            PlayerSettingsRepository.onProfileChanged()
            assertEquals("tr", PlayerSettingsRepository.uiState.value.subtitleTranslationLanguage)
        } finally {
            store.putString(key, original)
            PlayerSettingsRepository.onProfileChanged()
        }
    }
}
