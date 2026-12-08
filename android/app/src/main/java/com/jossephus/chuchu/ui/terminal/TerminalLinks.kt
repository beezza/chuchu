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
 * The snapshot carries no soft-wrap flags, so a URL that the terminal wrapped
 * onto following rows is reassembled heuristically: a row whose last cell holds
 * visible text is treated as continuing onto the next row. A false join only
 * matters when a URL ends exactly at the right edge and unrelated text starts
 * the next row, which is rare compared with long wrapped URLs.
 */
fun TerminalSnapshot.linkAt(cellIndex: Int): TerminalLink? {
    if (cols <= 0 || rows <= 0 || cellIndex !in codepoints.indices) return null
    val tappedRow = cellIndex / cols
    var firstRow = tappedRow
    while (firstRow > 0 && rowContinuesOnNext(firstRow - 1)) firstRow--
    var lastRow = tappedRow
    while (lastRow < rows - 1 && rowContinuesOnNext(lastRow)) lastRow++

    val text = StringBuilder((lastRow - firstRow + 1) * cols)
    // cellOfChar[i] is the viewport cell that produced text[i]; wide glyphs
    // and grapheme clusters map several UTF-16 units back to one cell.
    val cellOfChar = ArrayList<Int>((lastRow - firstRow + 1) * cols)
    for (index in firstRow * cols until (lastRow + 1) * cols) {
        if (isSpacerContinuation(index)) continue
        val cp = codepoints[index]
        val glyph = if (cp == 0) " " else glyphAt(index)
        text.append(glyph)
        repeat(glyph.length) { cellOfChar.add(index) }
    }

    val match = findLinkAt(text, cellOfChar.indexOf(cellIndex).takeIf { it >= 0 } ?: return null)
        ?: return null
    return TerminalLink(
        url = normalizeLinkUrl(text.substring(match.first, match.last + 1)),
        cells = cellOfChar[match.first]..cellOfChar[match.last],
    )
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

private fun TerminalSnapshot.rowContinuesOnNext(row: Int): Boolean {
    val last = row * cols + cols - 1
    val cp = codepoints[last]
    return cp != 0 && cp != ' '.code
}

// http(s) URLs plus bare www. hosts; other schemes (file://, intent:) would
// resolve on the phone rather than the remote host, so they are not linked. Restricted to RFC 3986 ASCII
// characters; see findLinkAt for why non-ASCII is excluded.
private val LINK_REGEX = Regex(
    """(?:https?://|www\.)[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+""",
    RegexOption.IGNORE_CASE,
)

private val SCHEME_PREFIX_REGEX = Regex("""^(?:https?://|www\.)""", RegexOption.IGNORE_CASE)
