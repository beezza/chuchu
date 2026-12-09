package com.jossephus.chuchu.ui.screens.Terminal

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.jossephus.chuchu.service.terminal.SessionStatus
import com.jossephus.chuchu.service.terminal.TabSession
import com.jossephus.chuchu.ui.components.ChuButton
import com.jossephus.chuchu.ui.components.ChuButtonVariant
import com.jossephus.chuchu.ui.components.ChuText
import com.jossephus.chuchu.ui.theme.ChuColors
import com.jossephus.chuchu.ui.theme.ChuTypography
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Open fraction of the session drawer, driven by finger drags and settle animations. */
@Stable
internal class SessionDrawerState(private val scope: CoroutineScope) {
    /** 0 = hidden, 1 = fully open. */
    var progress by mutableFloatStateOf(0f)
        private set

    private var animation: Job? = null

    val isVisible: Boolean
        get() = progress > 0f

    fun dragBy(deltaPx: Float, widthPx: Float) {
        animation?.cancel()
        progress = (progress + deltaPx / widthPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
    }

    /** Finishes a drag: a fling decides, otherwise whichever side is nearer. */
    fun settle(velocityPxPerSec: Float) {
        val target =
            when {
                velocityPxPerSec > FLING_VELOCITY -> 1f
                velocityPxPerSec < -FLING_VELOCITY -> 0f
                progress >= 0.5f -> 1f
                else -> 0f
            }
        animateTo(target)
    }

    fun open() = animateTo(1f)

    fun close() = animateTo(0f)

    private fun animateTo(target: Float) {
        animation?.cancel()
        animation =
            scope.launch {
                animate(progress, target, animationSpec = tween(SETTLE_MS)) { value, _ ->
                    progress = value
                }
            }
    }

    private companion object {
        /** px/s; a quick flick opens or closes regardless of how far it travelled. */
        const val FLING_VELOCITY = 800f
        const val SETTLE_MS = 180
    }
}

@Composable
internal fun rememberSessionDrawerState(): SessionDrawerState {
    val scope = rememberCoroutineScope()
    return remember(scope) { SessionDrawerState(scope) }
}

/**
 * Opens [state] when a drag starts within [edgeWidth] of the left edge and
 * moves right. Events are watched in the Initial pass so the terminal below
 * still gets taps, vertical scrolls and drags that start elsewhere; once a
 * rightward edge drag is recognised its moves are consumed so the terminal
 * does not also select text or scroll.
 */
internal fun Modifier.sessionDrawerEdgeSwipe(
    state: SessionDrawerState,
    drawerWidth: Dp,
    edgeWidth: Dp,
    onDragStart: () -> Unit = {},
): Modifier =
    pointerInput(state, drawerWidth, edgeWidth) {
        val widthPx = drawerWidth.toPx()
        val edgePx = edgeWidth.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.position.x > edgePx || state.isVisible) return@awaitEachGesture
            val slop = viewConfiguration.touchSlop
            val tracker = VelocityTracker()
            tracker.addPosition(down.uptimeMillis, down.position)
            var dragging = false
            var lastX = down.position.x
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                tracker.addPosition(change.uptimeMillis, change.position)
                if (!dragging) {
                    val dx = change.position.x - down.position.x
                    val dy = change.position.y - down.position.y
                    // Vertical or leftward movement belongs to the terminal.
                    if (abs(dy) > slop && abs(dy) >= abs(dx)) return@awaitEachGesture
                    if (dx < -slop) return@awaitEachGesture
                    if (dx <= slop) continue
                    dragging = true
                    lastX = change.position.x
                    onDragStart()
                }
                change.consume()
                state.dragBy(change.position.x - lastX, widthPx)
                lastX = change.position.x
            }
            if (dragging) state.settle(tracker.calculateVelocity().x)
        }
    }

/** A shortcut row in the drawer's lower section. */
internal data class SessionDrawerAction(val label: String, val onClick: () -> Unit)

/**
 * Side panel for the current host: its open sessions (switch, close, add) and
 * shortcuts to other screens. Drawn over the whole terminal screen; renders
 * nothing while hidden so it never intercepts touches.
 */
@Composable
internal fun TerminalSessionDrawer(
    state: SessionDrawerState,
    drawerWidth: Dp,
    title: String,
    subtitle: String,
    sessions: List<TabSession>,
    activeTabId: String?,
    onSelectSession: (String) -> Unit,
    onCloseSession: (String) -> Unit,
    onNewSession: () -> Unit,
    /** Sessions on the server for hosts that run tmux/zmx; null hides the section. */
    serverSessions: DrawerServerSessionsState?,
    onOpenServerSession: (DrawerServerSession) -> Unit,
    onRefreshServerSessions: () -> Unit,
    actions: List<SessionDrawerAction>,
) {
    if (!state.isVisible) return
    val colors = ChuColors.current
    val typography = ChuTypography.current
    val density = LocalDensity.current
    val widthPx = with(density) { drawerWidth.toPx() }
    val progress = state.progress

    BackHandler { state.close() }

    Box(
        modifier =
            Modifier.fillMaxSize()
                .pointerInput(state, widthPx) {
                    // Drag anywhere on the open drawer or scrim to push it back.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val slop = viewConfiguration.touchSlop
                        val tracker = VelocityTracker()
                        tracker.addPosition(down.uptimeMillis, down.position)
                        var dragging = false
                        var lastX = down.position.x
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            tracker.addPosition(change.uptimeMillis, change.position)
                            if (!dragging) {
                                val dx = change.position.x - down.position.x
                                val dy = change.position.y - down.position.y
                                if (abs(dy) > slop && abs(dy) >= abs(dx)) return@awaitEachGesture
                                if (abs(dx) <= slop) continue
                                dragging = true
                                lastX = change.position.x
                            }
                            change.consume()
                            state.dragBy(change.position.x - lastX, widthPx)
                            lastX = change.position.x
                        }
                        if (dragging) state.settle(tracker.calculateVelocity().x)
                    }
                },
    ) {
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .background(Color.Black.copy(alpha = SCRIM_ALPHA * progress))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { state.close() },
                    )
                    .semantics { contentDescription = "close session menu" },
        )
        Column(
            modifier =
                Modifier.offset { IntOffset(((progress - 1f) * widthPx).roundToInt(), 0) }
                    .width(drawerWidth)
                    .fillMaxHeight()
                    .background(colors.background)
                    .border(1.dp, colors.border)
                    // Swallow taps on empty panel space instead of closing via the scrim.
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ChuText(title, style = typography.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            ChuText(
                subtitle,
                style = typography.labelSmall,
                color = colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            DrawerSectionHeader("SESSIONS")
            val labels = remember(sessions) { sessionLabels(sessions) }
            sessions.forEachIndexed { index, tab ->
                DrawerSessionRow(
                    tab = tab,
                    label = labels[index],
                    active = tab.id == activeTabId,
                    onSelect = {
                        onSelectSession(tab.id)
                        state.close()
                    },
                    onClose = { onCloseSession(tab.id) },
                )
            }
            ChuButton(
                onClick = {
                    onNewSession()
                    state.close()
                },
                modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
                variant = ChuButtonVariant.Outlined,
                bracketed = true,
                contentDescription = "open a new session on this host",
            ) {
                ChuText("+ new session", style = typography.label, color = colors.accent)
            }
            if (serverSessions != null) {
                ServerSessionsSection(
                    state = serverSessions,
                    openNames = remember(sessions) { sessions.mapNotNull { it.spec.multiplexerSessionName }.toSet() },
                    onOpen = onOpenServerSession,
                    onRefresh = onRefreshServerSessions,
                )
            }
            if (actions.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                DrawerSectionHeader("GO TO")
                actions.forEach { action ->
                    ChuText(
                        action.label,
                        style = typography.body,
                        modifier =
                            Modifier.fillMaxWidth()
                                .defaultMinSize(minHeight = 44.dp)
                                .clickable {
                                    state.close()
                                    action.onClick()
                                }
                                .padding(vertical = 10.dp),
                    )
                }
            }
        }
    }
}

private const val SCRIM_ALPHA = 0.45f

/**
 * Sessions that exist on the server but are not open in a tab here, e.g. ones
 * started from a PC or closed on the phone earlier. Tapping one opens it in a
 * new tab; sessions already open are listed under SESSIONS instead.
 */
@Composable
private fun ServerSessionsSection(
    state: DrawerServerSessionsState,
    openNames: Set<String>,
    onOpen: (DrawerServerSession) -> Unit,
    onRefresh: () -> Unit,
) {
    val colors = ChuColors.current
    val typography = ChuTypography.current
    val others = remember(state.sessions, openNames) { state.sessions.filter { it.name !in openNames } }
    Spacer(Modifier.height(4.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { DrawerSectionHeader("ON SERVER") }
        ChuText(
            if (state.loading) "…" else "↻",
            style = typography.label,
            color = colors.accent,
            modifier =
                Modifier.defaultMinSize(minWidth = 44.dp, minHeight = 44.dp)
                    .clickable(enabled = !state.loading, onClick = onRefresh)
                    .semantics { contentDescription = "refresh sessions on server" }
                    .padding(start = 16.dp, top = 12.dp),
        )
    }
    others.forEach { session ->
        ServerSessionRow(
            session = session,
            opening = state.opening == session.name,
            enabled = state.opening == null,
            onOpen = { onOpen(session) },
        )
    }
    val note =
        when {
            state.error != null -> state.error
            state.loading && state.sessions.isEmpty() -> "loading…"
            !state.loading && others.isEmpty() -> "no other sessions"
            else -> null
        }
    if (note != null) {
        ChuText(
            note,
            style = typography.labelSmall,
            color = if (state.error != null) colors.error else colors.textMuted,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ServerSessionRow(
    session: DrawerServerSession,
    opening: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
) {
    val colors = ChuColors.current
    val typography = ChuTypography.current
    val detail = if (opening) "opening…" else serverSessionDetail(session)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .border(1.dp, colors.border)
                .clickable(enabled = enabled, onClick = onOpen)
                .semantics { contentDescription = "open session ${session.name} in a new tab" }
                .padding(start = 10.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChuText("○ ", style = typography.label, color = colors.textMuted)
        Column(modifier = Modifier.weight(1f).padding(vertical = 8.dp)) {
            ChuText(session.name, style = typography.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail.isNotEmpty()) {
                ChuText(
                    detail,
                    style = typography.labelSmall,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** "2 windows · attached · /home/u/proj": attached means another client is using it. */
internal fun serverSessionDetail(session: DrawerServerSession): String =
    listOfNotNull(
            session.windowCount?.let { if (it == 1) "1 window" else "$it windows" },
            "attached".takeIf { session.attached },
            session.workingDirectory?.takeIf { it.isNotBlank() },
        )
        .joinToString(" · ")

/**
 * tmux session names, else the tab's name. Local shell tabs all share one name,
 * so repeated names get a position number to tell the rows apart.
 */
internal fun sessionLabels(sessions: List<TabSession>): List<String> {
    val base =
        sessions.map { tab ->
            tab.spec.multiplexerSessionName?.takeIf { it.isNotBlank() } ?: terminalTabDisplayLabel(tab)
        }
    val counts = base.groupingBy { it }.eachCount()
    val seen = HashMap<String, Int>()
    return base.map { label ->
        if (counts.getValue(label) == 1) {
            label
        } else {
            val n = seen.merge(label, 1, Int::plus)!!
            "$label $n"
        }
    }
}

@Composable
private fun DrawerSectionHeader(label: String) {
    val colors = ChuColors.current
    val typography = ChuTypography.current
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
        ChuText(
            "── $label",
            style = typography.labelSmall,
            color = colors.textSecondary,
            modifier = Modifier.background(colors.background),
        )
    }
}

@Composable
private fun DrawerSessionRow(
    tab: TabSession,
    label: String,
    active: Boolean,
    onSelect: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = ChuColors.current
    val typography = ChuTypography.current
    val state by tab.sessionState.collectAsState()
    val detail = state.title?.takeIf { it.isNotBlank() } ?: state.pwd?.takeIf { it.isNotBlank() }
    val dotColor =
        when (state.status) {
            SessionStatus.Connected -> colors.success
            SessionStatus.Connecting,
            SessionStatus.Reconnecting -> colors.accent
            SessionStatus.Disconnected,
            SessionStatus.Error -> colors.error
        }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .border(1.dp, if (active) colors.accent else colors.border)
                .clickable(onClick = onSelect)
                .padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChuText("● ", style = typography.label, color = dotColor)
        Column(modifier = Modifier.weight(1f).padding(vertical = 8.dp)) {
            ChuText(
                label,
                style = typography.body,
                color = if (active) colors.accent else colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail != null) {
                ChuText(
                    detail,
                    style = typography.labelSmall,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        ChuButton(
            onClick = onClose,
            modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
            variant = ChuButtonVariant.Ghost,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            contentDescription = "close $label",
        ) {
            ChuText("x", style = typography.label, color = colors.textMuted)
        }
    }
}
