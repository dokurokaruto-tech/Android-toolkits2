package com.example.kennys_dokidoki_wallpaper

import android.media.MediaPlayer
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.File

@RunWith(AndroidJUnit4::class)
class MusicOnlineSearchServiceTest {

    companion object {
        private const val TAG = "MusicOnlineSearchTest"
        private const val TEST_QUERY = "YOASOBI"
        private const val MAX_PREPARE_MS = 30_000L
    }

    @Test
    fun searchAndPrepareYouTubeEphemeralStreamIsPlayable() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MusicOnlineSearchService.clearEphemeralCache(context)

        val results = MusicOnlineSearchService.search(
            context = context,
            addon = MusicSearchAddon.YOUTUBE_MUSIC,
            query = TEST_QUERY
        )
        assertTrue("YouTube Music search should return results", results.isNotEmpty())

        val item = results.first()
        val startMs = System.currentTimeMillis()
        val result = runCatching {
            MusicOnlineSearchService.prepareEphemeralStreamTrack(context, item)
        }
        val elapsedMs = System.currentTimeMillis() - startMs

        if (result.isFailure) {
            logNewPipeDiagnostics(item.sourceId)
            throw result.exceptionOrNull()!!
        }

        val track = result.getOrThrow()
        val audioFile = File(track.localPath)
        Log.d(TAG, "Prepared ${item.sourceId} (${audioFile.name}, ${audioFile.length()} bytes) in ${elapsedMs}ms")
        assertTrue("Audio file must exist: ${track.localPath}", audioFile.isFile)
        assertTrue("Audio file must be non-empty", audioFile.length() > 0L)
        assertTrue("Prepare took too long: ${elapsedMs}ms", elapsedMs < MAX_PREPARE_MS)

        // Android MediaPlayer で実際にデコード・再生準備できることを検証する
        val player = MediaPlayer()
        try {
            player.setDataSource(audioFile.absolutePath)
            player.prepare()
            val durationMs = player.duration
            Log.d(TAG, "MediaPlayer prepared successfully, duration=${durationMs}ms")
            assertTrue("Prepared audio duration must be positive", durationMs > 0)
        } finally {
            player.release()
        }
    }

    private fun logNewPipeDiagnostics(videoId: String) {
        runCatching {
            val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")
            Log.e(TAG, "audioStreams=${info.audioStreams.size}, videoStreams=${info.videoStreams.size}, hls=${info.hlsUrl}, dash=${info.dashMpdUrl}, errors=${info.errors.size}")
            for (err in info.errors) {
                Log.e(TAG, "info error: ${err.javaClass.name}: ${err.message}", err)
            }
        }.onFailure { exc ->
            Log.e(TAG, "diagnostic getInfo failed: ${exc.javaClass.name}: ${exc.message}", exc)
        }
    }
}
