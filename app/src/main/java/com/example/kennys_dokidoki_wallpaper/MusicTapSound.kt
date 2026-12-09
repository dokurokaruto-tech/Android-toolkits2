package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import java.util.concurrent.Executors

enum class MusicTapSound(val key: String, val label: String) {
    NONE("none", "Off"),
    KEYPRESS("keypress", "Keypress"),
    NOTES("notes", "Notes");

    companion object {
        fun fromKey(raw: String?): MusicTapSound {
            val clean = raw?.trim().orEmpty()
            return entries.firstOrNull { it.key.equals(clean, ignoreCase = true) } ?: NONE
        }
    }
}

/**
 * ミュージックプレイヤー専用ボタンタップ効果音の低遅延 SoundPool 再生ドライバ。
 * USAGE_MEDIA ストリームを使うことでマナーモード（バイブ／通知OFF）でも確実に発音し、
 * AudioFocus は奪わず音楽再生に重ねて鳴らす。
 */
internal object MusicTapSoundPlayer {

    private const val MAX_STREAMS = 4
    private const val DEFAULT_VOLUME = 0.85f

    private val lock = Any()
    private val sfxExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MusicTapSfx").apply { isDaemon = true }
    }
    private var pool: SoundPool? = null
    private var keypressId: Int = 0
    private var notesId: Int = 0
    private val loadedIds = HashSet<Int>()
    private var pendingSound: MusicTapSound = MusicTapSound.NONE
    private var pendingVolume: Float = DEFAULT_VOLUME

    fun preload(context: Context) {
        val app = context.applicationContext
        sfxExecutor.execute {
            synchronized(lock) {
                ensureInitializedLocked(app)
            }
        }
    }

    /**
     * SoundPool.play() の Binder IPC や初回ロードを専用スレッドへ逃がし、
     * メインスレッド上の曲切替・再生開始レスポンスを 1ms も遅延させない。
     */
    fun play(context: Context, sound: MusicTapSound, volume: Float = DEFAULT_VOLUME) {
        if (sound == MusicTapSound.NONE) {
            return
        }
        val clampedVol = volume.coerceIn(0f, 1f)
        if (clampedVol <= 0.001f) {
            return
        }
        val app = context.applicationContext
        sfxExecutor.execute {
            synchronized(lock) {
                ensureInitializedLocked(app)
                val sp = pool ?: return@synchronized
                val sampleId = sampleIdFor(sound)
                if (sampleId == 0) {
                    return@synchronized
                }
                if (sampleId in loadedIds) {
                    sp.play(sampleId, clampedVol, clampedVol, 1, 0, 1.0f)
                } else {
                    pendingSound = sound
                    pendingVolume = clampedVol
                }
            }
        }
    }

    private fun sampleIdFor(sound: MusicTapSound): Int = when (sound) {
        MusicTapSound.KEYPRESS -> keypressId
        MusicTapSound.NOTES -> notesId
        MusicTapSound.NONE -> 0
    }

    private fun ensureInitializedLocked(app: Context) {
        if (pool != null) {
            return
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val sp = SoundPool.Builder()
            .setMaxStreams(MAX_STREAMS)
            .setAudioAttributes(attrs)
            .build()
        sp.setOnLoadCompleteListener { loadedPool, sampleId, status ->
            if (status != 0) {
                return@setOnLoadCompleteListener
            }
            synchronized(lock) {
                loadedIds.add(sampleId)
                if (sampleId == sampleIdFor(pendingSound)) {
                    val vol = pendingVolume
                    pendingSound = MusicTapSound.NONE
                    loadedPool.play(sampleId, vol, vol, 1, 0, 1.0f)
                }
            }
        }
        keypressId = sp.load(app, R.raw.sfx_music_keypress, 1)
        notesId = sp.load(app, R.raw.sfx_music_notes, 1)
        pool = sp
    }
}
