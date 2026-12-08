package com.example.kennys_dokidoki_wallpaper

internal enum class PlaybackStartKind {
    FRESH_TRACK,
    RESUME_PAUSED
}

internal enum class StartVolumeMode {
    FULL_IMMEDIATE,
    FADE_IN
}

/**
 * 再生開始時の音量立ち上げポリシー。
 * 新規曲の頭出しは 100% 即時再生、一時停止からの再開のみフェードインを適用する。
 */
internal object MusicPlaybackFadePolicy {

    const val FULL_VOLUME = 1f
    const val SILENT_VOLUME = 0f

    fun resolveStartMode(kind: PlaybackStartKind): StartVolumeMode {
        return when (kind) {
            PlaybackStartKind.FRESH_TRACK -> StartVolumeMode.FULL_IMMEDIATE
            PlaybackStartKind.RESUME_PAUSED -> StartVolumeMode.FADE_IN
        }
    }

    fun initialVolume(mode: StartVolumeMode): Float {
        return when (mode) {
            StartVolumeMode.FULL_IMMEDIATE -> FULL_VOLUME
            StartVolumeMode.FADE_IN -> SILENT_VOLUME
        }
    }
}
