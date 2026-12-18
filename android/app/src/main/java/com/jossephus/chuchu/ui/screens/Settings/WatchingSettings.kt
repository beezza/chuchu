package com.jossephus.chuchu.ui.screens.Settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jossephus.chuchu.R
import com.jossephus.chuchu.data.repository.SettingsRepository
import com.jossephus.chuchu.ui.components.ChuCard
import com.jossephus.chuchu.ui.components.ChuSegmentedControl
import com.jossephus.chuchu.ui.components.ChuSwitch
import com.jossephus.chuchu.ui.components.ChuText
import com.jossephus.chuchu.ui.theme.ChuColors
import com.jossephus.chuchu.ui.theme.ChuTypography

/** Settings for leaving a terminal on screen while doing something else: alerts and dimming. */
@Composable
internal fun WatchingSettings() {
    val colors = ChuColors.current
    val typography = ChuTypography.current
    val context = LocalContext.current
    val settings = remember(context) { SettingsRepository.getInstance(context) }
    val alertsEnabled by settings.terminalAlertNotifications.collectAsStateWithLifecycle()
    val dimMinutes by settings.dimWhenIdleMinutes.collectAsStateWithLifecycle()
    val wakeScreen by settings.wakeScreenForAlerts.collectAsStateWithLifecycle()

    ChuCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                ChuText(stringResource(R.string.settings_terminal_alerts), style = typography.label)
                ChuText(
                    stringResource(R.string.settings_terminal_alerts_hint),
                    style = typography.bodySmall,
                    color = colors.textMuted,
                )
            }
            ChuSwitch(checked = alertsEnabled, onCheckedChange = settings::setTerminalAlertNotifications)
        }
    }

    ChuCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                ChuText(stringResource(R.string.settings_wake_screen_for_alerts), style = typography.label)
                ChuText(
                    stringResource(R.string.settings_wake_screen_for_alerts_hint),
                    style = typography.bodySmall,
                    color = colors.textMuted,
                )
            }
            ChuSwitch(checked = wakeScreen, onCheckedChange = settings::setWakeScreenForAlerts)
        }
    }

    ChuCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ChuText(stringResource(R.string.settings_dim_when_idle), style = typography.label)
            ChuText(
                stringResource(R.string.settings_dim_when_idle_hint),
                style = typography.bodySmall,
                color = colors.textMuted,
            )
            val choices = SettingsRepository.DIM_WHEN_IDLE_CHOICES
            ChuSegmentedControl(
                options = choices,
                labels =
                    choices.associateWith { minutes ->
                        if (minutes == 0) {
                            stringResource(R.string.settings_dim_when_idle_off)
                        } else {
                            stringResource(R.string.settings_dim_when_idle_minutes, minutes)
                        }
                    },
                selected = dimMinutes,
                onSelect = settings::setDimWhenIdleMinutes,
            )
        }
    }
}
