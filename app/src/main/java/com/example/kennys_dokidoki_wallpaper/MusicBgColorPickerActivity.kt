package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File

/**
 * 楽曲個別の背景色を手動設定（またはジャケット自動抽出へリセット）する軽量ダイアログActivity。
 * ライブ壁紙上のパレットアイコン・アプリ内再生画面の両方から起動できる。
 */
class MusicBgColorPickerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TRACK_ID = "music_bg_color_track_id"

        private val PRESET_SWATCHES = intArrayOf(
            0xFF570E24.toInt(), // Deep Burgundy
            0xFF1A1423.toInt(), // Midnight Plum
            0xFF0E1B33.toInt(), // Deep Navy
            0xFF102A24.toInt(), // Forest Emerald
            0xFF2B1B12.toInt(), // Espresso Terracotta
            0xFF1C1C21.toInt(), // Charcoal Black
            0xFF3A183D.toInt(), // Royal Violet
            0xFF122B3A.toInt(), // Ocean Slate
            0xFF3D280F.toInt(), // Warm Amber Dark
            0xFF2D161E.toInt(), // Wine Noir
            0xFF263238.toInt(), // Blue Grey
            0xFFF2ECE4.toInt()  // Warm Ivory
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
            Toast.makeText(this, "対象となる曲が見つかりません", Toast.LENGTH_SHORT).show()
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
            val modeText = if (track.bgColorArgb != null) "手動設定中" else "ジャケットから自動抽出中"
            text = "${track.title}\n現在: $modeText"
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

        // おすすめ単色スウォッチ (2行 x 6列)
        val tvSwatchLabel = TextView(this).apply {
            text = "プリセット単色"
            textSize = 12f
            setTextColor(Color.parseColor("#D0BCFF"))
            setPadding(0, (12 * dp).toInt(), 0, (6 * dp).toInt())
        }
        root.addView(tvSwatchLabel)

        val rows = PRESET_SWATCHES.toList().chunked(6)
        for (rowColors in rows) {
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

        // HSV微調整スライダー
        seekH = addSlider(root, "色相 (Hue)", 360, hsv[0].toInt().coerceIn(0, 360)) { p ->
            hsv[0] = p.toFloat()
            selectedColor = Color.HSVToColor(hsv)
            updatePreview(syncHex = true)
        }
        seekS = addSlider(root, "彩度 (Saturation)", 100, (hsv[1] * 100f).toInt().coerceIn(0, 100)) { p ->
            hsv[1] = p / 100f
            selectedColor = Color.HSVToColor(hsv)
            updatePreview(syncHex = true)
        }
        seekV = addSlider(root, "明るさ (Brightness)", 100, (hsv[2] * 100f).toInt().coerceIn(0, 100)) { p ->
            hsv[2] = p / 100f
            selectedColor = Color.HSVToColor(hsv)
            updatePreview(syncHex = true)
        }

        updatePreview(syncHex = true)

        val btnAuto = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "ジャケットから自動抽出に戻す"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (12 * dp).toInt()
            }
        }
        root.addView(btnAuto)

        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("背景色を設定")
            .setView(scroll)
            .setPositiveButton("この曲に保存") { _, _ ->
                val hexText = etHex.text?.toString()?.trim().orEmpty()
                val parsedHex = runCatching {
                    if (hexText.startsWith("#") && (hexText.length == 7 || hexText.length == 9)) {
                        Color.parseColor(hexText)
                    } else {
                        selectedColor
                    }
                }.getOrDefault(selectedColor)
                MusicLibraryStore.updateTrackBgColor(this, track.id, parsedHex)
                Toast.makeText(this, "背景色を保存しました", Toast.LENGTH_SHORT).show()
                finish()
            }
            .setNegativeButton("閉じる") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .create()

        btnAuto.setOnClickListener {
            MusicLibraryStore.updateTrackBgColor(this, track.id, null)
            Toast.makeText(this, "自動抽出に戻しました", Toast.LENGTH_SHORT).show()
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
