package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitleTranslationStateTest {

    @Test
    fun normalizesSupportedTranslationLanguages() {
        assertEquals("tr", normalizeSubtitleTranslationLanguage("tr"))
        assertEquals("tr", normalizeSubtitleTranslationLanguage("Turkish"))
        assertEquals("tr", normalizeSubtitleTranslationLanguage("TR"))
        assertEquals("de", normalizeSubtitleTranslationLanguage(" DE "))
        assertEquals("pt-br", normalizeSubtitleTranslationLanguage("pt_BR"))
        assertEquals("zh-cn", normalizeSubtitleTranslationLanguage("zh-CN"))
        assertEquals("es-419", normalizeSubtitleTranslationLanguage("es-419"))
    }

    @Test
    fun rejectsNonTranslatableAndInternalLanguageKeys() {
        val rejected = listOf(
            null,
            "",
            "   ",
            "none",
            "forced",
            "device",
            "und",
            "unk",
            "unknown",
            "original",
            "default",
            SubtitleOffLanguageKey,
            SubtitleUnknownLanguageKey,
            SubtitleTranslatedLanguageKey,
        )
        rejected.forEach { language ->
            assertNull(normalizeSubtitleTranslationLanguage(language), "expected $language to be rejected")
        }
    }

    @Test
    fun reportsMonotonicProgressForTheActiveTargetLanguage() {
        SubtitleTranslationState.reset()
        try {
            val initial = SubtitleTranslationState.status.value
            assertEquals(DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE, initial.targetLanguage)
            assertFalse(initial.isTranslating)
            assertFalse(initial.completed)
            assertEquals(0, initial.progressPercent)

            SubtitleTranslationState.onStarted("src", "German")
            val started = SubtitleTranslationState.status.value
            assertEquals("src", started.sourceKey)
            assertEquals("de", started.targetLanguage)
            assertTrue(started.isTranslating)
            assertFalse(started.completed)
            assertEquals(0, started.progressPercent)

            SubtitleTranslationState.onProgress("src", "de", 25)
            assertEquals(25, SubtitleTranslationState.status.value.progressPercent)

            SubtitleTranslationState.onProgress("src", "de", 10)
            assertEquals(25, SubtitleTranslationState.status.value.progressPercent)

            SubtitleTranslationState.onProgress("src", "fr", 60)
            assertEquals(25, SubtitleTranslationState.status.value.progressPercent)

            SubtitleTranslationState.onProgress("other", "de", 60)
            assertEquals(25, SubtitleTranslationState.status.value.progressPercent)

            SubtitleTranslationState.onProgress("src", "de", 140)
            assertEquals(100, SubtitleTranslationState.status.value.progressPercent)

            SubtitleTranslationState.onCompleted("src", "fr")
            assertTrue(SubtitleTranslationState.status.value.isTranslating)

            SubtitleTranslationState.onCompleted("src", "de")
            val completed = SubtitleTranslationState.status.value
            assertFalse(completed.isTranslating)
            assertTrue(completed.completed)
            assertEquals(100, completed.progressPercent)
            assertEquals("de", completed.targetLanguage)
        } finally {
            SubtitleTranslationState.reset()
        }
    }

    @Test
    fun startFallsBackToTurkishForInvalidTargetLanguage() {
        SubtitleTranslationState.reset()
        try {
            SubtitleTranslationState.onStarted("src", SubtitleOffLanguageKey)
            assertEquals(DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE, SubtitleTranslationState.status.value.targetLanguage)
            assertTrue(SubtitleTranslationState.status.value.isTranslating)
        } finally {
            SubtitleTranslationState.reset()
        }
    }

    @Test
    fun failureResetsOnlyMatchingInProgressTranslation() {
        SubtitleTranslationState.reset()
        try {
            SubtitleTranslationState.onStarted("src", "tr")
            SubtitleTranslationState.onProgress("src", "tr", 40)

            SubtitleTranslationState.onFailed("src", "de")
            assertTrue(SubtitleTranslationState.status.value.isTranslating)
            assertEquals(40, SubtitleTranslationState.status.value.progressPercent)

            SubtitleTranslationState.onFailed("other", "tr")
            assertTrue(SubtitleTranslationState.status.value.isTranslating)

            SubtitleTranslationState.onFailed("src", "tr")
            val failed = SubtitleTranslationState.status.value
            assertFalse(failed.isTranslating)
            assertFalse(failed.completed)
            assertEquals(0, failed.progressPercent)
            assertEquals("tr", failed.targetLanguage)

            SubtitleTranslationState.onProgress("src", "tr", 50)
            assertEquals(0, SubtitleTranslationState.status.value.progressPercent)
        } finally {
            SubtitleTranslationState.reset()
        }
    }

    @Test
    fun resetClearsCompletedTranslationAndStopsAcceptingProgress() {
        SubtitleTranslationState.reset()
        try {
            SubtitleTranslationState.onStarted("src", "es")
            SubtitleTranslationState.onProgress("src", "es", 70)
            SubtitleTranslationState.onCompleted("src", "es")
            assertTrue(SubtitleTranslationState.status.value.completed)

            SubtitleTranslationState.reset()
            assertEquals(SubtitleTranslationStatus(), SubtitleTranslationState.status.value)

            SubtitleTranslationState.onProgress("src", "es", 80)
            assertEquals(SubtitleTranslationStatus(), SubtitleTranslationState.status.value)
        } finally {
            SubtitleTranslationState.reset()
        }
    }
}
