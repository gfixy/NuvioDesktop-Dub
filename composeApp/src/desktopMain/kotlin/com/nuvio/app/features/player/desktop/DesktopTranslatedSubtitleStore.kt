package com.nuvio.app.features.player.desktop

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.player.SavedSubtitleTranslation
import com.nuvio.app.features.player.SubtitleTranslationState
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal fun subtitleTranslationSha1Hex(value: String): String =
    MessageDigest.getInstance("SHA-1")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte) }

@Serializable
private data class StoredSubtitleTranslation(
    val sourceKey: String = "",
    val targetLanguage: String = "",
    val language: String = "",
    val title: String = "",
    val sourceLabel: String = "",
    val fileName: String = "",
    val updatedAtMs: Long = 0L,
)

/**
 * Keeps translated subtitle files and their index in the app data folder (not the cache), so
 * translated subtitles survive restarts and are not translated again.
 */
internal class DesktopTranslatedSubtitleStore(
    private val directoryProvider: () -> File = { DesktopStorage.rootDir.resolve("subtitles").toFile() },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val records = mutableListOf<StoredSubtitleTranslation>()
    private var loaded = false

    private fun directory(): File = directoryProvider().also { it.mkdirs() }

    private fun indexFile(): File = File(directory(), "index.json")

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        records.clear()
        val file = indexFile()
        if (!file.isFile) return
        val parsed = runCatching {
            json.decodeFromString<List<StoredSubtitleTranslation>>(file.readText(Charsets.UTF_8))
        }.getOrNull().orEmpty()
        val dir = directory()
        records += parsed.filter { File(dir, it.fileName).isFile }
    }

    fun loadIntoState() {
        val snapshot = synchronized(lock) {
            ensureLoadedLocked()
            val dir = directory()
            records.map { it.toSaved(dir) }
        }
        SubtitleTranslationState.setSaved(snapshot)
    }

    fun findPath(sourceKey: String, targetLanguage: String): String? = synchronized(lock) {
        ensureLoadedLocked()
        records.firstOrNull { it.sourceKey == sourceKey && it.targetLanguage == targetLanguage }
            ?.let { File(directory(), it.fileName).takeIf(File::isFile)?.absolutePath }
    }

    fun save(
        sourceKey: String,
        targetLanguage: String,
        language: String,
        title: String,
        sourceLabel: String,
        translatedFile: File,
    ): SavedSubtitleTranslation {
        val record = synchronized(lock) {
            ensureLoadedLocked()
            val stored = StoredSubtitleTranslation(
                sourceKey = sourceKey,
                targetLanguage = targetLanguage,
                language = language,
                title = title,
                sourceLabel = sourceLabel,
                fileName = translatedFile.name,
                updatedAtMs = System.currentTimeMillis(),
            )
            records.removeAll { it.sourceKey == sourceKey && it.targetLanguage == targetLanguage }
            records += stored
            persistLocked()
            stored
        }
        return record.toSaved(directory())
    }

    fun sourceCacheFile(sourceKey: String, extension: String): File =
        File(directory(), "source_${subtitleTranslationSha1Hex(sourceKey)}.$extension")

    fun extractionCheckpointFile(sourceKey: String, targetLanguage: String): File =
        File(directory(), "checkpoint_extract_${subtitleTranslationSha1Hex("$sourceKey\n$targetLanguage")}.json")

    fun subtitlesDirectoryFile(): File = directory()

    private fun persistLocked() {
        val file = indexFile()
        val temp = File(file.parentFile, "${file.name}.tmp")
        runCatching {
            temp.writeText(json.encodeToString(records), Charsets.UTF_8)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { temp.delete() }
    }

    private fun StoredSubtitleTranslation.toSaved(dir: File) = SavedSubtitleTranslation(
        sourceKey = sourceKey,
        targetLanguage = targetLanguage,
        language = language,
        title = title,
        sourceLabel = sourceLabel,
        filePath = File(dir, fileName).absolutePath,
    )
}
