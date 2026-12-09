package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.Visualizer
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.pow

/**
 * Android AudioFX Visualizer から FFT スペクトラムを抽出し、
 * Choreographer 同期・ゼロアロケーションで 60fps 補間および停止時の余韻減衰を行うドライバ層。
 *
 *   [AudioFX Binder] ──(FFT)──▶ targetBands (事前計算ビンLUT)
 *   [Choreographer]  ──(sampleInto)──▶ 指数補間 & 余韻減衰 (GCゼロ・メインスレッド非圧迫)
 */
internal object MusicAudioVisualizer {

    const val BAND_COUNT = 48
    private const val TAG = "MusicAudioVisualizer"
    private const val ATTACK_RATE_PER_SEC = 28.0f
    private const val PLAY_DECAY_RATE_PER_SEC = 8.0f
    private const val PAUSE_DECAY_RATE_PER_SEC = 3.4f
    private const val SETTLE_EPSILON = 0.008f
    private const val DB_FLOOR = 6.0
    private const val DB_RANGE = 38.0
    private const val FFT_STALE_TIMEOUT_MS = 280L
    private const val FFT_REATTACH_STALE_MS = 700L

    private val lock = Any()
    private var visualizer: Visualizer? = null
    private var attachedSessionId: Int = -1
    private var capturing = false
    private var lastSampleMs: Long = 0L
    private var lastFftUptimeMs: Long = 0L

    private val targetBands = FloatArray(BAND_COUNT)
    private val currentBands = FloatArray(BAND_COUNT)

    // FFT ビン範囲の事前計算ルックアップテーブル（コールバック毎の Math.pow を排除）
    private var cachedBinCount = -1
    private val binStarts = IntArray(BAND_COUNT)
    private val binEnds = IntArray(BAND_COUNT)

    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    fun hasPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context.applicationContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isAnimating(): Boolean = synchronized(lock) {
        capturing || hasResidualEnergyLocked()
    }

    fun start(context: Context, audioSessionId: Int) {
        if (audioSessionId <= 0) {
            return
        }
        val app = context.applicationContext
        if (!hasPermission(app)) {
            pause()
            return
        }
        synchronized(lock) {
            val now = SystemClock.uptimeMillis()
            val existing = visualizer
            if (existing != null && attachedSessionId == audioSessionId) {
                val stalledWhileCapturing = capturing &&
                    lastFftUptimeMs > 0L &&
                    (now - lastFftUptimeMs) > FFT_REATTACH_STALE_MS
                val reEnabled = !stalledWhileCapturing && runCatching {
                    if (!existing.enabled) {
                        existing.enabled = true
                    }
                    true
                }.getOrDefault(false)
                if (reEnabled) {
                    if (!capturing) {
                        lastFftUptimeMs = now
                    }
                    capturing = true
                    lastSampleMs = now
                    _active.value = true
                    return
                }
            }
            releaseHardwareLocked()
            try {
                val range = Visualizer.getCaptureSizeRange()
                val captureSize = 1024.coerceIn(range[0], range[1])
                val rate = Visualizer.getMaxCaptureRate().coerceAtLeast(10_000)
                val v = Visualizer(audioSessionId).apply {
                    setCaptureSize(captureSize)
                    setDataCaptureListener(
                        object : Visualizer.OnDataCaptureListener {
                            override fun onWaveFormDataCapture(
                                visualizer: Visualizer?,
                                waveform: ByteArray?,
                                samplingRate: Int
                            ) = Unit

                            override fun onFftDataCapture(
                                visualizer: Visualizer?,
                                fft: ByteArray?,
                                samplingRate: Int
                            ) {
                                if (fft != null && fft.size >= 4) {
                                    updateTargetsFromFft(fft)
                                }
                            }
                        },
                        rate,
                        false,
                        true
                    )
                    enabled = true
                }
                visualizer = v
                attachedSessionId = audioSessionId
                capturing = true
                targetBands.fill(0f)
                val startedAt = SystemClock.uptimeMillis()
                lastSampleMs = startedAt
                lastFftUptimeMs = startedAt
                _active.value = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start audio visualizer: ${e.message}")
                releaseHardwareLocked()
                capturing = false
                targetBands.fill(0f)
                if (!hasResidualEnergyLocked()) {
                    _active.value = false
                }
            }
        }
    }

    /** 視覚的な減衰のみ即座に開始する（AudioFlinger へのエフェクト解除はまだ行わない） */
    fun beginVisualDecay() {
        synchronized(lock) {
            capturing = false
            targetBands.fill(0f)
            if (!hasResidualEnergyLocked()) {
                _active.value = false
            }
        }
    }

    /** 音声停止完了後にハードウェア Visualizer のみ安全に無効化する */
    fun disableHardware() {
        synchronized(lock) {
            if (!capturing) {
                runCatching { visualizer?.enabled = false }
            }
        }
    }

    /** 再生停止時: ハードウェアキャプチャを止め、余韻減衰でゆっくり 0 へ落とす */
    fun pause() {
        beginVisualDecay()
        disableHardware()
    }

    /** セッション解放時も即時消しせず余韻減衰に委ねる */
    fun release() {
        synchronized(lock) {
            releaseHardwareLocked()
            capturing = false
            targetBands.fill(0f)
            if (!hasResidualEnergyLocked()) {
                _active.value = false
            }
        }
    }

    /**
     * Choreographer の 1 フレームごとに呼び出し、フレームレート非依存の指数補間を行って
     * 呼び出し元バッファ [out] へゼロアロケーションで書き込む。
     * まだアニメーション継続中なら true、完全停止したら false を返す。
     */
    fun sampleInto(out: FloatArray): Boolean {
        val count = minOf(out.size, BAND_COUNT)
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            val dtSec = if (lastSampleMs > 0L) {
                ((now - lastSampleMs) / 1000f).coerceIn(0.004f, 0.08f)
            } else {
                0.016f
            }
            lastSampleMs = now

            // AudioFlinger のセッション切替や連打で FFT コールバックが一時途切れた場合、
            // 直前の波形値でバーが空中フリーズするのを防ぐため 280ms 超で 0 へ減衰させる。
            val fftStale = capturing &&
                lastFftUptimeMs > 0L &&
                (now - lastFftUptimeMs) > FFT_STALE_TIMEOUT_MS
            val effectiveCapturing = capturing && !fftStale

            val attackAlpha = 1f - exp(-ATTACK_RATE_PER_SEC * dtSec)
            val decayRate = if (effectiveCapturing) PLAY_DECAY_RATE_PER_SEC else PAUSE_DECAY_RATE_PER_SEC
            val decayAlpha = 1f - exp(-decayRate * dtSec)

            var anyAboveZero = false
            for (i in 0 until count) {
                val target = if (effectiveCapturing) targetBands[i] else 0f
                val prev = currentBands[i]
                val alpha = if (target > prev) attackAlpha else decayAlpha
                var next = prev + (target - prev) * alpha
                if (!effectiveCapturing && next < SETTLE_EPSILON) {
                    next = 0f
                }
                if (next >= SETTLE_EPSILON) {
                    anyAboveZero = true
                }
                currentBands[i] = next
                out[i] = next
            }

            val keepGoing = capturing || anyAboveZero
            if (!keepGoing && _active.value) {
                _active.value = false
            }
            return keepGoing
        }
    }

    private fun releaseHardwareLocked() {
        val v = visualizer ?: return
        visualizer = null
        attachedSessionId = -1
        runCatching {
            v.enabled = false
            v.release()
        }
    }

    private fun hasResidualEnergyLocked(): Boolean {
        for (i in 0 until BAND_COUNT) {
            if (currentBands[i] >= SETTLE_EPSILON) {
                return true
            }
        }
        return false
    }

    private fun ensureBinLutLocked(binCount: Int) {
        if (cachedBinCount == binCount) {
            return
        }
        cachedBinCount = binCount
        val maxBin = (binCount - 1).coerceAtLeast(2)
        for (band in 0 until BAND_COUNT) {
            val startFrac = band.toDouble() / BAND_COUNT.toDouble()
            val endFrac = (band + 1).toDouble() / BAND_COUNT.toDouble()
            val s = maxBin.toDouble().pow(startFrac).toInt().coerceIn(1, maxBin)
            val e = maxBin.toDouble().pow(endFrac).toInt().coerceIn(s, maxBin)
            binStarts[band] = s
            binEnds[band] = e
        }
    }

    private fun updateTargetsFromFft(fft: ByteArray) {
        val binCount = fft.size / 2
        if (binCount < 4) {
            return
        }
        synchronized(lock) {
            if (!capturing) {
                return
            }
            lastFftUptimeMs = SystemClock.uptimeMillis()
            ensureBinLutLocked(binCount)
            for (band in 0 until BAND_COUNT) {
                val startBin = binStarts[band]
                val endBin = binEnds[band]
                var peakMag = 0.0
                for (k in startBin..endBin) {
                    val re = fft[2 * k].toDouble()
                    val im = fft[2 * k + 1].toDouble()
                    val mag = hypot(re, im)
                    if (mag > peakMag) {
                        peakMag = mag
                    }
                }
                val db = if (peakMag > 0.5) 20.0 * log10(peakMag) else 0.0
                val norm = ((db - DB_FLOOR) / DB_RANGE).toFloat().coerceIn(0f, 1f)
                val tilt = 0.85f + 0.30f * (band.toFloat() / BAND_COUNT.toFloat())
                targetBands[band] = (norm * tilt).coerceIn(0f, 1f)
            }
        }
    }

    internal fun seedStateForTest(
        targetValue: Float,
        currentValue: Float,
        lastFftAgeMs: Long,
        isCapturing: Boolean = true
    ) {
        synchronized(lock) {
            val now = SystemClock.uptimeMillis()
            capturing = isCapturing
            targetBands.fill(targetValue)
            currentBands.fill(currentValue)
            lastSampleMs = now - 50L
            lastFftUptimeMs = now - lastFftAgeMs
            _active.value = isCapturing || currentValue >= SETTLE_EPSILON
        }
    }
}
