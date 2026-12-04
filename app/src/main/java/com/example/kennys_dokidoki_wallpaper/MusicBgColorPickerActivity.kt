package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File

/**
 * 楽曲個別の背景色を手動設定（またはジャケット自動抽出へリセット）する軽量ダイアログActivity。
 * Theme.TransparentOverlay (AppCompat) 上でクラッシュしないよう AppCompat/標準Widgetのみを使用する。
 */
class MusicBgColorPickerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TRACK_ID = "music_bg_color_track_id"

        private val PRESET_SWATCHES = intArrayOf(
            0xFF570E24.toInt(),
            0xFF1A1423.toInt(),
            0xFF0E1B33.toInt(),
            0xFF102A24.toInt(),
            0xFF2B1B12.toInt(),
            0xFF1C1C21.toInt(),
            0xFF3A183D.toInt(),
            0xFF122B3A.toInt(),
            0xFF3D280F.toInt(),
            0xFF2D161E.toInt(),
            0xFF263238.toInt(),
            0xFFF2ECE4.toInt()
        )

        fun createIntent(context: Context, trackId: String): Intent {
            return Intent(context, MusicBgColorPickerActivity::class.java).apply {
                putExtra(EXTRA_TRACK_ID, trackId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
    }

    private var selectedColor: Int = PRESET_SWATCHES.first()
    private val hsv = FloatArray(3)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MusicLibraryStore.ensureLoaded(this)

        val requestedId = intent.getStringExtra(EXTRA_TRACK_ID)
        val track = MusicLibraryStore.snapshot.value.tracks.firstOrNull { it.id == requestedId }
            ?: MusicPlayerController.state.value.currentTrack
            ?: MusicLibraryStore.snapshot.value.tracks.firstOrNull()

        if (track == null) {
            Toast.makeText(this, "No song found", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val artBitmap = (track.artPath ?: track.thumbPath)?.let { path ->
            val file = File(path)
            if (file.isFile) runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull() else null
        }
        val initialTheme = MusicColorExtractor.resolve(track, artBitmap)
        artBitmap?.recycle()

        selectedColor = track.bgColorArgb ?: initialTheme.backgroundArgb
        Color.colorToHSV(selectedColor, hsv)

        showColorPickerDialog(track)
    }

    private fun showColorPickerDialog(track: MusicTrack) {
        val dp = resources.displayMetrics.density
        val pad = (18 * dp).toInt()
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        scroll.addView(root)

        val tvInfo = TextView(this).apply {
            val modeText = if (track.bgColorArgb != null) "Custom" else "Auto from artwork"
            text = "${track.title}\nCurrent: $modeText"
            textSize = 13f
            setTextColor(Color.parseColor("#CAC4D0"))
        }
        root.addView(tvInfo)

        val previewView = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (54 * dp).toInt()
            ).apply {
                topMargin = (12 * dp).toInt()
            }
        }
        root.addView(previewView)

        val etHex = EditText(this).apply {
            hint = "#570E24"
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        root.addView(etHex)

        lateinit var seekH: SeekBar
        lateinit var seekS: SeekBar
        lateinit var seekV: SeekBar

        fun updatePreview(syncHex: Boolean) {
            previewView.background = GradientDrawable().apply {
                cornerRadius = 10 * dp
                setColor(selectedColor)
                setStroke((1 * dp).toInt(), 0x55FFFFFF)
            }
            if (syncHex) {
                etHex.setText(String.format("#%06X", 0xFFFFFF and selectedColor))
            }
        }

        val tvSwatchLabel = TextView(this).apply {
            text = "Preset Colors"
            textSize = 12f
            setTextColor(Color.parseColor("#D0BCFF"))
            setPadding(0, (12 * dp).toInt(), 0, (6 * dp).toInt())
        }
        root.addView(tvSwatchLabel)

        for (rowColors in PRESET_SWATCHES.toList().chunked(6)) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * dp).toInt()
                }
            }
            for (color in rowColors) {
                val swatch = View(this).apply {
                    val size = (38 * dp).toInt()
                    layoutParams = LinearLayout.LayoutParams(size, size).apply {
                        marginEnd = (8 * dp).toInt()
                    }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(color)
                        setStroke((1.5f * dp).toInt(), 0x66FFFFFF)
                    }
                    setOnClickListener {
                        selectedColor = color
                        Color.colorToHSV(selectedColor, hsv)
                        seekH.progress = hsv[0].toInt().coerceIn(0, 360)
                        seekS.progress = (hsv[1] * 100f).toInt().coerceIn(0, 100)
                        seekV.progress = (hsv[2] * 100f).toInt().coerceIn(0, 100)
                        updatePreview(syncHex = true)
                    }
                }
                rowLayout.addView(swatch)
            }
            root.addView(rowLayout)
        }

        seekH = addSlider(root, "Hue", 360, hsv[0].toInt().coerceIn(0, 360)) { p ->
            hsv[0] = p.toFloat()
            selectedColor = Color.HSVToColor(hsv)
            updatePreview(syncHex = true)
        }
        seekS = addSlider(root, "Saturation", 100, (hsv[1] * 100f).toInt().coerceIn(0, 100)) { p ->
            hsv[1] = p / 100f
            selectedColor = Color.HSVToColor(hsv)
            updatePreview(syncHex = true)
        }
        seekV = addSlider(root, "Brightness", 100, (hsv[2] * 100f).toInt().coerceIn(0, 100)) { p ->
            hsv[2] = p / 100f
            selectedColor = Color.HSVToColor(hsv)
            updatePreview(syncHex = true)
        }

        updatePreview(syncHex = true)

        val btnAuto = Button(this).apply {
            text = "Reset to Auto Artwork Color"
            isAllCaps = false
            setTextColor(Color.parseColor("#D0BCFF"))
            background = GradientDrawable().apply {
                cornerRadius = 10 * dp
                setColor(0xFF2B2731.toInt())
                setStroke((1 * dp).toInt(), 0xFF6750A4.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (12 * dp).toInt()
            }
        }
        root.addView(btnAuto)

        val dlg = AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("Background Color")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                val hexText = etHex.text?.toString()?.trim().orEmpty()
                val parsedHex = runCatching {
                    if (hexText.startsWith("#") && (hexText.length == 7 || hexText.length == 9)) {
                        Color.parseColor(hexText)
                    } else {
                        selectedColor
                    }
                }.getOrDefault(selectedColor)
                MusicLibraryStore.updateTrackBgColor(this, track.id, parsedHex)
                Toast.makeText(this, "Background color saved", Toast.LENGTH_SHORT).show()
                finish()
            }
            .setNegativeButton("Close") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .create()

        btnAuto.setOnClickListener {
            MusicLibraryStore.updateTrackBgColor(this, track.id, null)
            Toast.makeText(this, "Reset to auto color", Toast.LENGTH_SHORT).show()
            dlg.dismiss()
            finish()
        }

        dlg.show()
    }

    private fun addSlider(
        parent: LinearLayout,
        label: String,
        max: Int,
        initial: Int,
        onChanged: (Int) -> Unit
    ): SeekBar {
        val tv = TextView(this).apply {
            text = label
            textSize = 11f
            setTextColor(Color.parseColor("#A0A6B8"))
        }
        parent.addView(tv)
        val sb = SeekBar(this).apply {
            this.max = max
            progress = initial
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        onChanged(progress)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        parent.addView(sb)
        return sb
    }
}
