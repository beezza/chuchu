package com.jossephus.chuchu.ui.screens.Terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class ShellQuotePathTest {
    @Test
    fun plainPathsStayReadable() {
        assertEquals("/home/u/src/main.kt", shellQuotePath("/home/u/src/main.kt"))
        assertEquals("~/a-b_c.txt", shellQuotePath("~/a-b_c.txt"))
        // Shells take non-ASCII letters as-is, so Japanese names stay readable.
        assertEquals("/tmp/議事録.txt", shellQuotePath("/tmp/議事録.txt"))
    }

    @Test
    fun spacesAndShellCharactersAreQuoted() {
        assertEquals("'/tmp/my file.txt'", shellQuotePath("/tmp/my file.txt"))
        assertEquals("'/tmp/it'\\''s \$(x)'", shellQuotePath("/tmp/it's \$(x)"))
    }
}
