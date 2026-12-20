package com.jossephus.chuchu.service.linux

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.createTempDirectory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TarExtractorTest {
    private val root: Path = createTempDirectory("tar-extractor")
    private val outside: Path = createTempDirectory("tar-outside")

    @After
    fun cleanUp() {
        root.toFile().deleteRecursively()
        outside.toFile().deleteRecursively()
    }

    @Test
    fun extractsFilesDirectoriesAndSymlinksWithModes() {
        val tar =
            TarBuilder()
                .directory("./etc/", mode = 0b111_101_101)
                .file("./etc/shadow", "secret", mode = 0b110_100_000)
                .file("./usr/bin/tool", "#!/bin/sh\n", mode = 0b111_101_101)
                .symlink("./bin", "usr/bin")
                .end()

        val written = extract(tar)

        assertEquals(4, written)
        assertEquals("secret", read("etc/shadow"))
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_READ), permissions("etc/shadow"))
        assertTrue(PosixFilePermission.OWNER_EXECUTE in permissions("usr/bin/tool"))
        assertTrue(Files.isSymbolicLink(root.resolve("bin")))
        assertEquals("usr/bin", Files.readSymbolicLink(root.resolve("bin")).toString())
        // The implicit parent of usr/bin/tool was created even without an entry.
        assertTrue(Files.isDirectory(root.resolve("usr/bin"), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun readOnlyFilesKeepOwnerWriteSoTheFakeRootCanEditThem() {
        val tar = TarBuilder().file("etc/readonly", "x", mode = 0b100_100_100).end()

        extract(tar)

        assertTrue(PosixFilePermission.OWNER_WRITE in permissions("etc/readonly"))
    }

    @Test
    fun hardLinksBecomeCopies() {
        val tar =
            TarBuilder()
                .file("usr/bin/perl", "perl!", mode = 0b111_101_101)
                .hardLink("usr/bin/perl5.38.2", "usr/bin/perl")
                .end()

        extract(tar)

        assertEquals("perl!", read("usr/bin/perl5.38.2"))
        assertFalse(Files.isSymbolicLink(root.resolve("usr/bin/perl5.38.2")))
    }

    @Test
    fun paxAndGnuLongNamesOverrideTheHeaderName() {
        val longName = "usr/share/" + "deep/".repeat(30) + "file.txt"
        val tar =
            TarBuilder()
                .pax(mapOf("path" to longName))
                .file("ignored-short-name", "pax")
                .gnuLongName("usr/" + "gnu/".repeat(40) + "other.txt")
                .file("also-ignored", "gnu")
                .end()

        extract(tar)

        assertEquals("pax", read(longName))
        assertEquals("gnu", read("usr/" + "gnu/".repeat(40) + "other.txt"))
        assertFalse(Files.exists(root.resolve("ignored-short-name")))
    }

    @Test
    fun paxSizeOverridesTheHeaderSize() {
        val tar = TarBuilder().pax(mapOf("size" to "5")).file("f", "hello", headerSize = 0).end()

        extract(tar)

        assertEquals("hello", read("f"))
    }

    @Test
    fun refusesEntriesThatClimbOutOfTheRoot() {
        val tar = TarBuilder().file("../escape", "x").end()

        assertThrows(IOException::class.java) { extract(tar) }
        assertFalse(Files.exists(root.parent.resolve("escape")))
    }

    @Test
    fun refusesToWriteThroughASymlinkedDirectory() {
        val tar =
            TarBuilder()
                .symlink("lib", outside.toString())
                .file("lib/planted", "x")
                .end()

        assertThrows(IOException::class.java) { extract(tar) }
        assertFalse(Files.exists(outside.resolve("planted")))
    }

    @Test
    fun aFileReplacesAnEarlierSymlinkInsteadOfWritingThroughIt() {
        val target = outside.resolve("target")
        target.toFile().writeText("original")
        val tar =
            TarBuilder()
                .symlink("etc/resolv.conf", target.toString())
                .file("etc/resolv.conf", "nameserver 1.1.1.1\n")
                .end()

        extract(tar)

        assertEquals("original", target.toFile().readText())
        assertEquals("nameserver 1.1.1.1\n", read("etc/resolv.conf"))
    }

    @Test
    fun hardLinkToAMissingFileFails() {
        val tar = TarBuilder().hardLink("a", "never-written").end()

        assertThrows(IOException::class.java) { extract(tar) }
    }

    @Test
    fun corruptHeaderFailsTheChecksum() {
        val tar = TarBuilder().file("f", "x").end()
        tar[0] = 'g'.code.toByte()

        assertThrows(IOException::class.java) { extract(tar) }
    }

    @Test
    fun truncatedArchiveFails() {
        val tar = TarBuilder().file("f", "x".repeat(2000)).end()

        assertThrows(EOFException::class.java) { extract(tar.copyOf(1024)) }
    }

    @Test
    fun skipsDeviceNodesAndFifos() {
        val tar = TarBuilder().special("dev/null", type = '3').special("run/fifo", type = '6').end()

        assertEquals(0, extract(tar))
        assertFalse(Files.exists(root.resolve("dev/null")))
    }

    @Test
    fun beforeEntryCanStopTheExtraction() {
        val tar = TarBuilder().file("a", "1").file("b", "2").end()
        var calls = 0
        val extractor =
            TarExtractor(NioRootfsWriter(root)) {
                calls++
                if (calls == 2) throw IllegalStateException("cancelled")
            }

        assertThrows(IllegalStateException::class.java) { extractor.extract(ByteArrayInputStream(tar)) }
        assertEquals("1", read("a"))
        assertFalse(Files.exists(root.resolve("b")))
    }

    @Test
    fun normalizeStripsDotsAndLeadingSlashes() {
        assertEquals("usr/bin", TarExtractor.normalize("./usr//bin/"))
        assertEquals("etc/hosts", TarExtractor.normalize("/etc/hosts"))
        assertEquals(null, TarExtractor.normalize("./"))
        assertThrows(IOException::class.java) { TarExtractor.normalize("usr/../../etc") }
    }

    @Test
    fun parsesPaxRecordsWithMultibyteValues() {
        val records = TarBuilder.paxRecords(mapOf("path" to "usr/share/日本語.txt", "mtime" to "1.5"))

        val parsed = TarExtractor.parsePaxRecords(String(records, Charsets.UTF_8))

        assertEquals(listOf("path" to "usr/share/日本語.txt", "mtime" to "1.5"), parsed)
    }

    private fun extract(tar: ByteArray): Int = TarExtractor(NioRootfsWriter(root)).extract(ByteArrayInputStream(tar))

    private fun read(path: String): String = root.resolve(path).toFile().readText()

    private fun permissions(path: String): Set<PosixFilePermission> =
        Files.getPosixFilePermissions(root.resolve(path), LinkOption.NOFOLLOW_LINKS)
}

/** [RootfsWriter] over java.nio for JVM tests (the app uses android.system.Os). */
private class NioRootfsWriter(private val root: Path) : RootfsWriter {
    override fun kind(path: String): RootfsWriter.EntryKind? {
        val target = root.resolve(path)
        return when {
            Files.isSymbolicLink(target) -> RootfsWriter.EntryKind.Symlink
            !Files.exists(target, LinkOption.NOFOLLOW_LINKS) -> null
            Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) -> RootfsWriter.EntryKind.Directory
            Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) -> RootfsWriter.EntryKind.File
            else -> RootfsWriter.EntryKind.Other
        }
    }

    override fun createDirectory(path: String, mode: Int) {
        Files.createDirectory(root.resolve(path))
        setMode(path, mode)
    }

    override fun openFile(path: String): OutputStream = Files.newOutputStream(root.resolve(path))

    override fun setMode(path: String, mode: Int) {
        Files.setPosixFilePermissions(root.resolve(path), permissionsOf(mode))
    }

    override fun createSymlink(path: String, target: String) {
        Files.createSymbolicLink(root.resolve(path), Path.of(target))
    }

    override fun copyFile(from: String, to: String) {
        Files.copy(root.resolve(from), root.resolve(to))
    }

    override fun removeFile(path: String) = Files.delete(root.resolve(path))

    private fun permissionsOf(mode: Int): Set<PosixFilePermission> {
        val order =
            listOf(
                PosixFilePermission.OTHERS_EXECUTE, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_READ,
                PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_READ,
                PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_READ,
            )
        return order.filterIndexed { bit, _ -> mode and (1 shl bit) != 0 }.toSet()
    }
}

/** Writes ustar archives entry by entry, the way GNU tar lays them out. */
private class TarBuilder {
    private val out = ByteArrayOutputStream()

    fun directory(name: String, mode: Int = 0b111_101_101) = entry(name, '5', ByteArray(0), mode)

    fun file(name: String, content: String, mode: Int = 0b110_100_100, headerSize: Int? = null) =
        entry(name, '0', content.toByteArray(), mode, headerSize)

    fun symlink(name: String, target: String) = entry(name, '2', ByteArray(0), 0b111_111_111, link = target)

    fun hardLink(name: String, target: String) = entry(name, '1', ByteArray(0), 0b110_100_100, link = target)

    fun special(name: String, type: Char) = entry(name, type, ByteArray(0), 0b110_110_110)

    fun pax(records: Map<String, String>) = entry("PaxHeader", 'x', paxRecords(records), 0b110_100_100)

    fun gnuLongName(name: String) = entry("././@LongLink", 'L', (name + "\u0000").toByteArray(), 0b110_100_100)

    fun end(): ByteArray {
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun entry(
        name: String,
        type: Char,
        content: ByteArray,
        mode: Int,
        headerSize: Int? = null,
        link: String = "",
    ): TarBuilder {
        val header = ByteArray(512)
        put(header, 0, name.take(100))
        put(header, 100, octal(mode.toLong(), 7))
        put(header, 108, octal(0, 7))
        put(header, 116, octal(0, 7))
        put(header, 124, octal((headerSize ?: content.size).toLong(), 11))
        put(header, 136, octal(0, 11))
        header[156] = type.code.toByte()
        put(header, 157, link.take(100))
        put(header, 257, "ustar\u000000")
        for (index in 148 until 156) header[index] = ' '.code.toByte()
        val checksum = header.sumOf { it.toInt() and 0xff }
        put(header, 148, octal(checksum.toLong(), 6) + "\u0000 ")
        out.write(header)
        out.write(content)
        val padding = (512 - content.size % 512) % 512
        out.write(ByteArray(padding))
        return this
    }

    private fun put(header: ByteArray, offset: Int, text: String) {
        val bytes = text.toByteArray()
        System.arraycopy(bytes, 0, header, offset, bytes.size)
    }

    private fun octal(value: Long, digits: Int): String = value.toString(8).padStart(digits, '0')

    companion object {
        /** Each record is "<len> key=value\n" where len counts the whole record, itself included. */
        fun paxRecords(records: Map<String, String>): ByteArray {
            val out = ByteArrayOutputStream()
            for ((key, value) in records) {
                val body = " $key=$value\n".toByteArray()
                var length = body.size + 1
                while (length.toString().length + body.size != length) length = length.toString().length + body.size
                out.write(length.toString().toByteArray())
                out.write(body)
            }
            return out.toByteArray()
        }
    }
}
