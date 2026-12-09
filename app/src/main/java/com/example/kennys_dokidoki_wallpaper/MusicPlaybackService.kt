package com.example.kennys_dokidoki_wallpaper

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Android 標準のバックグラウンド音楽再生・メディアセッションサービス。
 *
 *   [SystemUI / ロック画面 / Bluetooth イヤホン]
 *                      │
 *                      v
 *        MusicPlaybackService (MediaSessionService)
 *                      │
 *                      v
 *          MusicSessionPlayer ──▶ MusicPlayerController (ExoPlayer)
 *
 * ライブ壁紙がオフの状態やメモリ逼迫時でも OS の mediaPlayback フォアグラウンド枠で保護される。
 */
@OptIn(UnstableApi::class)
class MusicPlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null

    companion object {
        private const val REQ_SESSION_ACTIVITY = 42081

        @Volatile
        private var activeInstance: MusicPlaybackService? = null

        /** 2 台待機体制でアクティブ ExoPlayer が入れ替わった際、MediaSession（ロック画面・Bluetooth）の接続先を差し替える */
        internal fun onActivePlayerSwapped(newPlayer: ExoPlayer) {
            val service = activeInstance ?: return
            val session = service.mediaSession ?: return
            runCatching {
                session.setPlayer(MusicSessionPlayer(service, newPlayer))
            }
        }

        /** 再生開始時に MediaSessionService を起動して OS 標準のバックグラウンド再生枠へ登録する */
        fun ensureStarted(context: Context) {
            val app = context.applicationContext
            val intent = Intent(app, MusicPlaybackService::class.java)
            val started = runCatching { app.startService(intent) }.isSuccess
            if (!started && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { app.startForegroundService(intent) }
            }
        }

        /** 完全停止時にサービスを終了して通知・セッションを片付ける */
        fun stopIfRunning(context: Context) {
            val app = context.applicationContext
            runCatching {
                app.stopService(Intent(app, MusicPlaybackService::class.java))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        val exo = MusicPlayerController.ensurePlayerForService(this) ?: return
        val sessionPlayer = MusicSessionPlayer(this, exo)
        val openIntent = Intent(this, MusicActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val sessionActivity = PendingIntent.getActivity(
            this,
            REQ_SESSION_ACTIVITY,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        mediaSession = MediaSession.Builder(this, sessionPlayer)
            .setSessionActivity(sessionActivity)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!MusicPlayerController.state.value.isPlaying) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }
}
