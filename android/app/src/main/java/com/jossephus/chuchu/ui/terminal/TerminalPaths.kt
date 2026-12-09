package com.jossephus.chuchu.ui.terminal

import com.jossephus.chuchu.service.terminal.TerminalSnapshot

/** Something in the terminal that looks like a file path, before checking the host. */
data class TerminalPathCandidate(
    /** The path as printed, without a trailing `:line[:col]`. */
    val path: String,
    /** Line number from compiler/grep style `path:line[:col]` output. */
    val line: Int?,
    /** Inclusive viewport cell range covering the printed path. */
    val cells: IntRange,
)

/**
 * Returns the path-like text under [cellIndex], or null. Only shape is checked
 * here; whether it exists is decided against the host when the user taps it.
 */
fun TerminalSnapshot.pathAt(cellIndex: Int): TerminalPathCandidate? {
    val joined = joinedTextAt(cellIndex) ?: return null
    val match = findPathAt(joined.text, joined.offset) ?: return null
    return TerminalPathCandidate(
        path = match.path,
        line = match.line,
        cells = joined.cellOfChar[match.range.first]..joined.cellOfChar[match.range.last],
    )
}

internal data class PathMatch(val path: String, val line: Int?, val range: IntRange)

/**
 * Finds a path-like token covering [offset]. Tokens end at whitespace, quotes,
 * brackets and shell/CJK punctuation, so `File "/a/b.py", line 3`, `--out=dist/x`
 * and `「src/a.kt」` all yield the bare path. A token counts as a path when it
 * starts with `/`, `~/`, `./` or `../`, contains a `/`, or is `name.ext`
 * (as `ls` prints). Non-ASCII stays in the token because file names can be
 * Japanese; the caller retries without a trailing non-ASCII run when prose
 * follows the path directly.
 */
internal fun findPathAt(text: CharSequence, offset: Int): PathMatch? {
    if (offset !in text.indices || isPathDelimiter(text[offset])) return null
    var start = offset
    while (start > 0 && !isPathDelimiter(text[start - 1])) start--
    var end = offset
    while (end < text.length - 1 && !isPathDelimiter(text[end + 1])) end++

    // Sentence punctuation and a trailing ':' from "path:12:" are not part of the path.
    while (end > start && text[end] in TRAILING_PUNCTUATION) end--
    var token = text.substring(start, end + 1)
    var line: Int? = null
    LINE_SUFFIX.find(token)?.let { suffix ->
        line = suffix.groupValues[1].toIntOrNull()
        token = token.substring(0, suffix.range.first)
        end = start + token.length - 1
    }
    if (offset > end || !looksLikePath(token)) return null
    return PathMatch(token, line, start..end)
}

private fun looksLikePath(token: String): Boolean {
    if (token.length < 2 || token.contains("://") || token.startsWith("www.", ignoreCase = true)) return false
    // Dates, fractions and version numbers: 2026/12/09, 1/2, 1.5.0.
    if (token.all { it.isDigit() || it == '/' || it == '.' || it == '-' }) return false
    if (token.startsWith("/") || token.startsWith("~/") || token.startsWith("./") || token.startsWith("../")) {
        return token.trim('/', '.', '~').isNotEmpty()
    }
    if ('/' in token) return token.split('/').count { it.isNotEmpty() } >= 2
    return looksLikeFileName(token)
}

/**
 * `README.md`, `main.kt`, `build.gradle.kts`. The stem and the extension each need a letter,
 * which rules out `1.5s`, `v1.2` and `e.g` style prose; dotfiles have no stem and are skipped.
 */
private fun looksLikeFileName(token: String): Boolean {
    val dot = token.lastIndexOf('.')
    if (dot <= 0 || dot == token.length - 1) return false
    val stem = token.substring(0, dot)
    val ext = token.substring(dot + 1)
    if (ext.length > 12 || !ext.all { it.isLetterOrDigit() || it == '_' } || ext.none { it.isLetter() }) return false
    if (stem.none { it.isLetter() } || (stem.length == 1 && ext.length == 1)) return false
    return true
}

private fun isPathDelimiter(c: Char): Boolean = c.isWhitespace() || c in PATH_DELIMITERS

private const val PATH_DELIMITERS = "\"'`<>|;,(){}[]=、。，；「」『』（）【】〈〉《》"
private const val TRAILING_PUNCTUATION = ".:!?"

/** `:12` or `:12:5`, as compilers, grep -n and stack traces print. */
private val LINE_SUFFIX = Regex(""":(\d+)(?::\d+)?$""")

/**
 * Turns a printed path into an absolute one on the host: `~` is [home] and
 * relative paths are resolved against [cwd]. `.` and `..` are folded without
 * touching the filesystem, so symlinked parents resolve lexically.
 */
fun resolveRemotePath(raw: String, cwd: String, home: String): String {
    val joined =
        when {
            raw == "~" -> home
            raw.startsWith("~/") -> home.trimEnd('/') + raw.substring(1)
            raw.startsWith("/") -> raw
            else -> cwd.trimEnd('/') + "/" + raw
        }
    val parts = ArrayList<String>()
    for (segment in joined.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
            else -> parts.add(segment)
        }
    }
    return "/" + parts.joinToString("/")
}

/**
 * Other spellings worth trying when [path] is not found: git diff's `a/` and
 * `b/` prefixes, and the ASCII part when Japanese prose follows the path.
 */
fun pathFallbacks(path: String): List<String> {
    val out = ArrayList<String>()
    if (path.startsWith("a/") || path.startsWith("b/")) out.add(path.substring(2))
    val asciiEnd = path.indexOfLast { it.code < 0x80 }
    if (asciiEnd in 0 until path.length - 1 && path.substring(asciiEnd + 1).none { it.code < 0x80 }) {
        out.add(path.substring(0, asciiEnd + 1))
    }
    return out.filter { it.isNotEmpty() && it != path }
}
