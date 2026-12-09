package com.example.kennys_dokidoki_wallpaper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import androidx.core.content.ContextCompat

internal enum class AudioFocusResult {
    GRANTED,
    DELAYED,
    DENIED
}

internal interface AudioFocusCallbacks {
    fun onFocusLoss()
    fun onFocusLossTransient()
    fun onFocusGain()
    fun onFocusDuck()
    fun onBecomingNoisy()
}

/**
 * AudioFocus の取得・放棄とイヤホン切断（ACTION_AUDIO_BECOMING_NOISY）検知を管理するドライバ層。
 */
internal class MusicAudioFocusHelper(
    private val mainHandler: Handler,
    private val callbacks: AudioFocusCallbacks
) {

    private var focusRequest: AudioFocusRequest? = null
    private var hasFocus: Boolean = false
    private var noisyRegistered: Boolean = false
    private val noisyLock = Any()

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                callbacks.onFocusLoss()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasFocus = false
                callbacks.onFocusLossTransient()
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                callbacks.onFocusGain()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                callbacks.onFocusDuck()
            }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                callbacks.onBecomingNoisy()
            }
        }
    }

    fun requestFocus(context: Context?): AudioFocusResult {
        val ctx = context ?: return AudioFocusResult.GRANTED
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return AudioFocusResult.GRANTED
        if (hasFocus && focusRequest != null) {
            return AudioFocusResult.GRANTED
        }
        focusRequest?.let { oldReq ->
            runCatching { audioManager.abandonAudioFocusRequest(oldReq) }
            focusRequest = null
        }
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .build()
        focusRequest = req
        return when (audioManager.requestAudioFocus(req)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                hasFocus = true
                AudioFocusResult.GRANTED
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                hasFocus = false
                AudioFocusResult.DELAYED
            }
            else -> {
                hasFocus = false
                AudioFocusResult.DENIED
            }
        }
    }

    fun abandonFocus(context: Context?) {
        val ctx = context ?: return
        val req = focusRequest ?: return
        focusRequest = null
        hasFocus = false
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { audioManager.abandonAudioFocusRequest(req) }
    }

    fun registerNoisy(context: Context?) {
        val ctx = context ?: return
        synchronized(noisyLock) {
            if (noisyRegistered) {
                return
            }
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            runCatching {
                ContextCompat.registerReceiver(
                    ctx,
                    noisyReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                noisyRegistered = true
            }
        }
    }

    fun unregisterNoisy(context: Context?) {
        val ctx = context ?: return
        synchronized(noisyLock) {
            if (!noisyRegistered) {
                return
            }
            noisyRegistered = false
            runCatching { ctx.unregisterReceiver(noisyReceiver) }
        }
    }
}
