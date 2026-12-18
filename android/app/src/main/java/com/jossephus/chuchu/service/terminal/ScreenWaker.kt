package com.jossephus.chuchu.service.terminal

import android.content.Context
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat

/**
 * Turns the screen on for a notification that arrives while it is off, so a phone lying next to
 * another screen shows what happened. The system turns it off again after its usual timeout.
 */
class ScreenWaker(private val context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)

    fun wakeIfOff() {
        val power = power ?: return
        if (power.isInteractive) return
        // Nothing would be on the lock screen to look at.
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        // The screen-bright lock is deprecated but remains the way for a non-activity component
        // to light the screen; ACQUIRE_CAUSES_WAKEUP is what turns it on (Android 14+ also
        // needs TURN_SCREEN_ON, declared in the manifest and revocable by the user).
        @Suppress("DEPRECATION")
        val lock =
            power.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "chuchu:alert",
            )
        lock.setReferenceCounted(false)
        lock.acquire(WAKE_MS)
    }

    private companion object {
        /** Long enough for the screen to come on; the display timeout takes over after that. */
        const val WAKE_MS = 3_000L
    }
}
