package com.shahaabapps.filestorm.data.vault

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import com.shahaabapps.filestorm.MainActivity
import com.shahaabapps.filestorm.util.Formatters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Keeps a vault run going while the app is in the background, and shows what it
 * is doing. Encrypting a large folder takes long enough that it will always
 * outlive the screen being on.
 */
class VaultService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            VaultSession.cancel()
            return START_NOT_STICKY
        }
        // startForeground has to happen within a few seconds of being started,
        // even when there is nothing to do, or the system kills the process.
        startForeground(NOTIFICATION_ID, build("Preparing…", 0, true))

        // A killed run used to come back here on START_STICKY with a null
        // intent: a fresh VaultSession with no run, no master key (it only ever
        // lived in memory) and nothing to do — holding a four-hour wake lock
        // behind an ongoing notification the user could not dismiss.
        if (!VaultSession.run.value.active) {
            stopEverything()
            return START_NOT_STICKY
        }

        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FileStorm:vault")
                .apply { acquire(4 * 60 * 60 * 1000L) }
        }
        // A second start must not leave the first collector running.
        watcher?.cancel()
        watcher = scope.launch {
            VaultSession.run.collectLatest { run ->
                if (!run.active) {
                    // Stop on our own account rather than waiting to be told,
                    // so the notification cannot outlive the work.
                    stopEverything()
                    return@collectLatest
                }
                val p = run.progress
                val verb = if (run.locking) "Encrypting" else "Decrypting"
                val text = when (p.phase) {
                    VaultPhase.SCANNING -> "Looking through the folder…"
                    VaultPhase.RESUMING -> "Finishing interrupted work…"
                    VaultPhase.CLEANING -> "Tidying up…"
                    else -> buildString {
                        append("${p.fileIndex} of ${p.fileCount} · ")
                        append("${Formatters.bytes(p.bytesDone)} of ${Formatters.bytes(p.bytesTotal)}")
                        if (p.speedBps > 1.0) append(" · ${Formatters.speed(p.speedBps)}")
                        if (p.etaSeconds > 0) append(" · ${Formatters.eta(p.etaSeconds)} left")
                        if (p.failed > 0) append(" · ${p.failed} failed")
                    }
                }
                notify(build("$verb · $text", (p.fraction * 100).toInt(), p.phase == VaultPhase.SCANNING))
            }
        }
        // Never sticky: the master key is gone with the process, so a restart
        // could not resume anything even if it wanted to.
        return START_NOT_STICKY
    }

    private fun stopEverything() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun build(text: String, percent: Int, indeterminate: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancel = PendingIntent.getService(
            this, 1,
            Intent(this, VaultService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("File Storm vault")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setProgress(100, percent, indeterminate)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(
                        this, android.R.drawable.ic_menu_close_clear_cancel,
                    ),
                    "Stop", cancel,
                ).build()
            )
            .build()
    }

    private fun notify(notification: Notification) {
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Vault", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress while a folder is being encrypted or decrypted"
                setShowBadge(false)
            }
        )
    }

    override fun onDestroy() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "filestorm_vault"
        private const val NOTIFICATION_ID = 4413
        const val ACTION_CANCEL = "com.shahaabapps.filestorm.VAULT_CANCEL"

        fun start(context: Context) {
            runCatching {
                context.startForegroundService(Intent(context, VaultService::class.java))
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, VaultService::class.java)) }
        }
    }
}
