package com.jossephus.chuchu.service.terminal

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.jossephus.chuchu.MainActivity
import com.jossephus.chuchu.R
import com.jossephus.chuchu.data.repository.SettingsRepository
import com.jossephus.chuchu.ui.theme.GhosttyThemeRegistry

class SessionForegroundService : Service() {
    private var currentLabel: String? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var progress: TabProgress? = null
    private var inForeground = false

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        val repository = TerminalSessionRepository.getInstance(applicationContext as Application)
        serviceScope.launch {
            repository.notificationProgress.collect { next ->
                progress = next
                if (inForeground) repostNotification()
                // The system drops notification updates posted faster than a few per second.
                delay(PROGRESS_UPDATE_GAP_MS)
            }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun repostNotification() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val label = currentLabel ?: getString(R.string.notification_default_label)
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification(label)) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                inForeground = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_DISCONNECT -> {
                val app = applicationContext as Application
                runCatching {
                    TerminalSessionRepository.getInstance(app).disconnect()
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                val label = intent?.getStringExtra(EXTRA_LABEL)
                if (!label.isNullOrBlank()) {
                    currentLabel = label
                }
                val type =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    } else {
                        0
                    }
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    buildNotification(
                        currentLabel ?: getString(R.string.notification_default_label)
                    ),
                    type,
                )
                inForeground = true
                return START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        channel.description = getString(R.string.notification_channel_description)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(label: String): Notification {
        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

        val tapIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val tapPending = PendingIntent.getActivity(this, 0, tapIntent, pendingFlags)

        val disconnectIntent = Intent(this, SessionForegroundService::class.java)
            .setAction(ACTION_DISCONNECT)
        val disconnectPending = PendingIntent.getService(
            this,
            1,
            disconnectIntent,
            pendingFlags,
        )

        val notificationBuilder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(label)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(tapPending)
            .addAction(0, getString(R.string.notification_action_disconnect), disconnectPending)

        val shownProgress = progress
        if (shownProgress == null) {
            resolveNotificationColor()?.let { argb ->
                notificationBuilder
                    .setColor(argb)
                    .setColorized(true)
            }
        } else {
            // Not colorized: Android 16 only promotes plain notifications to the status bar.
            val report = shownProgress.progress
            notificationBuilder
                .setContentTitle(shownProgress.label)
                .setContentText(describeProgress(report))
                .setProgress(
                    100,
                    report.percent ?: 0,
                    report.state == TerminalProgress.State.Indeterminate,
                )
        }

        val notification =
            if (shownProgress != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                promotedProgressNotification(notificationBuilder.build(), shownProgress.progress)
            } else {
                notificationBuilder.build()
            }
        notification.flags = notification.flags or
            Notification.FLAG_ONGOING_EVENT or
            Notification.FLAG_NO_CLEAR
        return notification
    }

    /**
     * Android 16 "Live Update": a progress-styled notification that asks to be promoted, which
     * shows the percentage as a chip in the status bar. Devices or users that do not allow
     * promotion still get the ordinary progress notification.
     */
    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun promotedProgressNotification(base: Notification, report: TerminalProgress): Notification {
        val style =
            Notification.ProgressStyle()
                .setProgressIndeterminate(report.state == TerminalProgress.State.Indeterminate)
                .setProgress(report.percent ?: 0)
        progressColor(report.state)?.let { color ->
            style.setProgressSegments(listOf(Notification.ProgressStyle.Segment(100).setColor(color)))
        }
        return Notification.Builder.recoverBuilder(this, base)
            .setStyle(style)
            .setShortCriticalText(report.percent?.let { "$it%" } ?: "…")
            .addExtras(Bundle().apply { putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true) })
            .build()
    }

    private fun progressColor(state: TerminalProgress.State): Int? =
        when (state) {
            TerminalProgress.State.Error -> 0xFFE5484D.toInt()
            TerminalProgress.State.Paused -> 0xFFE5A50A.toInt()
            TerminalProgress.State.Normal, TerminalProgress.State.Indeterminate -> null
        }

    private fun describeProgress(report: TerminalProgress): String {
        val percent = report.percent?.let { "$it%" }
        val state =
            when (report.state) {
                TerminalProgress.State.Normal -> null
                TerminalProgress.State.Indeterminate -> getString(R.string.progress_in_progress)
                TerminalProgress.State.Error -> getString(R.string.progress_error)
                TerminalProgress.State.Paused -> getString(R.string.progress_paused)
            }
        return listOfNotNull(state, percent).joinToString("  ·  ")
    }

    private fun resolveNotificationColor(): Int? {
        val selectedTheme = SettingsRepository.getInstance(applicationContext).themeName.value
        GhosttyThemeRegistry.init(applicationContext)
        val theme = GhosttyThemeRegistry.getTheme(applicationContext, selectedTheme) ?: return null
        return theme.background.toArgb()
    }

    companion object {
        private const val CHANNEL_ID = "chuchu_terminal_session"
        private const val NOTIFICATION_ID = 2002
        private const val ACTION_START = "com.jossephus.chuchu.action.START_SESSION_SERVICE"
        private const val ACTION_STOP = "com.jossephus.chuchu.action.STOP_SESSION_SERVICE"
        private const val ACTION_DISCONNECT = "com.jossephus.chuchu.action.DISCONNECT_SESSION"
        private const val EXTRA_LABEL = "extra_label"
        private const val PROGRESS_UPDATE_GAP_MS = 500L
        /** Notification.EXTRA_REQUEST_PROMOTED_ONGOING; the SDK stubs here do not carry it yet. */
        private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

        fun start(context: Context, label: String) {
            val intent = Intent(context, SessionForegroundService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_LABEL, label)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            val stopIntent = Intent(context, SessionForegroundService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(stopIntent) }
            context.stopService(Intent(context, SessionForegroundService::class.java))
        }
    }
}
