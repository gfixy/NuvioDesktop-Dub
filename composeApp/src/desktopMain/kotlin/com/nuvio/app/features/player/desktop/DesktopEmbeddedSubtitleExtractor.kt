package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.addons.desktopHttpClient
import com.nuvio.app.features.autosync.SubtitleCharsetDetector
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.URLDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Extracts the text of an embedded subtitle track from a Matroska/WebM container so it can be
 * translated. It streams the source (local file or HTTP) and reads only block headers for the
 * non-target tracks. Bitmap tracks (PGS, VobSub, DVB) are not supported and return null.
 */
internal object DesktopEmbeddedSubtitleExtractor {
    data class ExtractedSubtitle(val content: String, val format: String)

    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_INFO = 0x1549A966L
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_CLUSTER = 0x1F43B675L
    private const val ID_TIMESTAMP_SCALE = 0x2AD7B1L

    private const val ID_TRACK_ENTRY = 0xAEL
    private const val ID_TRACK_NUMBER = 0xD7L
    private const val ID_TRACK_TYPE = 0x83L
    private const val ID_CODEC_ID = 0x86L
    private const val ID_NAME = 0x536EL
    private const val ID_LANGUAGE = 0x22B59CL
    private const val ID_LANGUAGE_IETF = 0x22B59DL
    private const val TRACK_TYPE_SUBTITLE = 0x11L

    private const val ID_TIMESTAMP = 0xE7L
    private const val ID_SIMPLE_BLOCK = 0xA3L
    private const val ID_BLOCK_GROUP = 0xA0L
    private const val ID_BLOCK = 0xA1L
    private const val ID_BLOCK_DURATION = 0x9BL

    private const val DEFAULT_TIMESTAMP_SCALE_NS = 1_000_000L
    private const val MAX_TRACKS_BYTES = 8 * 1024 * 1024
    private const val MAX_INFO_BYTES = 512 * 1024
    private const val MAX_BLOCK_PAYLOAD_BYTES = 2 * 1024 * 1024

    private val supportedTextCodecs = setOf(
        "S_TEXT/UTF8",
        "S_TEXT/UT8",
        "S_TEXT/SRT",
        "S_TEXT/ASS",
        "S_TEXT/SSA",
        "S_ASS",
        "S_SSA",
        "S_TEXT/WEBVTT",
        "S_TEXT/WVTT",
    )

    private val clusterChildIds = setOf(
        ID_TIMESTAMP,
        ID_SIMPLE_BLOCK,
        ID_BLOCK_GROUP,
        0xABL, // PrevSize
        0xA7L, // Position
        0x5854L, // SilentTracks
        0xECL, // Void
        0xBFL, // CRC-32
    )

    suspend fun extract(
        mediaUrl: String,
        headers: Map<String, String>,
        trackId: String,
        trackLabel: String? = null,
        languageHint: String? = null,
        onProgress: (Int) -> Unit = {},
        onPartialSrt: ((String) -> Unit)? = null,
    ): ExtractedSubtitle? = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        openMediaStream(mediaUrl, headers)?.use { opened ->
            try {
                val counting = CountingStream(opened.stream)
                val buffered = BufferedInputStream(counting, 96 * 1024)
                buffered.use { input ->
                    val totalBytes = opened.totalBytes
                    val result = extractMatroska(
                        input = input,
                        counting = counting,
                        totalBytes = totalBytes,
                        trackId = trackId,
                        trackLabel = trackLabel,
                        languageHint = languageHint,
                        checkActive = { context.ensureActive() },
                        onProgress = onProgress,
                        onPartialSrt = onPartialSrt,
                    )
                    if (result != null) onProgress(100)
                    result
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun openMediaStream(mediaUrl: String, headers: Map<String, String>): OpenedStream? {
        if (mediaUrl.startsWith("http://", ignoreCase = true) ||
            mediaUrl.startsWith("https://", ignoreCase = true)
        ) {
            val requestHeaders = headers.filterKeys { key ->
                !key.equals("Accept-Encoding", ignoreCase = true) &&
                    !key.equals("Range", ignoreCase = true)
            }
            val builder = Request.Builder().get()
            if (runCatching { builder.url(mediaUrl) }.isFailure) return null
            requestHeaders.forEach { (key, value) ->
                if (key.isNotBlank() && value.isNotBlank()) builder.header(key, value)
            }
            val response = runCatching { desktopHttpClient.newCall(builder.build()).execute() }.getOrNull()
                ?: return null
            if (!response.isSuccessful) {
                response.close()
                return null
            }
            val body = response.body
            if (body == null) {
                response.close()
                return null
            }
            val rawStream = object : FilterInputStream(body.byteStream()) {
                override fun close() {
                    runCatching { super.close() }
                    response.close()
                }
            }
            return OpenedStream(rawStream, body.contentLength().takeIf { it > 0L })
        }
        val stripped = mediaUrl.removePrefix("file://")
        val decoded = runCatching { URLDecoder.decode(stripped, "UTF-8") }.getOrDefault(stripped)
        val file = File(mediaUrl).takeIf { it.isFile }
            ?: File(decoded).takeIf { it.isFile }
            ?: return null
        val input = runCatching { file.inputStream() }.getOrNull() ?: return null
        return OpenedStream(input, file.length().takeIf { it > 0L })
    }

    private class OpenedStream(
        val stream: InputStream,
        val totalBytes: Long?,
    ) : Closeable {
        override fun close() {
            runCatching { stream.close() }
        }
    }

    private fun extractMatroska(
        input: BufferedInputStream,
        counting: CountingStream,
        totalBytes: Long?,
        trackId: String,
        trackLabel: String?,
        languageHint: String?,
        checkActive: () -> Unit,
        onProgress: (Int) -> Unit,
        onPartialSrt: ((String) -> Unit)? = null,
    ): ExtractedSubtitle? {
        val marker = ByteArray(4)
        input.mark(4)
        var markerLen = 0
        while (markerLen < 4) {
            val read = input.read(marker, markerLen, 4 - markerLen)
            if (read <= 0) break
            markerLen += read
        }
        input.reset()
        if (markerLen < 4) return null
        val magic = ((marker[0].toLong() and 0xFFL) shl 24) or
            ((marker[1].toLong() and 0xFFL) shl 16) or
            ((marker[2].toLong() and 0xFFL) shl 8) or
            (marker[3].toLong() and 0xFFL)
        if (magic != ID_EBML) return null

        val stream = EbmlStream(input)
        onProgress(0)

        val headerId = stream.readId()
        if (headerId != ID_EBML) return null
        val headerSize = stream.readSize()
        if (headerSize < 0) return null
        stream.skip(headerSize)

        var outerId = stream.readId()
        if (outerId != ID_SEGMENT) return null
        // The Segment size may be unknown (-1); its children are scanned until the end of the input.
        stream.readSize()

        var timestampScaleNs = DEFAULT_TIMESTAMP_SCALE_NS
        var targetTrack: MkvSubtitleTrack? = null
        var targetCodec: String? = null
        val cues = mutableListOf<ExtractedCue>()
        var lastProgress = 0
        var emittedCueCount = 0

        fun emitPartialCues() {
            val callback = onPartialSrt ?: return
            if (cues.size - emittedCueCount < 20) return
            val partial = buildSrt(cues) ?: return
            emittedCueCount = cues.size
            callback(partial)
        }

        fun reportProgress() {
            val total = totalBytes ?: return
            if (total <= 0L) return
            val percent = ((counting.bytesRead * 100L) / total).toInt().coerceIn(0, 100)
            if (percent != lastProgress) {
                lastProgress = percent
                onProgress(percent)
            }
        }

        outerId = stream.readId()
        while (outerId > 0) {
            checkActive()
            reportProgress()
            val size = stream.readSize()
            if (size < 0) {
                if (outerId == ID_CLUSTER) {
                    val target = targetTrack
                    val codec = targetCodec
                    outerId = if (target != null && codec != null) {
                        scanUnknownSizeCluster(stream, timestampScaleNs, target.number, codec, cues, languageHint, checkActive, { reportProgress() })
                    } else {
                        skipUnknownSizeCluster(stream)
                    }
                    emitPartialCues()
                    continue
                }
                throw MalformedException()
            }
            when (outerId) {
                ID_TRACKS -> {
                    if (size > MAX_TRACKS_BYTES) return null
                    val tracks = parseTracks(stream.readBytes(size.toInt()))
                    val selected = selectTrack(tracks, trackId, trackLabel, languageHint)
                        ?: return null
                    val codec = selected.codecId.trim().uppercase()
                    if (codec !in supportedTextCodecs) return null
                    targetTrack = selected
                    targetCodec = selected.codecId.trim()
                }
                ID_INFO -> {
                    if (size <= MAX_INFO_BYTES) {
                        timestampScaleNs = parseTimestampScale(stream.readBytes(size.toInt())) ?: timestampScaleNs
                    } else {
                        stream.skip(size)
                    }
                }
                ID_CLUSTER -> {
                    val target = targetTrack
                    val codec = targetCodec
                    if (target == null || codec == null) {
                        stream.skip(size)
                    } else {
                        scanCluster(
                            stream = stream,
                            clusterSize = size,
                            timestampScaleNs = timestampScaleNs,
                            targetTrackNumber = target.number,
                            codecId = codec,
                            cues = cues,
                            languageHint = languageHint,
                            checkActive = checkActive,
                            reportProgress = { reportProgress() },
                        )
                        emitPartialCues()
                    }
                }
                else -> stream.skip(size)
            }
            outerId = stream.readId()
        }

        if (targetTrack == null) return null
        reportProgress()
        val srt = buildSrt(cues) ?: return null
        return ExtractedSubtitle(content = srt, format = "srt")
    }

    private fun scanCluster(
        stream: EbmlStream,
        clusterSize: Long,
        timestampScaleNs: Long,
        targetTrackNumber: Long,
        codecId: String,
        cues: MutableList<ExtractedCue>,
        languageHint: String?,
        checkActive: () -> Unit,
        reportProgress: () -> Unit,
    ) {
        val start = stream.bytesRead
        var clusterMs = 0L
        while (stream.bytesRead - start < clusterSize) {
            checkActive()
            reportProgress()
            val id = stream.readId()
            if (id <= 0) throw EofException()
            val childSize = stream.readSize()
            if (childSize < 0) throw MalformedException()
            when (id) {
                ID_TIMESTAMP -> {
                    val ticks = stream.readUInt(childSize.toInt())
                    clusterMs = ticksToMs(ticks, timestampScaleNs)
                }
                ID_SIMPLE_BLOCK -> handleSimpleBlock(
                    stream = stream,
                    blockSize = childSize,
                    clusterMs = clusterMs,
                    targetTrackNumber = targetTrackNumber,
                    codecId = codecId,
                    cues = cues,
                    languageHint = languageHint,
                )
                ID_BLOCK_GROUP -> handleBlockGroup(
                    stream = stream,
                    groupSize = childSize,
                    clusterMs = clusterMs,
                    timestampScaleNs = timestampScaleNs,
                    targetTrackNumber = targetTrackNumber,
                    codecId = codecId,
                    cues = cues,
                    languageHint = languageHint,
                )
                else -> stream.skip(childSize)
            }
        }
        val consumed = stream.bytesRead - start
        if (consumed < clusterSize) stream.skip(clusterSize - consumed)
    }

    /** Scans a cluster with unknown size. Returns the next top-level element id. */
    private fun scanUnknownSizeCluster(
        stream: EbmlStream,
        timestampScaleNs: Long,
        targetTrackNumber: Long,
        codecId: String,
        cues: MutableList<ExtractedCue>,
        languageHint: String?,
        checkActive: () -> Unit,
        reportProgress: () -> Unit,
    ): Long {
        var clusterMs = 0L
        while (true) {
            checkActive()
            reportProgress()
            val id = stream.readId()
            if (id <= 0) return -1L
            if (id !in clusterChildIds) return id
            val childSize = stream.readSize()
            if (childSize < 0) throw MalformedException()
            when (id) {
                ID_TIMESTAMP -> {
                    val ticks = stream.readUInt(childSize.toInt())
                    clusterMs = ticksToMs(ticks, timestampScaleNs)
                }
                ID_SIMPLE_BLOCK -> handleSimpleBlock(
                    stream = stream,
                    blockSize = childSize,
                    clusterMs = clusterMs,
                    targetTrackNumber = targetTrackNumber,
                    codecId = codecId,
                    cues = cues,
                    languageHint = languageHint,
                )
                ID_BLOCK_GROUP -> handleBlockGroup(
                    stream = stream,
                    groupSize = childSize,
                    clusterMs = clusterMs,
                    timestampScaleNs = timestampScaleNs,
                    targetTrackNumber = targetTrackNumber,
                    codecId = codecId,
                    cues = cues,
                    languageHint = languageHint,
                )
                else -> stream.skip(childSize)
            }
        }
    }

    /** Skips a cluster with unknown size that comes before any Tracks element. */
    private fun skipUnknownSizeCluster(stream: EbmlStream): Long {
        while (true) {
            val id = stream.readId()
            if (id <= 0) return -1L
            if (id !in clusterChildIds) return id
            val childSize = stream.readSize()
            if (childSize < 0) throw MalformedException()
            stream.skip(childSize)
        }
    }

    private fun handleSimpleBlock(
        stream: EbmlStream,
        blockSize: Long,
        clusterMs: Long,
        targetTrackNumber: Long,
        codecId: String,
        cues: MutableList<ExtractedCue>,
        languageHint: String?,
    ) {
        val block = readBlock(stream, blockSize, targetTrackNumber) ?: return
        appendCues(
            codecId = codecId,
            frames = block.frames,
            blockStartMs = clusterMs + block.relativeMs,
            blockDurationMs = null,
            cues = cues,
            languageHint = languageHint,
        )
    }

    private fun handleBlockGroup(
        stream: EbmlStream,
        groupSize: Long,
        clusterMs: Long,
        timestampScaleNs: Long,
        targetTrackNumber: Long,
        codecId: String,
        cues: MutableList<ExtractedCue>,
        languageHint: String?,
    ) {
        val groupStart = stream.bytesRead
        var blockFrames: List<ByteArray>? = null
        var blockStartMs = 0L
        var durationMs: Long? = null
        while (stream.bytesRead - groupStart < groupSize) {
            val id = stream.readId()
            if (id <= 0) break
            val childSize = stream.readSize()
            if (childSize < 0) throw MalformedException()
            when (id) {
                ID_BLOCK -> {
                    val block = readBlock(stream, childSize, targetTrackNumber)
                    if (block != null) {
                        blockFrames = block.frames
                        blockStartMs = clusterMs + block.relativeMs
                    }
                }
                ID_BLOCK_DURATION -> {
                    val durationTicks = stream.readUInt(childSize.toInt())
                    durationMs = ticksToMs(durationTicks, timestampScaleNs)
                }
                else -> stream.skip(childSize)
            }
        }
        val consumed = stream.bytesRead - groupStart
        if (consumed < groupSize) stream.skip(groupSize - consumed)
        val frames = blockFrames ?: return
        appendCues(
            codecId = codecId,
            frames = frames,
            blockStartMs = blockStartMs,
            blockDurationMs = durationMs,
            cues = cues,
            languageHint = languageHint,
        )
    }

    private data class BlockData(
        val relativeMs: Int,
        val frames: List<ByteArray>,
    )

    private fun readBlock(
        stream: EbmlStream,
        blockSize: Long,
        targetTrackNumber: Long,
    ): BlockData? {
        if (blockSize <= 0L || blockSize > Int.MAX_VALUE) {
            stream.skip(blockSize.coerceAtLeast(0L))
            return null
        }
        val start = stream.bytesRead
        val trackNumber = stream.readVintValue()
        val relativeMs = stream.readUInt(2).toShort().toInt()
        val flags = stream.readByte()
        val headerBytes = (stream.bytesRead - start).toInt()
        val payloadBytes = (blockSize - headerBytes).toInt()
        if (payloadBytes < 0) throw MalformedException()
        if (trackNumber != targetTrackNumber) {
            stream.skip(payloadBytes.toLong())
            return null
        }
        if (payloadBytes > MAX_BLOCK_PAYLOAD_BYTES) {
            stream.skip(payloadBytes.toLong())
            return null
        }
        val payload = stream.readBytes(payloadBytes)
        val lacing = (flags shr 1) and 0x03
        val frames = splitFrames(payload, lacing) ?: return null
        return BlockData(relativeMs, frames)
    }

    private fun splitFrames(payload: ByteArray, lacing: Int): List<ByteArray>? {
        if (lacing == 0) return listOf(payload)
        if (payload.isEmpty()) return null
        val frameCount = (payload[0].toInt() and 0xFF) + 1
        if (frameCount <= 0) return null
        var position = 1
        val sizes = IntArray(frameCount)
        when (lacing) {
            1 -> { // Xiph lacing
                for (index in 0 until frameCount - 1) {
                    var size = 0
                    while (true) {
                        if (position >= payload.size) return null
                        val value = payload[position++].toInt() and 0xFF
                        size += value
                        if (value != 255) break
                    }
                    sizes[index] = size
                }
            }
            2 -> { // fixed-size lacing
                if (position >= payload.size) return null
                position++
                val remaining = payload.size - position
                val size = remaining / frameCount
                if (size * frameCount != remaining) return null
                for (index in 0 until frameCount) sizes[index] = size
                position = payload.size - remaining
            }
            3 -> { // EBML lacing
                for (index in 0 until frameCount - 1) {
                    if (position >= payload.size) return null
                    val first = payload[position].toInt() and 0xFF
                    var length = 1
                    var mask = 0x80
                    while (length <= 8 && (first and mask) == 0) {
                        mask = mask shr 1
                        length++
                    }
                    if (length > 8 || position + length > payload.size) return null
                    var value = (first and (mask - 1)).toLong()
                    for (offset in 1 until length) {
                        value = (value shl 8) or (payload[position + offset].toLong() and 0xFFL)
                    }
                    position += length
                    sizes[index] = value.toInt()
                }
            }
            else -> return null
        }
        var used = sizes.take(frameCount - 1).sumOf { it.toLong() }
        val remaining = payload.size - position
        if (used > remaining) return null
        sizes[frameCount - 1] = (remaining - used).toInt()
        used = 0L
        val frames = ArrayList<ByteArray>(frameCount)
        for (index in 0 until frameCount) {
            val size = sizes[index]
            if (size < 0 || position + size > payload.size) return null
            frames += payload.copyOfRange(position, position + size)
            position += size
        }
        return frames
    }

    private data class ExtractedCue(
        val startMs: Long,
        val endMs: Long,
        val text: String,
    )

    private fun appendCues(
        codecId: String,
        frames: List<ByteArray>,
        blockStartMs: Long,
        blockDurationMs: Long?,
        cues: MutableList<ExtractedCue>,
        languageHint: String?,
    ) {
        val codec = codecId.trim().uppercase()
        for (frame in frames) {
            if (frame.isEmpty()) continue
            when (codec) {
                "S_TEXT/UTF8", "S_TEXT/UT8", "S_TEXT/SRT" -> {
                    val text = cleanSubtitleText(decodeFrameText(frame, languageHint))
                    if (text.isNotBlank()) {
                        cues += ExtractedCue(
                            startMs = blockStartMs,
                            endMs = blockDurationMs?.let { blockStartMs + it } ?: 0L,
                            text = text,
                        )
                    }
                }
                "S_TEXT/ASS", "S_TEXT/SSA", "S_ASS", "S_SSA" -> {
                    val raw = decodeFrameText(frame, languageHint).trim()
                    if (raw.isEmpty()) continue
                    val cue = parseAssDialogue(raw, blockStartMs, blockDurationMs) ?: continue
                    if (cue.text.isNotBlank()) cues += cue
                }
                "S_TEXT/WEBVTT", "S_TEXT/WVTT" -> {
                    val raw = decodeFrameText(frame, languageHint)
                    val cue = parseWebVttCue(raw, blockStartMs, blockDurationMs) ?: continue
                    if (cue.text.isNotBlank()) cues += cue
                }
            }
        }
    }

    private fun decodeFrameText(bytes: ByteArray, languageHint: String?): String =
        SubtitleCharsetDetector.decode(bytes, languageHint = languageHint)

    private val assOverrideTag = Regex("""\{[^}]*}""")
    private val htmlTag = Regex("""<[^>]*>""")

    private fun cleanSubtitleText(raw: String): String = raw
        .replace("\\N", "\n")
        .replace("\\n", "\n")
        .replace("\\h", " ")
        .replace(assOverrideTag, "")
        .replace(htmlTag, "")
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .lines()
        .joinToString("\n") { it.trim() }
        .trim('\n', ' ')

    private fun parseAssDialogue(
        rawLine: String,
        fallbackStartMs: Long,
        fallbackDurationMs: Long?,
    ): ExtractedCue? {
        var line = rawLine.trim()
        if (line.startsWith("Dialogue:", ignoreCase = true)) {
            line = line.substringAfter(':').trim()
        }
        if (line.isEmpty()) return null
        if (line.startsWith("Format:", ignoreCase = true) ||
            line.startsWith("Comment:", ignoreCase = true) ||
            line.startsWith("Picture:", ignoreCase = true) ||
            line.startsWith("Sound:", ignoreCase = true) ||
            line.startsWith("Movie:", ignoreCase = true) ||
            line.startsWith("Command:", ignoreCase = true)
        ) {
            return null
        }
        val parts = line.split(',', limit = 10)
        val parsedStart = parts.getOrNull(1)?.let(::parseAssTimestamp)
        val parsedEnd = parts.getOrNull(2)?.let(::parseAssTimestamp)
        val hasTimes = parts.size >= 10 && parsedStart != null && parsedEnd != null
        val startMs: Long
        val endMs: Long
        val textRaw: String
        if (hasTimes) {
            startMs = parsedStart ?: fallbackStartMs
            endMs = parsedEnd?.takeIf { it > startMs } ?: 0L
            textRaw = parts[9]
        } else {
            startMs = fallbackStartMs
            endMs = fallbackDurationMs?.let { fallbackStartMs + it } ?: 0L
            textRaw = parts.last()
        }
        return ExtractedCue(startMs, endMs, cleanSubtitleText(textRaw))
    }

    private fun parseWebVttCue(
        raw: String,
        fallbackStartMs: Long,
        fallbackDurationMs: Long?,
    ): ExtractedCue? {
        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val timingIndex = lines.indexOfFirst { it.contains("-->") }
        if (timingIndex < 0) {
            return ExtractedCue(
                startMs = fallbackStartMs,
                endMs = fallbackDurationMs?.let { fallbackStartMs + it } ?: 0L,
                text = cleanSubtitleText(raw),
            )
        }
        val timing = lines[timingIndex]
        val left = timing.substringBefore("-->").trim()
        val right = timing.substringAfter("-->").trim().substringBefore(' ').trim()
        val parsedStart = parseTimedTextTimestamp(left) ?: fallbackStartMs
        val parsedEnd = parseTimedTextTimestamp(right)?.takeIf { it > parsedStart } ?: 0L
        val text = cleanSubtitleText(lines.drop(timingIndex + 1).joinToString("\n"))
        return ExtractedCue(parsedStart, parsedEnd, text)
    }

    private fun parseAssTimestamp(value: String): Long? {
        val parts = value.trim().split(':')
        if (parts.size != 3) return null
        val hours = parts[0].trim().toLongOrNull() ?: return null
        val minutes = parts[1].trim().toLongOrNull() ?: return null
        val secondsAndFraction = parts[2].split('.')
        val seconds = secondsAndFraction[0].trim().toLongOrNull() ?: return null
        val fraction = secondsAndFraction.getOrNull(1)
            ?.trim()
            ?.padEnd(3, '0')
            ?.take(3)
            ?.toLongOrNull()
            ?: 0L
        return ((hours * 60L + minutes) * 60L + seconds) * 1000L + fraction
    }

    private fun parseTimedTextTimestamp(value: String): Long? {
        val normalized = value.trim().replace(',', '.')
        val parts = normalized.split(':')
        val hoursText: String
        val minutesText: String
        val secondsText: String
        when (parts.size) {
            3 -> {
                hoursText = parts[0]
                minutesText = parts[1]
                secondsText = parts[2]
            }
            2 -> {
                hoursText = "0"
                minutesText = parts[0]
                secondsText = parts[1]
            }
            else -> return null
        }
        val hours = hoursText.trim().toLongOrNull() ?: return null
        val minutes = minutesText.trim().toLongOrNull() ?: return null
        val secondsAndFraction = secondsText.trim().split('.')
        val seconds = secondsAndFraction[0].toLongOrNull() ?: return null
        val fraction = secondsAndFraction.getOrNull(1)
            ?.padEnd(3, '0')
            ?.take(3)
            ?.toLongOrNull()
            ?: 0L
        return ((hours * 60L + minutes) * 60L + seconds) * 1000L + fraction
    }

    private fun buildSrt(cues: List<ExtractedCue>): String? {
        val sorted = cues
            .filter { it.text.isNotBlank() && it.startMs >= 0L }
            .sortedBy { it.startMs }
        if (sorted.isEmpty()) return null
        val builder = StringBuilder()
        var index = 1
        for (position in sorted.indices) {
            val cue = sorted[position]
            val nextStart = sorted.getOrNull(position + 1)?.startMs
            var endMs = cue.endMs
            if (endMs <= cue.startMs) {
                endMs = if (nextStart != null && nextStart > cue.startMs && nextStart - cue.startMs <= 8_000L) {
                    nextStart
                } else {
                    cue.startMs + 3_000L
                }
            }
            if (endMs <= cue.startMs) endMs = cue.startMs + 500L
            builder.append(index++).append('\n')
            builder.append(formatSrtTime(cue.startMs))
                .append(" --> ")
                .append(formatSrtTime(endMs))
                .append('\n')
            builder.append(cue.text).append("\n\n")
        }
        return builder.toString().trimEnd() + "\n"
    }

    private fun formatSrtTime(ms: Long): String {
        val total = ms.coerceAtLeast(0L)
        val hours = total / 3_600_000L
        val minutes = (total / 60_000L) % 60L
        val seconds = (total / 1_000L) % 60L
        val millis = total % 1_000L
        return "${hours.toString().padStart(2, '0')}:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')},${millis.toString().padStart(3, '0')}"
    }

    private fun ticksToMs(ticks: Long, timestampScaleNs: Long): Long =
        if (timestampScaleNs == DEFAULT_TIMESTAMP_SCALE_NS) ticks else (ticks * timestampScaleNs) / 1_000_000L

    private data class MkvSubtitleTrack(
        val number: Long,
        val codecId: String,
        val name: String?,
        val language: String?,
    )

    private fun selectTrack(
        tracks: List<MkvSubtitleTrack>,
        trackId: String,
        trackLabel: String?,
        languageHint: String?,
    ): MkvSubtitleTrack? {
        val numericId = trackId.trim().toIntOrNull()
        if (numericId != null) {
            tracks.firstOrNull { it.number == numericId.toLong() }?.let { return it }
        }
        val label = trackLabel?.trim().orEmpty()
        if (label.isNotEmpty()) {
            tracks.firstOrNull { it.name?.equals(label, ignoreCase = true) == true }?.let { return it }
        }
        val language = languageHint?.trim().orEmpty()
        if (language.isNotEmpty()) {
            tracks.firstOrNull { track ->
                val trackLanguage = track.language?.trim().orEmpty()
                trackLanguage.equals(language, ignoreCase = true) ||
                    trackLanguage.startsWith("$language-", ignoreCase = true)
            }?.let { return it }
        }
        return null
    }

    private class EbmlStream(
        private val input: InputStream,
    ) {
        /** Logical position in the stream (does not include read-ahead buffering). */
        var bytesRead: Long = 0L
            private set

        private fun readOne(): Int {
            val value = input.read()
            if (value >= 0) bytesRead++
            return value
        }

        fun readByte(): Int {
            val value = readOne()
            if (value < 0) throw EofException()
            return value
        }

        fun readId(): Long {
            val first = readOne()
            if (first < 0) return -1L
            val length = vintLength(first)
            if (length < 1 || length > 4) throw MalformedException()
            var value = first.toLong()
            repeat(length - 1) {
                val next = readOne()
                if (next < 0) throw EofException()
                value = (value shl 8) or next.toLong()
            }
            return value
        }

        fun readSize(): Long {
            val (value, unknown) = readVint()
            return if (unknown) -1L else value
        }

        fun readVintValue(): Long = readVint().first

        private fun readVint(): Pair<Long, Boolean> {
            val first = readOne()
            if (first < 0) throw EofException()
            val length = vintLength(first)
            if (length < 1 || length > 8) throw MalformedException()
            val mask = 0x80 shr (length - 1)
            val firstData = first and (mask - 1)
            var value = firstData.toLong()
            var allOnes = firstData == (mask - 1)
            repeat(length - 1) {
                val next = readOne()
                if (next < 0) throw EofException()
                value = (value shl 8) or next.toLong()
                if (next != 0xFF) allOnes = false
            }
            return value to allOnes
        }

        fun readBytes(count: Int): ByteArray {
            if (count < 0) throw MalformedException()
            val out = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(out, offset, count - offset)
                if (read < 0) throw EofException()
                offset += read
                bytesRead += read
            }
            return out
        }

        fun readUInt(count: Int): Long {
            if (count < 1 || count > 8) throw MalformedException()
            var value = 0L
            repeat(count) {
                val next = readOne()
                if (next < 0) throw EofException()
                value = (value shl 8) or next.toLong()
            }
            return value
        }

        fun skip(count: Long) {
            var remaining = count
            if (remaining <= 0L) return
            val scratch = ByteArray(32 * 1024)
            while (remaining > 0L) {
                val skipped = input.skip(remaining)
                if (skipped > 0L) {
                    remaining -= skipped
                    bytesRead += skipped
                    continue
                }
                val read = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (read < 0) throw EofException()
                remaining -= read
                bytesRead += read
            }
        }

        private fun vintLength(first: Int): Int {
            var mask = 0x80
            for (length in 1..8) {
                if (first and mask != 0) return length
                mask = mask shr 1
            }
            return 0
        }
    }

    private class CountingStream(private val source: InputStream) : FilterInputStream(source) {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) bytesRead++
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = super.read(buffer, offset, length)
            if (read > 0) bytesRead += read
            return read
        }

        override fun skip(count: Long): Long {
            val skipped = super.skip(count)
            if (skipped > 0L) bytesRead += skipped
            return skipped
        }
    }

    private class EofException : Exception()
    private class MalformedException : Exception()

    // Track parsing from the in-memory Tracks element.

    private class ByteElement(
        val id: Long,
        val dataStart: Int,
        val size: Int,
    ) {
        val end: Int get() = dataStart + size
    }

    private fun parseTracks(bytes: ByteArray): List<MkvSubtitleTrack> {
        val tracks = mutableListOf<MkvSubtitleTrack>()
        var position = 0
        while (position < bytes.size) {
            val entry = readByteElement(bytes, position) ?: break
            if (entry.end > bytes.size) break
            position = entry.end
            if (entry.id != ID_TRACK_ENTRY) continue
            var number = -1L
            var type = -1L
            var codecId = ""
            var name: String? = null
            var language: String? = null
            var languageIetf: String? = null
            forEachByteChild(bytes, entry) { field ->
                when (field.id) {
                    ID_TRACK_NUMBER -> number = readUnsignedBytes(bytes, field)
                    ID_TRACK_TYPE -> type = readUnsignedBytes(bytes, field)
                    ID_CODEC_ID -> codecId = readUtf8Text(bytes, field)
                    ID_NAME -> name = readUtf8Text(bytes, field)
                    ID_LANGUAGE -> language = readUtf8Text(bytes, field)
                    ID_LANGUAGE_IETF -> languageIetf = readUtf8Text(bytes, field)
                }
            }
            if (type == TRACK_TYPE_SUBTITLE && number > 0L) {
                tracks += MkvSubtitleTrack(
                    number = number,
                    codecId = codecId,
                    name = name,
                    language = languageIetf?.takeIf { it.isNotBlank() } ?: language,
                )
            }
        }
        return tracks
    }

    private fun parseTimestampScale(bytes: ByteArray): Long? {
        var scale: Long? = null
        var position = 0
        while (position < bytes.size) {
            val child = readByteElement(bytes, position) ?: break
            if (child.end > bytes.size) break
            position = child.end
            if (child.id == ID_TIMESTAMP_SCALE) {
                val value = readUnsignedBytes(bytes, child)
                if (value > 0L) scale = value
            }
        }
        return scale
    }

    private fun readByteElement(bytes: ByteArray, offset: Int): ByteElement? {
        if (offset < 0 || offset >= bytes.size) return null
        var position = offset
        val first = bytes[position].toInt() and 0xFF
        var idLength = 0
        var mask = 0x80
        while (idLength < 4) {
            idLength++
            if (first and mask != 0) break
            mask = mask shr 1
        }
        if (idLength <= 0 || idLength > 4 || position + idLength > bytes.size) return null
        var id = 0L
        repeat(idLength) {
            id = (id shl 8) or (bytes[position].toLong() and 0xFFL)
            position++
        }
        if (position >= bytes.size) return null
        val sizeFirst = bytes[position].toInt() and 0xFF
        var sizeLength = 0
        var sizeMask = 0x80
        while (sizeLength < 8) {
            sizeLength++
            if (sizeFirst and sizeMask != 0) break
            sizeMask = sizeMask shr 1
        }
        if (sizeLength <= 0 || sizeLength > 8 || position + sizeLength > bytes.size) return null
        var size = (sizeFirst and (sizeMask - 1)).toLong()
        var allOnes = (sizeFirst and (sizeMask - 1)) == (sizeMask - 1)
        position++
        for (index in 1 until sizeLength) {
            val next = bytes[position++].toInt() and 0xFF
            size = (size shl 8) or next.toLong()
            if (next != 0xFF) allOnes = false
        }
        if (allOnes || size < 0L || size > Int.MAX_VALUE) return null
        val dataStart = position
        if (dataStart + size.toInt() > bytes.size) return null
        return ByteElement(id = id, dataStart = dataStart, size = size.toInt())
    }

    private inline fun forEachByteChild(
        bytes: ByteArray,
        parent: ByteElement,
        action: (ByteElement) -> Unit,
    ) {
        var position = parent.dataStart
        val limit = parent.end
        while (position < limit) {
            val child = readByteElement(bytes, position) ?: return
            if (child.end > limit) return
            action(child)
            position = child.end
        }
    }

    private fun readUnsignedBytes(bytes: ByteArray, element: ByteElement): Long {
        var value = 0L
        val count = minOf(element.size, 8)
        for (index in 0 until count) {
            value = (value shl 8) or (bytes[element.dataStart + index].toLong() and 0xFFL)
        }
        return value
    }

    private fun readUtf8Text(bytes: ByteArray, element: ByteElement): String =
        String(bytes, element.dataStart, element.size, Charsets.UTF_8)
            .trimEnd('\u0000')
            .trim()
}
