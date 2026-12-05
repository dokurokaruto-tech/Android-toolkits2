package com.example.kennys_dokidoki_wallpaper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * ロック画面での再生・一時停止・曲送り・シーク・再生リスト（Favorite List）切替を実現する
 * MediaSession + MediaStyle フォアグラウンドサービス。
 */
class MusicPlaybackService : Service() {

    companion object {
        private const val CHANNEL_ID = "kennys_music_playback_channel"
        private const val CHANNEL_NAME = "Music Playback"
        private const val NOTIFICATION_ID = 4102
        private const val SESSION_TAG = "KennysMusicSession"
        private const val MAX_ART_PX = 512

        private const val ACTION_SYNC = "com.example.kennys_dokidoki_wallpaper.music.SYNC"
        private const val ACTION_PLAY_PAUSE = "com.example.kennys_dokidoki_wallpaper.music.PLAY_PAUSE"
        private const val ACTION_PREV = "com.example.kennys_dokidoki_wallpaper.music.PREV"
        private const val ACTION_NEXT = "com.example.kennys_dokidoki_wallpaper.music.NEXT"
        private const val ACTION_STOP = "com.example.kennys_dokidoki_wallpaper.music.STOP"

        fun ensureStarted(context: Context) {
            val app = context.applicationContext
            val intent = Intent(app, MusicPlaybackService::class.java).setAction(ACTION_SYNC)
            runCatching {
                ContextCompat.startForegroundService(app, intent)
            }
        }

        fun stopService(context: Context) {
            val app = context.applicationContext
            runCatching {
                app.stopService(Intent(app, MusicPlaybackService::class.java))
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null
    private var mediaSession: MediaSession? = null
    private var lastArtPath: String? = null
    private var cachedArtBitmap: Bitmap? = null
    private var lastNotifiedKey: String? = null
    private var startedForeground = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
        setupMediaSession()
        observePlaybackState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> MusicPlayerController.togglePlayPause(this)
            ACTION_PREV -> MusicPlayerController.previous(this)
            ACTION_NEXT -> MusicPlayerController.next(this)
            ACTION_STOP -> {
                MusicPlayerController.stop()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        publishNotification(MusicPlayerController.state.value, forceForeground = !startedForeground)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        collectJob?.cancel()
        serviceScope.cancel()
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        cachedArtBitmap?.recycle()
        cachedArtBitmap = null
        super.onDestroy()
    }

    private fun setupMediaSession() {
        val session = MediaSession(this, SESSION_TAG).apply {
            setSessionActivity(buildQueuePendingIntent())
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    if (!MusicPlayerController.state.value.isPlaying) {
                        MusicPlayerController.togglePlayPause(this@MusicPlaybackService)
                    }
                }

                override fun onPause() {
                    if (MusicPlayerController.state.value.isPlaying) {
                        MusicPlayerController.togglePlayPause(this@MusicPlaybackService)
                    }
                }

                override fun onSkipToNext() {
                    MusicPlayerController.next(this@MusicPlaybackService)
                }

                override fun onSkipToPrevious() {
                    MusicPlayerController.previous(this@MusicPlaybackService)
                }

                override fun onSeekTo(pos: Long) {
                    MusicPlayerController.seekTo(pos)
                }

                override fun onStop() {
                    MusicPlayerController.stop()
                    stopSelf()
                }
            })
            isActive = true
        }
        mediaSession = session
    }

    private fun observePlaybackState() {
        collectJob?.cancel()
        collectJob = serviceScope.launch {
            MusicPlayerController.state.collect { st ->
                updateMediaSession(st)
                val key = "${st.currentTrack?.id}:${st.currentTrack?.title}:${st.currentTrack?.artist}:" +
                    "${st.currentTrack?.artPath}:${st.isPlaying}:${st.queueLabel}"
                if (key != lastNotifiedKey || !startedForeground) {
                    lastNotifiedKey = key
                    publishNotification(st, forceForeground = !startedForeground)
                }
            }
        }
    }

    private fun updateMediaSession(st: MusicPlaybackState) {
        val session = mediaSession ?: return
        val track = st.currentTrack
        val art = resolveArtBitmap(track?.artPath ?: track?.thumbPath)

        val metaBuilder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, track?.title ?: "No Song")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, track?.artist ?: "")
            .putString(MediaMetadata.METADATA_KEY_ALBUM, st.queueLabel.removePrefix("#"))
            .putLong(MediaMetadata.METADATA_KEY_DURATION, st.durationMs.coerceAtLeast(0L))
        if (art != null && !art.isRecycled) {
            metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
        }
        session.setMetadata(metaBuilder.build())

        val pbState = if (st.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val speed = if (st.isPlaying) 1.0f else 0.0f
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_STOP

        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(pbState, st.positionMs.coerceAtLeast(0L), speed)
                .build()
        )
    }

    private fun publishNotification(st: MusicPlaybackState, forceForeground: Boolean) {
        val track = st.currentTrack
        val title = track?.title?.ifBlank { "No Title" } ?: "Music Player"
        val artist = track?.artist?.ifBlank { "" } ?: ""
        val subText = st.queueLabel.removePrefix("#")
        val art = resolveArtBitmap(track?.artPath ?: track?.thumbPath)

        val prevAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_music_prev),
            "Previous",
            buildServicePendingIntent(ACTION_PREV, 101)
        ).build()

        val playPauseIcon = if (st.isPlaying) R.drawable.ic_music_pause else R.drawable.ic_music_play
        val playPauseLabel = if (st.isPlaying) "Pause" else "Play"
        val playPauseAction = Notification.Action.Builder(
            Icon.createWithResource(this, playPauseIcon),
            playPauseLabel,
            buildServicePendingIntent(ACTION_PLAY_PAUSE, 102)
        ).build()

        val nextAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_music_next),
            "Next",
            buildServicePendingIntent(ACTION_NEXT, 103)
        ).build()

        val queueAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_music_playlist),
            "Playing Next",
            buildQueuePendingIntent()
        ).build()

        val mediaStyle = Notification.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2)
        mediaSession?.sessionToken?.let { token ->
            mediaStyle.setMediaSession(token)
        }

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_home_music)
            .setContentTitle(title)
            .setContentText(if (artist.isNotEmpty()) "$artist · $subText" else subText)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(st.isPlaying)
            .setContentIntent(buildQueuePendingIntent())
            .setDeleteIntent(buildServicePendingIntent(ACTION_STOP, 105))
            .addAction(prevAction)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .addAction(queueAction)
            .setStyle(mediaStyle)

        if (art != null && !art.isRecycled) {
            builder.setLargeIcon(art)
        }

        val notification = builder.build()
        if (forceForeground || st.isPlaying) {
            startedForeground = true
            runCatching {
                startForeground(NOTIFICATION_ID, notification)
            }.onFailure {
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, notification)
            }
        } else {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun buildServicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, MusicPlaybackService::class.java).setAction(action)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getService(this, requestCode, intent, flags)
    }

    private fun buildQueuePendingIntent(): PendingIntent {
        val intent = MusicQueueSheetActivity.createIntent(this)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(this, 104, intent, flags)
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(channel)
    }

    private fun resolveArtBitmap(path: String?): Bitmap? {
        if (path == lastArtPath && cachedArtBitmap?.isRecycled == false) {
            return cachedArtBitmap
        }
        cachedArtBitmap?.recycle()
        cachedArtBitmap = null
        lastArtPath = path
        if (path.isNullOrBlank()) {
            return null
        }
        val file = File(path)
        if (!file.isFile) {
            return null
        }
        val decoded = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (maxDim / sample > MAX_ART_PX) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }.getOrNull()
        cachedArtBitmap = decoded
        return decoded
    }
}
