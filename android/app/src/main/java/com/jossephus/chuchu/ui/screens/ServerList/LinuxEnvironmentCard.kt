package com.jossephus.chuchu.ui.screens.ServerList

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jossephus.chuchu.R
import com.jossephus.chuchu.service.linux.LinuxEnvironment
import com.jossephus.chuchu.service.linux.LinuxEnvironment.State
import com.jossephus.chuchu.ui.components.ChuButton
import com.jossephus.chuchu.ui.components.ChuButtonVariant
import com.jossephus.chuchu.ui.components.ChuCard
import com.jossephus.chuchu.ui.components.ChuDialog
import com.jossephus.chuchu.ui.components.ChuText
import com.jossephus.chuchu.ui.components.TuiBadge
import com.jossephus.chuchu.ui.theme.ChuColors
import com.jossephus.chuchu.ui.theme.ChuTypography
import kotlin.math.roundToInt

/**
 * Host-list card for the in-app Linux environment: install it, follow the install,
 * open a shell in it, or remove it. Hidden on devices with no PRoot build.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LinuxEnvironmentCard(
    state: State,
    isOpen: Boolean,
    onInstall: () -> Unit,
    onCancelInstall: () -> Unit,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = ChuColors.current
    val typography = ChuTypography.current
    var confirmInstall by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    val installed = state is State.Installed

    ChuCard(
        modifier =
            Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = { if (installed) onOpen() }),
        background = colors.surfaceVariant,
        border = if (isOpen) colors.success else colors.border,
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ChuText(
                        if (isOpen) "● " else "○ ",
                        style = typography.title,
                        color = if (isOpen) colors.success else colors.textMuted,
                    )
                    ChuText(stringResource(R.string.server_list_linux), style = typography.title)
                }
                TuiBadge(text = stringResource(R.string.badge_ubuntu), color = colors.accent)
            }
            Spacer(modifier = Modifier.height(2.dp))
            ChuText(
                linuxStatusText(state),
                style = typography.body,
                color = if (state is State.Failed) colors.error else colors.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(8.dp))
            LinuxCardActions(
                state = state,
                isOpen = isOpen,
                onInstall = { confirmInstall = true },
                onCancelInstall = onCancelInstall,
                onOpen = onOpen,
                onRemove = { confirmRemove = true },
            )
        }
    }

    if (confirmInstall) {
        InstallDialog(
            state = state,
            onConfirm = {
                confirmInstall = false
                onInstall()
            },
            onDismiss = { confirmInstall = false },
        )
    }
    if (confirmRemove) {
        ChuDialog(
            title = stringResource(R.string.linux_remove_title),
            confirmLabel = stringResource(R.string.linux_action_remove),
            onConfirm = {
                confirmRemove = false
                onRemove()
            },
            onDismiss = { confirmRemove = false },
        ) {
            ChuText(stringResource(R.string.linux_remove_body), style = typography.body, color = colors.warning)
        }
    }
}

@Composable
private fun LinuxCardActions(
    state: State,
    isOpen: Boolean,
    onInstall: () -> Unit,
    onCancelInstall: () -> Unit,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = ChuColors.current
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        when (state) {
            is State.NotInstalled, is State.Failed ->
                CardButton(stringResource(R.string.linux_action_install), colors.accentSecondary, onInstall)
            is State.Installing ->
                CardButton(stringResource(R.string.linux_action_cancel), colors.textMuted, onCancelInstall)
            is State.Installed -> {
                CardButton(stringResource(R.string.action_open), colors.accentSecondary, onOpen)
                // Deleting the rootfs under a running shell would break it mid-command.
                if (!isOpen) CardButton(stringResource(R.string.linux_action_remove), colors.error, onRemove)
            }
            State.Removing, State.Unsupported -> Unit
        }
    }
}

@Composable
private fun CardButton(label: String, color: Color, onClick: () -> Unit) {
    ChuButton(
        onClick = onClick,
        variant = ChuButtonVariant.Outlined,
        bracketed = true,
        borderColor = color,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    ) {
        ChuText(label, style = ChuTypography.current.label, color = color)
    }
}

@Composable
private fun InstallDialog(state: State, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val image =
        when (state) {
            is State.NotInstalled -> state.image
            is State.Failed -> state.image
            else -> return
        }
    val typography = ChuTypography.current
    val colors = ChuColors.current
    ChuDialog(
        title = stringResource(R.string.linux_install_title, image.label),
        confirmLabel = stringResource(R.string.linux_action_install),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ChuText(
                stringResource(R.string.linux_install_body, megabytes(image.sizeBytes)),
                style = typography.body,
            )
            ChuText(stringResource(R.string.linux_install_note), style = typography.body, color = colors.textMuted)
        }
    }
}

@Composable
private fun linuxStatusText(state: State): String =
    when (state) {
        is State.NotInstalled ->
            stringResource(R.string.linux_status_not_installed, state.image.label, megabytes(state.image.sizeBytes))
        is State.Installing -> installingText(state)
        is State.Installed -> stringResource(R.string.linux_status_installed, state.image.label)
        is State.Failed -> stringResource(R.string.linux_status_failed, state.message)
        State.Removing -> stringResource(R.string.linux_status_removing)
        State.Unsupported -> ""
    }

@Composable
private fun installingText(state: State.Installing): String {
    val percent = state.fraction?.let { (it * 100).roundToInt() }
    return when (state.phase) {
        LinuxEnvironment.Phase.Downloading ->
            stringResource(R.string.linux_status_downloading, percent ?: 0, megabytes(state.image.sizeBytes))
        LinuxEnvironment.Phase.Extracting -> stringResource(R.string.linux_status_extracting, percent ?: 0)
        LinuxEnvironment.Phase.Configuring -> stringResource(R.string.linux_status_configuring)
    }
}

private fun megabytes(bytes: Long): Int = ((bytes + 999_999) / 1_000_000).toInt()
