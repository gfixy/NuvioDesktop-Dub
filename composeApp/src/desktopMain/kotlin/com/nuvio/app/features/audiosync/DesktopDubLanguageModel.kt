package com.nuvio.app.features.audiosync

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopStorage
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Multilingual Whisper Tiny model used to verify that a picked dub is really in the wanted
 * language. Downloaded only after the user turns automatic dub search on.
 */
internal object DesktopDubLanguageModel {
    class ModelFiles(
        val encoder: String,
        val decoder: String,
        val tokens: String,
    )

    private class Asset(val name: String, val size: Long, val sha256: String)

    private const val ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-tiny.tar.bz2"
    private const val ARCHIVE_NAME = "sherpa-onnx-whisper-tiny.tar.bz2"
    private const val ARCHIVE_SIZE = 116_204_861L
    private const val ARCHIVE_SHA256 = "c46116994e539aa165266d96b325252728429c12535eb9d8b6a2b10f129e66b1"
    private const val ARCHIVE_ROOT = "sherpa-onnx-whisper-tiny/"

    private val assets = listOf(
        Asset(
            "tiny-encoder.int8.onnx",
            12_937_772L,
            "d24fb083ae3b1041fc24e97971d60e280c9342201fbb67b0ab428a8b4a51a434",
        ),
        Asset(
            "tiny-decoder.int8.onnx",
            89_855_401L,
            "d2fece8dd42771f1df975c6c0445770d0c292bf7547c2cae04a6c0cc57540925",
        ),
        Asset(
            "tiny-tokens.txt",
            816_730L,
            "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126",
        ),
    )

    private val log = Logger.withTag("NuvioDubLanguage")
    private val downloading = AtomicBoolean(false)
    private val downloadRequested = AtomicBoolean(false)

    fun ensureDownloaded() {
        if (files() != null) return
        if (!downloadRequested.compareAndSet(false, true)) return
        startAudioSyncThread("NuvioWhisperDownload") { downloadModel() }
    }

    fun files(): ModelFiles? {
        val directory = modelDirectory()
        if (!isComplete(directory)) return null
        return ModelFiles(
            encoder = File(directory, "tiny-encoder.int8.onnx").absolutePath,
            decoder = File(directory, "tiny-decoder.int8.onnx").absolutePath,
            tokens = File(directory, "tiny-tokens.txt").absolutePath,
        )
    }

    private fun modelDirectory(): File = DesktopStorage.rootDir.resolve("audiosync/whisper-tiny").toFile()

    private fun isComplete(directory: File): Boolean =
        assets.all { asset -> File(directory, asset.name).let { it.isFile && it.length() == asset.size } }

    private fun downloadModel() {
        if (isComplete(modelDirectory())) {
            downloadRequested.set(false)
            return
        }
        if (!downloading.compareAndSet(false, true)) return
        var completed = false
        try {
            val directory = modelDirectory()
            if (!directory.isDirectory && !directory.mkdirs()) {
                throw IOException("could not create Whisper model directory")
            }
            val archive = File(directory, "$ARCHIVE_NAME.part")
            try {
                fetchArchive(archive)
                extract(archive, directory)
            } finally {
                archive.delete()
            }
            completed = isComplete(directory)
            if (!completed) log.w { "Whisper model files are incomplete after extraction" }
        } catch (failure: Exception) {
            log.w { "Whisper model download failed: ${failure.message}" }
        } finally {
            downloading.set(false)
            if (!completed) downloadRequested.set(false)
        }
    }

    private fun fetchArchive(target: File): Unit {
        var connection: HttpURLConnection? = null
        try {
            var location = URL(ARCHIVE_URL)
            var redirects = 0
            while (true) {
                val current = (location.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 30_000
                }
                connection = current
                if (current.responseCode !in 300..399) break
                if (++redirects > 5) throw IOException("too many redirects")
                val next = current.getHeaderField("Location") ?: throw IOException("missing redirect location")
                location = URL(location, next)
                current.disconnect()
            }
            val response = checkNotNull(connection)
            if (response.responseCode != 200) {
                throw IOException("HTTP ${response.responseCode} for $ARCHIVE_URL")
            }
            response.inputStream.use { input ->
                val partial = File(target.path + ".download")
                try {
                    saveVerified(input, partial, ARCHIVE_SIZE, ARCHIVE_SHA256)
                    target.delete()
                    if (!partial.renameTo(target)) throw IOException("could not save Whisper model archive")
                } finally {
                    partial.delete()
                }
            }
        } finally {
            connection?.disconnect()
        }
    }

    private fun extract(archive: File, directory: File) {
        val expected = assets.associateBy { it.name }
        val written = HashSet<String>()
        // Drop half-written files from an earlier attempt so the directory ends up complete.
        assets.forEach { File(directory, it.name + ".part").delete() }
        BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive))).use { bzip ->
            TarArchiveInputStream(bzip).use { tar ->
                while (true) {
                    val entry = tar.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val relative = entry.name.removePrefix("./")
                    if (!relative.startsWith(ARCHIVE_ROOT)) continue
                    val name = relative.removePrefix(ARCHIVE_ROOT)
                    val asset = expected[name] ?: continue
                    extractVerified(tar, directory, asset)
                    written += name
                }
            }
        }
        if (written.size != expected.size) {
            throw IOException("Whisper archive is missing model files: ${expected.keys - written}")
        }
    }

    private fun extractVerified(input: InputStream, directory: File, asset: Asset) {
        val partial = File(directory, asset.name + ".part")
        try {
            saveVerified(input, partial, asset.size, asset.sha256)
            val target = File(directory, asset.name)
            target.delete()
            if (!partial.renameTo(target)) throw IOException("could not save ${asset.name}")
        } finally {
            partial.delete()
        }
    }

    private fun saveVerified(input: InputStream, partial: File, expectedSize: Long, expectedSha256: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        partial.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                written += read
                if (written > expectedSize) throw IOException("Whisper model file exceeds expected size")
                digest.update(buffer, 0, read)
                output.write(buffer, 0, read)
            }
        }
        if (written != expectedSize) throw IOException("Whisper model file size $written != $expectedSize")
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        if (!hash.equals(expectedSha256, ignoreCase = true)) {
            throw IOException("Whisper model file checksum mismatch")
        }
    }
}
