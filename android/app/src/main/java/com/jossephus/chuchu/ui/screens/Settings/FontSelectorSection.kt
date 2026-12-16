package com.jossephus.chuchu.ui.screens.Settings

import android.net.Uri
import com.jossephus.chuchu.data.fonts.StagedFont
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Stable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jossephus.chuchu.R
import com.jossephus.chuchu.data.fonts.CustomFont
import com.jossephus.chuchu.data.fonts.FontImportException
import com.jossephus.chuchu.ui.components.ChuButton
import com.jossephus.chuchu.ui.components.ChuButtonVariant
import com.jossephus.chuchu.ui.components.ChuDialog
import com.jossephus.chuchu.ui.components.ChuText
import com.jossephus.chuchu.ui.theme.ChuColors
import com.jossephus.chuchu.ui.theme.ChuFontOption
import com.jossephus.chuchu.ui.theme.ChuTypography
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Import and removal of user fonts, run by the settings repository off the main thread. */
@Stable
class CustomFontActions(
    /** Copies the picked file in; throws [FontImportException] for non-fonts. */
    val stage: suspend (Uri) -> StagedFont,
    /** Lists one font of a staged file and selects it. */
    val commit: suspend (StagedFont, Int) -> CustomFont,
    val discard: (StagedFont) -> Unit,
    val delete: (String) -> Unit,
)

/** Outcome of the last "add font file", shown under the list until the next action. */
private sealed interface FontImportStatus {
    data object Importing : FontImportStatus

    data class Added(val font: CustomFont) : FontImportStatus

    data class Failed(val message: String) : FontImportStatus
}

@Composable
internal fun FontSelectorSection(
    currentFont: String,
    onFontSelected: (String) -> Unit,
    customFonts: List<CustomFont> = emptyList(),
    /** Null hides "add font file" (previews). */
    fontActions: CustomFontActions? = null,
) {
    val colors = ChuColors.current
    val typography = ChuTypography.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentLabel =
        customFonts.firstOrNull { it.id == currentFont }?.label ?: ChuFontOption.fromId(currentFont).label
    var expanded by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<FontImportStatus?>(null) }
    var pendingDelete by remember { mutableStateOf<CustomFont?>(null) }
    var pendingCollection by remember { mutableStateOf<StagedFont?>(null) }

    fun failure(err: Exception): FontImportStatus =
        if (err is FontImportException) {
            FontImportStatus.Failed(context.getString(err.reason.messageRes()))
        } else {
            FontImportStatus.Failed(
                context.getString(R.string.settings_font_error_read, err.message ?: err.javaClass.simpleName)
            )
        }

    fun commit(actions: CustomFontActions, staged: StagedFont, face: Int) {
        status = FontImportStatus.Importing
        scope.launch {
            status =
                try {
                    FontImportStatus.Added(actions.commit(staged, face))
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Exception) {
                    failure(err)
                }
        }
    }

    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val actions = fontActions
            if (uri == null || actions == null) return@rememberLauncherForActivityResult
            status = FontImportStatus.Importing
            scope.launch {
                val staged =
                    try {
                        actions.stage(uri)
                    } catch (err: CancellationException) {
                        throw err
                    } catch (err: Exception) {
                        status = failure(err)
                        return@launch
                    }
                if (staged.info.faces.size == 1) {
                    commit(actions, staged, 0)
                } else {
                    status = null
                    pendingCollection = staged
                }
            }
        }

    Row(verticalAlignment = Alignment.CenterVertically) {
        ChuText("── ", style = typography.labelSmall, color = colors.textMuted)
        ChuText(stringResource(R.string.settings_font_header), style = typography.labelSmall, color = colors.textMuted)
        ChuText(" ", style = typography.labelSmall, color = colors.textMuted)
        Box(modifier = Modifier.height(1.dp).background(colors.textMuted).fillMaxWidth())
    }
    Spacer(modifier = Modifier.height(12.dp))

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ChuButton(
            onClick = { expanded = !expanded },
            variant = ChuButtonVariant.Outlined,
            bracketed = true,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChuText(currentLabel, style = typography.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                ChuText(if (expanded) "▲" else "▼", style = typography.labelSmall, color = colors.textMuted)
            }
        }

        AnimatedVisibility(visible = expanded, enter = expandVertically(), exit = shrinkVertically()) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.fillMaxWidth()) {
                ChuFontOption.entries.forEach { option ->
                    FontRow(
                        label = option.label,
                        selected = option.id == currentFont,
                        onSelect = {
                            onFontSelected(option.id)
                            expanded = false
                        },
                    )
                }
                customFonts.forEach { font ->
                    FontRow(
                        label = font.label,
                        selected = font.id == currentFont,
                        note = if (font.monospaced) null else stringResource(R.string.settings_font_not_monospaced_tag),
                        onSelect = {
                            onFontSelected(font.id)
                            expanded = false
                        },
                        onDelete = { pendingDelete = font },
                    )
                }
                if (fontActions != null) ChuButton(
                    onClick = {
                        status = null
                        // Font files are often typed application/octet-stream, so allow any file
                        // and rely on the header check to reject non-fonts.
                        picker.launch(arrayOf("*/*"))
                    },
                    enabled = status != FontImportStatus.Importing,
                    variant = ChuButtonVariant.Ghost,
                    bracketed = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                ) {
                    ChuText(stringResource(R.string.settings_font_add), style = typography.label, color = colors.accent)
                }
                if (fontActions != null) {
                    ChuText(
                        stringResource(R.string.settings_font_add_hint),
                        style = typography.labelSmall,
                        color = colors.textMuted,
                    )
                }
            }
        }

        status?.let { FontImportStatusLine(it) }
    }

    pendingDelete?.let { font ->
        ChuDialog(
            title = stringResource(R.string.settings_font_remove_title),
            confirmLabel = stringResource(R.string.settings_font_remove_confirm),
            onConfirm = {
                pendingDelete = null
                status = null
                fontActions?.delete?.invoke(font.id)
            },
            onDismiss = { pendingDelete = null },
        ) {
            ChuText(
                stringResource(R.string.settings_font_remove_message, font.label, ChuFontOption.default.label),
                style = typography.body,
            )
        }
    }

    val staged = pendingCollection
    if (staged != null && fontActions != null) {
        FontFacePicker(
            staged = staged,
            onPick = { face ->
                pendingCollection = null
                commit(fontActions, staged, face)
            },
            onDismiss = {
                pendingCollection = null
                fontActions.discard(staged)
            },
        )
    }
}

/**
 * Chooses one font from a .ttc collection. The first font whose name says Mono is
 * preselected, since collections like Noto Sans CJK put proportional faces first.
 */
@Composable
private fun FontFacePicker(staged: StagedFont, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    val colors = ChuColors.current
    val typography = ChuTypography.current
    val faces = staged.info.faces
    var selected by remember(staged) {
        mutableStateOf(faces.indexOfFirst { it?.contains("mono", ignoreCase = true) == true }.coerceAtLeast(0))
    }
    ChuDialog(
        title = stringResource(R.string.settings_font_choose_face_title),
        confirmLabel = stringResource(R.string.settings_font_choose_face_confirm),
        onConfirm = { onPick(selected) },
        onDismiss = onDismiss,
    ) {
        Column(
            modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            faces.forEachIndexed { index, name ->
                FontRow(
                    label = name ?: stringResource(R.string.settings_font_face_unnamed, index + 1),
                    selected = index == selected,
                    onSelect = { selected = index },
                )
            }
        }
    }
}

@Composable
private fun FontRow(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
    note: String? = null,
    onDelete: (() -> Unit)? = null,
) {
    val colors = ChuColors.current
    val typography = ChuTypography.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .background(if (selected) colors.surface else colors.surfaceVariant)
                .clickable(onClick = onSelect)
                .padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(vertical = 10.dp)) {
            ChuText(
                label,
                style = typography.label,
                color = if (selected) colors.accent else colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (note != null) ChuText(note, style = typography.labelSmall, color = colors.textMuted)
        }
        if (selected) ChuText("●", style = typography.label, color = colors.accent, modifier = Modifier.padding(horizontal = 8.dp))
        if (onDelete != null) {
            val description = stringResource(R.string.settings_font_remove, label)
            Box(
                modifier =
                    Modifier.defaultMinSize(minWidth = 44.dp, minHeight = 44.dp)
                        .clickable(onClick = onDelete)
                        .semantics { contentDescription = description },
                contentAlignment = Alignment.Center,
            ) {
                ChuText("×", style = typography.label, color = colors.textMuted)
            }
        } else {
            Spacer(Modifier.padding(end = 12.dp))
        }
    }
}

@Composable
private fun FontImportStatusLine(status: FontImportStatus) {
    val colors = ChuColors.current
    val typography = ChuTypography.current
    val (text, color) =
        when (status) {
            FontImportStatus.Importing -> stringResource(R.string.settings_font_adding) to colors.textMuted
            is FontImportStatus.Added ->
                if (status.font.monospaced) {
                    stringResource(R.string.settings_font_added, status.font.label) to colors.textMuted
                } else {
                    stringResource(R.string.settings_font_added_not_monospaced, status.font.label) to colors.error
                }
            is FontImportStatus.Failed -> status.message to colors.error
        }
    ChuText(text, style = typography.labelSmall, color = color)
}

private fun FontImportException.Reason.messageRes(): Int =
    when (this) {
        FontImportException.Reason.NotAFont -> R.string.settings_font_error_not_font
        FontImportException.Reason.TooLarge -> R.string.settings_font_error_too_large
        FontImportException.Reason.CollectionUnsupported -> R.string.settings_font_error_collection
        FontImportException.Reason.CouldNotLoad -> R.string.settings_font_error_load
    }
