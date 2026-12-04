package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.launch

/**
 * ミュージックライブ壁紙の配置・サイズ・ビジュアライザー・プリセットを
 * リアルタイムプレビューしながら自由にデザインできる専用デザイナー画面。
 */
class MusicWallpaperDesignerActivity : AppCompatActivity() {

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, MusicWallpaperDesignerActivity::class.java)
    }

    private var presets: List<MusicWallpaperLayout> = emptyList()
    private var draft: MusicWallpaperLayout = MusicWallpaperLayoutStore.activeLayout.value
    private var bindingUi = false

    private lateinit var previewView: LivePreviewView
    private lateinit var spinnerPreset: Spinner
    private lateinit var switchVisualizer: SwitchMaterial
    private lateinit var btnRequestAudioPerm: MaterialButton
    private lateinit var seekVizHeight: SeekBar
    private lateinit var seekArtScale: SeekBar
    private lateinit var seekArtX: SeekBar
    private lateinit var seekArtY: SeekBar
    private lateinit var seekCorner: SeekBar
    private lateinit var seekControlsX: SeekBar
    private lateinit var seekControlsY: SeekBar
    private lateinit var seekControlsMarginX: SeekBar
    private lateinit var switchPaletteIcon: SwitchMaterial
    private lateinit var seekPaletteX: SeekBar
    private lateinit var seekPaletteY: SeekBar

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updateAudioPermissionUi()
        if (granted) {
            MusicPlayerController.refreshVisualizer(this)
            Toast.makeText(this, "Audio visualizer enabled", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Microphone permission denied; visualizer disabled", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        MusicLibraryStore.ensureLoaded(this)
        MusicWallpaperLayoutStore.ensureLoaded(this)
        presets = MusicWallpaperLayoutStore.getPresets(this)
        draft = MusicWallpaperLayoutStore.activeLayout.value

        val root = buildUi()
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        bindPresetSpinner(draft.id)
        syncControlsFromDraft()
        updateAudioPermissionUi()
        observeLivePreview()
    }

    override fun onPause() {
        MusicWallpaperLayoutStore.saveLayoutToPreset(this, draft)
        super.onPause()
    }

    override fun onDestroy() {
        previewView.releaseRenderer()
        super.onDestroy()
    }

    private fun buildUi(): View {
        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#141218"))
        }

        // トップバー
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
        }
        val tvTitle = TextView(this).apply {
            text = "Wallpaper Designer"
            textSize = 18f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClose = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "Done"
            setOnClickListener { finish() }
        }
        topBar.addView(tvTitle)
        topBar.addView(btnClose)
        root.addView(topBar)

        // 上半分: ライブ壁紙リアルタイムプレビュー（スマホ縦長比率）
        val previewFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.46f
            )
            setBackgroundColor(Color.parseColor("#0B0A0E"))
            setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
        }
        previewView = LivePreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }
        previewFrame.addView(previewView)
        root.addView(previewFrame)

        // 下半分: スクロール可能なデザイン設定パネル
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.54f
            )
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (24 * dp).toInt())
        }
        scroll.addView(panel)
        root.addView(scroll)

        // プリセット選択＆管理
        panel.addView(sectionLabel("Layout Preset", dp))
        spinnerPreset = Spinner(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (44 * dp).toInt()
            )
            setBackgroundColor(Color.parseColor("#25212B"))
        }
        panel.addView(spinnerPreset)

        val presetBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * dp).toInt() }
        }
        presetBtns.addView(smallTextBtn("Save") {
            presets = MusicWallpaperLayoutStore.saveLayoutToPreset(this, draft)
            Toast.makeText(this, "Saved \"${draft.name}\"", Toast.LENGTH_SHORT).show()
        })
        presetBtns.addView(smallTextBtn("New") { showAddPresetDialog() })
        presetBtns.addView(smallTextBtn("Rename") { showRenamePresetDialog() })
        presetBtns.addView(smallTextBtn("Delete") { confirmDeletePreset() })
        panel.addView(presetBtns)

        // ビジュアライザー設定
        panel.addView(sectionLabel("Audio Visualizer", dp))
        switchVisualizer = SwitchMaterial(this).apply {
            text = "Show Visualizer"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                if (bindingUi) {
                    return@setOnCheckedChangeListener
                }
                updateDraft(draft.copy(showVisualizer = checked))
                if (checked && !MusicAudioVisualizer.hasPermission(this@MusicWallpaperDesignerActivity)) {
                    audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }
        panel.addView(switchVisualizer)

        btnRequestAudioPerm = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Allow Audio Visualizer Permission"
            setOnClickListener {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        panel.addView(btnRequestAudioPerm)

        seekVizHeight = addLabeledSlider(panel, "Visualizer Height", 180, dp) { p ->
            updateDraft(draft.copy(visualizerHeight = 0.4f + p / 100f))
        }

        // ジャケット設定
        panel.addView(sectionLabel("Artwork", dp))
        seekArtScale = addLabeledSlider(panel, "Size", 56, dp) { p ->
            updateDraft(draft.copy(artScale = 0.40f + p / 100f))
        }
        seekArtX = addLabeledSlider(panel, "Position X", 70, dp) { p ->
            updateDraft(draft.copy(artCenterX = 0.15f + p / 100f))
        }
        seekArtY = addLabeledSlider(panel, "Position Y", 57, dp) { p ->
            updateDraft(draft.copy(artCenterY = 0.18f + p / 100f))
        }
        seekCorner = addLabeledSlider(panel, "Corner Radius", 32, dp) { p ->
            updateDraft(draft.copy(cornerRadiusDp = p.toFloat()))
        }

        // 操作パネル設定
        panel.addView(sectionLabel("Controls", dp))
        seekControlsX = addLabeledSlider(panel, "Position X", 60, dp) { p ->
            updateDraft(draft.copy(controlsCenterX = 0.20f + p / 100f))
        }
        seekControlsY = addLabeledSlider(panel, "Position Y", 75, dp) { p ->
            updateDraft(draft.copy(controlsY = 0.20f + p / 100f))
        }
        seekControlsMarginX = addLabeledSlider(panel, "Horizontal Margin", 26, dp) { p ->
            updateDraft(draft.copy(controlsMarginX = 0.04f + p / 100f))
        }

        // 背景色パレットアイコン設定
        panel.addView(sectionLabel("Background Color Icon", dp))
        switchPaletteIcon = SwitchMaterial(this).apply {
            text = "Show Color Icon on Wallpaper"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                if (!bindingUi) {
                    updateDraft(draft.copy(showPaletteIcon = checked))
                }
            }
        }
        panel.addView(switchPaletteIcon)

        seekPaletteX = addLabeledSlider(panel, "Icon Position X", 80, dp) { p ->
            updateDraft(draft.copy(paletteX = 0.10f + p / 100f))
        }
        seekPaletteY = addLabeledSlider(panel, "Icon Position Y", 89, dp) { p ->
            updateDraft(draft.copy(paletteY = 0.05f + p / 100f))
        }

        val btnBgColor = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Edit Track Background Color"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * dp).toInt() }
            setOnClickListener {
                val track = MusicPlayerController.state.value.currentTrack
                    ?: MusicLibraryStore.snapshot.value.tracks.firstOrNull()
                if (track == null) {
                    Toast.makeText(this@MusicWallpaperDesignerActivity, "No songs available", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                startActivity(MusicBgColorPickerActivity.createIntent(this@MusicWallpaperDesignerActivity, track.id))
            }
        }
        panel.addView(btnBgColor)

        return root
    }

    private fun observeLivePreview() {
        lifecycleScope.launch {
            launch { MusicPlayerController.state.collect { previewView.invalidate() } }
            launch { MusicLibraryStore.snapshot.collect { previewView.invalidate() } }
            launch { MusicWallpaperLayoutStore.activeLayout.collect { previewView.invalidate() } }
            launch { MusicAudioVisualizer.active.collect { previewView.invalidate() } }
        }
    }

    private fun updateDraft(next: MusicWallpaperLayout) {
        draft = next
        presets = MusicWallpaperLayoutStore.saveLayoutToPreset(this, next)
        previewView.invalidate()
    }

    private fun bindPresetSpinner(targetId: String) {
        val names = presets.map { it.name }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerPreset.adapter = adapter
        val idx = presets.indexOfFirst { it.id == targetId }.coerceAtLeast(0)
        if (presets.isNotEmpty()) {
            spinnerPreset.setSelection(idx)
        }
        spinnerPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val chosen = presets.getOrNull(position) ?: return
                if (chosen.id == draft.id) {
                    return
                }
                draft = MusicWallpaperLayoutStore.selectPreset(this@MusicWallpaperDesignerActivity, chosen.id)
                syncControlsFromDraft()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun syncControlsFromDraft() {
        bindingUi = true
        switchVisualizer.isChecked = draft.showVisualizer
        seekVizHeight.progress = ((draft.visualizerHeight - 0.4f) * 100f).toInt().coerceIn(0, 180)
        seekArtScale.progress = ((draft.artScale - 0.40f) * 100f).toInt().coerceIn(0, 56)
        seekArtX.progress = ((draft.artCenterX - 0.15f) * 100f).toInt().coerceIn(0, 70)
        seekArtY.progress = ((draft.artCenterY - 0.18f) * 100f).toInt().coerceIn(0, 57)
        seekCorner.progress = draft.cornerRadiusDp.toInt().coerceIn(0, 32)
        seekControlsX.progress = ((draft.controlsCenterX - 0.20f) * 100f).toInt().coerceIn(0, 60)
        seekControlsY.progress = ((draft.controlsY - 0.20f) * 100f).toInt().coerceIn(0, 75)
        seekControlsMarginX.progress = ((draft.controlsMarginX - 0.04f) * 100f).toInt().coerceIn(0, 26)
        switchPaletteIcon.isChecked = draft.showPaletteIcon
        seekPaletteX.progress = ((draft.paletteX - 0.10f) * 100f).toInt().coerceIn(0, 80)
        seekPaletteY.progress = ((draft.paletteY - 0.05f) * 100f).toInt().coerceIn(0, 89)
        bindingUi = false
    }

    private fun updateAudioPermissionUi() {
        val granted = MusicAudioVisualizer.hasPermission(this)
        btnRequestAudioPerm.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun showAddPresetDialog() {
        val input = EditText(this).apply { hint = "Preset name" }
        AlertDialog.Builder(this)
            .setTitle("New Layout Preset")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val created = MusicWallpaperLayoutStore.addPreset(this, input.text.toString(), draft)
                presets = MusicWallpaperLayoutStore.getPresets(this)
                draft = created
                bindPresetSpinner(created.id)
                Toast.makeText(this, "Created \"${created.name}\"", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRenamePresetDialog() {
        val input = EditText(this).apply { setText(draft.name) }
        AlertDialog.Builder(this)
            .setTitle("Rename Preset")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isEmpty()) {
                    return@setPositiveButton
                }
                draft = draft.copy(name = newName)
                presets = MusicWallpaperLayoutStore.saveLayoutToPreset(this, draft)
                bindPresetSpinner(draft.id)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeletePreset() {
        AlertDialog.Builder(this)
            .setTitle("Delete Preset")
            .setMessage("Delete \"${draft.name}\"?")
            .setPositiveButton("Delete") { _, _ ->
                presets = MusicWallpaperLayoutStore.deletePreset(this, draft.id)
                draft = MusicWallpaperLayoutStore.activeLayout.value
                bindPresetSpinner(draft.id)
                syncControlsFromDraft()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun sectionLabel(title: String, dp: Float): TextView = TextView(this).apply {
        text = title
        textSize = 13f
        setTextColor(Color.parseColor("#D0BCFF"))
        setPadding(0, (14 * dp).toInt(), 0, (4 * dp).toInt())
    }

    private fun smallTextBtn(label: String, onClick: () -> Unit): MaterialButton =
        MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = label
            textSize = 11f
            minWidth = 0
            setPadding(16, 0, 16, 0)
            setOnClickListener { onClick() }
        }

    private fun addLabeledSlider(
        parent: LinearLayout,
        label: String,
        max: Int,
        dp: Float,
        onChange: (Int) -> Unit
    ): SeekBar {
        parent.addView(TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor("#CAC4D0"))
            setPadding(0, (6 * dp).toInt(), 0, 0)
        })
        val sb = SeekBar(this).apply {
            this.max = max
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && !bindingUi) {
                        onChange(progress)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        parent.addView(sb)
        return sb
    }

    private inner class LivePreviewView(context: Context) : View(context) {
        private val renderer = MusicWallpaperRenderer()
        private val previewBands = FloatArray(MusicAudioVisualizer.BAND_COUNT)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val h = MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(300)
            val dm = resources.displayMetrics
            val ratio = if (dm.heightPixels > 0) dm.widthPixels.toFloat() / dm.heightPixels.toFloat() else 0.45f
            val w = (h * ratio).toInt().coerceAtLeast(160)
            setMeasuredDimension(w, h)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val keepGoing = if (draft.showVisualizer) {
                MusicAudioVisualizer.sampleInto(previewBands)
            } else {
                false
            }
            renderer.draw(
                canvas = canvas,
                state = MusicPlayerController.state.value,
                library = MusicLibraryStore.snapshot.value,
                layout = draft,
                visualizerBands = previewBands
            )
            if (keepGoing) {
                postInvalidateOnAnimation()
            }
        }

        fun releaseRenderer() {
            renderer.release()
        }
    }
}
