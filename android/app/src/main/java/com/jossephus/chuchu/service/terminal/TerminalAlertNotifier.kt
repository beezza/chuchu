package com.jossephus.chuchu.service.terminal

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.jossephus.chuchu.MainActivity
import com.jossephus.chuchu.R

/**
 * Posts bells and OSC 9/777 notifications from tabs the user is not looking at. Kept apart from
 * [ProgramStatusNotifier] so a program going back to "working" does not clear an alert.
 */
class TerminalAlertNotifier(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    fun notify(tabId: String, label: String, alert: TerminalAlert) {
        if (!manager.areNotificationsEnabled()) return
        ensureChannel()
        val tapIntent =
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(ProgramStatusNotifier.EXTRA_TAB_ID, tabId)
            }
        val tap =
            PendingIntent.getActivity(
                context,
                notificationId(tabId),
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val (title, text) =
            when (alert) {
                TerminalAlert.Bell -> label to context.getString(R.string.terminal_alert_bell)
                is TerminalAlert.Notification ->
                    if (alert.title != null) alert.title to (alert.body ?: label) else label to alert.body.orEmpty()
            }
        val notification =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .apply { if (alert is TerminalAlert.Notification && alert.title != null) setSubText(label) }
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentIntent(tap)
                .build()
        runCatching { manager.notify(notificationId(tabId), notification) }
    }

    fun cancel(tabId: String) {
        manager.cancel(notificationId(tabId))
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val system = context.getSystemService(NotificationManager::class.java) ?: return
        if (system.getNotificationChannel(CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.terminal_alert_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            )
        channel.description = context.getString(R.string.terminal_alert_channel_description)
        // Alerts are for someone not looking at the phone.
        channel.enableVibration(true)
        system.createNotificationChannel(channel)
    }

    private fun notificationId(tabId: String): Int = NOTIFICATION_ID_BASE + (tabId.hashCode() and 0xffff)

    private companion object {
        const val CHANNEL_ID = "terminal_alerts"
        const val NOTIFICATION_ID_BASE = 0x7502_0000
    }
}
