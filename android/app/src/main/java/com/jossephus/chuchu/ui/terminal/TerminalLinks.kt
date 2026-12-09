package com.jossephus.chuchu.ui.terminal

import com.jossephus.chuchu.service.terminal.TerminalSnapshot

/** A URL found in the visible terminal grid, with the cells it occupies. */
data class TerminalLink(
    /** URL ready to hand to an ACTION_VIEW intent (scheme always present). */
    val url: String,
    /** Inclusive viewport cell range covering the visible link text. */
    val cells: IntRange,
)

/**
 * Returns the link under [cellIndex], or null when the cell is not part of a URL.
 *
 * The snapshot carries no soft-wrap flags, and TUIs such as Claude Code wrap
 * long URLs themselves with a right margin and an indented continuation row,
 * so wrapped URLs are reassembled heuristically; see [rowContinuesOnNext].
 * Trailing blanks of a row and the indentation of its continuation are left
 * out of the joined text so the pieces form one URL.
 */
fun TerminalSnapshot.linkAt(cellIndex: Int): TerminalLink? {
    val joined = joinedTextAt(cellIndex) ?: return null
    val match = findLinkAt(joined.text, joined.offset) ?: return null
    return TerminalLink(
        url = normalizeLinkUrl(joined.text.substring(match.first, match.last + 1)),
        cells = joined.cellOfChar[match.first]..joined.cellOfChar[match.last],
    )
}

/** Text of the logical line around a tapped cell, rebuilt across heuristic wraps. */
internal class JoinedText(
    val text: String,
    /** cellOfChar[i] is the viewport cell that produced text[i]. */
    val cellOfChar: List<Int>,
    /** Index in [text] of the tapped cell. */
    val offset: Int,
)

internal fun TerminalSnapshot.joinedTextAt(cellIndex: Int): JoinedText? {
    if (cols <= 0 || rows <= 0 || cellIndex !in codepoints.indices) return null
    val tappedRow = cellIndex / cols
    var firstRow = tappedRow
    while (firstRow > 0 && rowContinuesOnNext(firstRow - 1)) firstRow--
    var lastRow = tappedRow
    while (lastRow < rows - 1 && rowContinuesOnNext(lastRow)) lastRow++

    val text = StringBuilder((lastRow - firstRow + 1) * cols)
    // Wide glyphs and grapheme clusters map several UTF-16 units back to one cell.
    val cellOfChar = ArrayList<Int>((lastRow - firstRow + 1) * cols)
    for (row in firstRow..lastRow) {
        val fromCol = if (row == firstRow) 0 else firstContentCol(row) ?: 0
        val toCol = if (row == lastRow) cols - 1 else lastContentCol(row) ?: (cols - 1)
        for (col in fromCol..toCol) {
            val index = row * cols + col
            if (isSpacerContinuation(index)) continue
            val cp = codepoints[index]
            val glyph = if (cp == 0) " " else glyphAt(index)
            text.append(glyph)
            repeat(glyph.length) { cellOfChar.add(index) }
        }
    }
    val offset = cellOfChar.indexOf(cellIndex).takeIf { it >= 0 } ?: return null
    return JoinedText(text.toString(), cellOfChar, offset)
}

/**
 * Finds the URL in [text] that covers [offset] and returns its inclusive
 * character range. Only ASCII URL characters are accepted: Japanese and other
 * CJK prose routinely puts text directly after a URL without a space
 * ("https://example.comを開く"), and treating those characters as part of the
 * URL would open the wrong page. Percent-encoded non-ASCII paths still match.
 */
internal fun findLinkAt(text: CharSequence, offset: Int): IntRange? {
    if (offset !in text.indices) return null
    for (match in LINK_REGEX.findAll(text)) {
        if (match.range.first > offset) return null
        val trimmed = trimLinkTail(text, match.range) ?: continue
        if (offset in trimmed) return trimmed
    }
    return null
}

/** Adds a scheme to bare `www.` links so Android can resolve a browser. */
internal fun normalizeLinkUrl(raw: String): String =
    if (raw.startsWith("www.", ignoreCase = true)) "https://$raw" else raw

/**
 * Drops trailing characters that are almost always sentence punctuation
 * rather than part of the URL, e.g. "see https://a.b/c." or "(https://a.b/c)".
 * Closing brackets are kept when balanced inside the URL so that links such as
 * Wikipedia's `.../Foo_(bar)` survive.
 */
private fun trimLinkTail(text: CharSequence, range: IntRange): IntRange? {
    var end = range.last
    while (end > range.first) {
        val c = text[end]
        val drop = when (c) {
            '.', ',', ';', ':', '!', '?', '\'', '"', '*' -> true
            ')' -> !isBalanced(text, range.first, end, '(', ')')
            ']' -> !isBalanced(text, range.first, end, '[', ']')
            else -> false
        }
        if (!drop) break
        end--
    }
    val candidate = range.first..end
    // A bare scheme ("https://") or "www." with nothing after it is not a link.
    val body = text.subSequence(candidate.first, candidate.last + 1)
    val prefixLen = SCHEME_PREFIX_REGEX.find(body)?.value?.length ?: return null
    return if (body.length > prefixLen) candidate else null
}

/** True when the closing bracket at [closeAt] has a matching opener after [from]. */
private fun isBalanced(text: CharSequence, from: Int, closeAt: Int, open: Char, close: Char): Boolean {
    var depth = 0
    for (i in from..closeAt) {
        when (text[i]) {
            open -> depth++
            close -> depth--
        }
    }
    return depth >= 0
}

/**
 * True when [row] looks like it wraps onto the next row: its text reaches the
 * right edge (allowing [WRAP_EDGE_SLACK] blank cells for TUI margins), ends in
 * a URL character, and the next row continues with a URL character after at
 * most [MAX_CONTINUATION_INDENT] cells of indentation. A URL that happens to
 * end near the edge followed by a wrapped ASCII word can be joined wrongly;
 * the confirmation dialog shows the full URL so that case is visible.
 */
private fun TerminalSnapshot.rowContinuesOnNext(row: Int): Boolean {
    if (row + 1 >= rows) return false
    val last = lastContentCol(row) ?: return false
    if (last < cols - 1 - WRAP_EDGE_SLACK) return false
    if (!isLinkChar(codepoints[row * cols + last])) return false
    val first = firstContentCol(row + 1) ?: return false
    if (first > MAX_CONTINUATION_INDENT) return false
    return isLinkChar(codepoints[(row + 1) * cols + first])
}

private fun TerminalSnapshot.lastContentCol(row: Int): Int? {
    for (col in cols - 1 downTo 0) if (!isBlankCell(row * cols + col)) return col
    return null
}

private fun TerminalSnapshot.firstContentCol(row: Int): Int? {
    for (col in 0 until cols) if (!isBlankCell(row * cols + col)) return col
    return null
}

private fun TerminalSnapshot.isBlankCell(index: Int): Boolean {
    val cp = codepoints[index]
    return cp == 0 || (cp == ' '.code && !isSpacerContinuation(index))
}

private fun isLinkChar(cp: Int): Boolean = cp < 0x80 && cp.toChar() in LINK_CHARS

// Claude Code leaves up to four blank cells at the right edge when it wraps
// (measured on a 235-column pane: wrapped prose ends at columns 231-232).
private const val WRAP_EDGE_SLACK = 4

// Covers Claude Code's message indent (2), list hanging indents (4) and
// tool-call continuation lines (5) while rejecting unrelated indented blocks.
private const val MAX_CONTINUATION_INDENT = 8

private const val LINK_CHARS =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~:/?#[]@!$&'()*+,;=%"

// http(s) URLs plus bare www. hosts; other schemes (file://, intent:) would
// resolve on the phone rather than the remote host, so they are not linked. Restricted to RFC 3986 ASCII
// characters; see findLinkAt for why non-ASCII is excluded.
private val LINK_REGEX = Regex(
    """(?:https?://|www\.)[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+""",
    RegexOption.IGNORE_CASE,
)

private val SCHEME_PREFIX_REGEX = Regex("""^(?:https?://|www\.)""", RegexOption.IGNORE_CASE)
