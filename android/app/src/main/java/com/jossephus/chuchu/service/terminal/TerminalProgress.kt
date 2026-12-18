package com.jossephus.chuchu.service.terminal

/** A progress report from the remote program (OSC 9;4, as in ConEmu, Windows Terminal and Ghostty). */
data class TerminalProgress(val state: State, val percent: Int?) {
    enum class State { Normal, Error, Indeterminate, Paused }

    companion object {
        /** No report since the last poll. */
        const val UNCHANGED = -1

        /** Ghostty drops a report that is not refreshed within this long; a crashed program cannot clear its own. */
        const val STALE_AFTER_MS = 15_000L

        private const val NO_PERCENT = 0xff

        /**
         * Applies a native report code, `(state << 8) | percent`, to [previous]. Error and pause
         * without a percent keep the last one, so the bar stays where it stopped.
         */
        fun next(previous: TerminalProgress?, code: Int): TerminalProgress? {
            if (code == UNCHANGED) return previous
            val percent = (code and 0xff).takeIf { it != NO_PERCENT }?.coerceIn(0, 100)
            val state =
                when (code shr 8) {
                    1 -> State.Normal
                    2 -> State.Error
                    3 -> State.Indeterminate
                    4 -> State.Paused
                    else -> return null
                }
            return when (state) {
                State.Indeterminate -> TerminalProgress(state, null)
                State.Normal -> TerminalProgress(state, percent ?: 0)
                State.Error, State.Paused -> TerminalProgress(state, percent ?: previous?.percent)
            }
        }
    }
}

/** A tab's progress, labelled for the session notification. */
data class TabProgress(val label: String, val progress: TerminalProgress)
