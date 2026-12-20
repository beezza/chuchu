package com.jossephus.chuchu.service.linux

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Filesystem operations the extractor needs, relative to the root being filled.
 *
 * Android's java.nio.file needs API 26 and the app supports 24, so the app uses an
 * android.system.Os implementation while tests use java.nio. Paths are already
 * normalized: no leading slash, no `.` or `..` components.
 */
interface RootfsWriter {
    /** Kind of the entry at [path] without following a final symlink, or null. */
    fun kind(path: String): EntryKind?

    fun createDirectory(path: String, mode: Int)

    fun openFile(path: String): OutputStream

    fun setMode(path: String, mode: Int)

    fun createSymlink(path: String, target: String)

    fun copyFile(from: String, to: String)

    /** Removes a file or symlink (never a directory). */
    fun removeFile(path: String)

    enum class EntryKind { File, Directory, Symlink, Other }
}

/**
 * Unpacks a tar stream (ustar, GNU long names and pax headers) into a [RootfsWriter].
 *
 * Built for distro rootfs tarballs: ownership is ignored (PRoot fakes root),
 * device nodes and FIFOs are skipped (the rootfs binds the real /dev), hard links
 * become copies because Android forbids link(2) in app storage, and every file keeps
 * its owner read/write bits so the fake root can update it later. Entries that would
 * land outside the root, directly or through a symlink, fail the extraction.
 */
class TarExtractor(
    private val writer: RootfsWriter,
    /** Called before each entry; throw to stop (cancellation). */
    private val beforeEntry: () -> Unit = {},
) {
    private val knownDirectories = HashSet<String>()

    /** Extracts every entry; returns the number of entries written. */
    fun extract(input: InputStream): Int {
        val header = ByteArray(BLOCK)
        var pending = PendingNames()
        var written = 0
        while (true) {
            if (!readBlock(input, header)) throw EOFException("tar ended without an end marker")
            if (header.all { it == 0.toByte() }) return written
            beforeEntry()
            val entry = TarHeader.parse(header)
            val size = pending.size ?: entry.size
            when (entry.type) {
                TYPE_PAX -> pending = pending.withPax(readText(input, size))
                TYPE_PAX_GLOBAL -> skipEntry(input, size)
                TYPE_GNU_LONG_NAME -> pending = pending.copy(name = readText(input, size).trimEnd('\u0000'))
                TYPE_GNU_LONG_LINK -> pending = pending.copy(link = readText(input, size).trimEnd('\u0000'))
                else -> {
                    val name = pending.name ?: entry.name
                    val link = pending.link ?: entry.linkName
                    if (writeEntry(input, entry, name, link, size)) written++
                    pending = PendingNames()
                }
            }
        }
    }

    private fun writeEntry(input: InputStream, entry: TarHeader, rawName: String, link: String, size: Long): Boolean {
        val path = normalize(rawName)
        if (path == null) {
            skipEntry(input, size)
            return false
        }
        val mode = entry.mode and 0x1ff
        when (entry.type) {
            TYPE_FILE, TYPE_FILE_OLD, TYPE_CONTIGUOUS -> writeFile(input, path, mode, size)
            TYPE_DIRECTORY -> {
                ensureDirectory(path, mode or OWNER_RWX)
                skipEntry(input, size)
            }
            TYPE_SYMLINK -> {
                prepareSlot(path)
                writer.createSymlink(path, link)
                skipEntry(input, size)
            }
            TYPE_HARDLINK -> {
                val target = normalize(link) ?: throw IOException("Hard link $rawName points outside the root")
                requireExtractedFile(target)
                prepareSlot(path)
                writer.copyFile(target, path)
                skipEntry(input, size)
            }
            else -> {
                skipEntry(input, size)
                return false
            }
        }
        return true
    }

    private fun writeFile(input: InputStream, path: String, mode: Int, size: Long) {
        prepareSlot(path)
        writer.openFile(path).use { output -> copyExactly(input, output, size) }
        writer.setMode(path, mode or OWNER_RW)
        skipPadding(input, size)
    }

    /** Makes sure [path]'s parents are real directories and nothing but a file sits at [path]. */
    private fun prepareSlot(path: String) {
        ensureParents(path)
        when (writer.kind(path)) {
            null -> Unit
            RootfsWriter.EntryKind.Directory -> throw IOException("$path is a directory")
            else -> writer.removeFile(path)
        }
    }

    private fun ensureParents(path: String) {
        val slash = path.lastIndexOf('/')
        if (slash > 0) ensureDirectory(path.substring(0, slash), DEFAULT_DIRECTORY_MODE)
    }

    /** A hard link may only name a regular file this extraction already wrote. */
    private fun requireExtractedFile(path: String) {
        val parent = path.substringBeforeLast('/', missingDelimiterValue = "")
        val reachable = parent.isEmpty() || parent in knownDirectories
        if (!reachable || writer.kind(path) != RootfsWriter.EntryKind.File) {
            throw IOException("Hard link target $path is not an extracted file")
        }
    }

    /** Creates [path] and any missing parents; a symlink anywhere on the way is refused. */
    private fun ensureDirectory(path: String, mode: Int) {
        if (path in knownDirectories) {
            if (mode != DEFAULT_DIRECTORY_MODE) writer.setMode(path, mode)
            return
        }
        ensureParents(path)
        when (writer.kind(path)) {
            null -> writer.createDirectory(path, mode)
            RootfsWriter.EntryKind.Directory -> writer.setMode(path, mode)
            RootfsWriter.EntryKind.Symlink -> throw IOException("$path is a symlink; refusing to write through it")
            else -> throw IOException("$path is not a directory")
        }
        knownDirectories += path
    }

    private fun readText(input: InputStream, size: Long): String {
        if (size > MAX_META_BYTES) throw IOException("tar metadata entry of $size bytes")
        val bytes = ByteArray(size.toInt())
        readFully(input, bytes, bytes.size)
        skipPadding(input, size)
        return String(bytes, Charsets.UTF_8)
    }

    private fun skipEntry(input: InputStream, size: Long) {
        skipFully(input, size)
        skipPadding(input, size)
    }

    private fun skipPadding(input: InputStream, size: Long) {
        val remainder = (size % BLOCK).toInt()
        if (remainder != 0) skipFully(input, (BLOCK - remainder).toLong())
    }

    /** Names a pax or GNU header gave the next entry. */
    private data class PendingNames(
        val name: String? = null,
        val link: String? = null,
        val size: Long? = null,
    ) {
        fun withPax(records: String): PendingNames {
            var next = this
            for ((key, value) in parsePaxRecords(records)) {
                next =
                    when (key) {
                        "path" -> next.copy(name = value)
                        "linkpath" -> next.copy(link = value)
                        "size" -> next.copy(size = value.toLongOrNull() ?: throw IOException("Bad pax size $value"))
                        else -> next
                    }
            }
            return next
        }
    }

    companion object {
        const val BLOCK = 512
        private const val OWNER_RW = 0x180 // 0600
        private const val OWNER_RWX = 0x1c0 // 0700
        private const val DEFAULT_DIRECTORY_MODE = 0x1ed // 0755
        private const val MAX_META_BYTES = 1L shl 20

        private const val TYPE_FILE = '0'
        private const val TYPE_FILE_OLD = '\u0000'
        private const val TYPE_HARDLINK = '1'
        private const val TYPE_SYMLINK = '2'
        private const val TYPE_DIRECTORY = '5'
        private const val TYPE_CONTIGUOUS = '7'
        private const val TYPE_PAX = 'x'
        private const val TYPE_PAX_GLOBAL = 'g'
        private const val TYPE_GNU_LONG_NAME = 'L'
        private const val TYPE_GNU_LONG_LINK = 'K'

        /**
         * Root-relative form of a tar name, or null for the root itself. Absolute
         * names are taken relative to the root, as GNU tar does by default; `..`
         * is refused outright rather than resolved.
         */
        fun normalize(name: String): String? {
            val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.any { it == ".." }) throw IOException("tar entry $name leaves the root")
            return parts.takeIf { it.isNotEmpty() }?.joinToString("/")
        }

        /** Parses pax extended header records: "<length> <key>=<value>\n". */
        fun parsePaxRecords(text: String): List<Pair<String, String>> {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val records = mutableListOf<Pair<String, String>>()
            var offset = 0
            while (offset < bytes.size) {
                val space = bytes.indexOfFrom(' '.code.toByte(), offset)
                if (space < 0) break
                val length = String(bytes, offset, space - offset, Charsets.US_ASCII).toIntOrNull()
                    ?: throw IOException("Bad pax record length")
                if (length <= 0 || offset + length > bytes.size) throw IOException("Bad pax record length $length")
                val record = String(bytes, space + 1, offset + length - space - 2, Charsets.UTF_8)
                val equals = record.indexOf('=')
                if (equals > 0) records += record.substring(0, equals) to record.substring(equals + 1)
                offset += length
            }
            return records
        }

        private fun ByteArray.indexOfFrom(value: Byte, from: Int): Int {
            for (index in from until size) if (this[index] == value) return index
            return -1
        }

        private fun readBlock(input: InputStream, block: ByteArray): Boolean {
            val first = input.read(block, 0, block.size)
            if (first < 0) return false
            if (first < block.size) readFully(input, block, block.size, first)
            return true
        }

        private fun readFully(input: InputStream, buffer: ByteArray, length: Int, start: Int = 0) {
            var offset = start
            while (offset < length) {
                val read = input.read(buffer, offset, length - offset)
                if (read < 0) throw EOFException("tar ended inside an entry")
                offset += read
            }
        }

        private fun copyExactly(input: InputStream, output: OutputStream, size: Long) {
            val buffer = ByteArray(64 * 1024)
            var remaining = size
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) throw EOFException("tar ended inside a file")
                output.write(buffer, 0, read)
                remaining -= read
            }
        }

        private fun skipFully(input: InputStream, count: Long) {
            var remaining = count
            val scratch = ByteArray(8 * 1024)
            while (remaining > 0) {
                val read = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                if (read < 0) throw EOFException("tar ended early")
                remaining -= read
            }
        }
    }
}

/** The fields of one 512-byte tar header the extractor uses. */
internal data class TarHeader(
    val name: String,
    val mode: Int,
    val size: Long,
    val type: Char,
    val linkName: String,
) {
    companion object {
        fun parse(block: ByteArray): TarHeader {
            verifyChecksum(block)
            val name = cString(block, 0, 100)
            val prefix = if (isUstar(block)) cString(block, 345, 155) else ""
            return TarHeader(
                name = if (prefix.isEmpty()) name else "$prefix/$name",
                mode = octal(block, 100, 8).toInt(),
                size = number(block, 124, 12),
                type = block[156].toInt().toChar(),
                linkName = cString(block, 157, 100),
            )
        }

        private fun isUstar(block: ByteArray): Boolean =
            String(block, 257, 5, Charsets.US_ASCII) == "ustar"

        private fun verifyChecksum(block: ByteArray) {
            val stored = octal(block, 148, 8)
            var sum = 0L
            for (index in block.indices) {
                sum += if (index in 148 until 156) ' '.code else block[index].toInt() and 0xff
            }
            if (sum != stored) throw IOException("tar header checksum mismatch")
        }

        private fun cString(block: ByteArray, offset: Int, length: Int): String {
            var end = offset
            while (end < offset + length && block[end] != 0.toByte()) end++
            return String(block, offset, end - offset, Charsets.UTF_8)
        }

        /** Size fields may use GNU base-256 when the high bit of the first byte is set. */
        private fun number(block: ByteArray, offset: Int, length: Int): Long {
            if (block[offset].toInt() and 0x80 == 0) return octal(block, offset, length)
            var value = (block[offset].toLong() and 0x7f)
            for (index in offset + 1 until offset + length) {
                value = (value shl 8) or (block[index].toLong() and 0xff)
            }
            return value
        }

        private fun octal(block: ByteArray, offset: Int, length: Int): Long {
            var value = 0L
            var index = offset
            while (index < offset + length && (block[index] == ' '.code.toByte() || block[index] == 0.toByte())) index++
            while (index < offset + length) {
                val digit = block[index].toInt()
                if (digit !in '0'.code..'7'.code) break
                value = value * 8 + (digit - '0'.code)
                index++
            }
            return value
        }
    }
}
