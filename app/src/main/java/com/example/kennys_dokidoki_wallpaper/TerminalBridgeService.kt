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

/**
 * TerminalHttpServer（127.0.0.1:8787）と CloudflaredTunnelManager（Quick Tunnel）を
 * バックグラウンド／スリープ中も安定稼働させる ForegroundService。
 * PC不要・追加アプリ不要でワンタップ起動し、通知バーからも即停止できる。
 */
class TerminalBridgeService : Service() {

    companion object {
        private const val CHANNEL_ID = "lunar_terminal_live_bridge"
        private const val NOTIFICATION_ID = 7871
        const val ACTION_START = "com.example.kennys_dokidoki_wallpaper.TERMINAL_BRIDGE_START"
        const val ACTION_STOP = "com.example.kennys_dokidoki_wallpaper.TERMINAL_BRIDGE_STOP"
        const val ACTION_UPDATE_MODE = "com.example.kennys_dokidoki_wallpaper.TERMINAL_BRIDGE_MODE"
        const val EXTRA_READ_ONLY = "extra_read_only"

        @Volatile
        private var activeServer: TerminalHttpServer? = null

        @Volatile
        private var activeTunnel: CloudflaredTunnelManager? = null

        @Volatile
        var lastError: String? = null
            private set

        val isRunning: Boolean
            get() = activeServer?.isRunning == true

        val currentToken: String
            get() = activeServer?.token ?: ""

        val currentPort: Int
            get() = activeServer?.boundPort ?: TerminalHttpServer.DEFAULT_PORT

        val isReadOnly: Boolean
            get() = activeServer?.readOnly ?: true

        val tunnelState: CloudflaredTunnelManager.TunnelState
            get() = activeTunnel?.state ?: CloudflaredTunnelManager.TunnelState.STOPPED

        val publicTunnelUrl: String
            get() = activeTunnel?.publicUrl ?: ""

        val tunnelStatusMessage: String
            get() = activeTunnel?.statusMessage ?: ""

        fun getRecentLogs(): List<String> = activeServer?.getRecentLogs() ?: emptyList()

        fun getRecentTunnelLogs(): List<String> = activeTunnel?.getRecentLogs() ?: emptyList()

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

        fun setReadOnly(readOnly: Boolean) {
            activeServer?.readOnly = readOnly
        }

        fun buildHandoffText(): String {
            val urlLine = publicTunnelUrl.ifBlank { "http://127.0.0.1:$currentPort" }
            val modeLabel = if (isReadOnly) "READ-ONLY（見るだけ）" else "READ-WRITE（.lunarterminal-trash への安全退避のみ許可）"
            return """
                私のAndroidスマホ（LunarTerminal Live Bridge）が稼働中です。ストレージの中身を確認して整理を手伝ってください。

                URL: $urlLine
                TOKEN: $currentToken
                モード: $modeLabel

                【使える主な GET エンドポイント（末尾に ?token=... を付与）】
                ・/health … 空き容量・モード確認
                ・/help … エンドポイント一覧
                ・/du?path=&depth=2 … フォルダ別容量集計
                ・/list?path=...&sort=size … フォルダ一覧
                ・/top?n=50 … 大容量ファイル上位
                ・/find?q=...&ext=...&min_mb=... … 条件検索
                ・/read?path=... / /hex?path=... … テキスト・バイナリ先頭確認
                ・/image?path=...&max_side=900 … 画像サムネイル (JPEG)
                ・/video_thumb?path=... … 動画フレームサムネイル (JPEG)
                ・/gallery?path=... … 写真・動画のブラウザ目視ギャラリー (HTML)
                ・/trash?path=...&ack=1 … 安全退避（READ-WRITE時のみ）
            """.trimIndent()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAllInternal()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_UPDATE_MODE -> {
                val ro = intent.getBooleanExtra(EXTRA_READ_ONLY, true)
                activeServer?.readOnly = ro
                updateNotification()
                return START_STICKY
            }

            else -> {
                val ro = intent?.getBooleanExtra(EXTRA_READ_ONLY, true) ?: true
                startAllInternal(ro)
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopAllInternal()
        super.onDestroy()
    }

    private fun startAllInternal(readOnly: Boolean) {
        ensureNotificationChannel()
        val notif = buildNotification(readOnly)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }

        if (activeServer?.isRunning == true) {
            activeServer?.readOnly = readOnly
            updateNotification()
            return
        }

        try {
            lastError = null
            // pcbridge と同じく 127.0.0.1 のみにバインドし、外部からは暗号化トンネル経由のみ許可
            val srv = TerminalHttpServer(
                context = applicationContext,
                port = TerminalHttpServer.DEFAULT_PORT,
                bindAllInterfaces = false,
                readOnly = readOnly
            )
            srv.start()
            activeServer = srv

            val tunnel = CloudflaredTunnelManager()
            activeTunnel = tunnel
            tunnel.start(applicationContext, srv.boundPort) { state, _, msg ->
                if (state == CloudflaredTunnelManager.TunnelState.ERROR) {
                    lastError = msg
                }
                updateNotification()
            }
            updateNotification()
        } catch (e: Exception) {
            lastError = e.message ?: "サーバー起動に失敗しました"
            stopAllInternal()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopAllInternal() {
        runCatching { activeTunnel?.stop() }
        activeTunnel = null
        runCatching { activeServer?.stop() }
        activeServer = null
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
                    description = "LunarTerminal リアルタイム探索サーバー稼働中の通知"
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(readOnly: Boolean): Notification {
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
        val modeText = if (readOnly) "読み取り専用" else "安全退避可"
        val title = when (tunnelState) {
            CloudflaredTunnelManager.TunnelState.CONNECTED -> "Live Bridge 接続中（$modeText）"
            CloudflaredTunnelManager.TunnelState.STARTING -> "Live Bridge トンネル接続中..."
            CloudflaredTunnelManager.TunnelState.ERROR -> "Live Bridge トンネルエラー"
            CloudflaredTunnelManager.TunnelState.STOPPED -> "Live Bridge 待機中"
        }
        val subtitle = when {
            publicTunnelUrl.isNotBlank() -> publicTunnelUrl
            tunnelStatusMessage.isNotBlank() -> tunnelStatusMessage
            else -> "タップして管理画面を開く"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_home_scripts)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "停止する", stopIntent)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(isReadOnly))
    }
}
