package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitleSelectionModelTest {

    @Test
    fun groupsTracksAndAddonsByLanguageWithPreferredLanguagesFirst() {
        val tracks = listOf(
            subtitleTrack(index = 0, language = "fr"),
            subtitleTrack(index = 1, language = "en"),
        )
        val addons = listOf(
            addonSubtitle(id = "es", language = "es"),
            addonSubtitle(id = "en", language = "en"),
        )

        val items = buildSubtitleLanguageItems(
            subtitleTracks = tracks,
            addonSubtitles = addons,
            preferredLanguages = listOf("en", "fr"),
            showOnlyPreferredLanguages = false,
            selectedLanguageKey = "en",
        )

        assertEquals(
            listOf(SubtitleOffLanguageKey, "en", "fr", "es"),
            items.map { it.key },
        )
        assertEquals(2, items.first { it.key == "en" }.count)
    }

    @Test
    fun preferredOnlyModeKeepsTheCurrentlySelectedLanguage() {
        val items = buildSubtitleLanguageItems(
            subtitleTracks = listOf(
                subtitleTrack(index = 0, language = "en"),
                subtitleTrack(index = 1, language = "ja"),
            ),
            addonSubtitles = emptyList(),
            preferredLanguages = listOf("en"),
            showOnlyPreferredLanguages = true,
            selectedLanguageKey = "ja",
        )

        assertEquals(listOf(SubtitleOffLanguageKey, "en", "ja"), items.map { it.key })
    }

    @Test
    fun preferredOnlyModeKeepsSubtitlesWithoutALanguage() {
        val items = buildSubtitleLanguageItems(
            subtitleTracks = listOf(
                subtitleTrack(index = 0, language = "en"),
                subtitleTrack(index = 1, language = "ja"),
                subtitleTrack(index = 2, language = "und"),
            ),
            addonSubtitles = emptyList(),
            preferredLanguages = listOf("en"),
            showOnlyPreferredLanguages = true,
            selectedLanguageKey = SubtitleOffLanguageKey,
        )

        assertEquals(listOf(SubtitleOffLanguageKey, "en", SubtitleUnknownLanguageKey), items.map { it.key })
    }

    @Test
    fun preferredOnlyModeShowsDeviceLanguages() {
        val items = buildSubtitleLanguageItems(
            subtitleTracks = listOf(
                subtitleTrack(index = 0, language = "en"),
                subtitleTrack(index = 1, language = "ja"),
                subtitleTrack(index = 2, language = "pl"),
            ),
            addonSubtitles = emptyList(),
            preferredLanguages = resolvePreferredSubtitleLanguageTargets(
                preferredSubtitleLanguage = SubtitleLanguageOption.DEVICE,
                secondaryPreferredSubtitleLanguage = "pl",
                deviceLanguages = listOf("en-US"),
            ),
            showOnlyPreferredLanguages = true,
            selectedLanguageKey = SubtitleOffLanguageKey,
        )

        assertEquals(listOf(SubtitleOffLanguageKey, "en", "pl"), items.map { it.key })
    }

    @Test
    fun detectsRegionalVariantsFromEmbeddedTrackLabels() {
        val items = buildSubtitleLanguageItems(
            subtitleTracks = listOf(
                subtitleTrack(index = 0, language = "por", label = "Portuguese (Brazilian)"),
                subtitleTrack(index = 1, language = "spa", label = "Español Latino"),
            ),
            addonSubtitles = emptyList(),
            preferredLanguages = emptyList(),
            showOnlyPreferredLanguages = false,
            selectedLanguageKey = SubtitleOffLanguageKey,
        )

        assertEquals(
            setOf(SubtitleOffLanguageKey, "pt-br", "es-419"),
            items.map { it.key }.toSet(),
        )
    }

    @Test
    fun combinesBuiltInAndAddonOptionsWithoutDuplicateAddons() {
        val track = subtitleTrack(index = 2, language = "en")
        val addon = addonSubtitle(id = "main", language = "en")

        val options = buildSubtitleSelectionOptions(
            languageKey = "en",
            subtitleTracks = listOf(track),
            addonSubtitles = listOf(addon, addon),
        )

        assertEquals(2, options.size)
        assertIs<SubtitleSelectionOption.BuiltIn>(options[0])
        assertIs<SubtitleSelectionOption.Addon>(options[1])
    }

    @Test
    fun keepsAddonOptionsWithTheSameNameAndTitleWhenUrlsDiffer() {
        val first = addonSubtitle(
            id = "en",
            language = "en",
            url = "https://example.com/en-a.srt",
            display = "English",
        )
        val second = addonSubtitle(
            id = "en",
            language = "en",
            url = "https://example.com/en-b.srt",
            display = "English",
        )

        val options = buildSubtitleSelectionOptions(
            languageKey = "en",
            subtitleTracks = emptyList(),
            addonSubtitles = listOf(first, second),
        )

        assertEquals(listOf(first.url, second.url), options.map { (it as SubtitleSelectionOption.Addon).subtitle.url })
        assertEquals(2, options.map { it.id }.distinct().size)
        assertEquals(second, listOf(first, second).findSelectedAddon(second.selectionKey))
        assertEquals(second, listOf(first, second).findSelectedAddon(second.url))
    }

    @Test
    fun structureKeyIgnoresSelectionSoTheListDoesNotRebuildOnToggle() {
        val unselected = subtitleTrack(index = 0, language = "en", label = "English")
        val selected = unselected.copy(isSelected = true)

        assertEquals(subtitleTracksStructureKey(listOf(unselected)), subtitleTracksStructureKey(listOf(selected)))
    }

    @Test
    fun emptySubtitleRailSaysNoSubtitlesWhenNoLanguagesAreAvailable() {
        assertEquals(
            SubtitleOptionsRailEmptyContent.NO_SUBTITLES,
            subtitleOptionsRailEmptyContent(
                selectedLanguageKey = SubtitleOffLanguageKey,
                hasAvailableLanguages = false,
                isLoadingAddonSubtitles = false,
            ),
        )
    }

    @Test
    fun emptySubtitleRailShowsLoadingWhileBackgroundFetchRuns() {
        assertEquals(
            SubtitleOptionsRailEmptyContent.LOADING,
            subtitleOptionsRailEmptyContent(
                selectedLanguageKey = SubtitleOffLanguageKey,
                hasAvailableLanguages = false,
                isLoadingAddonSubtitles = true,
            ),
        )
    }

    @Test
    fun subtitleRailShowsNoneWhenOffIsSelectedAndLanguagesExist() {
        assertEquals(
            SubtitleOptionsRailEmptyContent.NONE,
            subtitleOptionsRailEmptyContent(
                selectedLanguageKey = SubtitleOffLanguageKey,
                hasAvailableLanguages = true,
                isLoadingAddonSubtitles = false,
            ),
        )
    }

    @Test
    fun translationCategoryIncludesOnlyAddonsThatStillNeedTranslation() {
        val english = addonSubtitle(id = "en", language = "en")
        val german = addonSubtitle(id = "de", language = "de")
        val turkish = addonSubtitle(id = "tr", language = "tr")
        val unknown = addonSubtitle(id = "und", language = "und")
        val missingLanguage = addonSubtitle(id = "none", language = "")
        val duplicateEnglish = english.copy()

        assertTrue(isTranslatableAddonSubtitleForLanguage(english, "tr"))
        assertFalse(isTranslatableAddonSubtitleForLanguage(turkish, "tr"))
        assertFalse(isTranslatableAddonSubtitleForLanguage(english, "none"))
        assertTrue(isTranslatableAddonSubtitleForLanguage(unknown, "tr"))
        assertTrue(isTranslatableAddonSubtitleForLanguage(missingLanguage, "tr"))

        val sourceUrl = "https://example.com/episode-1.mkv"
        val englishKey = addonSubtitleTranslationSourceKey(english.url)
        val germanKey = addonSubtitleTranslationSourceKey(german.url)
        val englishTrack = subtitleTrack(index = 3, language = "en")
        val turkishTrack = subtitleTrack(index = 4, language = "tr")
        val builtinKey = builtinSubtitleTranslationSourceKey(sourceUrl, englishTrack.id)
        val saved = listOf(
            SavedSubtitleTranslation(sourceKey = englishKey, targetLanguage = "tr"),
            SavedSubtitleTranslation(sourceKey = builtinKey, targetLanguage = "tr"),
            SavedSubtitleTranslation(sourceKey = addonSubtitleTranslationSourceKey(turkish.url), targetLanguage = "tr"),
        )
        val options = buildTranslatedSubtitleSelectionOptions(
            addonSubtitles = listOf(english, german, turkish, unknown, missingLanguage, duplicateEnglish),
            subtitleTracks = listOf(englishTrack, turkishTrack),
            savedTranslations = saved,
            targetLanguage = "tr",
            sourceUrl = sourceUrl,
            activeSourceKey = germanKey,
        )
        assertEquals(
            listOf("en", "de"),
            options.filterIsInstance<SubtitleSelectionOption.Addon>().map { it.subtitle.id },
        )
        assertEquals(
            listOf(englishTrack),
            options.filterIsInstance<SubtitleSelectionOption.BuiltIn>().map { it.track },
        )
        assertEquals(
            SubtitleLanguageItem(SubtitleTranslatedLanguageKey, options.size),
            translatedSubtitleLanguageItem(options.size),
        )
        assertTrue(
            buildTranslatedSubtitleSelectionOptions(emptyList(), emptyList(), emptyList(), "tr", sourceUrl).isEmpty(),
        )
        assertTrue(
            buildTranslatedSubtitleSelectionOptions(
                addonSubtitles = emptyList(),
                subtitleTracks = emptyList(),
                savedTranslations = saved,
                targetLanguage = "none",
                sourceUrl = sourceUrl,
            ).isEmpty(),
        )
        assertNull(translatedSubtitleLanguageItem(0))
    }

    private fun subtitleTrack(
        index: Int,
        language: String,
        label: String = "Track $index",
    ) = SubtitleTrack(
        index = index,
        id = "track-$index",
        label = label,
        language = language,
    )

    private fun addonSubtitle(
        id: String,
        language: String,
        url: String = "https://example.com/$id.srt",
        display: String = id,
    ) = AddonSubtitle(
        id = id,
        url = url,
        language = language,
        display = display,
        addonName = "Addon",
    )
}
