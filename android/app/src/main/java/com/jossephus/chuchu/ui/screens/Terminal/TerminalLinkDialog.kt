package com.jossephus.chuchu.ui.screens.Terminal

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.jossephus.chuchu.service.terminal.ForwardableLink
import com.jossephus.chuchu.ui.components.ChuButton
import com.jossephus.chuchu.ui.components.ChuButtonVariant
import com.jossephus.chuchu.ui.components.ChuDialog
import com.jossephus.chuchu.ui.components.ChuText
import com.jossephus.chuchu.ui.terminal.TerminalLink
import com.jossephus.chuchu.ui.theme.ChuColors
import com.jossephus.chuchu.ui.theme.ChuTypography
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Forward setups faster than this open the browser without a progress toast. */
private const val FORWARD_PROGRESS_DELAY_MS = 400L

/**
 * Links come from remote output, so the URL is shown for confirmation
 * instead of launching a browser on a stray tap. A link to the server's own
 * localhost is opened through an SSH tunnel, since the phone cannot reach it.
 */
@Composable
internal fun TerminalLinkDialog(
    link: TerminalLink,
    vm: TerminalViewModel,
    /** Must outlive the dialog: the tunnel is set up after it closes. */
    scope: CoroutineScope,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val colors = ChuColors.current
    val typography = ChuTypography.current
    // Resolved when the dialog opens so it can name the server whose
    // localhost the link points at.
    val forward = remember(link) { vm.forwardableLink(link.url) }
    ChuDialog(
        title = "Open link?",
        confirmLabel = "Open",
        onConfirm = {
            onDismiss()
            if (forward != null) {
                openForwardedLink(context, scope, vm, forward)
            } else {
                openTerminalLink(context, link.url)
            }
        },
        onDismiss = onDismiss,
    ) {
        ChuText(link.url, style = typography.body)
        forward?.let {
            ChuText(
                "On ${it.hostLabel}. Opens through an SSH tunnel.",
                style = typography.label,
                color = colors.textMuted,
            )
        }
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

private fun openForwardedLink(
    context: Context,
    scope: CoroutineScope,
    vm: TerminalViewModel,
    link: ForwardableLink,
) {
    scope.launch {
        // Only announce slow setups; a queued progress toast would otherwise
        // delay the error toast behind it.
        var progressToast: Toast? = null
        val progress = launch {
            delay(FORWARD_PROGRESS_DELAY_MS)
            progressToast =
                Toast.makeText(
                        context,
                        "Forwarding ${link.target.label} from ${link.hostLabel}…",
                        Toast.LENGTH_SHORT,
                    )
                    .also { it.show() }
        }
        val result = runCatching { vm.openForward(link) }
        progress.cancel()
        progressToast?.cancel()
        result.exceptionOrNull()?.let { error ->
            if (error is CancellationException) throw error
            Toast.makeText(
                    context,
                    error.message ?: "Could not forward ${link.target.label}",
                    Toast.LENGTH_LONG,
                )
                .show()
            return@launch
        }
        openTerminalLink(context, result.getOrThrow())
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
