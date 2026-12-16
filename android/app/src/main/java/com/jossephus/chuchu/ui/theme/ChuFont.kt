package com.jossephus.chuchu.ui.theme

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.font.FontFamily
import androidx.core.content.res.ResourcesCompat
import com.jossephus.chuchu.data.fonts.CustomFont
import com.jossephus.chuchu.data.fonts.FontImportException
import java.io.File

/** The font chosen in settings: one bundled with the app, or a file the user added. */
@Immutable
sealed interface ChuFont {
    val id: String
    val label: String

    data class Bundled(val option: ChuFontOption) : ChuFont {
        override val id: String get() = option.id
        override val label: String get() = option.label
    }

    data class Custom(val font: CustomFont) : ChuFont {
        override val id: String get() = font.id
        override val label: String get() = font.label
    }

    companion object {
        val default: ChuFont = Bundled(ChuFontOption.default)
    }
}

/** The typeface the terminal draws with; falls back to monospace if the file went missing. */
fun ChuFont.loadTypeface(context: Context): Typeface =
    when (this) {
        is ChuFont.Bundled ->
            runCatching { ResourcesCompat.getFont(context, option.regularFontResId) }.getOrNull()
        is ChuFont.Custom -> runCatching { loadFontFile(font.file, font.ttcIndex) }.getOrNull()
    } ?: Typeface.MONOSPACE

/** Compose family for app text. Bundled fonts keep their resource-backed family. */
internal fun ChuFont.fontFamily(context: Context): FontFamily =
    when (this) {
        is ChuFont.Bundled -> monoFamily(option)
        is ChuFont.Custom -> FontFamily(loadTypeface(context))
    }

/**
 * Loads a font file, failing loudly: [Typeface.createFromFile] on Android 8+ quietly returns
 * the default typeface for a bad file, which would look like a successful import.
 */
internal fun loadFontFile(file: File, ttcIndex: Int?): Typeface =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Typeface.Builder(file).apply { if (ttcIndex != null) setTtcIndex(ttcIndex) }.build()
            ?: throw FontImportException(FontImportException.Reason.CouldNotLoad)
    } else {
        // Before Android 8 there is no way to pick a font inside a collection.
        if (ttcIndex != null) throw FontImportException(FontImportException.Reason.CollectionUnsupported)
        Typeface.createFromFile(file)
    }

/**
 * Loads a freshly imported file and reports whether it is monospaced. Measured rather than
 * read from the font's fixed-pitch flag: Japanese programming fonts such as HackGen and
 * PlemolJP clear that flag because their full-width glyphs are double width, yet their
 * Latin glyphs share one width, which is what the terminal grid needs.
 */
fun validateImportedFont(file: File, ttcIndex: Int?): Boolean {
    val paint = Paint().apply { typeface = loadFontFile(file, ttcIndex) }
    val widths = MONOSPACE_PROBE.map { paint.measureText(it.toString()) }
    val narrowest = widths.min()
    return narrowest > 0f && widths.max() / narrowest <= MONOSPACE_TOLERANCE
}

private const val MONOSPACE_PROBE = "iMW0.l_"

// Rounding of hinted advances differs by a fraction of a pixel even in true monospace fonts.
private const val MONOSPACE_TOLERANCE = 1.02f
