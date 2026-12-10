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
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Drive 自動リアルタイム中継（Live Bridge）のフォアグラウンド監視サービス。
 * オンの間、10秒ごとに My digital record/terminal/inbox/live_cmd.json をチェックし、
 * Gemini からの画像・動画サムネ・バイナリ・一覧・安全退避リクエストへ自動応答する。
 */
class TerminalBridgeService : Service() {

    companion object {
        private const val CHANNEL_ID = "lunar_terminal_live_bridge"
        private const val NOTIFICATION_ID = 7871
        private const val POLL_INTERVAL_MS = 10_000L

        const val ACTION_START = "com.example.kennys_dokidoki_wallpaper.TERMINAL_BRIDGE_START"
        const val ACTION_STOP = "com.example.kennys_dokidoki_wallpaper.TERMINAL_BRIDGE_STOP"
        const val ACTION_UPDATE_MODE = "com.example.kennys_dokidoki_wallpaper.TERMINAL_BRIDGE_MODE"
        const val ACTION_POLL_NOW = "com.example.kennys_dokidoki_wallpaper.TERMINAL_BRIDGE_POLL_NOW"
        const val EXTRA_READ_ONLY = "extra_read_only"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isBusyProcessing: Boolean = false
            private set

        @Volatile
        var isReadOnly: Boolean = true
            private set

        @Volatile
        var lastCheckTimeMs: Long = 0L
            private set

        @Volatile
        var lastStatusLine: String = "オフライン"
            private set

        @Volatile
        var lastError: String? = null
            private set

        private val logsLock = Any()
        private val recentLogs = ArrayDeque<String>()

        fun getRecentLogs(): List<String> = synchronized(logsLock) { recentLogs.toList() }

        private fun appendLog(message: String) {
            val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            synchronized(logsLock) {
                recentLogs.addLast("[$stamp] $message")
                while (recentLogs.size > 80) recentLogs.removeFirst()
            }
        }

        fun start(context: Context, readOnly: Boolean) {
            val intent = Intent(context, TerminalBridgeService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_READ_ONLY, readOnly)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, TerminalBridgeService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        fun pollNow(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, TerminalBridgeService::class.java).apply {
                action = ACTION_POLL_NOW
            }
            runCatching { context.startService(intent) }
        }

        fun setReadOnly(readOnly: Boolean) {
            isReadOnly = readOnly
        }

        fun buildReadyMessage(): String {
            val modeLabel = if (isReadOnly) "読み取り専用（見るだけ）" else "安全退避を許可（.lunarterminal-trash）"
            return "LunarTerminal の Live Bridge（Drive 自動リアルタイム中継・$modeLabel）をオンにしたよ！My digital record/terminal/inbox/live_cmd.json にリクエストを置いてくれれば10秒以内に画像・動画サムネや中身を返すから、整理を始めよう！"
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollLoopJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopLoopInternal()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_UPDATE_MODE -> {
                isReadOnly = intent.getBooleanExtra(EXTRA_READ_ONLY, true)
                appendLog(if (isReadOnly) "モード変更: 読み取り専用" else "モード変更: 安全退避を許可")
                updateNotification()
                return START_STICKY
            }

            ACTION_POLL_NOW -> {
                if (isRunning && !isBusyProcessing) {
                    serviceScope.launch { runSinglePoll() }
                }
                return START_STICKY
            }

            else -> {
                val ro = intent?.getBooleanExtra(EXTRA_READ_ONLY, true) ?: true
                startLoopInternal(ro)
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopLoopInternal()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startLoopInternal(readOnly: Boolean) {
        isReadOnly = readOnly
        ensureNotificationChannel()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }

        if (isRunning && pollLoopJob?.isActive == true) {
            updateNotification()
            return
        }

        isRunning = true
        lastError = null
        lastStatusLine = "監視を開始しました（10秒ごと自動チェック）"
        appendLog("Live Bridge 監視開始（10秒間隔・Drive 自動中継）")
        updateNotification()

        pollLoopJob?.cancel()
        pollLoopJob = serviceScope.launch {
            while (isActive && isRunning) {
                runSinglePoll()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private suspend fun runSinglePoll() {
        if (isBusyProcessing) return
        isBusyProcessing = true
        updateNotification()
        try {
            val outcome = TerminalLiveDriveWorker.pollAndProcessOnce(
                context = applicationContext,
                readOnly = isReadOnly,
                onLog = { line -> appendLog(line) }
            )
            lastCheckTimeMs = System.currentTimeMillis()
            lastError = null
            lastStatusLine = if (outcome.processed) {
                "応答完了: ${outcome.summary}"
            } else {
                outcome.summary.ifBlank { "監視中（新着リクエスト待機）" }
            }
        } catch (e: Exception) {
            lastCheckTimeMs = System.currentTimeMillis()
            val msg = e.message ?: "Drive チェックエラー"
            lastError = msg
            lastStatusLine = "エラー: $msg"
            appendLog("ERROR: $msg")
        } finally {
            isBusyProcessing = false
            updateNotification()
        }
    }

    private fun stopLoopInternal() {
        isRunning = false
        isBusyProcessing = false
        pollLoopJob?.cancel()
        pollLoopJob = null
        lastStatusLine = "オフライン"
        appendLog("Live Bridge を停止しました")
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Terminal Live Bridge",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "LunarTerminal Drive 自動リアルタイム中継の稼働通知"
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, ScriptsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TerminalBridgeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val modeText = if (isReadOnly) "読み取り専用" else "安全退避可"
        val title = if (isBusyProcessing) {
            "Live Bridge 処理中...（$modeText）"
        } else {
            "Live Bridge 監視中（$modeText）"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_home_scripts)
            .setContentTitle(title)
            .setContentText(lastStatusLine)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "停止する", stopIntent)
            .build()
    }

    private fun updateNotification() {
        if (!isRunning) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }
}
