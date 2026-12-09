package com.example.kennys_dokidoki_wallpaper

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * ローカル音声ファイルから波形表示用のピーク振幅配列（0f..1f）を抽出するユーティリティ。
 * MediaExtractor + MediaCodec で 16-bit PCM をストリーム復号しながらビン単位で最大振幅を集計し、
 * ファイル同一性キーでメモリ内キャッシュする。
 */
internal object MusicWaveformExtractor {

    const val DEFAULT_BIN_COUNT = 2048
    private const val MAX_CACHE_ENTRIES = 12
    private const val DEQUEUE_TIMEOUT_US = 10_000L

    private data class CacheKey(
        val path: String,
        val length: Long,
        val lastModified: Long,
        val binCount: Int
    )

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<CacheKey, FloatArray>(MAX_CACHE_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, FloatArray>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    suspend fun extractPeaks(
        file: File,
        fallbackDurationMs: Long,
        binCount: Int = DEFAULT_BIN_COUNT
    ): FloatArray? = withContext(Dispatchers.IO) {
        if (!file.isFile || file.length() <= 0L || binCount <= 0) {
            return@withContext null
        }
        val key = CacheKey(file.absolutePath, file.length(), file.lastModified(), binCount)
        synchronized(cacheLock) {
            cache[key]?.let { return@withContext it }
        }
        val decoded = runCatching {
            decodePeaksInternal(file, fallbackDurationMs, binCount)
        }.getOrNull() ?: return@withContext null

        synchronized(cacheLock) {
            cache[key] = decoded
        }
        decoded
    }

    /** ユニットテスト可能な純粋関数: 16-bit PCM サンプル配列から正規化ピークビン配列を生成する */
    fun computePeakBins(pcmSamples: ShortArray, sampleCount: Int, binCount: Int): FloatArray {
        val safeBins = binCount.coerceAtLeast(1)
        val peaks = FloatArray(safeBins)
        val count = sampleCount.coerceIn(0, pcmSamples.size)
        if (count == 0) {
            return peaks
        }
        var maxPeak = 0f
        for (i in 0 until count) {
            val bin = ((i.toLong() * safeBins) / count).toInt().coerceIn(0, safeBins - 1)
            val amp = abs(pcmSamples[i].toInt()) / 32768f
            if (amp > peaks[bin]) {
                peaks[bin] = amp
                if (amp > maxPeak) {
                    maxPeak = amp
                }
            }
        }
        return normalizePeaks(peaks, maxPeak)
    }

    internal fun normalizePeaks(rawPeaks: FloatArray, knownMax: Float = -1f): FloatArray {
        var maxVal = knownMax
        if (maxVal < 0f) {
            maxVal = 0f
            for (v in rawPeaks) {
                if (v > maxVal) {
                    maxVal = v
                }
            }
        }
        if (maxVal <= 1e-4f) {
            return rawPeaks
        }
        val out = FloatArray(rawPeaks.size)
        val inv = 1f / maxVal
        for (i in rawPeaks.indices) {
            out[i] = (rawPeaks[i] * inv).coerceIn(0f, 1f)
        }
        return out
    }

    private fun decodePeaksInternal(
        file: File,
        fallbackDurationMs: Long,
        binCount: Int
    ): FloatArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var audioTrackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val trackFormat = extractor.getTrackFormat(i)
                val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    format = trackFormat
                    break
                }
            }
            if (audioTrackIndex < 0 || format == null) {
                return null
            }
            extractor.selectTrack(audioTrackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val durationUs = when {
                format.containsKey(MediaFormat.KEY_DURATION) -> format.getLong(MediaFormat.KEY_DURATION)
                fallbackDurationMs > 0L -> fallbackDurationMs * 1_000L
                else -> 0L
            }
            if (durationUs <= 0L) {
                return null
            }

            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
            } else {
                44_100
            }
            var channelCount = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else {
                2
            }

            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            val peaks = FloatArray(binCount)
            var maxPeak = 0f
            var inputDone = false
            var outputDone = false
            val info = MediaCodec.BufferInfo()

            while (!outputDone) {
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
                                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                decoder.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = decoder.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = decoder.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val shortBuf = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val totalShorts = shortBuf.remaining()
                            val frameCount = totalShorts / channelCount
                            if (frameCount > 0) {
                                val basePtsUs = info.presentationTimeUs.coerceAtLeast(0L)
                                val usPerFrame = 1_000_000.0 / sampleRate.toDouble()
                                // 1フレームごとに全チャンネルの最大振幅を対応ビンへ集計
                                val stride = (frameCount / 64).coerceAtLeast(1)
                                var frame = 0
                                while (frame < frameCount) {
                                    val ptsUs = basePtsUs + (frame * usPerFrame).toLong()
                                    val bin = ((ptsUs * binCount) / durationUs).toInt().coerceIn(0, binCount - 1)
                                    var localPeak = 0f
                                    val baseShortIdx = frame * channelCount
                                    for (ch in 0 until channelCount) {
                                        val idx = baseShortIdx + ch
                                        if (idx < totalShorts) {
                                            val amp = abs(shortBuf.get(idx).toInt()) / 32768f
                                            if (amp > localPeak) {
                                                localPeak = amp
                                            }
                                        }
                                    }
                                    if (localPeak > peaks[bin]) {
                                        peaks[bin] = localPeak
                                        if (localPeak > maxPeak) {
                                            maxPeak = localPeak
                                        }
                                    }
                                    frame += stride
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
            return normalizePeaks(peaks, maxPeak)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
