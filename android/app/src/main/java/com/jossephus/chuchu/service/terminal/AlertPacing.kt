package com.jossephus.chuchu.service.terminal

/**
 * Decides which alerts of one tab reach the notification shade. A shell can ring on every
 * rejected keystroke, and some programs send a notification and a bell for the same event.
 */
class AlertPacing {
    private var lastShownAt: Long? = null
    private var lastBellAt: Long? = null

    fun allow(alert: TerminalAlert, nowMs: Long): Boolean {
        val sinceShown = lastShownAt?.let { nowMs - it }
        val allowed =
            when (alert) {
                TerminalAlert.Bell -> {
                    val sinceBell = lastBellAt?.let { nowMs - it }
                    (sinceShown == null || sinceShown >= SAME_EVENT_MS) &&
                        (sinceBell == null || sinceBell >= BELL_GAP_MS)
                }
                is TerminalAlert.Notification -> sinceShown == null || sinceShown >= NOTIFICATION_GAP_MS
            }
        if (allowed) {
            lastShownAt = nowMs
            if (alert == TerminalAlert.Bell) lastBellAt = nowMs
        }
        return allowed
    }

    companion object {
        /** A bell this soon after another alert belongs to the same event. */
        const val SAME_EVENT_MS = 2_000L
        const val BELL_GAP_MS = 30_000L
        const val NOTIFICATION_GAP_MS = 1_000L
    }
}
