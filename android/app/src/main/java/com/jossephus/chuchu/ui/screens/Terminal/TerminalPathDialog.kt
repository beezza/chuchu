package com.jossephus.chuchu.ui.screens.Terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.jossephus.chuchu.R
import com.jossephus.chuchu.ui.components.ChuButton
import com.jossephus.chuchu.ui.components.ChuButtonVariant
import com.jossephus.chuchu.ui.components.ChuText
import com.jossephus.chuchu.ui.screens.Files.FileBrowserEntry
import com.jossephus.chuchu.ui.screens.Files.FileEntryType
import com.jossephus.chuchu.ui.screens.Files.formatFileSize
import com.jossephus.chuchu.ui.terminal.TerminalPathCandidate
import com.jossephus.chuchu.ui.theme.ChuColors
import com.jossephus.chuchu.ui.theme.ChuTypography

/**
 * Actions for a path printed in the terminal. The dialog opens at once and
 * checks the host in the background, so a tap never feels ignored; paths that
 * do not exist still offer copy and insert of the printed text.
 */
@Composable
internal fun TerminalPathDialog(
    candidate: TerminalPathCandidate,
    vm: TerminalViewModel,
    transfers: TerminalFileTransfers,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val colors = ChuColors.current
    val typography = ChuTypography.current
    val tabId by vm.activeTabId.collectAsState()
    var lookup by remember(candidate) { mutableStateOf<TerminalPathLookup?>(null) }
    LaunchedEffect(candidate) { lookup = vm.lookUpTerminalPath(candidate.path) }

    val found = (lookup as? TerminalPathLookup.Found)?.entry
    val shownPath = found?.path ?: candidate.path
    val title = shownPath.trimEnd('/').substringAfterLast('/').ifEmpty { shownPath }

    fun copy(text: String) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
            ClipData.newPlainText(context.getString(R.string.terminal_clipboard_path_label), text)
        )
        Toast.makeText(context, context.getString(R.string.terminal_copied_path), Toast.LENGTH_SHORT).show()
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .background(colors.surfaceVariant, RectangleShape)
                    .border(BorderStroke(1.dp, colors.border), RectangleShape)
                    .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ChuText(title, style = typography.title)
            ChuText(shownPath, style = typography.body, color = colors.textSecondary)
            when (val state = lookup) {
                null ->
                    ChuText(
                        stringResource(R.string.terminal_path_checking, candidate.path),
                        style = typography.labelSmall,
                        color = colors.textMuted,
                    )
                is TerminalPathLookup.Found ->
                    ChuText(
                        describe(state.entry, candidate.line),
                        style = typography.labelSmall,
                        color = colors.textMuted,
                    )
                is TerminalPathLookup.Missing ->
                    ChuText(
                        stringResource(R.string.terminal_path_not_found, state.path),
                        style = typography.labelSmall,
                        color = colors.error,
                    )
                is TerminalPathLookup.Failed ->
                    ChuText(state.message, style = typography.labelSmall, color = colors.error)
            }

            val currentTabId = tabId
            if (found != null && currentTabId != null) {
                val isDirectory = found.type == FileEntryType.Directory
                if (!isDirectory) {
                    PathAction(stringResource(R.string.terminal_path_open)) {
                        onDismiss()
                        transfers.openFile(currentTabId, found)
                    }
                    PathAction(stringResource(R.string.terminal_path_download)) {
                        onDismiss()
                        transfers.downloadFile(currentTabId, found)
                    }
                }
                PathAction(stringResource(R.string.terminal_path_show_in_files)) {
                    onDismiss()
                    vm.showInFiles(if (isDirectory) found.path else found.path.substringBeforeLast('/').ifEmpty { "/" })
                }
            }
            val pathText = found?.path ?: candidate.path
            PathAction(stringResource(R.string.terminal_path_copy)) {
                onDismiss()
                copy(pathText)
            }
            PathAction(stringResource(R.string.terminal_path_insert)) {
                onDismiss()
                // No Enter: the user decides what command the path goes into.
                vm.onPasteText(shellQuotePath(pathText))
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                ChuButton(
                    onClick = onDismiss,
                    variant = ChuButtonVariant.Ghost,
                    bracketed = true,
                    borderColor = colors.textMuted,
                ) {
                    ChuText(stringResource(R.string.terminal_path_close), style = typography.label, color = colors.textMuted)
                }
            }
        }
    }
}

@Composable
private fun PathAction(label: String, onClick: () -> Unit) {
    val colors = ChuColors.current
    ChuButton(
        onClick = onClick,
        variant = ChuButtonVariant.Ghost,
        bracketed = false,
        modifier = Modifier.fillMaxWidth(),
        contentDescription = label,
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ChuText("› $label", style = ChuTypography.current.label, color = colors.accent)
        }
    }
}

@Composable
private fun describe(entry: FileBrowserEntry, line: Int?): String {
    val kind =
        if (entry.type == FileEntryType.Directory) stringResource(R.string.terminal_path_directory)
        else entry.sizeBytes?.let(::formatFileSize) ?: formatFileSize(0)
    val parts = listOfNotNull(kind, entry.modifiedAtText, line?.let { stringResource(R.string.terminal_path_line, it) })
    return parts.joinToString("  ")
}

/** Leaves plain paths alone and single-quotes anything the shell would split or expand. */
internal fun shellQuotePath(path: String): String =
    if (path.isNotEmpty() && path.all { it.isLetterOrDigit() || it in "/._-+~@%:," }) path
    else "'" + path.replace("'", "'\\''") + "'"
