package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
    fun preferredAudioPrefersLosslessSurroundAndSkipsCommentary() {
        val tracks = listOf(
            AudioTrack(0, "1", "Türkçe Yorum", "tur", codec = "TrueHD", channelCount = 8),
            AudioTrack(1, "2", "Türkçe", "tur", codec = "AAC", channelCount = 2),
            AudioTrack(2, "3", "Türkçe", "tur", codec = "AC-3", channelCount = 6),
        )

        assertEquals(2, findPreferredAudioTrackIndex(tracks, listOf("tr")))
    }
}
