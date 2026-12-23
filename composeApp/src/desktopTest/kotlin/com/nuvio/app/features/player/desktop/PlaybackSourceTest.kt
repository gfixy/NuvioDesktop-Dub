package com.nuvio.app.features.player.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackSourceTest {
    @Test
    fun videoSourceKeepsItsOriginalUrl() {
        val url = "https://example.com/stream.mp4?token=abc%3D"
        assertEquals(url, mpvPlaybackSource(url))
    }

    @Test
    fun pickedAudioSourceIsAnExternalAudioFile() {
        val audio = "https://example.com/dub.mkv"
        assertEquals(audio, mpvPlaybackAudioFile(audio))
        assertEquals(null, mpvPlaybackAudioFile(null))
        assertEquals(null, mpvPlaybackAudioFile(" "))
    }

    @Test
    fun localFileUrlsStillResolveToPaths() {
        val file = File("media/My Clip.mp4").absoluteFile
        assertEquals(file.path, mpvPlaybackSource(file.toURI().toString()))
        assertEquals(file.path, mpvPlaybackAudioFile(file.toURI().toString()))
    }
}
