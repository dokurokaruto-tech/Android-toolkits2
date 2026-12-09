package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import java.io.File
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * フルスクリーンの再生コントロールダイアログ。
 */
internal class MusicNowPlayingDialog(
    private val context: Context,
    private val onEditTags: (MusicTrack) -> Unit = {}
) {

    private companion object {
        const val SEEK_MAX = 1000
    }

    private enum class PillStyle {
        TAG,
        ACTION
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var draggingSeekBar = false
    private var lastArtPath: String? = null
    private var lastTagTrackKey: String? = null
    private var lastThemeKey: String? = null

    fun show() {
        val contentView = LayoutInflater.from(context).inflate(R.layout.dialog_music_now_playing, null)
        val fluidBgView = FluidBgView(context).apply {
            visibility = View.GONE
        }
        val wrapper = FrameLayout(context).apply {
            addView(
                fluidBgView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                contentView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        val dlg = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dlg.setContentView(wrapper)
        dlg.setOnDismissListener { scope.cancel() }

        val view = contentView
        val root = view.findViewById<View>(R.id.now_playing_root)
        val baseTop = root.paddingTop
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, baseTop + bars.top, v.paddingRight, baseBottom + bars.bottom)
            insets
        }

        val btnDismiss = view.findViewById<ImageButton>(R.id.btn_now_dismiss)
        val ivPlaceholder = view.findViewById<ImageView>(R.id.iv_now_placeholder)
        val ivArt = view.findViewById<ImageView>(R.id.iv_now_art)
        val tvTitle = view.findViewById<TextView>(R.id.tv_now_title)
        val tvArtist = view.findViewById<TextView>(R.id.tv_now_artist)
        val llNowTags = view.findViewById<LinearLayout>(R.id.ll_now_tags)
        val seekBar = view.findViewById<SeekBar>(R.id.seek_now_playing)
        val tvElapsed = view.findViewById<TextView>(R.id.tv_now_elapsed)
        val tvDuration = view.findViewById<TextView>(R.id.tv_now_duration)
        val btnMode = view.findViewById<ImageButton>(R.id.btn_now_mode)
        val btnPrev = view.findViewById<ImageButton>(R.id.btn_now_prev)
        val btnPlayPause = view.findViewById<View>(R.id.btn_now_play_pause)
        val ivPlayPause = view.findViewById<ImageView>(R.id.iv_now_play_pause)
        val btnNext = view.findViewById<ImageButton>(R.id.btn_now_next)
        val btnQueue = view.findViewById<ImageButton>(R.id.btn_now_queue)

        btnDismiss.setOnClickListener { dlg.dismiss() }
        btnMode.setOnClickListener {
            MusicPlayerController.cyclePlayMode()
            val l = MusicWallpaperLayoutStore.activeLayout.value
            MusicTapSoundPlayer.play(context, l.effectiveSfx(MusicTapSound.KEYPRESS), l.sfxVolume)
        }
        btnPrev.setOnClickListener {
            MusicPlayerController.previous(context)
            val l = MusicWallpaperLayoutStore.activeLayout.value
            MusicTapSoundPlayer.play(context, l.effectiveSfx(MusicTapSound.KEYPRESS), l.sfxVolume)
        }
        btnPlayPause.setOnClickListener {
            MusicPlayerController.togglePlayPause(context)
            val l = MusicWallpaperLayoutStore.activeLayout.value
            MusicTapSoundPlayer.play(context, l.effectiveSfx(MusicTapSound.KEYPRESS), l.sfxVolume)
        }
        btnNext.setOnClickListener {
            MusicPlayerController.next(context)
            val l = MusicWallpaperLayoutStore.activeLayout.value
            MusicTapSoundPlayer.play(context, l.effectiveSfx(MusicTapSound.KEYPRESS), l.sfxVolume)
        }
        btnQueue.setOnClickListener {
            val l = MusicWallpaperLayoutStore.activeLayout.value
            MusicTapSoundPlayer.play(context, l.effectiveSfx(MusicTapSound.NOTES), l.sfxVolume)
            MusicQueueSheet.show(context)
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) {
                    return
                }
                val dur = MusicPlayerController.state.value.durationMs
                val targetMs = (dur * progress) / SEEK_MAX
                tvElapsed.text = MusicDrivePolicy.formatDuration(targetMs)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                draggingSeekBar = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                draggingSeekBar = false
                val dur = MusicPlayerController.state.value.durationMs
                val progress = sb?.progress ?: 0
                MusicPlayerController.seekTo((dur * progress) / SEEK_MAX)
            }
        })

        scope.launch {
            MusicPlayerController.state.collect { st ->
                val track = st.currentTrack
                if (track == null) {
                    dlg.dismiss()
                    return@collect
                }
                tvTitle.text = track.title
                tvArtist.text = track.artist

                if (lastArtPath != track.artPath) {
                    lastArtPath = track.artPath
                    MusicArtworkBinder.bind(ivArt, ivPlaceholder, track.artPath)
                }

                val bgStyle = MusicWallpaperLayoutStore.activeLayout.value.backgroundStyle
                val themeKey = "${track.id}:${track.artPath}:${track.bgColorArgb}:$bgStyle"
                if (lastThemeKey != themeKey) {
                    lastThemeKey = themeKey
                    val bmp = (track.artPath ?: track.thumbPath)?.let { path ->
                        val f = File(path)
                        if (f.isFile) runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull() else null
                    }
                    if (bgStyle == MusicBackgroundStyle.FLUID_GRADIENT) {
                        val palette = MusicColorExtractor.extractFluidPalette(
                            "${track.id}:${track.artPath ?: track.thumbPath ?: "none"}",
                            bmp
                        )
                        bmp?.recycle()
                        fluidBgView.setPalette(palette)
                        fluidBgView.visibility = View.VISIBLE
                        root.setBackgroundColor(Color.TRANSPARENT)
                        val fg = Color.WHITE
                        val muted = 0xB8FFFFFF.toInt()
                        tvTitle.setTextColor(fg)
                        tvArtist.setTextColor(muted)
                        tvElapsed.setTextColor(muted)
                        tvDuration.setTextColor(muted)
                        btnDismiss.setColorFilter(fg)
                        btnPrev.setColorFilter(fg)
                        btnNext.setColorFilter(fg)
                        btnQueue.setColorFilter(fg)
                        seekBar.progressTintList = ColorStateList.valueOf(fg)
                        seekBar.thumbTintList = ColorStateList.valueOf(fg)
                    } else {
                        val theme = MusicColorExtractor.resolve(track, bmp)
                        bmp?.recycle()
                        fluidBgView.visibility = View.GONE
                        root.setBackgroundColor(theme.backgroundArgb)
                        tvTitle.setTextColor(theme.foregroundArgb)
                        tvArtist.setTextColor(theme.mutedForegroundArgb)
                        tvElapsed.setTextColor(theme.mutedForegroundArgb)
                        tvDuration.setTextColor(theme.mutedForegroundArgb)
                        btnDismiss.setColorFilter(theme.foregroundArgb)
                        btnPrev.setColorFilter(theme.foregroundArgb)
                        btnNext.setColorFilter(theme.foregroundArgb)
                        btnQueue.setColorFilter(theme.foregroundArgb)
                        seekBar.progressTintList = ColorStateList.valueOf(theme.accentArgb)
                        seekBar.thumbTintList = ColorStateList.valueOf(theme.accentArgb)
                    }
                }

                val tagKey = "${track.id}:${track.effectiveTags().joinToString("|")}"
                if (lastTagTrackKey != tagKey) {
                    lastTagTrackKey = tagKey
                    renderTagPills(llNowTags, track)
                }

                ivPlayPause.setImageResource(
                    if (st.isPlaying) R.drawable.ic_music_pause else R.drawable.ic_music_play
                )

                val accent = ContextCompat.getColor(context, R.color.music_accent)
                when (st.playbackMode) {
                    PlaybackMode.REPEAT_ALL -> {
                        btnMode.setImageResource(R.drawable.ic_music_repeat)
                        btnMode.setColorFilter(accent)
                    }
                    PlaybackMode.REPEAT_ONE -> {
                        btnMode.setImageResource(R.drawable.ic_music_repeat_one)
                        btnMode.setColorFilter(accent)
                    }
                    PlaybackMode.SHUFFLE -> {
                        btnMode.setImageResource(R.drawable.ic_music_shuffle)
                        btnMode.setColorFilter(accent)
                    }
                }

                tvDuration.text = MusicDrivePolicy.formatDuration(st.durationMs)
                if (!draggingSeekBar) {
                    tvElapsed.text = MusicDrivePolicy.formatDuration(st.positionMs)
                    val progress = if (st.durationMs > 0L) {
                        ((st.positionMs * SEEK_MAX) / st.durationMs).toInt().coerceIn(0, SEEK_MAX)
                    } else {
                        0
                    }
                    seekBar.progress = progress
                }
            }
        }

        dlg.show()
    }

    private fun renderTagPills(container: LinearLayout, track: MusicTrack) {
        container.removeAllViews()
        val dp = context.resources.displayMetrics.density
        val tags = track.effectiveTags()
        for (tag in tags) {
            val pill = buildTagPill("#$tag", dp, PillStyle.TAG) {
                val matching = MusicLibraryStore.snapshot.value.tracksWithTag(tag)
                if (matching.isEmpty()) {
                    return@buildTagPill
                }
                val startIdx = matching.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
                MusicPlayerController.playQueue(context, matching, startIndex = startIdx, queueLabel = "#$tag")
                Toast.makeText(context, "Playing #$tag (${matching.size} songs)", Toast.LENGTH_SHORT).show()
            }
            container.addView(pill)
        }
        val editPill = buildTagPill("Song Info", dp, PillStyle.ACTION) {
            onEditTags(track)
        }
        container.addView(editPill)
    }

    private fun buildTagPill(
        label: String,
        dp: Float,
        style: PillStyle,
        onClick: () -> Unit
    ): TextView {
        val isAccent = style == PillStyle.ACTION
        return TextView(context).apply {
            text = label
            textSize = 12f
            setTextColor(if (isAccent) Color.parseColor("#D0BCFF") else Color.parseColor("#E6E1E5"))
            setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(if (isAccent) Color.parseColor("#2E2440") else Color.parseColor("#252834"))
                setStroke((1 * dp).toInt(), Color.parseColor(if (isAccent) "#D0BCFF" else "#3C4052"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = (6 * dp).toInt()
            }
            setOnClickListener { onClick() }
        }
    }

    private class FluidBgView(context: Context) : View(context) {
        private val renderer = MusicFluidBgRenderer()
        private var palette: MusicFluidPalette = MusicColorExtractor.extractFluidPalette("default", null)

        fun setPalette(next: MusicFluidPalette) {
            palette = next
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            renderer.draw(canvas, width.toFloat(), height.toFloat(), palette)
            if (visibility == View.VISIBLE) {
                postInvalidateOnAnimation()
            }
        }
    }
}
