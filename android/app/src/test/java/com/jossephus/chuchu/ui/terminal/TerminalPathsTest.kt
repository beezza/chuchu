package com.jossephus.chuchu.ui.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalPathsTest {
    private fun at(text: String, needle: String): PathMatch? = findPathAt(text, text.indexOf(needle))

    @Test
    fun findsAbsoluteHomeAndRelativePaths() {
        assertEquals("/etc/hosts", at("cat /etc/hosts now", "hosts")?.path)
        assertEquals("~/notes/todo.md", at("open ~/notes/todo.md", "todo")?.path)
        assertEquals("./build.sh", at("run ./build.sh", "build")?.path)
        assertEquals("../lib/a.c", at("see ../lib/a.c", "lib")?.path)
        assertEquals("src/main/App.kt", at("M  src/main/App.kt", "App")?.path)
    }

    @Test
    fun bareFileNamesFromLsCount() {
        assertEquals("README.md", at("LICENSE  README.md  build.gradle.kts", "README")?.path)
        assertEquals("build.gradle.kts", at("LICENSE  README.md  build.gradle.kts", "gradle")?.path)
        assertNull(at("LICENSE  README.md", "LICENSE"))
    }

    @Test
    fun stripsLineNumbersAndPunctuation() {
        val match = at("src/app.ts:42:7: error TS2322", "app")
        assertEquals("src/app.ts", match?.path)
        assertEquals(42, match?.line)
        assertEquals("/tmp/out.log", at("Wrote /tmp/out.log.", "out")?.path)
        assertEquals("/a/b.py", at("File \"/a/b.py\", line 3", "b.py")?.path)
        assertEquals("dist/x.js", at("--out=dist/x.js", "dist")?.path)
        assertEquals("src/a.kt", at("「src/a.kt」を編集", "src")?.path)
    }

    @Test
    fun tapOnLineNumberIsNotThePath() {
        val text = "main.c:120: warning"
        assertNull(findPathAt(text, text.indexOf("120")))
    }

    @Test
    fun rejectsProseNumbersAndUrls() {
        assertNull(at("on 2026/12/09 we", "2026"))
        assertNull(at("about 1/2 done", "1/2"))
        assertNull(at("version 1.5.0 out", "1.5"))
        assertNull(at("took 1.5s total", "1.5s"))
        assertNull(at("see e.g. this", "e.g"))
        assertNull(at("v1.2 released", "v1.2"))
        assertNull(at("https://a.b/c/d", "c/d"))
        assertNull(at("a b", " "))
    }

    @Test
    fun resolvesAgainstCwdAndHome() {
        assertEquals("/home/u/p/src/a.kt", resolveRemotePath("src/a.kt", "/home/u/p", "/home/u"))
        assertEquals("/home/u/x", resolveRemotePath("~/x", "/tmp", "/home/u"))
        assertEquals("/home/u", resolveRemotePath("~", "/tmp", "/home/u"))
        assertEquals("/home/u/lib", resolveRemotePath("../lib", "/home/u/p", "/home/u"))
        assertEquals("/etc/hosts", resolveRemotePath("/etc/./hosts", "/tmp", "/home/u"))
        assertEquals("/", resolveRemotePath("../../..", "/a", "/home/u"))
    }

    @Test
    fun fallbacksCoverGitPrefixesAndTrailingProse() {
        assertEquals(listOf("src/a.kt"), pathFallbacks("b/src/a.kt"))
        assertEquals(listOf("src/main.kt"), pathFallbacks("src/main.ktを編集"))
        assertEquals(emptyList<String>(), pathFallbacks("資料/議事録.txt"))
        assertEquals(emptyList<String>(), pathFallbacks("/etc/hosts"))
    }
}
