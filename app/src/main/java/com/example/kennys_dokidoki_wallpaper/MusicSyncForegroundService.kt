package com.example.kennys_dokidoki_wallpaper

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
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground dataSync service that keeps Google Drive music synchronization
 * running reliably even when the screen turns off or battery saver is active.
 *
 *   [MusicDriveDiffSync] ──▶ sessionState (StateFlow)
 *                                   │
 *                                   v
 *                      MusicSyncForegroundService ──▶ progress notification & cancel action
 */
class MusicSyncForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var observerJob: Job? = null
    private var lastNotifyMs: Long = 0L
    private var lastPhaseTitle: String = ""

    companion object {
        private const val CHANNEL_ID = "music_drive_sync_channel"
        private const val NOTIFICATION_ID = 42071
        private const val NOTIFY_MIN_INTERVAL_MS = 400L
        private const val REQ_OPEN_MUSIC = 42071
        private const val REQ_CANCEL_SYNC = 42072

        internal const val ACTION_CANCEL_SYNC =
            "com.example.kennys_dokidoki_wallpaper.action.CANCEL_MUSIC_SYNC"

        @Volatile
        private var isForegroundStarted: Boolean = false

        @Volatile
        private var stopRequested: Boolean = false

        /** Starts the foreground service when sync begins (safely ignores background start restrictions). */
        fun start(context: Context) {
            val app = context.applicationContext
            stopRequested = false
            val intent = Intent(app, MusicSyncForegroundService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
            }
        }

        /**
         * Stops the foreground service when sync ends.
         * If startForegroundService() was just called and the service has not yet entered
         * startForeground(), we defer stopping until onStartCommand() completes startForeground()
         * to prevent Android 12+ ForegroundServiceDidNotStartInTimeException on fast syncs.
         */
        fun stop(context: Context) {
            val app = context.applicationContext
            stopRequested = true
            if (!isForegroundStarted) {
                return
            }
            runCatching {
                app.stopService(Intent(app, MusicSyncForegroundService::class.java))
            }
        }

        internal fun buildSyncNotification(
            context: Context,
            state: MusicSyncSessionState
        ): Notification {
            ensureChannel(context)

            val openIntent = Intent(context, MusicActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPending = PendingIntent.getActivity(
                context,
                REQ_OPEN_MUSIC,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val cancelIntent = Intent(context, MusicSyncForegroundService::class.java).apply {
                action = ACTION_CANCEL_SYNC
            }
            val cancelPending = PendingIntent.getService(
                context,
                REQ_CANCEL_SYNC,
                cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val tel = state.telemetry
            val title = tel.phaseTitle.ifBlank { "Syncing music with Google Drive..." }
            val detail = state.progressMessage.ifBlank { tel.detailMessage.ifBlank { "Preparing sync..." } }
            val hasDeterminate = tel.totalCount > 0

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(detail)
                .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPending)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Cancel",
                    cancelPending
                )

            if (hasDeterminate) {
                val max = tel.totalCount.coerceAtLeast(1)
                val cur = tel.completedCount.coerceIn(0, max)
                builder.setProgress(max, cur, false)
            } else {
                builder.setProgress(0, 0, true)
            }
            return builder.build()
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                return
            }
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Music Cloud Sync",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress while syncing music files with Google Drive"
                setShowBadge(false)
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.createNotificationChannel(channel)
        }
    }

    private fun promoteToForeground() {
        ensureChannel(this)
        val initial = buildSyncNotification(this, MusicDriveDiffSync.sessionState.value)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, initial, fgsType)
        isForegroundStarted = true
    }

    override fun onCreate() {
        super.onCreate()
        promoteToForeground()
        observeSession()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always satisfy the startForegroundService() contract on every onStartCommand()
        // before calling stopSelf(), even when a tiny sync already finished.
        promoteToForeground()
        if (intent?.action == ACTION_CANCEL_SYNC) {
            MusicDriveDiffSync.cancelBackgroundSync(this)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (stopRequested || !MusicDriveDiffSync.isSyncRunning()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isForegroundStarted = false
        observerJob?.cancel()
        observerJob = null
        serviceScope.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun observeSession() {
        observerJob?.cancel()
        observerJob = serviceScope.launch {
            MusicDriveDiffSync.sessionState.collectLatest { state ->
                if (!state.running) {
                    if (isForegroundStarted) {
                        stopSelf()
                    }
                    return@collectLatest
                }
                val now = SystemClock.elapsedRealtime()
                val phaseChanged = state.telemetry.phaseTitle != lastPhaseTitle
                if (!phaseChanged && now - lastNotifyMs < NOTIFY_MIN_INTERVAL_MS) {
                    return@collectLatest
                }
                lastNotifyMs = now
                lastPhaseTitle = state.telemetry.phaseTitle
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.notify(NOTIFICATION_ID, buildSyncNotification(this@MusicSyncForegroundService, state))
            }
        }
    }
}
