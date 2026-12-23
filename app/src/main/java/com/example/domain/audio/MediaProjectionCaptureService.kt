package com.example.domain.audio

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.example.MainActivity
import com.example.R

class MediaProjectionCaptureService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_CAPTURE) {
            PlaybackAudioCaptureCoordinator.stopCaptureInternal(
                targetStatus = PlaybackCaptureStatus.IDLE,
                reason = getString(R.string.capture_status_idle),
            )
            stopForegroundSafely()
            stopSelf()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        val notification = buildOngoingNotification()
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
        } catch (t: Throwable) {
            PlaybackAudioCaptureCoordinator.markError(
                "Could not start media projection foreground service: ${t.message ?: t.javaClass.simpleName}",
            )
            stopSelf()
            return START_NOT_STICKY
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            PlaybackAudioCaptureCoordinator.markUnsupportedOs()
            stopForegroundSafely()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData = intent?.let {
            IntentCompat.getParcelableExtra(it, EXTRA_RESULT_DATA, Intent::class.java)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            PlaybackAudioCaptureCoordinator.markPermissionDenied(
                getString(R.string.capture_status_denied),
            )
            stopForegroundSafely()
            stopSelf()
            return START_NOT_STICKY
        }

        // Consent belongs to the exact source/session approved before this service was queued.
        val approvedMediaId = intent?.getStringExtra(EXTRA_CAPTURE_MEDIA_ID).orEmpty()
        if (!PlaybackAudioCaptureCoordinator.matchesPlaybackTarget(approvedMediaId)) {
            PlaybackAudioCaptureCoordinator.markError(
                "Capture start cancelled because the video or playback speed changed. Tap Capture Audio again.",
            )
            stopForegroundSafely()
            stopSelf()
            return START_NOT_STICKY
        }

        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        val projection = try {
            projectionManager?.getMediaProjection(resultCode, resultData)
        } catch (t: Throwable) {
            PlaybackAudioCaptureCoordinator.markError(
                "MediaProjection acquisition failed: ${t.message ?: t.javaClass.simpleName}",
            )
            stopForegroundSafely()
            stopSelf()
            return START_NOT_STICKY
        }

        if (projection == null) {
            PlaybackAudioCaptureCoordinator.markError("MediaProjection returned null")
            stopForegroundSafely()
            stopSelf()
            return START_NOT_STICKY
        }

        PlaybackAudioCaptureCoordinator.startWithProjection(
            context = applicationContext,
            projection = projection,
            onCaptureEnded = {
                stopForegroundSafely()
                stopSelf()
            },
        )

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (PlaybackAudioCaptureCoordinator.state.value.isCaptureActive) {
            PlaybackAudioCaptureCoordinator.stopCaptureInternal(
                targetStatus = PlaybackCaptureStatus.IDLE,
                reason = getString(R.string.capture_status_idle),
            )
        }
        super.onDestroy()
    }

    private fun stopForegroundSafely() {
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.capture_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.capture_notification_channel_description)
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildOngoingNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            1001,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, MediaProjectionCaptureService::class.java).apply {
            action = ACTION_STOP_CAPTURE
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1002,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_audio_capture)
            .setContentTitle(getString(R.string.capture_notification_title))
            .setContentText(getString(R.string.capture_notification_body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPendingIntent)
            .addAction(
                R.drawable.ic_notification_audio_capture,
                getString(R.string.capture_notification_action_stop),
                stopPendingIntent,
            )
            .build()
    }

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "playback_audio_capture_channel"
        const val NOTIFICATION_ID = 4207
        const val ACTION_START_CAPTURE = "com.example.domain.audio.ACTION_START_CAPTURE"
        const val ACTION_STOP_CAPTURE = "com.example.domain.audio.ACTION_STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_CAPTURE_MEDIA_ID = "extra_capture_media_id"

        fun startCapture(context: Context, resultCode: Int, resultData: Intent, captureMediaId: String) {
            val intent = Intent(context, MediaProjectionCaptureService::class.java).apply {
                action = ACTION_START_CAPTURE
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                putExtra(EXTRA_CAPTURE_MEDIA_ID, captureMediaId)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
