package com.jossephus.chuchu.data.fonts

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Properties
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A font file the user added in settings, kept in the app's private storage. */
data class CustomFont(
    /** Settings id, "custom:<uuid>"; never collides with a bundled font id. */
    val id: String,
    val label: String,
    val file: File,
    /** Which font of a .ttc collection to use; null for a single-font file. */
    val ttcIndex: Int?,
    /** Measured on import; false means columns may not line up in the terminal. */
    val monospaced: Boolean,
)

/** Why a file was not added; the settings screen turns this into a message. */
class FontImportException(val reason: Reason) : Exception(reason.name) {
    enum class Reason { NotAFont, TooLarge, CollectionUnsupported, CouldNotLoad }
}

/**
 * A copied-in file that passed the header check but is not listed yet. A collection holds
 * several fonts (e.g. Noto Sans CJK JP and its Mono variant), so the user picks one first.
 */
class StagedFont internal constructor(
    internal val file: File,
    val info: FontFileInfo,
    internal val displayName: String?,
)

/**
 * Imported font files. Each font is `<uuid>.<ext>` plus a `<uuid>.properties` sidecar with
 * its label, so a half-written import (no sidecar) is never listed and is cleaned up later.
 */
class CustomFontStore(private val dir: File) {
    private val _fonts = MutableStateFlow(load())
    val fonts: StateFlow<List<CustomFont>> = _fonts.asStateFlow()

    fun find(id: String?): CustomFont? = id?.let { wanted -> _fonts.value.firstOrNull { it.id == wanted } }

    /** Copies [input] in and checks it is a font. Blocking: call off the main thread. */
    fun stage(input: InputStream, displayName: String?): StagedFont {
        dir.mkdirs()
        val temp = File(dir, "${UUID.randomUUID()}.part")
        try {
            copyCapped(input, temp)
            val info = RandomAccessFile(temp, "r").use { readFontFileInfo(it) }
                ?: throw FontImportException(FontImportException.Reason.NotAFont)
            return StagedFont(temp, info, displayName)
        } catch (err: Throwable) {
            temp.delete()
            throw err
        }
    }

    /**
     * Lists font [face] of [staged]. [validate] loads it with the platform and reports whether
     * it is monospaced; it throws when Android cannot load it. Blocking: call off the main thread.
     */
    fun commit(staged: StagedFont, face: Int, validate: (File, Int?) -> Boolean): CustomFont {
        require(face in staged.info.faces.indices) { "No font $face in this file" }
        val uuid = UUID.randomUUID().toString()
        val file = File(dir, "$uuid.${if (staged.info.isCollection) "ttc" else "ttf"}")
        try {
            if (!staged.file.renameTo(file)) throw IOException("Could not store the font")
            val ttcIndex = face.takeIf { staged.info.isCollection }
            val monospaced =
                try {
                    validate(file, ttcIndex)
                } catch (err: Exception) {
                    throw err as? FontImportException ?: FontImportException(FontImportException.Reason.CouldNotLoad)
                }
            val label =
                staged.info.faces[face]
                    ?: staged.displayName?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
                    ?: "custom font"
            val props = Properties().apply {
                setProperty(KEY_LABEL, label)
                setProperty(KEY_FILE, file.name)
                ttcIndex?.let { setProperty(KEY_TTC_INDEX, it.toString()) }
                setProperty(KEY_MONOSPACED, monospaced.toString())
            }
            File(dir, "$uuid.properties").outputStream().use { props.store(it, null) }
            val font = CustomFont(ID_PREFIX + uuid, label, file, ttcIndex, monospaced)
            _fonts.value = (_fonts.value + font).sortedBy { it.label.lowercase() }
            return font
        } catch (err: Throwable) {
            file.delete()
            throw err
        } finally {
            staged.file.delete()
        }
    }

    fun discard(staged: StagedFont) {
        staged.file.delete()
    }

    /** Stage and commit the first font; for callers that do not offer a choice. */
    fun import(input: InputStream, displayName: String?, validate: (File, Int?) -> Boolean): CustomFont =
        commit(stage(input, displayName), 0, validate)

    fun delete(id: String) {
        val font = find(id) ?: return
        font.file.delete()
        File(dir, font.id.removePrefix(ID_PREFIX) + ".properties").delete()
        _fonts.value = _fonts.value.filterNot { it.id == id }
    }

    private fun load(): List<CustomFont> {
        val files = dir.listFiles() ?: return emptyList()
        val fonts = ArrayList<CustomFont>()
        val kept = HashSet<String>()
        for (sidecar in files.filter { it.name.endsWith(".properties") }) {
            val props = runCatching { Properties().apply { sidecar.inputStream().use { load(it) } } }.getOrNull() ?: continue
            val file = File(dir, props.getProperty(KEY_FILE) ?: continue)
            if (!file.isFile) continue
            kept += sidecar.name
            kept += file.name
            fonts +=
                CustomFont(
                    id = ID_PREFIX + sidecar.name.removeSuffix(".properties"),
                    label = props.getProperty(KEY_LABEL) ?: file.name,
                    file = file,
                    ttcIndex = props.getProperty(KEY_TTC_INDEX)?.toIntOrNull(),
                    monospaced = props.getProperty(KEY_MONOSPACED) != "false",
                )
        }
        // Leftovers of imports interrupted by the app being killed.
        files.filter { it.name !in kept }.forEach { it.delete() }
        return fonts.sortedBy { it.label.lowercase() }
    }

    private fun copyCapped(input: InputStream, target: File) {
        target.outputStream().use { out ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_FONT_BYTES) throw FontImportException(FontImportException.Reason.TooLarge)
                out.write(buffer, 0, read)
            }
        }
    }

    companion object {
        const val ID_PREFIX = "custom:"

        // Full CJK fonts with Nerd Font symbols (e.g. HackGen NF, PlemolJP) are 10-25 MB; this
        // leaves room for those while stopping a wrong pick, such as a video, from filling storage.
        const val MAX_FONT_BYTES = 64L * 1024 * 1024

        private const val KEY_LABEL = "label"
        private const val KEY_FILE = "file"
        private const val KEY_TTC_INDEX = "ttc_index"
        private const val KEY_MONOSPACED = "monospaced"
    }
}
