package com.jossephus.chuchu.data.fonts

import java.io.RandomAccessFile

/** What an imported file turned out to be, read from its OpenType/TrueType headers. */
data class FontFileInfo(
    /**
     * Name of each font in the file: full name (name ID 4), else family name (ID 1), null
     * when a font names neither. One entry for .ttf/.otf; one per font for a .ttc collection.
     */
    val faces: List<String?>,
    val isCollection: Boolean,
) {
    val name: String? get() = faces.firstOrNull()
}

/**
 * Reads [file]'s sfnt headers, or returns null when it is not a TrueType/OpenType font or
 * collection. Android would load some broken files as a silent fallback typeface, so this
 * is the check that the user picked a real font, and where the display name comes from.
 * Only headers and the name table are read, so multi-megabyte CJK fonts stay cheap.
 */
fun readFontFileInfo(file: RandomAccessFile): FontFileInfo? {
    return try {
        val reader = SfntReader(file)
        val tag = reader.u32(0)
        val isCollection = tag == TAG_TTCF
        val fontOffsets =
            when {
                isCollection -> {
                    val count = reader.u32(8)
                    if (count < 1 || count > MAX_COLLECTION_FONTS) return null
                    (0 until count.toInt()).map { reader.u32(12 + it * 4L) }
                }
                tag in SINGLE_FONT_TAGS -> listOf(0L)
                else -> return null
            }
        val faces =
            fontOffsets.map { offset ->
                val tables = reader.tableDirectory(offset) ?: return null
                // Every usable outline font maps characters through cmap; without it nothing renders.
                if (TAG_CMAP !in tables) return null
                tables[TAG_NAME]?.let { reader.preferredName(it) }
            }
        FontFileInfo(faces = faces, isCollection = isCollection)
    } catch (_: java.io.IOException) {
        null
    } catch (_: IndexOutOfBoundsException) {
        null
    }
}

private class TableRecord(val offset: Long, val length: Long)

private class SfntReader(private val file: RandomAccessFile) {
    private val size = file.length()

    fun u16(at: Long): Int {
        checkRange(at, 2)
        file.seek(at)
        return file.readUnsignedShort()
    }

    fun u32(at: Long): Long {
        checkRange(at, 4)
        file.seek(at)
        return file.readInt().toLong() and 0xFFFFFFFFL
    }

    fun bytes(at: Long, length: Int): ByteArray {
        checkRange(at, length.toLong())
        file.seek(at)
        return ByteArray(length).also { file.readFully(it) }
    }

    fun tableDirectory(fontOffset: Long): Map<Long, TableRecord>? {
        val count = u16(fontOffset + 4)
        if (count == 0 || count > MAX_TABLES) return null
        val tables = HashMap<Long, TableRecord>(count)
        for (i in 0 until count) {
            val record = fontOffset + 12 + i * 16L
            val offset = u32(record + 8)
            val length = u32(record + 12)
            if (offset + length > size) return null
            tables[u32(record)] = TableRecord(offset, length)
        }
        return tables
    }

    /** Windows-platform English names first (UTF-16BE), then any Windows name, then Mac Roman. */
    fun preferredName(table: TableRecord): String? {
        val count = u16(table.offset + 2)
        val storage = table.offset + u16(table.offset + 4)
        var best: Pair<Int, String>? = null
        for (i in 0 until count.coerceAtMost(MAX_NAME_RECORDS)) {
            val record = table.offset + 6 + i * 12L
            val platform = u16(record)
            val language = u16(record + 4)
            val nameId = u16(record + 6)
            val length = u16(record + 8)
            if (nameId != NAME_FULL && nameId != NAME_FAMILY) continue
            val raw = bytes(storage + u16(record + 10), length)
            val text =
                when (platform) {
                    PLATFORM_UNICODE, PLATFORM_WINDOWS -> String(raw, Charsets.UTF_16BE)
                    PLATFORM_MAC -> String(raw, Charsets.ISO_8859_1)
                    else -> continue
                }.trim().takeIf { it.isNotEmpty() } ?: continue
            val score =
                (if (nameId == NAME_FULL) 4 else 0) +
                    when {
                        platform == PLATFORM_WINDOWS && language == LANGUAGE_EN_US -> 3
                        platform == PLATFORM_WINDOWS || platform == PLATFORM_UNICODE -> 2
                        else -> 1
                    }
            if (best == null || score > best.first) best = score to text
        }
        return best?.second
    }

    private fun checkRange(at: Long, length: Long) {
        if (at < 0 || at + length > size) throw IndexOutOfBoundsException("$at+$length > $size")
    }
}

private fun tag(text: String): Long = text.fold(0L) { acc, c -> (acc shl 8) or c.code.toLong() }

private val TAG_TTCF = tag("ttcf")
private val TAG_CMAP = tag("cmap")
private val TAG_NAME = tag("name")
private val SINGLE_FONT_TAGS = setOf(0x00010000L, tag("true"), tag("OTTO"))

// Real fonts carry 10-40 tables; the caps only stop a corrupt count from looping for long.
private const val MAX_TABLES = 512
private const val MAX_COLLECTION_FONTS = 256
private const val MAX_NAME_RECORDS = 4096
private const val NAME_FAMILY = 1
private const val NAME_FULL = 4
private const val PLATFORM_UNICODE = 0
private const val PLATFORM_MAC = 1
private const val PLATFORM_WINDOWS = 3
private const val LANGUAGE_EN_US = 0x0409
