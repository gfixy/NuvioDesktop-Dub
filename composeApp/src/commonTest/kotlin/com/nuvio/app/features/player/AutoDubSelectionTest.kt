package com.nuvio.app.features.player

import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoDubSelectionTest {
    @Test
    fun embeddedDubPrefersDubbedLosslessTrackOverEarlierLossyOne() {
        val tracks = listOf(
            AudioTrack(0, "1", "Türkçe", "tur", codec = "AAC", channelCount = 2),
            AudioTrack(1, "2", "Türkçe Dublaj", "tur", codec = "truehd", channelCount = 8),
        )

        assertEquals(1, pickEmbeddedDubTrack(tracks, "tr")?.index)
    }

    @Test
    fun embeddedDubSkipsCommentaryTracks() {
        val tracks = listOf(
            AudioTrack(0, "1", "Turkish Commentary", "tur", codec = "TrueHD", channelCount = 8),
            AudioTrack(1, "2", "Türkçe Dublaj", "tur", codec = "AAC", channelCount = 2),
        )

        assertEquals(1, pickEmbeddedDubTrack(tracks, "tr")?.index)
    }

    @Test
    fun embeddedDubFindsLocalizedNameWhenLanguageTagIsMissing() {
        val tracks = listOf(
            AudioTrack(0, "1", "English 5.1", "eng", codec = "AC-3", channelCount = 6),
            AudioTrack(1, "2", "Türkçe Dublaj 2.0", "und", codec = "AAC", channelCount = 2),
        )

        assertEquals(1, pickEmbeddedDubTrack(tracks, "tr")?.index)
    }

    @Test
    fun embeddedDubReturnsNullWhenOnlyCommentaryMatches() {
        val tracks = listOf(
            AudioTrack(0, "1", "Türkçe Yorum", "tur", codec = "AAC", channelCount = 2),
            AudioTrack(1, "2", "English", "eng", codec = "AC-3", channelCount = 6),
        )

        assertNull(pickEmbeddedDubTrack(tracks, "tr"))
    }

    @Test
    fun streamQualityRankOrdersResolutions() {
        assertEquals(4, autoDubStreamQualityRank("Film 2160p WEB-DL"))
        assertEquals(3, autoDubStreamQualityRank("Film 1440p"))
        assertEquals(2, autoDubStreamQualityRank("Film 1080p Dublaj"))
        assertEquals(1, autoDubStreamQualityRank("Film 720p"))
        assertEquals(0, autoDubStreamQualityRank("Film Dublaj"))
    }

    @Test
    fun turkishDubWordAloneCountsAsTurkishDub() {
        val turkish = testStream("Film 2024 1080p Dublaj", "https://example.com/tr-dub")
        val german = testStream("Film 2024 1080p Almanca Dublaj", "https://example.com/de-dub")

        // "Dublaj" alone is tried as a Turkish candidate, but the panel does not label it Turkish
        // until the audio itself is verified.
        assertEquals(6, turkish.autoDubScore("tr"))
        assertEquals(0, german.autoDubScore("tr"))
        assertNull(turkish.detectedAudioLanguageCode())
    }

    @Test
    fun dubCandidateMatchesTheResolutionPlayingAndBeatsBetterResolutionDub() {
        val playing = testStream("Film 2024 1080p WEB-DL", "https://example.com/playing")
        val dub4k = testStream("Film 2024 2160p TR Dublaj", "https://example.com/dub-4k")
        val dub1080p = testStream("Film 2024 1080p TR Dublaj", "https://example.com/dub-1080p")

        val pick = pickAutoDubCandidate(listOf(dub4k, dub1080p, playing), "tr", playing)

        assertEquals(dub1080p.url, pick?.stream?.url)
    }

    @Test
    fun lateBetterDubCandidateReplacesAppliedOne() {
        val earlier = pickAutoDubCandidate(
            listOf(testStream("Film 2024 1080p Turkce", "https://example.com/plain")),
            "tr",
            null,
        )
        val better = pickAutoDubCandidate(
            listOf(testStream("Film 2024 1080p TR Dublaj", "https://example.com/dub")),
            "tr",
            null,
        )

        assertEquals(true, better?.isMeaningfullyBetterThan(earlier))
        assertEquals(false, earlier?.isMeaningfullyBetterThan(better))
    }

    @Test
    fun englishTrackInADubFileIsRejectedForTurkish() {
        val english = AudioTrack(0, "1", "İngilizce Dublaj · Sinners", "eng", codec = "AAC", channelCount = 2)
        val turkish = AudioTrack(1, "2", "İngilizce Dublaj · Sinners", "tur", codec = "AAC", channelCount = 2)
        val untitled = AudioTrack(2, "3", "Sinners (AAC Stereo)", null, codec = "AAC", channelCount = 2)

        assertEquals(true, audioTrackTargetLanguageMismatch(english, "tr"))
        assertEquals(false, audioTrackTargetLanguageMismatch(turkish, "tr"))
        assertEquals(false, audioTrackTargetLanguageMismatch(untitled, "tr"))
    }

    @Test
    fun germanDubWithTurkishSubtitlesIsNotTurkishAudio() {
        val german = testStream(
            "Sinners 2025 1080p Almanca Dublaj Türkçe Altyazılı",
            "https://example.com/de-dub",
        )
        val mixed = testStream(
            "Sinners 2025 1080p Almanca Dublaj Türkçe Dublaj",
            "https://example.com/multi-dub",
        )

        assertEquals(0, german.autoDubScore("tr"))
        assertEquals("de", german.detectedAudioLanguageCode())
        assertEquals(15, mixed.autoDubScore("tr"))
        assertEquals(15, mixed.autoDubScore("de"))
    }

    @Test
    fun subtitleOnlyTurkishIsNotCountedAsTurkishAudio() {
        val stream = testStream(
            "Sinners 2025 1080p İngilizce Dublaj Türkçe Altyazılı",
            "https://example.com/en-dub-tr-sub",
        )

        assertEquals(0, stream.autoDubScore("tr"))
        assertEquals("en", stream.detectedAudioLanguageCode())
    }

    @Test
    fun preferredAudioPrefersLosslessSurroundAndSkipsCommentary() {
        val tracks = listOf(
            AudioTrack(0, "1", "Türkçe Yorum", "tur", codec = "TrueHD", channelCount = 8),
            AudioTrack(1, "2", "Türkçe", "tur", codec = "AAC", channelCount = 2),
            AudioTrack(2, "3", "Türkçe", "tur", codec = "AC-3", channelCount = 6),
        )

        assertEquals(2, findPreferredAudioTrackIndex(tracks, listOf("tr")))
    }

    @Test
    fun dublinIsNotMistakenForADub() {
        val dublin = testStream("Film 2024 1080p Dublin", "https://example.com/dublin")

        assertFalse(dublin.audioTextHasDubMarker())
        assertEquals(0, dublin.autoDubScore("tr"))
        assertEquals(0, dublin.autoDubScore("en"))
    }

    @Test
    fun multiSubIsSubtitleOnlyNotADub() {
        val multiSub = testStream("Film 2024 1080p MultiSub", "https://example.com/multisub")
        val turkishMultiSub = testStream(
            "Film 2024 1080p Türkçe MultiSub",
            "https://example.com/tr-multisub",
        )
        val dubAndMultiSub = testStream(
            "Film 2024 1080p Türkçe Dublaj MultiSub",
            "https://example.com/tr-dub-multisub",
        )
        val turkishMulti = testStream(
            "Film 2024 1080p Türkçe MULTI",
            "https://example.com/tr-multi",
        )
        val turkishMultiSubDashed = testStream(
            "Film 2024 1080p Türkçe Multi-Sub",
            "https://example.com/tr-multi-sub",
        )

        assertEquals(0, multiSub.autoDubScore("tr"))
        assertNull(multiSub.detectedAudioLanguageCode())
        assertEquals(0, turkishMultiSub.autoDubScore("tr"))
        assertNull(turkishMultiSub.detectedAudioLanguageCode())
        assertEquals(15, dubAndMultiSub.autoDubScore("tr"))
        assertEquals("tr", dubAndMultiSub.detectedAudioLanguageCode())
        assertEquals(15, turkishMulti.autoDubScore("tr"))
        assertEquals("tr", turkishMulti.detectedAudioLanguageCode())
        assertEquals(0, turkishMultiSubDashed.autoDubScore("tr"))
        assertNull(turkishMultiSubDashed.detectedAudioLanguageCode())
    }

    @Test
    fun turkishDubIsNotMatchedByChineseKeywordSubstring() {
        val turkish = testStream(
            "Sinners 2024 1080p Cinayet Türkçe Dublaj",
            "https://example.com/tr-dub",
        )
        val chinese = testStream(
            "Sinners 2024 1080p Çince Dublaj",
            "https://example.com/zh-dub",
        )

        assertEquals(15, turkish.autoDubScore("tr"))
        assertEquals("tr", turkish.detectedAudioLanguageCode())
        assertEquals(0, turkish.autoDubScore("zh"))
        assertEquals(15, chinese.autoDubScore("zh"))
        assertEquals("zh", chinese.detectedAudioLanguageCode())
        assertEquals(0, chinese.autoDubScore("tr"))
    }

    @Test
    fun preferredDubAddonsKeepNewestFirstAndFilterByLanguage() {
        val entries = listOf(
            "en|Other",
            "tr|Torrentio",
            "tr|FilmC",
            "tr|torrentio",
        )

        assertEquals(listOf("Torrentio", "FilmC"), autoDubPreferredAddonNames(entries, "tr"))
        assertEquals(emptyList(), autoDubPreferredAddonNames(entries, "de"))
        assertEquals(0, autoDubPreferredAddonRank("Torrentio", listOf("Torrentio", "FilmC")))
        assertEquals(1, autoDubPreferredAddonRank("filmc", listOf("Torrentio", "FilmC")))
        assertEquals(Int.MAX_VALUE, autoDubPreferredAddonRank("Addon", listOf("Torrentio")))
    }

    @Test
    fun recordingPreferredDubAddonMovesItToFrontAndCapsTheList() {
        var entries = listOf("tr|First", "tr|Second")
        entries = recordPreferredDubAddon(entries, "tr", "Second")
        assertEquals(listOf("tr|Second", "tr|First"), entries)

        var many = emptyList<String>()
        repeat(AutoDubPreferredAddonLimit + 5) { index ->
            many = recordPreferredDubAddon(many, "tr", "Addon$index")
        }
        assertEquals(AutoDubPreferredAddonLimit, many.size)
        assertEquals("tr|Addon${AutoDubPreferredAddonLimit + 4}", many.first())
        assertFalse(many.any { it == "tr|Addon0" })
    }

    @Test
    fun rememberedDubAddonWinsBetweenEqualCandidates() {
        val preferred = testStream(
            "Film 2024 1080p TR Dublaj",
            "https://example.com/preferred",
            addonName = "FilmC",
        )
        val other = testStream(
            "Film 2024 1080p TR Dublaj",
            "https://example.com/other",
            addonName = "Torrentio",
        )

        val withoutPreference = pickAutoDubCandidate(listOf(other, preferred), "tr", null)
        val withPreference = pickAutoDubCandidate(
            streams = listOf(other, preferred),
            targetLanguage = "tr",
            activeStream = null,
            preferredDubAddons = listOf("FilmC"),
        )
        assertEquals(other.url, withoutPreference?.stream?.url)
        assertEquals(preferred.url, withPreference?.stream?.url)
    }

    @Test
    fun dubLanguageAcceptanceRequiresTheTargetLanguageAndFallsBackWhenModelMissing() {
        assertTrue(audioDubLanguageAccepted("tr", "tr"))
        assertTrue(audioDubLanguageAccepted("TR", "tr"))
        assertTrue(audioDubLanguageAccepted("tur", "tr"))
        assertFalse(audioDubLanguageAccepted("en", "tr"))
        assertFalse(audioDubLanguageAccepted("de", "tr"))
        assertTrue(audioDubLanguageAccepted(null, "tr"))
        assertFalse(audioDubLanguageAccepted("und", "tr"))
        assertFalse(audioDubLanguageAccepted("unknown", "tr"))
    }

    @Test
    fun dubLanguageCacheKeyIsStablePerEpisodeAndFileContent() {
        val first = testStream(
            "Film 2024 1080p TR Dublaj",
            "https://example.com/signed-1",
            videoHash = "hash-1",
            filename = "Film.TR.mkv",
        )
        val sameContentNewUrl = testStream(
            "Film 2024 1080p TR Dublaj",
            "https://example.com/signed-2",
            videoHash = "hash-1",
            filename = "Film.TR.mkv",
        )
        val otherContent = testStream(
            "Film 2024 1080p TR Dublaj",
            "https://example.com/signed-3",
            videoHash = "hash-2",
            filename = "Film.TR.mkv",
        )

        val key = autoDubLanguageCacheKey("movie|tt1234", first)
        assertEquals(key, autoDubLanguageCacheKey("movie|tt1234", sameContentNewUrl))
        assertNotEquals(key, autoDubLanguageCacheKey("movie|tt1234", otherContent))
        assertNotEquals(key, autoDubLanguageCacheKey("series|tt1234|1|2", first))
    }

    @Test
    fun nextEpisodeDubPrefetchKeySeparatesEpisodesAndSkipsDisabledLanguage() {
        val key = nextEpisodeDubPrefetchKey("tr", "series", "tt1:1:2", 1, 2)
        assertEquals("tr|series|tt1:1:2|1|2", key)
        assertNotEquals(key, nextEpisodeDubPrefetchKey("tr", "series", "tt1:1:2", 1, 3))
        assertNotEquals(key, nextEpisodeDubPrefetchKey("en", "series", "tt1:1:2", 1, 2))
        assertNull(nextEpisodeDubPrefetchKey(null, "series", "tt1:1:2", 1, 2))
        assertNull(nextEpisodeDubPrefetchKey(AudioLanguageOption.DEFAULT, "series", "tt1:1:2", 1, 2))
        assertNull(nextEpisodeDubPrefetchKey(AudioLanguageOption.DEVICE, "series", "tt1:1:2", 1, 2))
        assertNull(nextEpisodeDubPrefetchKey(AudioLanguageOption.ORIGINAL, "series", "tt1:1:2", 1, 2))
        assertNull(nextEpisodeDubPrefetchKey("tr", "", "tt1:1:2", 1, 2))
        assertNull(nextEpisodeDubPrefetchKey("tr", "series", " ", 1, 2))
    }

    @Test
    fun flagEmojiInStreamOrProviderNameCountsAsThatLanguage() {
        val turkishFlag = testStream("Film 2024 1080p 🇹🇷", "https://example.com/flag")
        val turkishDub = testStream("Film 2024 1080p 🇹🇷 Dublaj", "https://example.com/flag-dub")
        val turkishAddon = testStream(
            "Film 2024 1080p",
            "https://example.com/flag-addon",
            addonName = "🇹🇷 Dizipod",
        )
        val englishFlag = testStream("Film 2024 1080p 🇬🇧", "https://example.com/uk-flag")
        val subtitleOnly = testStream(
            "Film 2024 1080p 🇹🇷 Altyazılı",
            "https://example.com/flag-sub",
        )

        assertEquals("tr", turkishFlag.detectedAudioLanguageCode())
        assertEquals(10, turkishFlag.autoDubScore("tr"))
        assertEquals(15, turkishDub.autoDubScore("tr"))
        // A flag in the addon name describes the provider, not the audio of this stream.
        assertNull(turkishAddon.detectedAudioLanguageCode())
        assertEquals(0, turkishAddon.autoDubScore("tr"))
        assertTrue(turkishAddon.isAutoDubUnlabeledCandidate())
        assertEquals("en", englishFlag.detectedAudioLanguageCode())
        assertEquals(0, englishFlag.autoDubScore("tr"))
        assertNull(subtitleOnly.detectedAudioLanguageCode())
        assertEquals(0, subtitleOnly.autoDubScore("tr"))
        assertFalse(subtitleOnly.isAutoDubUnlabeledCandidate())
    }

    @Test
    fun silentTestCandidatesTryNamedTurkishFirstThenUnlabeledProviders() {
        val namedDub = testStream(
            "Film 2024 1080p 🇹🇷 Dublaj",
            "https://example.com/named-dub",
            addonName = "Provider",
        )
        val namedPlain = testStream(
            "Film 2024 1080p Türkçe",
            "https://example.com/named-plain",
            addonName = "Provider",
        )
        val dizipod = testStream(
            "Film 2024 1080p",
            "https://example.com/dizipod",
            addonName = "Dizipod",
        )
        val powerSinema = testStream(
            "Film 2024 1080p",
            "https://example.com/power",
            addonName = "PowerSinema",
        )
        val german = testStream(
            "Film 2024 1080p Almanca Dublaj",
            "https://example.com/de-dub",
            addonName = "Provider",
        )
        val subtitleOnly = testStream(
            "Film 2024 1080p Türkçe Altyazılı",
            "https://example.com/sub-only",
            addonName = "Provider",
        )
        val playing = testStream("Film 2024 1080p WEB-DL", "https://example.com/playing")

        val candidates = pickAutoDubTestCandidates(
            streams = listOf(powerSinema, german, dizipod, subtitleOnly, namedPlain, namedDub, playing),
            targetLanguage = "tr",
            activeStream = playing,
        )

        // Every playable candidate is checked one by one: named target language first, unlabeled
        // next, then differently labeled sources (their titles may lie about the spoken language).
        assertEquals(
            listOf(
                namedDub.url,
                namedPlain.url,
                powerSinema.url,
                dizipod.url,
                german.url,
                subtitleOnly.url,
            ),
            candidates.map { it.stream.url },
        )
        assertTrue(candidates.take(2).all { it.score > 0 })
        assertTrue(candidates.drop(2).all { it.score == 0 })
    }

    @Test
    fun silentTestCandidatesStopAtMaxAttemptsAndSkipExcludedKeys() {
        val streams = (0 until 60).map { index ->
            testStream(
                "Film 1080p $index",
                "https://example.com/provider-$index",
                addonName = "Dizipod",
            )
        }
        val firstKey = streams.first().playerSourceIdentityKey() ?: streams.first().streamLabel

        val withoutFirst = pickAutoDubTestCandidates(
            streams = streams,
            targetLanguage = "tr",
            activeStream = null,
            excludedKeys = setOf(firstKey),
        )
        val limited = pickAutoDubTestCandidates(
            streams = streams,
            targetLanguage = "tr",
            activeStream = null,
            limit = 2,
        )

        assertEquals(AutoDubMaxCandidateAttempts, withoutFirst.size)
        assertFalse(withoutFirst.any { it.stream.url == streams.first().url })
        assertEquals(streams[1].url, withoutFirst.first().stream.url)
        assertEquals(2, limited.size)
        assertEquals(300_000L, AutoDubPreparationTimeoutMs)
        assertEquals(30_000L, AutoDubCandidateTimeoutMs)
    }

    @Test
    fun nextEpisodeDubPrefetchStoresStreamsPerKey() {
        clearNextEpisodeDubStreams()
        val key = nextEpisodeDubPrefetchKey("tr", "series", "tt-prefetch-test", 1, 2)!!
        assertFalse(hasNextEpisodeDubPrefetch(key))
        val stream = testStream("Film 2024 1080p TR Dublaj", "https://example.com/ep2-dub")
        val duplicate = testStream("Film 2024 1080p TR Dublaj", "https://example.com/ep2-dub")

        rememberNextEpisodeDubStreams(key, listOf(stream, duplicate))
        assertTrue(hasNextEpisodeDubPrefetch(key))
        assertEquals(listOf(stream.url), nextEpisodeDubStreams(key).map { it.url })
        assertTrue(nextEpisodeDubStreams(nextEpisodeDubPrefetchKey("en", "series", "tt-prefetch-test", 1, 2)).isEmpty())
        clearNextEpisodeDubStreams()
        assertFalse(hasNextEpisodeDubPrefetch(key))
    }
}

private fun testStream(
    name: String,
    url: String,
    addonName: String = "Addon",
    videoHash: String? = null,
    filename: String? = null,
) = StreamItem(
    name = name,
    url = url,
    addonName = addonName,
    addonId = addonName.lowercase(),
    behaviorHints = StreamBehaviorHints(
        videoHash = videoHash,
        filename = filename,
    ),
)
