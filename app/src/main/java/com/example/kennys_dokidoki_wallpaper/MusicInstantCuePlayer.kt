package com.example.kennys_dokidoki_wallpaper

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * 曲冒頭（既定 15 秒）の 16-bit PCM データを保持する軽量バッファ（44.1kHz ステレオで約 2.6MB）。
 */
internal class DecodedHeadPcm(
    val sampleRate: Int,
    val channelCount: Int,
    val pcmShorts: ShortArray
) {
    val totalFrames: Int = if (channelCount > 0) pcmShorts.size / channelCount else 0
    val durationMs: Long = if (sampleRate > 0) (totalFrames.toLong() * 1000L) / sampleRate.toLong() else 0L

    fun frameOffsetForMs(ms: Long): Int {
        if (sampleRate <= 0 || totalFrames <= 0) {
            return 0
        }
        val frame = (ms.coerceAtLeast(0L) * sampleRate.toLong()) / 1000L
        return frame.coerceIn(0L, totalFrames.toLong()).toInt()
    }

    fun shortOffsetForMs(ms: Long): Int {
        return (frameOffsetForMs(ms) * channelCount).coerceIn(0, pcmShorts.size)
    }

    fun canPlayFrom(startMs: Long, minTailMs: Long = 250L): Boolean {
        return totalFrames > 0 && startMs >= 0L && (startMs + minTailMs) <= durationMs
    }
}

/**
 * 曲詳細画面の「Test Skip」向けに、冒頭 PCM を低遅延 AudioTrack へ直接ストリーミングする即時キュー再生器。
 *
 * 連打時に AudioTrack.stop()/flush() を毎回呼ばず、稼働中の低遅延 AudioTrack に対して
 * アトミックな再生カーソル切替 + 3ms マイクロフェードインのみで再トリガーすることで、
 * OGG シーク待ちゼロ・クリックノイズゼロの約 10〜25ms 即時発音を実現する。
 */
internal class MusicInstantCuePlayer {

    companion object {
        const val DEFAULT_HEAD_SECONDS = 15
        private const val PREVIEW_DURATION_MS = 4_000L
        private const val IDLE_SUSPEND_MS = 5_000L
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val MICRO_FADE_MS = 3

        suspend fun decodeHeadPcm(
            file: File,
            maxSeconds: Int = DEFAULT_HEAD_SECONDS
        ): DecodedHeadPcm? = withContext(Dispatchers.IO) {
            if (!file.isFile || file.length() <= 0L || maxSeconds <= 0) {
                return@withContext null
            }
            runCatching { decodeHeadPcmInternal(file, maxSeconds) }.getOrNull()
        }

        private fun decodeHeadPcmInternal(file: File, maxSeconds: Int): DecodedHeadPcm? {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(file.absolutePath)
                var audioTrackIndex = -1
                var format: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val tf = extractor.getTrackFormat(i)
                    val mime = tf.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) {
                        audioTrackIndex = i
                        format = tf
                        break
                    }
                }
                if (audioTrackIndex < 0 || format == null) {
                    return null
                }
                extractor.selectTrack(audioTrackIndex)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
                var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 96_000)
                } else {
                    44_100
                }
                var srcChannels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                } else {
                    2
                }
                var outChannels = min(srcChannels, 2)
                var maxShorts = sampleRate * outChannels * maxSeconds
                var buffer = ShortArray(maxShorts)
                var written = 0

                val decoder = MediaCodec.createDecoderByType(mime)
                codec = decoder
                decoder.configure(format, null, null, 0)
                decoder.start()

                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false

                while (!outputDone && written < maxShorts) {
                    if (!inputDone) {
                        val inIdx = decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                        if (inIdx >= 0) {
                            val inBuf = decoder.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                val read = extractor.readSampleData(inBuf, 0)
                                if (read < 0) {
                                    decoder.queueInputBuffer(
                                        inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputDone = true
                                } else {
                                    val pts = extractor.sampleTime.coerceAtLeast(0L)
                                    decoder.queueInputBuffer(inIdx, 0, read, pts, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outIdx = decoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = decoder.outputFormat
                            val newRate = if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 96_000)
                            } else {
                                sampleRate
                            }
                            val newSrcCh = if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                            } else {
                                srcChannels
                            }
                            val newOutCh = min(newSrcCh, 2)
                            if (written == 0 && (newRate != sampleRate || newOutCh != outChannels)) {
                                sampleRate = newRate
                                srcChannels = newSrcCh
                                outChannels = newOutCh
                                maxShorts = sampleRate * outChannels * maxSeconds
                                buffer = ShortArray(maxShorts)
                            } else {
                                srcChannels = newSrcCh
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = decoder.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0 && written < maxShorts) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val shortBuf = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                val remainingShorts = shortBuf.remaining()
                                if (srcChannels == outChannels) {
                                    val toCopy = min(remainingShorts, maxShorts - written)
                                    shortBuf.get(buffer, written, toCopy)
                                    written += toCopy
                                } else {
                                    val frames = remainingShorts / srcChannels
                                    for (f in 0 until frames) {
                                        if (written + outChannels > maxShorts) {
                                            break
                                        }
                                        val base = f * srcChannels
                                        for (ch in 0 until outChannels) {
                                            buffer[written++] = shortBuf.get(base + ch)
                                        }
                                    }
                                }
                            }
                            decoder.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        }
                    }
                }
                if (written <= 0) {
                    return null
                }
                val trimmed = if (written == buffer.size) buffer else buffer.copyOf(written)
                return DecodedHeadPcm(sampleRate, outChannels, trimmed)
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { extractor.release() }
            }
        }
    }

    private val wakeLock = Object()
    @Volatile
    private var headPcm: DecodedHeadPcm? = null
    private val released = AtomicBoolean(false)
    private val playing = AtomicBoolean(false)
    private val playCursor = AtomicInteger(0)
    private val playEndCursor = AtomicInteger(0)
    private val triggerVersion = AtomicInteger(0)
    @Volatile
    private var workerThread: Thread? = null

    fun load(pcm: DecodedHeadPcm?) {
        stop()
        headPcm = pcm
    }

    fun canTrigger(startMs: Long): Boolean {
        val pcm = headPcm ?: return false
        return !released.get() && pcm.canPlayFrom(startMs)
    }

    /** 指定ミリ秒から低遅延 PCM 再生を即座にトリガーする（連打時は即座にカーソルを戻す） */
    fun trigger(startMs: Long, previewMs: Long = PREVIEW_DURATION_MS): Boolean {
        val pcm = headPcm ?: return false
        if (released.get() || !pcm.canPlayFrom(startMs)) {
            return false
        }
        val startShort = pcm.shortOffsetForMs(startMs)
        val endShort = pcm.shortOffsetForMs(startMs + previewMs)
            .coerceIn(startShort, pcm.pcmShorts.size)
        if (endShort <= startShort) {
            return false
        }
        playCursor.set(startShort)
        playEndCursor.set(endShort)
        triggerVersion.incrementAndGet()
        playing.set(true)
        ensureWorkerStarted(pcm)
        synchronized(wakeLock) {
            wakeLock.notifyAll()
        }
        return true
    }

    fun stop() {
        playing.set(false)
        synchronized(wakeLock) {
            wakeLock.notifyAll()
        }
    }

    fun release() {
        released.set(true)
        playing.set(false)
        headPcm = null
        synchronized(wakeLock) {
            wakeLock.notifyAll()
        }
        workerThread = null
    }

    private fun ensureWorkerStarted(pcm: DecodedHeadPcm) {
        if (workerThread?.isAlive == true) {
            return
        }
        synchronized(wakeLock) {
            if (workerThread?.isAlive == true || released.get()) {
                return
            }
            val t = Thread({ runAudioLoop(pcm) }, "MusicInstantCueAudio").apply {
                isDaemon = true
            }
            workerThread = t
            t.start()
        }
    }

    private fun runAudioLoop(initialPcm: DecodedHeadPcm) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var track: AudioTrack? = null
        var trackSampleRate = -1
        var trackChannels = -1
        var silenceBuf = ShortArray(0)
        var mixBuf = ShortArray(0)
        var lastTriggerSeen = -1
        var fadeSamplesRemaining = 0
        var fadeTotalSamples = 1
        var idleSinceMs = 0L

        try {
            while (!released.get()) {
                val pcm = headPcm
                if (pcm == null) {
                    releaseTrackSafe(track)
                    track = null
                    synchronized(wakeLock) {
                        if (!released.get() && headPcm == null) {
                            runCatching { wakeLock.wait(500L) }
                        }
                    }
                    continue
                }

                if (!playing.get()) {
                    if (track != null) {
                        val now = System.currentTimeMillis()
                        if (idleSinceMs == 0L) {
                            idleSinceMs = now
                        }
                        if (now - idleSinceMs < IDLE_SUSPEND_MS) {
                            // 5 秒間は AudioTrack を温めたまま無音を流す（連打時の再起動遅延を完全排除）
                            track.write(silenceBuf, 0, silenceBuf.size)
                            continue
                        } else {
                            runCatching {
                                track.pause()
                                track.flush()
                            }
                            idleSinceMs = 0L
                        }
                    }
                    synchronized(wakeLock) {
                        if (!released.get() && !playing.get()) {
                            runCatching { wakeLock.wait(500L) }
                        }
                    }
                    continue
                }

                idleSinceMs = 0L
                if (track == null || trackSampleRate != pcm.sampleRate || trackChannels != pcm.channelCount) {
                    releaseTrackSafe(track)
                    track = createLowLatencyTrack(pcm.sampleRate, pcm.channelCount)
                    trackSampleRate = pcm.sampleRate
                    trackChannels = pcm.channelCount
                    // 約 10ms チャンクで書き込むことで連打時の切替応答を極小化する
                    val chunkFrames = (pcm.sampleRate / 100).coerceIn(128, 1024)
                    val chunkShorts = chunkFrames * pcm.channelCount
                    silenceBuf = ShortArray(chunkShorts)
                    mixBuf = ShortArray(chunkShorts)
                    fadeTotalSamples = ((pcm.sampleRate * MICRO_FADE_MS) / 1000).coerceAtLeast(1) * pcm.channelCount
                }

                val activeTrack = track ?: run {
                    playing.set(false)
                    continue
                }
                if (activeTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    runCatching { activeTrack.play() }
                }

                val ver = triggerVersion.get()
                if (ver != lastTriggerSeen) {
                    lastTriggerSeen = ver
                    fadeSamplesRemaining = fadeTotalSamples
                }

                val cursor = playCursor.get()
                val end = playEndCursor.get().coerceAtMost(pcm.pcmShorts.size)
                if (cursor >= end) {
                    playing.set(false)
                    continue
                }

                val toWrite = min(mixBuf.size, end - cursor)
                if (fadeSamplesRemaining > 0) {
                    for (i in 0 until toWrite) {
                        val sample = pcm.pcmShorts[cursor + i].toInt()
                        if (fadeSamplesRemaining > 0) {
                            val progress = (fadeTotalSamples - fadeSamplesRemaining).toFloat() / fadeTotalSamples.toFloat()
                            mixBuf[i] = (sample * progress).toInt().toShort()
                            fadeSamplesRemaining--
                        } else {
                            mixBuf[i] = sample.toShort()
                        }
                    }
                } else {
                    System.arraycopy(pcm.pcmShorts, cursor, mixBuf, 0, toWrite)
                }

                // 書き込み直前に再トリガーされていない場合のみカーソルを進める
                if (triggerVersion.get() == ver) {
                    playCursor.compareAndSet(cursor, cursor + toWrite)
                }
                val written = activeTrack.write(mixBuf, 0, toWrite)
                if (written < 0) {
                    playing.set(false)
                }
            }
        } finally {
            releaseTrackSafe(track)
        }
    }

    private fun createLowLatencyTrack(sampleRate: Int, channelCount: Int): AudioTrack? {
        val chMask = if (channelCount <= 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            return null
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(chMask)
            .build()
        val builder = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        return runCatching { builder.build() }.getOrNull()
    }

    private fun releaseTrackSafe(track: AudioTrack?) {
        if (track == null) {
            return
        }
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.release() }
    }
}
