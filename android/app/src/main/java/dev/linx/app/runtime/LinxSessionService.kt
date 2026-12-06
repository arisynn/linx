package dev.linx.app.runtime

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
import dev.linx.app.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class LinxSessionService : Service() {

    companion object {
        private const val CHANNEL_ID = "linx_session_channel"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "dev.linx.app.ACTION_STOP_SESSION"
        private const val ACTION_STOP_SHARE = "dev.linx.app.ACTION_STOP_SCREEN_SHARE"

        fun start(context: Context) {
            val intent = Intent(context, LinxSessionService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LinxSessionService::class.java))
        }
    }

    private val notificationScope = CoroutineScope(Dispatchers.Main.immediate)
    private var promoted = false

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        notificationScope.launch {
            LinxScreenShare.url.collect {
                if (promoted) {
                    getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification())
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            LinxSessionManager.stopAll(applicationContext)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_STOP_SHARE && promoted) {
            LinxScreenShare.stop()
            return START_STICKY
        }
        val env = LinxEnvironment(applicationContext)
        var enableMic = intent != null && env.hasMicrophoneAccess()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val playback = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            try {
                val type = if (enableMic) playback or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else playback
                startForeground(NOTIF_ID, notification, type)
            } catch (error: SecurityException) {
                if (!enableMic) throw error
                enableMic = false
                startForeground(NOTIF_ID, notification, playback)
            }
        } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        promoted = true
        LinxAudioSession.configure(env, enableMic)
        return START_STICKY
    }

    override fun onDestroy() {
        promoted = false
        notificationScope.cancel()
        LinxScreenShare.stop()
        LinxAudioSession.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            val existing = mgr.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Linx Active Session",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Keeps terminal and Linux apps running in background"
                    setShowBadge(false)
                }
                mgr.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, LinxSessionService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val sharing = LinxScreenShare.url.value != null
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Linx")
            .setContentText(if (sharing) "Linux desktop sharing is active" else "Session active in background")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPending)
            .addAction(0, "Exit", stopPending)
        if (sharing) {
            val stopShare = Intent(this, LinxSessionService::class.java).apply { action = ACTION_STOP_SHARE }
            val sharePending = PendingIntent.getService(this, 2, stopShare, PendingIntent.FLAG_IMMUTABLE)
            notification.addAction(0, "Stop sharing", sharePending)
        }
        return notification.build()
    }
}
