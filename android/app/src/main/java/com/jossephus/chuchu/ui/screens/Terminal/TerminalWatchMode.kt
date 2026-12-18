package com.jossephus.chuchu.ui.screens.Terminal

import android.app.Activity
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.jossephus.chuchu.R
import com.jossephus.chuchu.service.terminal.TerminalAlert
import com.jossephus.chuchu.ui.components.ChuText
import com.jossephus.chuchu.ui.theme.ChuColors
import com.jossephus.chuchu.ui.theme.ChuTypography
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest

/**
 * Dims a terminal that has been quiet for a while. Every frame of output, touch and alert counts
 * as activity, so a running program keeps the screen bright and a finished one lets it dim.
 */
internal class IdleDimmer {
    private val activity = MutableStateFlow(0L)

    var dimmed by mutableStateOf(false)
        private set

    fun wake() {
        activity.value += 1
        dimmed = false
    }

    /** Dims after [idleMs] without [wake]; runs until cancelled and leaves the screen bright. */
    suspend fun run(idleMs: Long) {
        try {
            activity.collectLatest {
                delay(idleMs)
                dimmed = true
            }
        } finally {
            dimmed = false
        }
    }
}

/** Brightness while dimmed: low enough to save the panel, high enough to still read. */
private const val DIMMED_BRIGHTNESS = 0.02f

/** Lowers the window brightness while [dimmed]; the system brightness returns afterwards. */
@Composable
internal fun DimWindowEffect(dimmed: Boolean, view: View) {
    DisposableEffect(dimmed, view) {
        val window = (view.context as? Activity)?.window
        fun setBrightness(value: Float) {
            window ?: return
            window.attributes = window.attributes.apply { screenBrightness = value }
        }
        if (dimmed) setBrightness(DIMMED_BRIGHTNESS)
        onDispose { if (dimmed) setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) }
    }
}

/** Counts touches on [this] as activity without taking them from the terminal. [onTouch] is captured once. */
internal fun Modifier.observeTouches(onTouch: () -> Unit): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            onTouch()
        }
    }

/** Covers a dimmed terminal so the first touch only brightens it instead of typing or scrolling. */
@Composable
internal fun TerminalDimOverlay(onWake: () -> Unit) {
    val currentOnWake by rememberUpdatedState(onWake)
    Box(
        Modifier.fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .testTag("terminal_dim_overlay")
            .consumeAllTouches { currentOnWake() },
    )
}

/**
 * Watching mode: the terminal keeps updating but ignores touches, so a phone propped up next to
 * another screen cannot be typed into by accident. A long-press on the badge unlocks it.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TerminalLockOverlay(onUnlock: () -> Unit, onTouch: () -> Unit) {
    val colors = ChuColors.current
    val typography = ChuTypography.current
    val haptics = LocalHapticFeedback.current
    var hinted by remember { mutableStateOf(false) }
    val currentOnTouch by rememberUpdatedState(onTouch)
    // Back would leave the terminal: while locked it only points at how to unlock.
    BackHandler { hinted = true }
    Box(
        Modifier.fillMaxSize()
            .testTag("terminal_lock_overlay")
            .consumeAllTouches {
                hinted = true
                currentOnTouch()
            },
    ) {
        val unlockLabel = stringResource(R.string.terminal_unlock)
        ChuText(
            "🔒 " + stringResource(if (hinted) R.string.terminal_locked_hint else R.string.terminal_locked),
            style = typography.label,
            color = if (hinted) colors.accent else colors.textSecondary,
            modifier =
                Modifier.align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(bottom = 20.dp)
                    .background(colors.surface.copy(alpha = 0.92f))
                    .border(1.dp, if (hinted) colors.accent else colors.border)
                    .combinedClickable(
                        onClickLabel = unlockLabel,
                        onLongClickLabel = unlockLabel,
                        onClick = {
                            hinted = true
                            onTouch()
                        },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onUnlock()
                        },
                    )
                    .testTag("terminal_unlock")
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/** Shows an OSC 9/777 notification from the tab on screen; a tap dismisses it. */
@Composable
internal fun TerminalAlertBanner(alert: TerminalAlert.Notification, onDismiss: () -> Unit) {
    val colors = ChuColors.current
    val typography = ChuTypography.current
    Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp)) {
        Column(
            Modifier.fillMaxWidth()
                .background(colors.surface)
                .border(1.dp, colors.accent)
                .clickable(onClick = onDismiss)
                .testTag("terminal_alert_banner")
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .semantics { liveRegion = LiveRegionMode.Assertive },
        ) {
            alert.title?.let { ChuText("🔔 $it", style = typography.label, color = colors.accent) }
            alert.body?.let {
                ChuText(
                    if (alert.title == null) "🔔 $it" else it,
                    style = typography.body,
                    color = colors.textPrimary,
                )
            }
        }
    }
}

/** [onDown] is captured once, so callers pass a lambda that reads current state. */
private fun Modifier.consumeAllTouches(onDown: () -> Unit): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            down.consume()
            onDown()
            do {
                val event = awaitPointerEvent()
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }
