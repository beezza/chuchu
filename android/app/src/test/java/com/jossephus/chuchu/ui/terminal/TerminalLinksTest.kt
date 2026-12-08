package com.jossephus.chuchu.ui.terminal

import com.jossephus.chuchu.service.terminal.TerminalSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalLinksTest {
    @Test
    fun findsLinkUnderTappedCell() {
        val snapshot = snapshotOf(cols = 40, "see https://example.com/a?b=1 now")
        val link = snapshot.linkAt(10)!!
        assertEquals("https://example.com/a?b=1", link.url)
        assertEquals(4..28, link.cells)
    }

    @Test
    fun ignoresTapOutsideLink() {
        val snapshot = snapshotOf(cols = 40, "see https://example.com now")
        assertNull(snapshot.linkAt(1))
        assertNull(snapshot.linkAt(25))
    }

    @Test
    fun trimsSentencePunctuationAndUnbalancedParens() {
        assertEquals(
            "https://example.com/x",
            snapshotOf(cols = 40, "(go to https://example.com/x).").linkAt(10)!!.url,
        )
        assertEquals(
            "https://en.wikipedia.org/wiki/Foo_(bar)",
            snapshotOf(cols = 60, "https://en.wikipedia.org/wiki/Foo_(bar).").linkAt(0)!!.url,
        )
    }

    @Test
    fun stopsAtJapaneseTextFollowingUrl() {
        // Wide glyphs occupy a cell plus a spacer continuation cell.
        val snapshot = snapshotOf(cols = 40, "https://example.comを開く")
        assertEquals("https://example.com", snapshot.linkAt(3)!!.url)
        assertNull(snapshot.linkAt(19))
    }

    @Test
    fun addsSchemeToBareWwwLinks() {
        val snapshot = snapshotOf(cols = 30, "visit www.example.com")
        assertEquals("https://www.example.com", snapshot.linkAt(8)!!.url)
    }

    @Test
    fun rejectsBareSchemeAndOtherSchemes() {
        assertNull(snapshotOf(cols = 20, "https:// x").linkAt(2))
        assertNull(snapshotOf(cols = 30, "file:///etc/passwd").linkAt(3))
    }

    @Test
    fun joinsUrlWrappedAcrossRows() {
        // "https://example.com/long/path" wrapped at 16 columns.
        val snapshot = snapshotOf(cols = 16, "https://example.", "com/long/path")
        val expected = "https://example.com/long/path"
        assertEquals(expected, snapshot.linkAt(2)!!.url)
        assertEquals(expected, snapshot.linkAt(16 + 5)!!.url)
        assertEquals(0..(16 + 12), snapshot.linkAt(16 + 5)!!.cells)
    }

    @Test
    fun doesNotJoinRowsThatEndInBlankCells() {
        val snapshot = snapshotOf(cols = 30, "https://example.com", "next")
        assertEquals("https://example.com", snapshot.linkAt(0)!!.url)
        assertNull(snapshot.linkAt(30))
    }

    @Test
    fun joinsTuiWrappedUrlWithRightMarginAndIndent() {
        // Claude Code-style wrap at 46 columns: text stops four cells short
        // of the edge and the continuation row keeps the 2-cell indent.
        val snapshot = snapshotOf(
            cols = 46,
            "  https://github.com/ghostty-org/ghostty/b",
            "  lob/main/README.md",
            "  next paragraph",
        )
        val expected = "https://github.com/ghostty-org/ghostty/blob/main/README.md"
        assertEquals(expected, snapshot.linkAt(10)!!.url)
        val fromSecondRow = snapshot.linkAt(46 + 5)!!
        assertEquals(expected, fromSecondRow.url)
        assertEquals(2..(46 + 19), fromSecondRow.cells)
        assertNull(snapshot.linkAt(46 * 2 + 4))
    }

    @Test
    fun doesNotJoinDeeplyIndentedOrNonUrlContinuation() {
        val deepIndent = snapshotOf(
            cols = 30,
            "  https://example.com/abcdefgh",
            "            continued",
        )
        assertEquals("https://example.com/abcdefgh", deepIndent.linkAt(5)!!.url)

        val japanese = snapshotOf(cols = 30, "  https://example.com/abcdefgh", "  を参照")
        assertEquals("https://example.com/abcdefgh", japanese.linkAt(5)!!.url)
    }

    /** Builds a snapshot where each string fills one row; wide chars get a spacer. */
    private fun snapshotOf(cols: Int, vararg rowTexts: String): TerminalSnapshot {
        val rows = rowTexts.size
        val codepoints = IntArray(cols * rows)
        val flags = ByteArray(cols * rows)
        rowTexts.forEachIndexed { row, text ->
            var col = 0
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                val index = row * cols + col
                codepoints[index] = cp
                col++
                if (cp >= 0x3000) {
                    codepoints[row * cols + col] = 32
                    flags[row * cols + col] = TerminalSnapshot.CELL_FLAG_SPACER.toByte()
                    col++
                }
            }
        }
        return TerminalSnapshot(
            cols = cols,
            rows = rows,
            cursorX = 0,
            cursorY = 0,
            cursorVisible = false,
            defaultBgArgb = 0,
            defaultFgArgb = 0,
            codepoints = codepoints,
            fgArgb = IntArray(cols * rows),
            bgArgb = IntArray(cols * rows),
            flags = flags,
        )
    }
}
