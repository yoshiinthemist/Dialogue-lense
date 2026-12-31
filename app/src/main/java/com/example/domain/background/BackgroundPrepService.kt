package com.example.domain.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.MainActivity

/**
 * Lightweight Android foreground service that keeps DialogueLens scout transcription & translation
 * alive in the background when a video takes longer than 12 seconds to prepare, and posts a
 * tap-to-open "Ready to Watch" notification the moment opening speech bubbles are ready.
 */
class BackgroundPrepService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_READY -> {
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Your video" }
                val lines = intent.getIntExtra(EXTRA_READY_LINES, 0)
                stopForeground(STOP_FOREGROUND_REMOVE)
                postReadyNotification(this, title, lines)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Video" }
                val status = intent?.getStringExtra(EXTRA_STATUS).orEmpty().ifBlank {
                    "Scouts gathering dialogue & translating..."
                }
                val lines = intent?.getIntExtra(EXTRA_READY_LINES, 0) ?: 0
                ensureChannels(this)
                val notification = buildProgressNotification(this, title, status, lines)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        PROGRESS_NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    )
                } else {
                    startForeground(PROGRESS_NOTIFICATION_ID, notification)
                }
                return START_STICKY
            }
        }
    }

    companion object {
        private const val CHANNEL_PROGRESS_ID = "dialoguelens_bg_prep_progress"
        private const val CHANNEL_READY_ID = "dialoguelens_bg_prep_ready"
        private const val PROGRESS_NOTIFICATION_ID = 4101
        private const val READY_NOTIFICATION_ID = 4102

        private const val ACTION_UPDATE = "com.dialoguelens.action.BG_PREP_UPDATE"
        private const val ACTION_READY = "com.dialoguelens.action.BG_PREP_READY"
        private const val ACTION_STOP = "com.dialoguelens.action.BG_PREP_STOP"

        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_STATUS = "extra_status"
        private const val EXTRA_READY_LINES = "extra_ready_lines"

        const val BACKGROUND_HANDOFF_THRESHOLD_MS = 12_000L

        fun startOrUpdate(
            context: Context,
            title: String,
            statusText: String,
            readyLines: Int,
        ) {
            runCatching {
                ensureChannels(context)
                val intent = Intent(context, BackgroundPrepService::class.java).apply {
                    action = ACTION_UPDATE
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_STATUS, statusText)
                    putExtra(EXTRA_READY_LINES, readyLines)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun notifyReadyAndStop(
            context: Context,
            title: String,
            readyLines: Int,
        ) {
            runCatching {
                ensureChannels(context)
                postReadyNotification(context, title, readyLines)
                val stopIntent = Intent(context, BackgroundPrepService::class.java).apply {
                    action = ACTION_STOP
                }
                context.stopService(stopIntent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(PROGRESS_NOTIFICATION_ID)
                val stopIntent = Intent(context, BackgroundPrepService::class.java).apply {
                    action = ACTION_STOP
                }
                context.stopService(stopIntent)
            }
        }

        private fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_PROGRESS_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_PROGRESS_ID,
                        "Background Video Preparation",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "Shows progress while DialogueLens scouts prepare speech bubbles in the background."
                        setShowBadge(false)
                    }
                )
            }
            if (nm.getNotificationChannel(CHANNEL_READY_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_READY_ID,
                        "Video Ready to Watch",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ).apply {
                        description = "Alerts you when background dialogue preparation finishes so you can jump back in."
                    }
                )
            }
        }

        private fun launchAppPendingIntent(context: Context): PendingIntent {
            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                4100,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun buildProgressNotification(
            context: Context,
            title: String,
            statusText: String,
            readyLines: Int,
        ): Notification {
            val lineSuffix = if (readyLines > 0) " · $readyLines lines ready" else ""
            return NotificationCompat.Builder(context, CHANNEL_PROGRESS_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Preparing $title")
                .setContentText("$statusText$lineSuffix")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(0, 0, true)
                .setContentIntent(launchAppPendingIntent(context))
                .build()
        }

        private fun postReadyNotification(
            context: Context,
            title: String,
            readyLines: Int,
        ) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val detail = if (readyLines > 0) {
                "Tap to watch with manga speech bubbles ($readyLines lines ready)."
            } else {
                "Tap to start watching with live manga speech bubbles."
            }
            val notification = NotificationCompat.Builder(context, CHANNEL_READY_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Ready to watch: $title")
                .setContentText(detail)
                .setAutoCancel(true)
                .setContentIntent(launchAppPendingIntent(context))
                .build()
            nm.notify(READY_NOTIFICATION_ID, notification)
        }
    }
}
