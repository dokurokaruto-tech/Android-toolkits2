package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.Visualizer
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.pow

/**
 * Android AudioFX Visualizer を使って MediaPlayer の実音声から FFT スペクトラムを抽出し、
 * 60fps 補間ループと余韻のある減衰物理で 48 バンドのエネルギーを StateFlow 配信するドライバ層。
 */
internal object MusicAudioVisualizer {

    const val BAND_COUNT = 48
    private const val TAG = "MusicAudioVisualizer"
    private const val FRAME_INTERVAL_MS = 16L
    private const val ATTACK_ALPHA = 0.42f
    private const val PLAY_DECAY_ALPHA = 0.11f
    private const val PAUSE_DECAY_ALPHA = 0.055f
    private const val SETTLE_EPSILON = 0.008f
    private const val DB_FLOOR = 6.0
    private const val DB_RANGE = 38.0

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var visualizer: Visualizer? = null
    private var attachedSessionId: Int = -1
    private var capturing = false
    private var renderJob: Job? = null

    private val targetBands = FloatArray(BAND_COUNT)
    private val currentBands = FloatArray(BAND_COUNT)

    private val _bands = MutableStateFlow(FloatArray(BAND_COUNT))
    val bands: StateFlow<FloatArray> = _bands.asStateFlow()

    fun hasPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context.applicationContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun start(context: Context, audioSessionId: Int) {
        if (audioSessionId <= 0) {
            return
        }
        val app = context.applicationContext
        if (!hasPermission(app)) {
            stopWithDecay()
            return
        }
        synchronized(lock) {
            if (visualizer != null && attachedSessionId == audioSessionId) {
                runCatching { visualizer?.enabled = true }
                capturing = true
                ensureRenderLoopLocked()
                return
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
                ensureRenderLoopLocked()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start audio visualizer: ${e.message}")
                releaseHardwareLocked()
                capturing = false
            }
        }
    }

    /** 再生停止時: キャプチャを止めて目標値を 0 にし、余韻を残しながらゆっくり下げ切る */
    fun pause() {
        synchronized(lock) {
            runCatching { visualizer?.enabled = false }
            capturing = false
            targetBands.fill(0f)
            if (hasResidualEnergyLocked()) {
                ensureRenderLoopLocked()
            }
        }
    }

    /** セッション解放時も即時消しせず余韻の減衰アニメーションに委ねる */
    fun release() {
        synchronized(lock) {
            releaseHardwareLocked()
            capturing = false
            targetBands.fill(0f)
            if (hasResidualEnergyLocked()) {
                ensureRenderLoopLocked()
            }
        }
    }

    private fun stopWithDecay() {
        synchronized(lock) {
            capturing = false
            targetBands.fill(0f)
            if (hasResidualEnergyLocked()) {
                ensureRenderLoopLocked()
            }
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

    private fun ensureRenderLoopLocked() {
        if (renderJob?.isActive == true) {
            return
        }
        renderJob = scope.launch {
            while (isActive) {
                val nextFrame: FloatArray?
                val shouldContinue: Boolean
                synchronized(lock) {
                    val decayAlpha = if (capturing) PLAY_DECAY_ALPHA else PAUSE_DECAY_ALPHA
                    var anyAboveZero = false
                    val out = FloatArray(BAND_COUNT)
                    for (i in 0 until BAND_COUNT) {
                        val target = if (capturing) targetBands[i] else 0f
                        val prev = currentBands[i]
                        val alpha = if (target > prev) ATTACK_ALPHA else decayAlpha
                        var next = prev + (target - prev) * alpha
                        if (!capturing && next < SETTLE_EPSILON) {
                            next = 0f
                        }
                        if (next >= SETTLE_EPSILON) {
                            anyAboveZero = true
                        }
                        currentBands[i] = next
                        out[i] = next
                    }
                    nextFrame = out
                    shouldContinue = capturing || anyAboveZero
                }
                if (nextFrame != null) {
                    _bands.value = nextFrame
                }
                if (!shouldContinue) {
                    break
                }
                delay(FRAME_INTERVAL_MS)
            }
        }
    }

    private fun updateTargetsFromFft(fft: ByteArray) {
        val binCount = fft.size / 2
        if (binCount < 4) {
            return
        }
        val maxBin = (binCount - 1).coerceAtLeast(2)

        synchronized(lock) {
            if (!capturing) {
                return
            }
            for (band in 0 until BAND_COUNT) {
                // 低音〜高音を対数スケールで均等に割り当てる
                val startFrac = band.toDouble() / BAND_COUNT.toDouble()
                val endFrac = (band + 1).toDouble() / BAND_COUNT.toDouble()
                val startBin = (1.0 * (maxBin.toDouble()).pow(startFrac)).toInt().coerceIn(1, maxBin)
                val endBin = (1.0 * (maxBin.toDouble()).pow(endFrac)).toInt().coerceIn(startBin, maxBin)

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
                // 高音域の減衰を少し補正して全幅で見栄え良く反応させる
                val tilt = 0.85f + 0.30f * (band.toFloat() / BAND_COUNT.toFloat())
                targetBands[band] = (norm * tilt).coerceIn(0f, 1f)
            }
        }
    }
}
