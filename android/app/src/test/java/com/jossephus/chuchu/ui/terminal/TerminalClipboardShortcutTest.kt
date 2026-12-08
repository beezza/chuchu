package com.jossephus.chuchu.ui.terminal

import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28, 35])
class TerminalClipboardShortcutTest {
    private val shortcutMods = KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON

    @Test
    fun clipboardChordsNeverReachTheRemoteEvenWhenModifiersAreReleasedFirst() {
        for (throughIme in listOf(false, true)) {
            for (keyCode in listOf(KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_V)) {
                val view = TerminalInputView(RuntimeEnvironment.getApplication())
                val remoteKeys = mutableListOf<Int>()
                view.onTerminalKey = { key, _, _, _, _ -> remoteKeys += key }
                view.onTerminalText = { error("Clipboard chord emitted terminal text: $it") }
                val connection = view.onCreateInputConnection(EditorInfo())
                val send = if (throughIme) connection::sendKeyEvent else view::dispatchKeyEvent

                send(keyEvent(KeyEvent.ACTION_DOWN, keyCode, shortcutMods))
                send(keyEvent(KeyEvent.ACTION_DOWN, keyCode, shortcutMods, repeat = 1))
                send(keyEvent(KeyEvent.ACTION_DOWN, keyCode, mods = 0, repeat = 2))
                send(keyEvent(KeyEvent.ACTION_UP, keyCode, mods = 0))

                assertEquals("Clipboard chord leaked remote keys", emptyList<Int>(), remoteKeys)
            }
        }
    }

    @Test
    fun holdingPasteDoesNotPasteAgainOnRepeatOrRelease() {
        val view = TerminalInputView(RuntimeEnvironment.getApplication())
        var pastes = 0
        var copies = 0
        view.onTerminalPaste = { pastes++ }
        view.onTerminalCopy = { copies++ }
        val mods = shortcutMods or KeyEvent.META_CAPS_LOCK_ON

        view.dispatchKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, mods))
        view.dispatchKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, mods, repeat = 1))
        view.dispatchKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_V, mods = 0))
        assertEquals(1, pastes)
        assertEquals(0, copies)

        view.dispatchKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, mods))
        view.dispatchKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_V, mods))
        assertEquals(2, pastes)
    }

    @Test
    fun otherModifierCombinationsRemainTerminalInput() {
        val view = TerminalInputView(RuntimeEnvironment.getApplication())
        view.onTerminalCopy = { error("Other modifiers triggered copy") }
        view.onTerminalPaste = { error("Other modifiers triggered paste") }
        val remoteActions = mutableListOf<Int>()
        view.onTerminalKey = { _, _, _, action, _ -> remoteActions += action }
        for (mods in listOf(
            0,
            KeyEvent.META_SHIFT_ON,
            KeyEvent.META_CTRL_ON,
            shortcutMods or KeyEvent.META_ALT_ON,
            shortcutMods or KeyEvent.META_META_ON,
        )) {
            for (keyCode in listOf(KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_V)) {
                remoteActions.clear()
                view.dispatchKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, keyCode, mods))
                view.dispatchKeyEvent(keyEvent(KeyEvent.ACTION_UP, keyCode, mods))
                assertEquals(listOf(GhosttyKeyAction.Press, GhosttyKeyAction.Release), remoteActions)
            }
        }
    }

    @Test
    fun missingShortcutReleaseDoesNotSwallowTheNextPlainKeyPress() {
        val view = TerminalInputView(RuntimeEnvironment.getApplication())
        val remoteActions = mutableListOf<Int>()
        view.onTerminalKey = { _, _, _, action, _ -> remoteActions += action }
        view.dispatchKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, shortcutMods))

        view.dispatchKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, mods = 0))
        view.dispatchKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_C, mods = 0))
        assertEquals(listOf(GhosttyKeyAction.Press, GhosttyKeyAction.Release), remoteActions)
    }

    private fun keyEvent(action: Int, keyCode: Int, mods: Int, repeat: Int = 0) =
        KeyEvent(0, 0, action, keyCode, repeat, mods)
}
