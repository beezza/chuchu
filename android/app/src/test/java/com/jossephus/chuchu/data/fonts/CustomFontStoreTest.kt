package com.jossephus.chuchu.data.fonts

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class CustomFontStoreTest {
    private lateinit var dir: File
    private val hack = File("src/main/res/font/hack_regular.ttf")
    private val jetbrains = File("src/main/res/font/jetbrains_mono_regular.ttf")

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("chuchu-fonts-test").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun info(bytes: ByteArray): FontFileInfo? {
        val file = File(dir, "probe.bin").apply { writeBytes(bytes) }
        return RandomAccessFile(file, "r").use { readFontFileInfo(it) }
    }

    @Test
    fun readsNamesOfBundledFonts() {
        assertEquals("Hack Regular", info(hack.readBytes())?.name)
        assertEquals("JetBrains Mono Regular", info(jetbrains.readBytes())?.name)
        File("src/main/res/font").listFiles()!!.filter { it.extension == "ttf" }.forEach {
            val parsed = info(it.readBytes())
            assertFalse("${it.name} should not parse as a collection", parsed?.isCollection ?: true)
        }
    }

    @Test
    fun readsTheFirstFontOfACollection() {
        // A minimal ttcf header pointing at a font stored right after it.
        val font = hack.readBytes()
        val header = ByteBuffer.allocate(16).put("ttcf".toByteArray()).putInt(0x00010000).putInt(1).putInt(16).array()
        val shifted = shiftTableOffsets(font, 16)
        val parsed = info(header + shifted)
        assertEquals("Hack Regular", parsed?.name)
        assertTrue(parsed!!.isCollection)
    }

    @Test
    fun listsEveryFontOfACollectionAndStoresTheChosenOne() {
        // Two fonts in one collection: Hack and JetBrains Mono, each after the header.
        val hackBytes = hack.readBytes()
        val first = 20
        val second = first + hackBytes.size
        val header = ByteBuffer.allocate(20).put("ttcf".toByteArray()).putInt(0x00010000).putInt(2)
            .putInt(first).putInt(second).array()
        val bytes = header + shiftTableOffsets(hackBytes, first) + shiftTableOffsets(jetbrains.readBytes(), second)
        assertEquals(listOf("Hack Regular", "JetBrains Mono Regular"), info(bytes)?.faces)

        val store = CustomFontStore(dir)
        var loadedIndex: Int? = -1
        val staged = store.stage(ByteArrayInputStream(bytes), "pair.ttc")
        val font = store.commit(staged, 1) { _, index -> loadedIndex = index; true }
        assertEquals(1, loadedIndex)
        assertEquals("JetBrains Mono Regular", font.label)
        assertEquals(1, CustomFontStore(dir).find(font.id)?.ttcIndex)
    }

    @Test
    fun discardedStagingLeavesNothingBehind() {
        val store = CustomFontStore(dir)
        store.discard(store.stage(hack.inputStream(), "Hack.ttf"))
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun rejectsNonFontsAndTruncatedFonts() {
        assertNull(info("<html>not a font</html>".toByteArray()))
        assertNull(info(ByteArray(0)))
        assertNull(info(hack.readBytes().copyOf(64)))
        assertNull(info(ByteArray(4096) { 0x50 }))
    }

    @Test
    fun importStoresListsAndReloads() {
        val store = CustomFontStore(dir)
        val font = store.import(hack.inputStream(), "Hack-Regular.ttf") { _, _ -> true }
        assertEquals("Hack Regular", font.label)
        assertTrue(font.id.startsWith(CustomFontStore.ID_PREFIX))
        assertTrue(font.file.isFile)
        assertEquals(listOf(font), store.fonts.value)

        val notMono = store.import(jetbrains.inputStream(), null) { _, _ -> false }
        val reloaded = CustomFontStore(dir)
        assertEquals(listOf("Hack Regular", "JetBrains Mono Regular"), reloaded.fonts.value.map { it.label })
        assertEquals(false, reloaded.find(notMono.id)?.monospaced)

        reloaded.delete(font.id)
        assertNull(reloaded.find(font.id))
        assertFalse(font.file.exists())
        assertEquals(listOf(notMono.id), CustomFontStore(dir).fonts.value.map { it.id })
    }

    @Test
    fun failedImportsLeaveNothingBehind() {
        val store = CustomFontStore(dir)
        expectReason(FontImportException.Reason.NotAFont) {
            store.import(ByteArrayInputStream("hello".toByteArray()), "notes.txt") { _, _ -> true }
        }
        expectReason(FontImportException.Reason.CouldNotLoad) {
            store.import(hack.inputStream(), "Hack.ttf") { _, _ -> error("platform refused") }
        }
        expectReason(FontImportException.Reason.TooLarge) {
            store.import(ZeroStream(CustomFontStore.MAX_FONT_BYTES + 1), "huge.ttf") { _, _ -> true }
        }
        assertEquals(emptyList<CustomFont>(), store.fonts.value)
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun interruptedImportsAreCleanedUpOnLoad() {
        File(dir, "abc.part").writeText("partial")
        File(dir, "def.ttf").writeBytes(hack.readBytes())
        assertEquals(emptyList<CustomFont>(), CustomFontStore(dir).fonts.value)
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    private fun expectReason(reason: FontImportException.Reason, block: () -> Unit) {
        try {
            block()
            fail("expected $reason")
        } catch (err: FontImportException) {
            assertEquals(reason, err.reason)
        }
    }

    /** Rewrites the table directory so the font still parses when stored [by] bytes later. */
    private fun shiftTableOffsets(font: ByteArray, by: Int): ByteArray {
        val buffer = ByteBuffer.wrap(font.copyOf())
        val count = buffer.getShort(4).toInt() and 0xFFFF
        for (i in 0 until count) {
            val at = 12 + i * 16 + 8
            buffer.putInt(at, buffer.getInt(at) + by)
        }
        return buffer.array()
    }

    private class ZeroStream(private var remaining: Long) : InputStream() {
        override fun read(): Int = if (remaining-- > 0) 0 else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = minOf(len.toLong(), remaining).toInt()
            b.fill(0, off, off + n)
            remaining -= n
            return n
        }
    }
}
