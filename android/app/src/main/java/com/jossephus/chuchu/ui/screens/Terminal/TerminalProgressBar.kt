package com.jossephus.chuchu.ui.screens.Terminal

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.jossephus.chuchu.service.terminal.TerminalProgress
import com.jossephus.chuchu.ui.theme.ChuColors

/** Thin bar along the top of the terminal for the program's OSC 9;4 progress report. */
@Composable
internal fun TerminalProgressBar(progress: TerminalProgress?, modifier: Modifier = Modifier) {
    progress ?: return
    val colors = ChuColors.current
    val color =
        when (progress.state) {
            TerminalProgress.State.Normal, TerminalProgress.State.Indeterminate -> colors.accent
            TerminalProgress.State.Error -> colors.error
            TerminalProgress.State.Paused -> colors.warning
        }
    val barModifier =
        modifier.fillMaxWidth().height(3.dp).testTag("terminal_progress").semantics {
            progressBarRangeInfo =
                progress.percent?.let { ProgressBarRangeInfo(it / 100f, 0f..1f) }
                    ?: ProgressBarRangeInfo.Indeterminate
        }
    if (progress.state == TerminalProgress.State.Indeterminate) {
        val sweep by
            rememberInfiniteTransition(label = "progress").animateFloat(
                initialValue = -0.3f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(1_200, easing = LinearEasing), RepeatMode.Restart),
                label = "sweep",
            )
        Canvas(barModifier) {
            drawRect(color.copy(alpha = 0.2f))
            drawRect(color, topLeft = Offset(sweep * size.width, 0f), size = Size(size.width * 0.3f, size.height))
        }
        return
    }
    val fraction by animateFloatAsState((progress.percent ?: 0) / 100f, label = "fraction")
    Canvas(barModifier) {
        drawRect(color.copy(alpha = 0.2f))
        drawRect(color, size = Size(size.width * fraction, size.height))
    }
}
