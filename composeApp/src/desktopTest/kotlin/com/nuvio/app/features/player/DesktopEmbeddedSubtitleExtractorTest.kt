package com.nuvio.app.features.player

import com.nuvio.app.features.player.desktop.DesktopEmbeddedSubtitleExtractor
import java.io.File
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class DesktopEmbeddedSubtitleExtractorTest {
    @Test
    fun extractsEmbeddedTextSubtitleFromMatroskaAsset() = runTest {
        val asset = listOf(
            File("src/androidHostTest/resources/autosync/video_srt.mkv"),
            File("composeApp/src/androidHostTest/resources/autosync/video_srt.mkv"),
        ).firstOrNull { it.isFile }
        assertNotNull(asset, "Matroska test asset is missing")
        val attempts = mutableListOf<String>()
        var extracted: DesktopEmbeddedSubtitleExtractor.ExtractedSubtitle? = null
        for (trackId in 1..4) {
            val result = DesktopEmbeddedSubtitleExtractor.extract(
                mediaUrl = asset.absolutePath,
                headers = emptyMap(),
                trackId = trackId.toString(),
            )
            attempts += "track $trackId -> ${result?.content?.length ?: "null"}"
            if (result != null) {
                extracted = result
                break
            }
        }
        val subtitle = assertNotNull(extracted, attempts.joinToString())
        assertTrue(subtitle.format == "srt")
        assertTrue(subtitle.content.contains("-->"), subtitle.content.take(200))
    }

    @Test
    fun returnsNullForNonMatroskaInput() = runTest {
        val temp = File.createTempFile("not-a-video", ".mp4")
        try {
            temp.writeBytes(ByteArray(64) { 0x11 })
            val result = DesktopEmbeddedSubtitleExtractor.extract(
                mediaUrl = temp.absolutePath,
                headers = emptyMap(),
                trackId = "2",
            )
            assertTrue(result == null)
        } finally {
            temp.delete()
        }
    }
}
