package com.pestpoint.radioauto.tvcam.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.pestpoint.radioauto.tvcam.R

/**
 * Does nothing but exist. A separate, always-running foreground service from
 * [CameraOverlayService] (which still only runs on-demand while actively showing/resolving
 * something) — its only job is keeping this app's process alive and "recently used" so a
 * background-only Android TV box doesn't fully evict it from memory, keeping SHOW/HIDE triggers
 * responding instantly instead of paying a cold-start penalty (or missing the trigger entirely if
 * the process was gone). START_STICKY means the OS restarts it if it's ever killed under memory
 * pressure; [com.pestpoint.radioauto.tvcam.overlay.BootReceiver] restarts it after a reboot.
 */
class KeepAliveService : Service() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        // native WebRTC ready before the first webrtc_url show (saves ~1.5 s on the TV)
        NativeWebRtcView.prewarm(this)
    }

    // Every startForegroundService() call needs its own startForeground() within ~5s, not just the
    // first one that created the service — the receivers call it on every trigger, and on the
    // slower TV a trigger arriving while it was waking from standby crashed the whole process with
    // "did not then call Service.startForeground()". Repeating it here is cheap and idempotent.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val channel = NotificationChannel(NOTIFICATION_CHANNEL_ID, "Ενεργή σύνδεση", NotificationManager.IMPORTANCE_MIN)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification =
        Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .build()

    companion object {
        private const val NOTIFICATION_CHANNEL_ID = "keep_alive"
        private const val NOTIFICATION_ID = 2
    }
}
