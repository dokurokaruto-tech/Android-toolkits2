package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool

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
 * AudioFocus を奪わず音楽再生に重ねて即時発音する。
 */
internal object MusicTapSoundPlayer {

    private const val MAX_STREAMS = 4
    private const val DEFAULT_VOLUME = 0.85f

    private val lock = Any()
    private var pool: SoundPool? = null
    private var keypressId: Int = 0
    private var notesId: Int = 0
    private val loadedIds = HashSet<Int>()
    private var pendingSound: MusicTapSound = MusicTapSound.NONE

    fun preload(context: Context) {
        synchronized(lock) {
            ensureInitializedLocked(context.applicationContext)
        }
    }

    fun play(context: Context, sound: MusicTapSound) {
        if (sound == MusicTapSound.NONE) {
            return
        }
        synchronized(lock) {
            ensureInitializedLocked(context.applicationContext)
            val sp = pool ?: return
            val sampleId = sampleIdFor(sound)
            if (sampleId == 0) {
                return
            }
            if (sampleId in loadedIds) {
                sp.play(sampleId, DEFAULT_VOLUME, DEFAULT_VOLUME, 1, 0, 1.0f)
            } else {
                pendingSound = sound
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
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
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
                    pendingSound = MusicTapSound.NONE
                    loadedPool.play(sampleId, DEFAULT_VOLUME, DEFAULT_VOLUME, 1, 0, 1.0f)
                }
            }
        }
        keypressId = sp.load(app, R.raw.sfx_music_keypress, 1)
        notesId = sp.load(app, R.raw.sfx_music_notes, 1)
        pool = sp
    }
}
