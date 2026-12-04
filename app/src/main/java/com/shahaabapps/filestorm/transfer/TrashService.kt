package com.shahaabapps.filestorm.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.shahaabapps.filestorm.MainActivity
import com.shahaabapps.filestorm.data.TrashManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground service keeping a large trash operation alive with a live
 * notification.
 *
 * Moving 8,000 files to the trash is as long a job as copying them, but it was
 * the one bulk operation with nothing holding the process up, so Android was
 * free to kill it partway. TrashManager starts this only for batches big enough
 * to be worth it.
 */
class TrashService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Trash", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Progress of moving, restoring and emptying trash" }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val p = TrashManager.state.value
        startForeground(NOTIFICATION_ID, build(p.title.ifEmpty { "Working…" }, "", 0, true))
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FileStorm:trash")
                .apply { acquire(60 * 60 * 1000L) }
        }
        scope.launch {
            TrashManager.state.collectLatest { s ->
                if (!s.active) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return@collectLatest
                }
                val pct = (s.fraction * 100).toInt()
                val text = buildString {
                    append("${s.done} of ${s.total}")
                    if (s.failed > 0) append(" · ${s.failed} failed")
                }
                notify(build(s.title, text, pct, s.total <= 0))
            }
        }
        return START_NOT_STICKY
    }

    private fun notify(notification: Notification) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this, 4,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE
    )

    private fun build(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean,
    ): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("File Storm · $title")
            .setContentText(text)
            .setProgress(100, progress, indeterminate)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(contentIntent())
            .build()

    override fun onDestroy() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "trash"
        private const val NOTIFICATION_ID = 48

        fun start(context: Context) {
            val intent = Intent(context, TrashService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
