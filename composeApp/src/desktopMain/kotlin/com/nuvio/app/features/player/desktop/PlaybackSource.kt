package com.nuvio.app.features.player.desktop

import java.io.File
import java.net.URI
import java.net.URLDecoder

/**
 * The video source is always the main file. A picked audio source is loaded as an external
 * audio-only file, so its video tracks never replace the video of the video source.
 */
internal fun mpvPlaybackSource(videoUrl: String): String = videoUrl.toMpvPath()

internal fun mpvPlaybackAudioFile(audioUrl: String?): String? {
    val trimmed = audioUrl?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    return trimmed.toMpvPath()
}

private fun String.toMpvPath(): String {
    if (!startsWith("file:", ignoreCase = true)) return this
    return runCatching { File(URI(this)).absolutePath }.getOrElse {
        val stripped = replaceFirst(Regex("^file:/{1,3}", RegexOption.IGNORE_CASE), "")
        runCatching { URLDecoder.decode(stripped, "UTF-8") }.getOrDefault(stripped)
    }
}
