package com.jossephus.chuchu.ui.screens.Terminal

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.jossephus.chuchu.ui.components.ChuButton
import com.jossephus.chuchu.ui.components.ChuButtonVariant
import com.jossephus.chuchu.ui.components.ChuDialog
import com.jossephus.chuchu.ui.components.ChuText
import com.jossephus.chuchu.ui.terminal.TerminalLink
import com.jossephus.chuchu.ui.theme.ChuColors
import com.jossephus.chuchu.ui.theme.ChuTypography

/**
 * Links come from remote output, so the URL is shown for confirmation
 * instead of launching a browser on a stray tap.
 */
@Composable
internal fun TerminalLinkDialog(link: TerminalLink, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val colors = ChuColors.current
    val typography = ChuTypography.current
    ChuDialog(
        title = "Open link?",
        confirmLabel = "Open",
        onConfirm = {
            onDismiss()
            openTerminalLink(context, link.url)
        },
        onDismiss = onDismiss,
    ) {
        ChuText(link.url, style = typography.body)
        ChuButton(
            onClick = {
                context.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("link", link.url))
                Toast.makeText(context, "Copied link", Toast.LENGTH_SHORT).show()
                onDismiss()
            },
            variant = ChuButtonVariant.Ghost,
            bracketed = true,
            borderColor = colors.textMuted,
        ) {
            ChuText("Copy", style = typography.label, color = colors.textMuted)
        }
    }
}

internal fun openTerminalLink(context: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No app can open this link", Toast.LENGTH_SHORT).show()
    }
}
