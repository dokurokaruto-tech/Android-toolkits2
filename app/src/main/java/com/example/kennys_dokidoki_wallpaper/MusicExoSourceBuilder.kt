package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import java.io.File

/**
 * ExoPlayer 用の MediaSource / ClippingMediaSource と MediaSession 用メタデータを組み立てるビルダー。
 *
 * ローカルファイルは既定で DefaultDataSource から直接ストリーミングし、48MB RAM コピーを行わない。
 */
@OptIn(UnstableApi::class)
internal object MusicExoSourceBuilder {

    const val MEDIA_ID_INTRO = "clip_intro"
    const val MEDIA_ID_LOOP_A = "clip_loop_a"
    const val MEDIA_ID_LOOP_B = "clip_loop_b"
    const val MEDIA_ID_SINGLE = "clip_single"
    const val MEDIA_ID_NEXT_PREFIX = "next_queue:"
    private const val US_PER_MS = 1_000L

    fun nextTrackMediaId(trackId: String): String = "$MEDIA_ID_NEXT_PREFIX$trackId"

    fun parseNextTrackId(mediaId: String?): String? {
        if (mediaId.isNullOrBlank() || !mediaId.startsWith(MEDIA_ID_NEXT_PREFIX)) {
            return null
        }
        return mediaId.removePrefix(MEDIA_ID_NEXT_PREFIX).ifBlank { null }
    }

    fun buildMetadata(track: MusicTrack?): MediaMetadata {
        if (track == null) {
            return MediaMetadata.EMPTY
        }
        val builder = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
        val artPath = track.artPath?.takeIf { File(it).isFile }
            ?: track.thumbPath?.takeIf { File(it).isFile }
        if (artPath != null) {
            builder.setArtworkUri(Uri.fromFile(File(artPath)))
        }
        return builder.build()
    }

    fun buildTaggedSource(
        app: Context,
        file: File,
        ramBytes: ByteArray?,
        spec: PlaybackClipSpec,
        phase: ClipPassPhase,
        mediaId: String,
        track: MusicTrack? = null
    ): MediaSource {
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
        val dataSourceFactory: DataSource.Factory = if (ramBytes != null && ramBytes.isNotEmpty()) {
            DataSource.Factory { ByteArrayDataSource(ramBytes) }
        } else {
            DefaultDataSource.Factory(app)
        }
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .setMediaId(mediaId)
            .setMediaMetadata(buildMetadata(track))
            .build()
        val baseSource: MediaSource = ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
            .createMediaSource(mediaItem)

        // ループ折り返し時の AudioSink 不連続フラッシュによる無音を防ぐため enableInitialDiscontinuity=false を指定する
        return when (spec.kind) {
            PlaybackClipKind.CUSTOM_AB_LOOP -> {
                val startUs = if (phase == ClipPassPhase.INTRO_PASS && spec.hasIntroPass) {
                    spec.introStartUs
                } else {
                    spec.clipStartUs
                }
                val endUs = spec.clipEndUs ?: C.TIME_END_OF_SOURCE
                ClippingMediaSource(
                    baseSource,
                    startUs,
                    endUs,
                    /* enableInitialDiscontinuity = */ false,
                    /* allowDynamicClippingUpdates = */ false,
                    /* relativeToDefaultPosition = */ false
                )
            }
            PlaybackClipKind.LEADING_SILENCE_REPEAT -> {
                ClippingMediaSource(
                    baseSource,
                    spec.clipStartUs,
                    C.TIME_END_OF_SOURCE,
                    /* enableInitialDiscontinuity = */ false,
                    /* allowDynamicClippingUpdates = */ false,
                    /* relativeToDefaultPosition = */ false
                )
            }
            PlaybackClipKind.FULL -> baseSource
        }
    }

    /**
     * 通常キュー再生（REPEAT_ALL / SHUFFLE）時に ExoPlayer の次アイテムとして連結する MediaSource を生成する。
     * 冒頭無音が確定している曲は ClippingMediaSource で頭出し済みにして曲間を完全ギャップレスに繋ぐ。
     */
    fun buildNextQueueSource(
        app: Context,
        track: MusicTrack,
        file: File,
        knownSilenceMs: Long
    ): MediaSource {
        val hydrated = if (knownSilenceMs >= 0L) {
            track.copy(leadingSilenceMs = knownSilenceMs)
        } else {
            track
        }
        val startMs = MusicLeadingSilencePolicy.resolveStartMs(
            track = hydrated,
            durationMs = hydrated.durationMs,
            mode = TrackStartMode.NORMAL
        )
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .setMediaId(nextTrackMediaId(track.id))
            .setMediaMetadata(buildMetadata(hydrated))
            .build()
        val baseSource: MediaSource = ProgressiveMediaSource.Factory(
            DefaultDataSource.Factory(app),
            extractorsFactory
        ).createMediaSource(mediaItem)

        if (startMs <= 0L) {
            return baseSource
        }
        return ClippingMediaSource(
            baseSource,
            startMs * US_PER_MS,
            C.TIME_END_OF_SOURCE,
            /* enableInitialDiscontinuity = */ false,
            /* allowDynamicClippingUpdates = */ false,
            /* relativeToDefaultPosition = */ false
        )
    }
}
