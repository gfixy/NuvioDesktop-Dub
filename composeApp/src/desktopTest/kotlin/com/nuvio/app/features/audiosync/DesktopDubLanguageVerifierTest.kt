package com.nuvio.app.features.audiosync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopDubLanguageVerifierTest {
    @Test
    fun majorityOfThreeClipsDecidesTheDubLanguage() {
        assertEquals("tr", pickDubLanguageFromClips(listOf("tr", "tr", "en")))
        assertEquals("tr", pickDubLanguageFromClips(listOf("TR", "tr", null)))
        assertEquals("en", pickDubLanguageFromClips(listOf("en", "tr", "en")))
    }

    @Test
    fun clipsInDifferentLanguagesDoNotAccept() {
        // Three different languages: no majority, reported as undetermined.
        assertEquals("und", pickDubLanguageFromClips(listOf("tr", "en", "de")))
        // Two clips with and without a third invalid still agree.
        assertEquals("tr", pickDubLanguageFromClips(listOf("tr", "tr", "und")))
    }

    @Test
    fun fewerThanTwoDecodedClipsIsUnknown() {
        assertNull(pickDubLanguageFromClips(emptyList()))
        assertNull(pickDubLanguageFromClips(listOf("tr")))
        assertNull(pickDubLanguageFromClips(listOf("tr", null, "und")))
        assertNull(pickDubLanguageFromClips(listOf(null, null, null)))
    }

    @Test
    fun clipPositionsAreSpreadOverTheFileAndStayInsideIt() {
        for (durationMs in listOf(60_000L, 5 * 60_000L, 45 * 60_000L)) {
            val (clipMs, positions) = dubLanguageClipPositions(durationMs)
            assertEquals(3, positions.size, "duration=$durationMs")
            assertEquals(positions.sorted(), positions)
            assertEquals(positions.distinct().size, positions.size)
            for (position in positions) {
                assertTrue(position >= 0L)
                assertTrue(position + clipMs <= durationMs, "position=$position clip=$clipMs duration=$durationMs")
            }
        }
        val (longClipMs, longPositions) = dubLanguageClipPositions(45 * 60_000L)
        assertEquals(25_000L, longClipMs)
        assertTrue(longPositions.first() < 10 * 60_000L)
        assertTrue(longPositions.last() > 35 * 60_000L)

        val (shortClipMs, _) = dubLanguageClipPositions(50_000L)
        assertEquals(20_000L, shortClipMs)
    }
}
