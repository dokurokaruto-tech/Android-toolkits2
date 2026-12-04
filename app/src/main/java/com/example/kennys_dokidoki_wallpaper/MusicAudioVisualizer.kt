package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.Visualizer
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow

/**
 * Android AudioFX Visualizer を使って MediaPlayer の実音声から FFT スペクトラムを抽出し、
 * 対数周波数帯域（48バンド）の平滑化エネルギーを StateFlow で配信するドライバ層。
 */
internal object MusicAudioVisualizer {

    const val BAND_COUNT = 48
    private const val TAG = "MusicAudioVisualizer"
    private const val ATTACK_ALPHA = 0.68f
    private const val DECAY_ALPHA = 0.28f
    private const val DB_FLOOR = 6.0
    private const val DB_RANGE = 38.0

    private val lock = Any()
    private var visualizer: Visualizer? = null
    private var attachedSessionId: Int = -1
    private val smoothed = FloatArray(BAND_COUNT)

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
            resetBands()
            return
        }
        synchronized(lock) {
            if (visualizer != null && attachedSessionId == audioSessionId) {
                runCatching { visualizer?.enabled = true }
                return
            }
            releaseLocked()
            try {
                val range = Visualizer.getCaptureSizeRange()
                val captureSize = 1024.coerceIn(range[0], range[1])
                val rate = (Visualizer.getMaxCaptureRate() / 2).coerceAtLeast(10_000)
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
                                    processFft(fft)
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
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start audio visualizer: ${e.message}")
                releaseLocked()
            }
        }
    }

    fun pause() {
        synchronized(lock) {
            runCatching { visualizer?.enabled = false }
        }
        resetBands()
    }

    fun release() {
        synchronized(lock) {
            releaseLocked()
        }
        resetBands()
    }

    private fun releaseLocked() {
        val v = visualizer ?: return
        visualizer = null
        attachedSessionId = -1
        runCatching {
            v.enabled = false
            v.release()
        }
    }

    private fun resetBands() {
        synchronized(smoothed) {
            smoothed.fill(0f)
        }
        _bands.value = FloatArray(BAND_COUNT)
    }

    private fun processFft(fft: ByteArray) {
        val binCount = fft.size / 2
        if (binCount < 4) {
            return
        }
        val maxBin = (binCount - 1).coerceAtLeast(2)
        val out = FloatArray(BAND_COUNT)

        synchronized(smoothed) {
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
                val target = (norm * tilt).coerceIn(0f, 1f)

                val prev = smoothed[band]
                val alpha = if (target > prev) ATTACK_ALPHA else DECAY_ALPHA
                val next = prev + (target - prev) * alpha
                smoothed[band] = next
                out[band] = next
            }
        }
        _bands.value = out
    }
}
