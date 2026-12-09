package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi

/**
 * MediaSession（ロック画面・通知コントロール・Bluetooth イヤホン操作）と
 * MusicPlayerController（独自キュー・A-B ループ時間軸・フェード制御）を橋渡しする ForwardingPlayer。
 */
@OptIn(UnstableApi::class)
internal class MusicSessionPlayer(
    context: Context,
    delegate: Player
) : ForwardingPlayer(delegate) {

    private val appContext = context.applicationContext

    override fun getAvailableCommands(): Player.Commands {
        val base = super.getAvailableCommands()
        val hasQueue = MusicPlayerController.state.value.queue.isNotEmpty()
        val builder = base.buildUpon()
            .add(Player.COMMAND_PLAY_PAUSE)
            .add(Player.COMMAND_STOP)
            .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
            .add(Player.COMMAND_GET_METADATA)
        if (hasQueue) {
            builder
                .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        }
        return builder.build()
    }

    override fun isCommandAvailable(command: Int): Boolean {
        return getAvailableCommands().contains(command)
    }

    override fun hasNextMediaItem(): Boolean {
        return MusicPlayerController.state.value.queue.isNotEmpty()
    }

    override fun hasPreviousMediaItem(): Boolean {
        return MusicPlayerController.state.value.queue.isNotEmpty()
    }

    override fun play() {
        MusicPlayerController.playFromSession(appContext)
    }

    override fun pause() {
        MusicPlayerController.pauseFromSession()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) {
            MusicPlayerController.playFromSession(appContext)
        } else {
            MusicPlayerController.pauseFromSession()
        }
    }

    override fun stop() {
        // MediaSession / OS / Bluetooth からの停止要求でユーザーのキューや再生リスト名が消えないよう一時停止に留める
        MusicPlayerController.pauseFromSession()
    }

    override fun seekTo(positionMs: Long) {
        MusicPlayerController.seekTo(positionMs)
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        MusicPlayerController.seekTo(positionMs)
    }

    override fun seekToNext() {
        MusicPlayerController.next(appContext)
    }

    override fun seekToNextMediaItem() {
        MusicPlayerController.next(appContext)
    }

    override fun seekToPrevious() {
        MusicPlayerController.previous(appContext)
    }

    override fun seekToPreviousMediaItem() {
        MusicPlayerController.previous(appContext)
    }

    override fun getDuration(): Long {
        val full = MusicPlayerController.currentFullDurationMs()
        return if (full > 0L) full else C.TIME_UNSET
    }

    override fun getCurrentPosition(): Long {
        return MusicPlayerController.getLivePositionMs()
    }

    override fun getMediaMetadata(): MediaMetadata {
        return MusicExoSourceBuilder.buildMetadata(MusicPlayerController.state.value.currentTrack)
    }
}
