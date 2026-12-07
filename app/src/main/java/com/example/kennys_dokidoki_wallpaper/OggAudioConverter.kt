package com.example.kennys_dokidoki_wallpaper

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Android 標準の MediaExtractor / MediaCodec / MediaMuxer (API 29+ MUXER_OUTPUT_OGG) を使い、
 * 外部ネイティブライブラリなしで任意音声（.m4a / .mp3 / .webm 等）を Ogg Opus (.ogg) へ変換するドライバ。
 *
 * - 入力が既に Opus (WebM 等) の場合は無劣化高速リマックス
 * - 入力が AAC / MP3 等の場合は PCM デコード → 48kHz ステレオ変換 → Opus エンコード → OGG 出力
 */
internal object OggAudioConverter {

    private const val TARGET_SAMPLE_RATE = 48_000
    private const val TARGET_CHANNELS = 2
    private const val TARGET_BITRATE = 128_000
    private const val TIMEOUT_US = 10_000L
    private const val REMUX_BUF_SIZE = 256 * 1024

    fun convertToOgg(inputFile: File, outputOggFile: File) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IOException("OGG 変換には Android 10 (API 29) 以上が必要です。")
        }
        if (!inputFile.isFile || inputFile.length() <= 0L) {
            throw IOException("変換元音声ファイルが見つかりません。")
        }
        outputOggFile.parentFile?.mkdirs()

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(inputFile.absolutePath)
            val audioTrackIdx = findAudioTrackIndex(extractor)
            if (audioTrackIdx < 0) {
                throw IOException("音声トラックが見つかりません。")
            }
            extractor.selectTrack(audioTrackIdx)
            val inputFormat = extractor.getTrackFormat(audioTrackIdx)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME).orEmpty()

            if (mime.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, ignoreCase = true)) {
                val remuxed = runCatching {
                    remuxOpusToOgg(extractor, inputFormat, outputOggFile)
                    outputOggFile.isFile && outputOggFile.length() > 0L
                }.getOrDefault(false)
                if (remuxed) {
                    return
                }
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }

            transcodeToOggOpus(extractor, inputFormat, mime, outputOggFile)
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun findAudioTrackIndex(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) {
                return i
            }
        }
        return -1
    }

    private fun remuxOpusToOgg(
        extractor: MediaExtractor,
        inputFormat: MediaFormat,
        outputOggFile: File
    ) {
        val muxer = MediaMuxer(outputOggFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
        var started = false
        try {
            val trackIdx = muxer.addTrack(inputFormat)
            muxer.start()
            started = true

            val buffer = ByteBuffer.allocate(REMUX_BUF_SIZE)
            val info = MediaCodec.BufferInfo()
            while (true) {
                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) {
                    break
                }
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(trackIdx, buffer, info)
                extractor.advance()
            }
        } finally {
            if (started) {
                runCatching { muxer.stop() }
            }
            runCatching { muxer.release() }
        }
    }

    private fun transcodeToOggOpus(
        extractor: MediaExtractor,
        inputFormat: MediaFormat,
        inputMime: String,
        outputOggFile: File
    ) {
        val decoder = MediaCodec.createDecoderByType(inputMime)
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        val muxer = MediaMuxer(outputOggFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)

        var muxerTrack = -1
        var muxerStarted = false

        try {
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            val encFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_OPUS,
                TARGET_SAMPLE_RATE,
                TARGET_CHANNELS
            ).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, TARGET_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            var decSampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var decChannels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val pendingPcm = ArrayDeque<ByteArray>()
            var pendingOffset = 0
            var encodedSamplesCount = 0L

            var extractorDone = false
            var decoderDone = false
            var encoderInputDone = false
            var encoderDone = false

            while (!encoderDone) {
                // 1. Extractor -> Decoder
                if (!extractorDone) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            extractorDone = true
                        } else {
                            val pts = extractor.sampleTime.coerceAtLeast(0L)
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            extractor.advance()
                        }
                    }
                }

                // 2. Decoder -> PCM queue
                if (!decoderDone && pendingPcm.size < 16) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val fmt = decoder.outputFormat
                            if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                decSampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            }
                            if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                decChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                        }
                        outIdx >= 0 -> {
                            if (decInfo.size > 0) {
                                val outBuf = decoder.getOutputBuffer(outIdx)!!
                                outBuf.position(decInfo.offset)
                                outBuf.limit(decInfo.offset + decInfo.size)
                                val raw = ByteArray(decInfo.size)
                                outBuf.get(raw)
                                val normalized = normalizePcmTo48kStereo(raw, decSampleRate, decChannels)
                                if (normalized.isNotEmpty()) {
                                    pendingPcm.addLast(normalized)
                                }
                            }
                            decoder.releaseOutputBuffer(outIdx, false)
                            if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                decoderDone = true
                            }
                        }
                    }
                }

                // 3. PCM queue -> Encoder
                if (!encoderInputDone) {
                    val encInIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                    if (encInIdx >= 0) {
                        val encInBuf = encoder.getInputBuffer(encInIdx)!!
                        encInBuf.clear()
                        var written = 0
                        val cap = encInBuf.capacity()
                        while (pendingPcm.isNotEmpty() && written < cap) {
                            val head = pendingPcm.first()
                            val avail = head.size - pendingOffset
                            val toCopy = minOf(avail, cap - written)
                            encInBuf.put(head, pendingOffset, toCopy)
                            written += toCopy
                            pendingOffset += toCopy
                            if (pendingOffset >= head.size) {
                                pendingPcm.removeFirst()
                                pendingOffset = 0
                            }
                        }
                        if (written > 0) {
                            val ptsUs = (encodedSamplesCount * 1_000_000L) / TARGET_SAMPLE_RATE
                            val framesWritten = written / (TARGET_CHANNELS * 2)
                            encodedSamplesCount += framesWritten
                            encoder.queueInputBuffer(encInIdx, 0, written, ptsUs, 0)
                        } else if (decoderDone) {
                            val ptsUs = (encodedSamplesCount * 1_000_000L) / TARGET_SAMPLE_RATE
                            encoder.queueInputBuffer(encInIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            encoderInputDone = true
                        } else {
                            encoder.queueInputBuffer(encInIdx, 0, 0, 0L, 0)
                        }
                    }
                }

                // 4. Encoder -> MediaMuxer (OGG)
                while (true) {
                    val encOutIdx = encoder.dequeueOutputBuffer(encInfo, TIMEOUT_US)
                    if (encOutIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    } else if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            muxerTrack = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    } else if (encOutIdx >= 0) {
                        val encOutBuf = encoder.getOutputBuffer(encOutIdx)!!
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                            encInfo.size > 0 &&
                            muxerStarted
                        ) {
                            encOutBuf.position(encInfo.offset)
                            encOutBuf.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(muxerTrack, encOutBuf, encInfo)
                        }
                        encoder.releaseOutputBuffer(encOutIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true
                            break
                        }
                    }
                }
            }
        } finally {
            runCatching { decoder.stop() }
            runCatching { decoder.release() }
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            if (muxerStarted) {
                runCatching { muxer.stop() }
            }
            runCatching { muxer.release() }
        }
    }

    /** 16-bit Little-Endian PCM を 48kHz ステレオへ線形補間変換する */
    private fun normalizePcmTo48kStereo(
        pcmBytes: ByteArray,
        srcSampleRate: Int,
        srcChannels: Int
    ): ByteArray {
        val safeChannels = srcChannels.coerceAtLeast(1)
        val safeRate = srcSampleRate.coerceAtLeast(8_000)
        if (safeRate == TARGET_SAMPLE_RATE && safeChannels == TARGET_CHANNELS) {
            return pcmBytes
        }
        val bytesPerFrame = safeChannels * 2
        val srcFrames = pcmBytes.size / bytesPerFrame
        if (srcFrames <= 0) {
            return ByteArray(0)
        }
        val srcBuf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val dstFrames = ((srcFrames.toLong() * TARGET_SAMPLE_RATE) / safeRate).toInt().coerceAtLeast(1)
        val out = ByteArray(dstFrames * TARGET_CHANNELS * 2)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val ratio = safeRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()

        for (i in 0 until dstFrames) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, srcFrames - 1)
            val idx1 = (idx0 + 1).coerceIn(0, srcFrames - 1)
            val frac = (srcPos - idx0).toFloat()

            val l0 = srcBuf.get(idx0 * safeChannels).toFloat()
            val l1 = srcBuf.get(idx1 * safeChannels).toFloat()
            val r0 = if (safeChannels >= 2) srcBuf.get(idx0 * safeChannels + 1).toFloat() else l0
            val r1 = if (safeChannels >= 2) srcBuf.get(idx1 * safeChannels + 1).toFloat() else l1

            val l = (l0 + (l1 - l0) * frac).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            val r = (r0 + (r1 - r0) * frac).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            outBuf.put(l)
            outBuf.put(r)
        }
        return out
    }
}
