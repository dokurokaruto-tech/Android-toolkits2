package com.example.kennys_dokidoki_wallpaper

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 楽曲先頭の無音検出・スキップ位置決定を担う純粋ポリシー層。
 *
 *   PCM チャンク ──▶ LeadingSilenceScanner (10ms 窓 RMS/Peak 解析)
 *                        │
 *                        v
 *               finalizeSkipMs (プリロール 25ms 手前へ補正)
 *                        │
 *                        v
 *               resolveStartMs / resolvePrevAction
 */
internal enum class TrackStartMode {
    NORMAL,
    RESTART,
    CUSTOM_LOOP
}

internal enum class PcmEncoding {
    PCM_16,
    PCM_8,
    PCM_FLOAT
}

internal enum class PrevAction {
    RESTART_TRACK,
    GO_PREVIOUS
}

internal object MusicLeadingSilencePolicy {

    const val UNANALYZED_MS = -1L
    const val MAX_SCAN_MS = 15_000L
    const val PRE_ROLL_MS = 25L
    const val MIN_SKIP_MS = 40L
    const val MIN_REMAINING_MS = 1_000L
    const val WINDOW_MS = 10
    const val CONSECUTIVE_WINDOWS = 2
    const val LATE_SKIP_MARGIN_MS = 80L
    const val PREFETCH_AHEAD_COUNT = 2

    // 約 -42 dBFS (RMS) / -36 dBFS (Peak) / -26 dBFS (強いアタック即時検知)
    const val RMS_THRESHOLD = 0.008f
    const val PEAK_THRESHOLD = 0.016f
    const val STRONG_PEAK_THRESHOLD = 0.050f

    private const val MIN_SAMPLE_RATE = 8_000
    private const val PCM_16_SCALE = 32_768f
    private const val PCM_8_CENTER = 128
    private const val PCM_8_SCALE = 128f
    private const val PTS_JUMP_TOLERANCE_MS = 20L

    /**
     * 最初に音を検出した時刻から、アタックを削らないプリロール補正済みの開始位置を返す。
     * スキップする価値がない短い無音や、無音のみの極端な音声は 0ms を返す。
     */
    fun finalizeSkipMs(firstAudibleMs: Long?, durationMs: Long): Long {
        if (firstAudibleMs == null || firstAudibleMs <= 0L) {
            return 0L
        }
        val candidate = (firstAudibleMs - PRE_ROLL_MS).coerceAtLeast(0L)
        if (candidate < MIN_SKIP_MS) {
            return 0L
        }
        if (durationMs > 0L && candidate >= durationMs - MIN_REMAINING_MS) {
            return 0L
        }
        return candidate
    }

    /** 再生開始時のシーク先（ms）をモードに応じて決定する */
    fun resolveStartMs(
        track: MusicTrack?,
        durationMs: Long,
        mode: TrackStartMode
    ): Long {
        if (track == null) {
            return 0L
        }
        if (mode == TrackStartMode.CUSTOM_LOOP && track.hasValidCustomLoop()) {
            return track.loopStartMs.coerceAtLeast(0L)
        }
        val silenceMs = track.leadingSilenceMs
        if (silenceMs <= 0L) {
            return 0L
        }
        if (durationMs > 0L && silenceMs >= durationMs - MIN_REMAINING_MS) {
            return 0L
        }
        return silenceMs
    }

    /** 編集UIで指定された先頭スキップ時間（ms）を曲長に応じた安全範囲へ収める */
    fun clampEditableSkipMs(candidateMs: Long, durationMs: Long): Long {
        val upperBound = if (durationMs > MIN_REMAINING_MS) {
            durationMs - MIN_REMAINING_MS
        } else {
            MAX_SCAN_MS
        }
        return candidateMs.coerceIn(0L, upperBound)
    }

    /** 先頭スキップ秒数を 0.01 秒単位（例: 1.48s）で整形する */
    fun formatSkipSeconds(ms: Long): String {
        val safeMs = ms.coerceAtLeast(0L)
        return String.format(Locale.US, "%.2fs", safeMs / 1000.0)
    }

    /** 時刻を 0.01 秒単位（例: 1:23.45）で整形する */
    fun formatTimeHundredths(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val totalSec = safe / 1000L
        val min = totalSec / 60L
        val sec = totalSec % 60L
        val hundredths = (safe % 1000L) / 10L
        return String.format(Locale.US, "%d:%02d.%02d", min, sec, hundredths)
    }

    /** 「前の曲」操作時に、現在曲の頭出し（無音後）にするか前の曲へ戻るかを判定する */
    fun resolvePrevAction(
        positionMs: Long,
        startMs: Long,
        restartThresholdMs: Long
    ): PrevAction {
        val base = startMs.coerceAtLeast(0L)
        val elapsedSinceStart = positionMs - base
        if (elapsedSinceStart > restartThresholdMs) {
            return PrevAction.RESTART_TRACK
        }
        return PrevAction.GO_PREVIOUS
    }

    /** 初回再生開始後に遅延完了した解析結果で、今すぐ前方シークすべきかを判定する */
    fun shouldLateSkip(currentPosMs: Long, detectedMs: Long): Boolean {
        if (detectedMs < MIN_SKIP_MS) {
            return false
        }
        return currentPosMs >= 0L && currentPosMs + LATE_SKIP_MARGIN_MS < detectedMs
    }

    /** 現在の再生位置の直後に続く未解析トラックを先読み対象として抽出する */
    fun prefetchTargets(
        queue: List<MusicTrack>,
        currentIndex: Int
    ): List<MusicTrack> {
        if (queue.isEmpty() || currentIndex !in queue.indices) {
            return emptyList()
        }
        val out = ArrayList<MusicTrack>(PREFETCH_AHEAD_COUNT)
        val limit = minOf(PREFETCH_AHEAD_COUNT, queue.size - 1)
        for (offset in 1..limit) {
            val idx = (currentIndex + offset) % queue.size
            val candidate = queue[idx]
            if (!candidate.isEphemeralStream && candidate.leadingSilenceMs < 0L) {
                out.add(candidate)
            }
        }
        return out
    }

    /**
     * デコード済み PCM バイト列を 10ms 窓ごとにストリーム解析するスキャナ。
     * 音を検出した瞬間または maxScanMs 到達時に finished となり、デコードを即打ち切れる。
     */
    class LeadingSilenceScanner(
        sampleRate: Int,
        channels: Int,
        private val maxScanMs: Long = MAX_SCAN_MS
    ) {
        private val safeRate = sampleRate.coerceAtLeast(MIN_SAMPLE_RATE)
        private val safeChannels = channels.coerceAtLeast(1)
        private val windowFrames = ((safeRate.toLong() * WINDOW_MS) / 1000L).toInt().coerceAtLeast(1)

        private var sumSquares = 0.0
        private var windowPeak = 0f
        private var framesInWindow = 0
        private var windowSampleCount = 0
        private var windowStartMs = 0L

        private var consecutiveAudible = 0
        private var firstCandidateMs = -1L
        private var detectedAudibleMs: Long? = null
        private var scannedFrames = 0L
        private var baseTimelineMs = 0L
        private var exhausted = false

        fun isFinished(): Boolean = detectedAudibleMs != null || exhausted

        fun feed(
            bytes: ByteArray,
            length: Int,
            ptsMs: Long,
            encoding: PcmEncoding
        ) {
            if (isFinished() || length <= 0) {
                return
            }
            val bytesPerSample = when (encoding) {
                PcmEncoding.PCM_8 -> 1
                PcmEncoding.PCM_16 -> 2
                PcmEncoding.PCM_FLOAT -> 4
            }
            val bytesPerFrame = bytesPerSample * safeChannels
            val frameCount = length / bytesPerFrame
            if (frameCount <= 0) {
                return
            }

            val cumulativeMs = (scannedFrames * 1000L) / safeRate
            val chunkStartMs = if (ptsMs > cumulativeMs + PTS_JUMP_TOLERANCE_MS) {
                ptsMs
            } else {
                maxOf(cumulativeMs, baseTimelineMs)
            }
            if (framesInWindow == 0) {
                windowStartMs = chunkStartMs
            }

            val buf = ByteBuffer.wrap(bytes, 0, frameCount * bytesPerFrame)
                .order(ByteOrder.LITTLE_ENDIAN)

            for (frameIdx in 0 until frameCount) {
                if (framesInWindow == 0) {
                    windowStartMs = chunkStartMs + (frameIdx.toLong() * 1000L) / safeRate
                }
                for (ch in 0 until safeChannels) {
                    val sample = readNormalizedSample(buf, encoding)
                    val magnitude = abs(sample)
                    if (magnitude > windowPeak) {
                        windowPeak = magnitude
                    }
                    sumSquares += (sample * sample).toDouble()
                    windowSampleCount++
                }
                framesInWindow++
                scannedFrames++

                if (framesInWindow >= windowFrames) {
                    evaluateWindow()
                    if (isFinished()) {
                        return
                    }
                }
                val currentMs = chunkStartMs + ((frameIdx + 1).toLong() * 1000L) / safeRate
                if (currentMs >= maxScanMs) {
                    exhausted = true
                    return
                }
            }
            baseTimelineMs = chunkStartMs + (frameCount.toLong() * 1000L) / safeRate
        }

        fun resultMs(durationMs: Long): Long {
            if (detectedAudibleMs == null && framesInWindow > 0 && !exhausted) {
                evaluateWindow()
            }
            return finalizeSkipMs(detectedAudibleMs, durationMs)
        }

        private fun evaluateWindow() {
            val rms = if (windowSampleCount > 0) {
                sqrt(sumSquares / windowSampleCount.toDouble()).toFloat()
            } else {
                0f
            }
            val peak = windowPeak
            val startOfWindow = windowStartMs

            sumSquares = 0.0
            windowPeak = 0f
            framesInWindow = 0
            windowSampleCount = 0

            // 強いアタック音（ドラム・ギター等）は 1 窓目で即確定し、頭切れを防ぐ
            if (peak >= STRONG_PEAK_THRESHOLD) {
                detectedAudibleMs = if (consecutiveAudible > 0 && firstCandidateMs >= 0L) {
                    firstCandidateMs
                } else {
                    startOfWindow
                }
                return
            }

            val audible = rms >= RMS_THRESHOLD || peak >= PEAK_THRESHOLD
            if (audible) {
                if (consecutiveAudible == 0) {
                    firstCandidateMs = startOfWindow
                }
                consecutiveAudible++
                if (consecutiveAudible >= CONSECUTIVE_WINDOWS) {
                    detectedAudibleMs = firstCandidateMs
                }
                return
            }

            consecutiveAudible = 0
            firstCandidateMs = -1L
        }

        private fun readNormalizedSample(buf: ByteBuffer, encoding: PcmEncoding): Float {
            return when (encoding) {
                PcmEncoding.PCM_16 -> buf.short.toFloat() / PCM_16_SCALE
                PcmEncoding.PCM_8 -> ((buf.get().toInt() and 0xFF) - PCM_8_CENTER).toFloat() / PCM_8_SCALE
                PcmEncoding.PCM_FLOAT -> buf.float.coerceIn(-1f, 1f)
            }
        }
    }
}
