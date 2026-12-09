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
 * 音楽の大量 Google Drive 同期を画面オフ・省電力モードでも継続させる dataSync フォアグラウンドサービス。
 *
 *   [MusicDriveDiffSync] ──▶ sessionState (StateFlow)
 *                                   │
 *                                   v
 *                      MusicSyncForegroundService ──▶ 進捗通知 & キャンセル操作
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

        /** 同期開始時にフォアグラウンドサービスを起動する（制限環境での例外は安全に吸収する） */
        fun start(context: Context) {
            val app = context.applicationContext
            val intent = Intent(app, MusicSyncForegroundService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
            }
        }

        /** 同期終了時にフォアグラウンドサービスを停止する */
        fun stop(context: Context) {
            val app = context.applicationContext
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
            val title = tel.phaseTitle.ifBlank { "Google Drive と音楽を同期中..." }
            val detail = state.progressMessage.ifBlank { tel.detailMessage.ifBlank { "同期を準備しています..." } }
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
                    "キャンセル",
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
                "音楽クラウド同期",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Google Drive との音楽ファイル同期中に進捗を表示します"
                setShowBadge(false)
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.createNotificationChannel(channel)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        val initial = buildSyncNotification(this, MusicDriveDiffSync.sessionState.value)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, initial, fgsType)
        observeSession()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL_SYNC) {
            MusicDriveDiffSync.cancelBackgroundSync(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!MusicDriveDiffSync.isSyncRunning()) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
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
                    stopSelf()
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
