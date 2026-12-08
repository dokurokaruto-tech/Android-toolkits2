package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class MusicLeadingSilencePolicyTest {

    private fun track(
        id: String = "t1",
        durationMs: Long = 180_000L,
        leadingSilenceMs: Long = MusicLeadingSilencePolicy.UNANALYZED_MS,
        loopEnabled: Boolean = false,
        loopStartMs: Long = 0L,
        loopEndMs: Long = 0L,
        ephemeral: Boolean = false
    ): MusicTrack {
        return MusicTrack(
            id = id,
            driveFileId = null,
            title = "Track $id",
            artist = "Artist",
            album = "Album",
            durationMs = durationMs,
            localPath = "/tmp/$id.ogg",
            artPath = null,
            driveFolderId = null,
            loopEnabled = loopEnabled,
            loopStartMs = loopStartMs,
            loopEndMs = loopEndMs,
            isEphemeralStream = ephemeral,
            leadingSilenceMs = leadingSilenceMs
        )
    }

    @Test
    fun detectsLeadingDigitalSilenceWithPreRoll() {
        val sampleRate = 44_100
        val channels = 2
        val scanner = MusicLeadingSilencePolicy.LeadingSilenceScanner(sampleRate, channels)
        val pcm = buildPcm16(
            sampleRate = sampleRate,
            channels = channels,
            silenceMs = 1_500,
            toneMs = 500,
            toneAmplitude = 0.4f
        )

        feedInChunks(scanner, pcm, sampleRate, channels, chunkBytes = 4096)

        assertTrue(scanner.isFinished())
        val skipMs = scanner.resultMs(durationMs = 10_000L)
        assertTrue("Expected ~1475ms, got $skipMs", skipMs in 1_450L..1_490L)
    }

    @Test
    fun ignoresSingleClickAndLowHissBeforeRealMusic() {
        val sampleRate = 44_100
        val channels = 1
        val scanner = MusicLeadingSilencePolicy.LeadingSilenceScanner(sampleRate, channels)
        val pcm = buildPcm16(
            sampleRate = sampleRate,
            channels = channels,
            silenceMs = 1_200,
            toneMs = 500,
            toneAmplitude = 0.03f,
            noiseAmplitude = 0.002f
        )
        // 先頭 0ms 付近に 1 サンプルだけのクリックノイズ（約 0.03）を混入する
        val clickSample = (0.03f * 32_767f).toInt().toShort()
        pcm[0] = (clickSample.toInt() and 0xFF).toByte()
        pcm[1] = ((clickSample.toInt() shr 8) and 0xFF).toByte()

        feedInChunks(scanner, pcm, sampleRate, channels, chunkBytes = 2048)

        val skipMs = scanner.resultMs(durationMs = 10_000L)
        assertTrue("Expected click to be ignored (~1175ms), got $skipMs", skipMs in 1_150L..1_195L)
    }

    @Test
    fun returnsZeroWhenSilenceIsTooShortOrEntireTrackIsSilent() {
        val sampleRate = 44_100
        val channels = 2

        val shortScanner = MusicLeadingSilencePolicy.LeadingSilenceScanner(sampleRate, channels)
        val shortPcm = buildPcm16(sampleRate, channels, silenceMs = 35, toneMs = 300, toneAmplitude = 0.5f)
        feedInChunks(shortScanner, shortPcm, sampleRate, channels, chunkBytes = 4096)
        assertEquals(0L, shortScanner.resultMs(durationMs = 10_000L))

        val silentScanner = MusicLeadingSilencePolicy.LeadingSilenceScanner(sampleRate, channels)
        val silentPcm = buildPcm16(sampleRate, channels, silenceMs = 2_000, toneMs = 0, toneAmplitude = 0f)
        feedInChunks(silentScanner, silentPcm, sampleRate, channels, chunkBytes = 4096)
        assertEquals(0L, silentScanner.resultMs(durationMs = 2_000L))
    }

    @Test
    fun analyzesRealWavFileDirectlyAndCachesResult() {
        val wavWithSilence = File.createTempFile("silence_test_", ".wav")
        val wavImmediate = File.createTempFile("immediate_test_", ".wav")
        try {
            writeWav16(wavWithSilence, sampleRate = 44_100, channels = 2, silenceMs = 1_200, toneMs = 1_500)
            writeWav16(wavImmediate, sampleRate = 44_100, channels = 2, silenceMs = 0, toneMs = 1_500)

            val skipMs = MusicLeadingSilenceAnalyzer.analyzeFile(wavWithSilence, durationMs = 2_700L)
            assertTrue("Expected ~1175ms for WAV, got $skipMs", skipMs in 1_150L..1_190L)
            assertEquals(skipMs, MusicLeadingSilenceAnalyzer.cachedSilenceMs(wavWithSilence))

            val immediateSkipMs = MusicLeadingSilenceAnalyzer.analyzeFile(wavImmediate, durationMs = 1_500L)
            assertEquals(0L, immediateSkipMs)
        } finally {
            wavWithSilence.delete()
            wavImmediate.delete()
        }
    }

    @Test
    fun resolvesStartAndPreviousBehaviorRespectingLeadingSilence() {
        val silentIntroTrack = track(
            durationMs = 120_000L,
            leadingSilenceMs = 4_000L,
            loopEnabled = true,
            loopStartMs = 15_000L,
            loopEndMs = 45_000L
        )

        assertEquals(
            4_000L,
            MusicLeadingSilencePolicy.resolveStartMs(silentIntroTrack, 120_000L, TrackStartMode.NORMAL)
        )
        assertEquals(
            15_000L,
            MusicLeadingSilencePolicy.resolveStartMs(silentIntroTrack, 120_000L, TrackStartMode.CUSTOM_LOOP)
        )
        // 無音終了後 1 秒しか再生していないなら前の曲へ戻る（4000ms > 3000ms でも誤爆しない）
        assertEquals(
            PrevAction.GO_PREVIOUS,
            MusicLeadingSilencePolicy.resolvePrevAction(
                positionMs = 5_000L,
                startMs = 4_000L,
                restartThresholdMs = 3_000L
            )
        )
        // 無音終了後 4 秒経過していれば曲頭（無音直後）へ戻す
        assertEquals(
            PrevAction.RESTART_TRACK,
            MusicLeadingSilencePolicy.resolvePrevAction(
                positionMs = 8_000L,
                startMs = 4_000L,
                restartThresholdMs = 3_000L
            )
        )
    }

    @Test
    fun selectsNextUnanalyzedSavedTracksForPrefetch() {
        val queue = listOf(
            track(id = "a", leadingSilenceMs = 120L),
            track(id = "b", leadingSilenceMs = MusicLeadingSilencePolicy.UNANALYZED_MS),
            track(id = "c", leadingSilenceMs = MusicLeadingSilencePolicy.UNANALYZED_MS, ephemeral = true),
            track(id = "d", leadingSilenceMs = MusicLeadingSilencePolicy.UNANALYZED_MS)
        )

        val targetsFrom0 = MusicLeadingSilencePolicy.prefetchTargets(queue, currentIndex = 0)
        assertEquals(listOf("b"), targetsFrom0.map { it.id })

        val targetsFrom3 = MusicLeadingSilencePolicy.prefetchTargets(queue, currentIndex = 3)
        assertEquals(listOf("b"), targetsFrom3.map { it.id })
        assertTrue(MusicLeadingSilencePolicy.shouldLateSkip(currentPosMs = 50L, detectedMs = 1_200L))
        assertFalse(MusicLeadingSilencePolicy.shouldLateSkip(currentPosMs = 1_150L, detectedMs = 1_200L))
    }

    @Test
    fun clampsEditableSkipAndFormatsHundredthsPrecision() {
        assertEquals(0L, MusicLeadingSilencePolicy.clampEditableSkipMs(-50L, 120_000L))
        assertEquals(1_460L, MusicLeadingSilencePolicy.clampEditableSkipMs(1_460L, 120_000L))
        assertEquals(4_000L, MusicLeadingSilencePolicy.clampEditableSkipMs(9_000L, 5_000L))

        assertEquals("0.00s", MusicLeadingSilencePolicy.formatSkipSeconds(0L))
        assertEquals("1.46s", MusicLeadingSilencePolicy.formatSkipSeconds(1_460L))
        assertEquals("0:00.01", MusicLeadingSilencePolicy.formatTimeHundredths(10L))
        assertEquals("2:05.79", MusicLeadingSilencePolicy.formatTimeHundredths(125_790L))
    }

    private fun buildPcm16(
        sampleRate: Int,
        channels: Int,
        silenceMs: Int,
        toneMs: Int,
        toneAmplitude: Float,
        noiseAmplitude: Float = 0f
    ): ByteArray {
        val silenceFrames = (sampleRate.toLong() * silenceMs / 1000L).toInt()
        val toneFrames = (sampleRate.toLong() * toneMs / 1000L).toInt()
        val totalFrames = silenceFrames + toneFrames
        val out = ByteArray(totalFrames * channels * 2)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        for (frame in 0 until totalFrames) {
            val value = if (frame < silenceFrames) {
                if (noiseAmplitude > 0f) {
                    val sign = if (frame % 2 == 0) 1f else -1f
                    (sign * noiseAmplitude * 32_767f).toInt().toShort()
                } else {
                    0.toShort()
                }
            } else {
                val t = (frame - silenceFrames).toDouble() / sampleRate.toDouble()
                (sin(2.0 * PI * 440.0 * t) * toneAmplitude * 32_767.0).toInt().toShort()
            }
            for (ch in 0 until channels) {
                bb.putShort(value)
            }
        }
        return out
    }

    private fun feedInChunks(
        scanner: MusicLeadingSilencePolicy.LeadingSilenceScanner,
        pcm: ByteArray,
        sampleRate: Int,
        channels: Int,
        chunkBytes: Int
    ) {
        val bytesPerFrame = channels * 2
        val alignedChunk = (chunkBytes / bytesPerFrame) * bytesPerFrame
        var offset = 0
        while (offset < pcm.size && !scanner.isFinished()) {
            val len = minOf(alignedChunk, pcm.size - offset)
            val slice = pcm.copyOfRange(offset, offset + len)
            val ptsMs = ((offset / bytesPerFrame).toLong() * 1000L) / sampleRate
            scanner.feed(slice, slice.size, ptsMs, PcmEncoding.PCM_16)
            offset += len
        }
    }

    private fun writeWav16(
        file: File,
        sampleRate: Int,
        channels: Int,
        silenceMs: Int,
        toneMs: Int
    ) {
        val pcm = buildPcm16(sampleRate, channels, silenceMs, toneMs, toneAmplitude = 0.5f)
        val byteRate = sampleRate * channels * 2
        val blockAlign = channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + pcm.size)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcm.size)
        }.array()

        FileOutputStream(file).use { out ->
            out.write(header)
            out.write(pcm)
        }
    }
}
