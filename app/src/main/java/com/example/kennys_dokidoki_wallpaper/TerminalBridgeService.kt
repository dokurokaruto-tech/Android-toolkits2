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
        var lastStatusLine: String = "Offline"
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

    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollLoopJob: Job? = null
    private var liveSnapshotJob: Job? = null
    @Volatile
    private var consecutiveIdlePolls: Int = 0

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
                appendLog(if (isReadOnly) "Mode changed: Read-only" else "Mode changed: Safe archive allowed")
                DeviceProfileStore.syncRegistryAsync(applicationContext, liveBridgeOnline = isRunning, force = true)
                updateNotification()
                return START_STICKY
            }

            ACTION_POLL_NOW -> {
                consecutiveIdlePolls = 0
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
        consecutiveIdlePolls = 0
        lastError = null
        lastStatusLine = "Monitoring started (adaptive polling)"
        appendLog("Live Bridge started [${DeviceProfileStore.getDeviceNickname(applicationContext)}] (${DeviceProfileStore.getDriveTerminalPathLabel(applicationContext)})")
        DeviceProfileStore.syncRegistryAsync(applicationContext, liveBridgeOnline = true, force = true)
        updateNotification()

        pollLoopJob?.cancel()
        pollLoopJob = serviceScope.launch {
            while (isActive && isRunning) {
                val processed = runSinglePoll()
                consecutiveIdlePolls = LiveBridgePollPolicy.nextIdleCount(consecutiveIdlePolls, processed)
                val nextDelayMs = LiveBridgePollPolicy.nextDelayMs(
                    isScreenAgentArmed = LunarScreenAgentService.isArmed,
                    consecutiveIdlePolls = consecutiveIdlePolls
                )
                delay(nextDelayMs)
            }
        }

        liveSnapshotJob?.cancel()
        liveSnapshotJob = serviceScope.launch {
            while (isActive && isRunning) {
                if (LunarScreenAgentService.isArmed && !LunarScreenAgentService.isEmergencyStopped() && !isBusyProcessing) {
                    runCatchingCancellable {
                        TerminalLiveDriveWorker.pushLiveScreenSnapshotOnce(applicationContext)
                    }
                    delay(5_000L)
                } else {
                    delay(2_000L)
                }
            }
        }
    }

    private suspend fun runSinglePoll(): Boolean {
        if (isBusyProcessing) return false
        isBusyProcessing = true
        updateNotification()
        var processed = false
        try {
            val outcome = TerminalLiveDriveWorker.pollAndProcessOnce(
                context = applicationContext,
                readOnly = isReadOnly,
                onLog = { line -> appendLog(line) }
            )
            processed = outcome.processed
            lastCheckTimeMs = System.currentTimeMillis()
            lastError = null
            lastStatusLine = if (outcome.processed) {
                "Responded: ${outcome.summary}"
            } else {
                outcome.summary.ifBlank { "Monitoring (waiting for requests)" }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            lastCheckTimeMs = System.currentTimeMillis()
            val msg = e.message ?: "Drive check error"
            lastError = msg
            lastStatusLine = "Error: $msg"
            appendLog("ERROR: $msg")
        } finally {
            isBusyProcessing = false
            updateNotification()
        }
        return processed
    }

    private fun stopLoopInternal() {
        isRunning = false
        isBusyProcessing = false
        pollLoopJob?.cancel()
        pollLoopJob = null
        liveSnapshotJob?.cancel()
        liveSnapshotJob = null
        consecutiveIdlePolls = 0
        lastStatusLine = "Offline"
        if (LunarScreenAgentService.isArmed) LunarScreenAgentService.disarm("Live Bridge stopped")
        DeviceProfileStore.syncRegistryAsync(applicationContext, liveBridgeOnline = false, force = true)
        appendLog("Live Bridge stopped")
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
                    description = "LunarTerminal Drive Live Bridge status notification"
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
        val deviceNick = DeviceProfileStore.getDeviceNickname(this)
        val modeText = (if (isReadOnly) "Read-only" else "Safe Archive") + (if (LunarScreenAgentService.isArmed) " • Screen Agent ON" else "")
        val title = if (isBusyProcessing) {
            "Live Bridge [$deviceNick] Processing... ($modeText)"
        } else {
            "Live Bridge [$deviceNick] Monitoring ($modeText)"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_home_scripts)
            .setContentTitle(title)
            .setContentText(lastStatusLine)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun updateNotification() {
        if (!isRunning) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }
}
