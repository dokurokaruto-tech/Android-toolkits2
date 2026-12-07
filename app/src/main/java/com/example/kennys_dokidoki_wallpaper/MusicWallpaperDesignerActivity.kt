package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.animation.PathInterpolator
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
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.launch

/**
 * ミュージックライブ壁紙のホーム画面用・ロック画面用の配置・サイズ・ビジュアライザー・
 * プリセットをリアルタイムプレビューしながらデザインできる専用デザイナー画面。
 * 各パラメーター横に個別リセットボタンを備え、ロック→ホームのトランジション試聴にも対応。
 */
class MusicWallpaperDesignerActivity : AppCompatActivity() {

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, MusicWallpaperDesignerActivity::class.java)
    }

    private var activeTarget: WallpaperLayoutTarget = WallpaperLayoutTarget.HOME
    private var presets: List<MusicWallpaperLayout> = emptyList()
    private var draft: MusicWallpaperLayout = MusicWallpaperLayoutStore.activeLayout.value
    private var bindingUi = false
    private var morphPreviewLayout: MusicWallpaperLayout? = null
    private var morphAnimator: ValueAnimator? = null

    private lateinit var previewView: LivePreviewView
    private lateinit var btnTabHome: TextView
    private lateinit var btnTabLock: TextView
    private lateinit var spinnerPreset: Spinner
    private lateinit var spinBgStyle: Spinner
    private lateinit var bgColorIconSection: LinearLayout
    private lateinit var btnBgColor: MaterialButton
    private lateinit var switchVisualizer: SwitchMaterial
    private lateinit var btnRequestAudioPerm: MaterialButton
    private class SliderControl(
        val seekBar: SeekBar,
        val valueView: TextView,
        private val formatValue: (Int) -> String
    ) {
        fun setProgress(progress: Int) {
            val clamped = progress.coerceIn(0, seekBar.max)
            seekBar.progress = clamped
            valueView.text = formatValue(clamped)
        }

        fun refreshLabel() {
            valueView.text = formatValue(seekBar.progress)
        }
    }

    private lateinit var seekVizHeight: SliderControl
    private lateinit var seekArtScale: SliderControl
    private lateinit var seekArtX: SliderControl
    private lateinit var seekArtY: SliderControl
    private lateinit var seekCorner: SliderControl
    private lateinit var seekShadowAlpha: SliderControl
    private lateinit var seekShadowX: SliderControl
    private lateinit var seekShadowY: SliderControl
    private lateinit var seekControlsX: SliderControl
    private lateinit var seekControlsY: SliderControl
    private lateinit var seekControlsMarginX: SliderControl
    private lateinit var switchPaletteIcon: SwitchMaterial
    private lateinit var seekPaletteX: SliderControl
    private lateinit var seekPaletteY: SliderControl
    private lateinit var switchSfxEnabled: SwitchMaterial
    private lateinit var seekSfxVolume: SliderControl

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
        MusicTapSoundPlayer.preload(this)
        presets = MusicWallpaperLayoutStore.getPresets(this)
        draft = MusicWallpaperLayoutStore.getActiveLayout(this, activeTarget)

        val root = buildUi()
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        updateTargetTabsUi()
        bindPresetSpinner(draft.id)
        syncControlsFromDraft()
        updateAudioPermissionUi()
        observeLivePreview()
    }

    override fun onPause() {
        morphAnimator?.cancel()
        MusicWallpaperLayoutStore.saveLayoutToPreset(this, draft, activeTarget)
        super.onPause()
    }

    override fun onDestroy() {
        morphAnimator?.cancel()
        previewView.releaseRenderer()
        super.onDestroy()
    }

    private fun buildUi(): View {
        val dp = resources.displayMetrics.density
        val accent = ContextCompat.getColor(this, R.color.music_accent)
        val defaults = MusicWallpaperLayout.DEFAULT_VALUES

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#141218"))
        }

        // トップバー
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
        }
        val tvTitle = TextView(this).apply {
            text = "Wallpaper Designer"
            textSize = 18f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnPreviewMorph = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "▶ Transition"
            isAllCaps = false
            textSize = 12.5f
            setTextColor(accent)
            setOnClickListener { playMorphPreview() }
        }
        val btnClose = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "Done"
            isAllCaps = false
            setOnClickListener { finish() }
        }
        topBar.addView(tvTitle)
        topBar.addView(btnPreviewMorph)
        topBar.addView(btnClose)
        root.addView(topBar)

        // Home / Lock セグメント切替バー
        val segmentRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(0xFF23202B.toInt())
            }
            setPadding((3 * dp).toInt(), (3 * dp).toInt(), (3 * dp).toInt(), (3 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (14 * dp).toInt()
                marginEnd = (14 * dp).toInt()
                bottomMargin = (6 * dp).toInt()
            }
        }
        btnTabHome = buildSegmentTab("Home Screen", dp) { switchTarget(WallpaperLayoutTarget.HOME) }
        btnTabLock = buildSegmentTab("Lock Screen", dp) { switchTarget(WallpaperLayoutTarget.LOCK) }
        segmentRow.addView(btnTabHome)
        segmentRow.addView(btnTabLock)
        root.addView(segmentRow)

        // 上半分: ライブ壁紙リアルタイムプレビュー
        val previewFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.44f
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
                0.56f
            )
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (24 * dp).toInt())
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
            presets = MusicWallpaperLayoutStore.saveLayoutToPreset(this, draft, activeTarget)
            Toast.makeText(this, "Saved \"${draft.name}\"", Toast.LENGTH_SHORT).show()
        })
        presetBtns.addView(smallTextBtn("New") { showAddPresetDialog() })
        presetBtns.addView(smallTextBtn("Rename") { showRenamePresetDialog() })
        presetBtns.addView(smallTextBtn("Delete") { confirmDeletePreset() })
        panel.addView(presetBtns)

        // 背景描写スタイル選択（単色 / Fluid Gradient）
        panel.addView(sectionLabel("Background Style", dp))
        spinBgStyle = addBgStyleSelector(
            parent = panel,
            dp = dp,
            onSelect = { style ->
                val next = if (style == MusicBackgroundStyle.FLUID_GRADIENT) {
                    draft.copy(backgroundStyle = style, showPaletteIcon = false)
                } else {
                    draft.copy(backgroundStyle = style)
                }
                updateDraft(next)
                updateBgStyleUi()
            },
            onReset = {
                updateDraft(draft.copy(backgroundStyle = defaults.backgroundStyle))
                syncControlsFromDraft()
            }
        )

        // ビジュアライザー設定
        panel.addView(sectionLabel("Audio Visualizer", dp))
        switchVisualizer = addLabeledSwitch(
            parent = panel,
            label = "Show Visualizer",
            dp = dp,
            onToggle = { checked ->
                updateDraft(draft.copy(showVisualizer = checked))
                if (checked && !MusicAudioVisualizer.hasPermission(this)) {
                    audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            onReset = {
                updateDraft(draft.copy(showVisualizer = defaults.showVisualizer))
                syncControlsFromDraft()
            }
        )

        btnRequestAudioPerm = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Allow Audio Visualizer Permission"
            setOnClickListener {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        panel.addView(btnRequestAudioPerm)

        seekVizHeight = addLabeledSlider(
            parent = panel,
            label = "Visualizer Height",
            minDisplay = 40,
            maxDisplay = 220,
            unit = "%",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(visualizerHeight = 0.4f + p / 100f)) },
            onReset = {
                updateDraft(draft.copy(visualizerHeight = defaults.visualizerHeight))
                syncControlsFromDraft()
            }
        )

        // ジャケット設定
        panel.addView(sectionLabel("Artwork", dp))
        seekArtScale = addLabeledSlider(
            parent = panel,
            label = "Size",
            minDisplay = 40,
            maxDisplay = 96,
            unit = "%",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(artScale = 0.40f + p / 100f)) },
            onReset = {
                updateDraft(draft.copy(artScale = defaults.artScale))
                syncControlsFromDraft()
            }
        )
        seekArtX = addLabeledSlider(
            parent = panel,
            label = "Position X",
            minDisplay = 15,
            maxDisplay = 85,
            unit = "%",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(artCenterX = 0.15f + p / 100f)) },
            onReset = {
                updateDraft(draft.copy(artCenterX = defaults.artCenterX))
                syncControlsFromDraft()
            }
        )
        seekArtY = addLabeledSlider(
            parent = panel,
            label = "Position Y",
            minDisplay = 18,
            maxDisplay = 75,
            unit = "%",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(artCenterY = 0.18f + p / 100f)) },
            onReset = {
                updateDraft(draft.copy(artCenterY = defaults.artCenterY))
                syncControlsFromDraft()
            }
        )
        seekCorner = addLabeledSlider(
            parent = panel,
            label = "Corner Radius",
            minDisplay = 0,
            maxDisplay = 32,
            unit = "dp",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(cornerRadiusDp = p.toFloat())) },
            onReset = {
                updateDraft(draft.copy(cornerRadiusDp = defaults.cornerRadiusDp))
                syncControlsFromDraft()
            }
        )
        seekShadowAlpha = addLabeledSlider(
            parent = panel,
            label = "Shadow Opacity",
            minDisplay = 0,
            maxDisplay = 85,
            unit = "%",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(artShadowAlpha = p / 100f)) },
            onReset = {
                updateDraft(draft.copy(artShadowAlpha = defaults.artShadowAlpha))
                syncControlsFromDraft()
            }
        )
        seekShadowX = addLabeledSlider(
            parent = panel,
            label = "Shadow Offset X",
            minDisplay = -40,
            maxDisplay = 40,
            unit = "",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(artShadowOffsetX = (p - 40) / 1000f)) },
            onReset = {
                updateDraft(draft.copy(artShadowOffsetX = defaults.artShadowOffsetX))
                syncControlsFromDraft()
            }
        )
        seekShadowY = addLabeledSlider(
            parent = panel,
            label = "Shadow Offset Y",
            minDisplay = -40,
            maxDisplay = 40,
            unit = "",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(artShadowOffsetY = (p - 40) / 1000f)) },
            onReset = {
                updateDraft(draft.copy(artShadowOffsetY = defaults.artShadowOffsetY))
                syncControlsFromDraft()
            }
        )

        // 操作パネル設定
        panel.addView(sectionLabel("Controls", dp))
        seekControlsX = addLabeledSlider(
            parent = panel,
            label = "Position X",
            minDisplay = 20,
            maxDisplay = 80,
            unit = "%",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(controlsCenterX = 0.20f + p / 100f)) },
            onReset = {
                updateDraft(draft.copy(controlsCenterX = defaults.controlsCenterX))
                syncControlsFromDraft()
            }
        )
        seekControlsY = addLabeledSlider(
            parent = panel,
            label = "Position Y",
            minDisplay = 20,
            maxDisplay = 95,
            unit = "%",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(controlsY = 0.20f + p / 100f)) },
            onReset = {
                updateDraft(draft.copy(controlsY = defaults.controlsY))
                syncControlsFromDraft()
            }
        )
        seekControlsMarginX = addLabeledSlider(
            parent = panel,
            label = "Horizontal Margin",
            minDisplay = 4,
            maxDisplay = 30,
            unit = "%",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(controlsMarginX = 0.04f + p / 100f)) },
            onReset = {
                updateDraft(draft.copy(controlsMarginX = defaults.controlsMarginX))
                syncControlsFromDraft()
            }
        )

        // 背景色パレットアイコン設定（Fluid Gradient 時は自動非表示）
        bgColorIconSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        bgColorIconSection.addView(sectionLabel("Background Color Icon", dp))
        switchPaletteIcon = addLabeledSwitch(
            parent = bgColorIconSection,
            label = "Show Color Icon on Wallpaper",
            dp = dp,
            onToggle = { checked -> updateDraft(draft.copy(showPaletteIcon = checked)) },
            onReset = {
                updateDraft(draft.copy(showPaletteIcon = defaults.showPaletteIcon))
                syncControlsFromDraft()
            }
        )

        seekPaletteX = addLabeledSlider(
            parent = bgColorIconSection,
            label = "Icon Position X",
            minDisplay = 10,
            maxDisplay = 90,
            unit = "%",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(paletteX = 0.10f + p / 100f)) },
            onReset = {
                updateDraft(draft.copy(paletteX = defaults.paletteX))
                syncControlsFromDraft()
            }
        )
        seekPaletteY = addLabeledSlider(
            parent = bgColorIconSection,
            label = "Icon Position Y",
            minDisplay = 5,
            maxDisplay = 94,
            unit = "%",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(paletteY = 0.05f + p / 100f)) },
            onReset = {
                updateDraft(draft.copy(paletteY = defaults.paletteY))
                syncControlsFromDraft()
            }
        )
        panel.addView(bgColorIconSection)

        // ボタンタップ効果音設定（音種は正式割り当て固定、ON/OFF と音量のみ調整可能）
        panel.addView(sectionLabel("Button Tap Sounds", dp))
        switchSfxEnabled = addLabeledSwitch(
            parent = panel,
            label = "Tap Sounds",
            dp = dp,
            onToggle = { checked -> updateDraft(draft.copy(sfxEnabled = checked)) },
            onReset = {
                updateDraft(draft.copy(sfxEnabled = defaults.sfxEnabled))
                syncControlsFromDraft()
            }
        )
        seekSfxVolume = addLabeledSlider(
            parent = panel,
            label = "Tap Sound Volume",
            minDisplay = 0,
            maxDisplay = 100,
            unit = "%",
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(sfxVolume = p / 100f)) },
            onReset = {
                updateDraft(draft.copy(sfxVolume = defaults.sfxVolume))
                syncControlsFromDraft()
            }
        )

        btnBgColor = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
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

    private fun switchTarget(target: WallpaperLayoutTarget) {
        if (activeTarget == target) {
            return
        }
        morphAnimator?.cancel()
        morphPreviewLayout = null
        MusicWallpaperLayoutStore.saveLayoutToPreset(this, draft, activeTarget)
        activeTarget = target
        presets = MusicWallpaperLayoutStore.getPresets(this)
        draft = MusicWallpaperLayoutStore.getActiveLayout(this, activeTarget)
        updateTargetTabsUi()
        bindPresetSpinner(draft.id)
        syncControlsFromDraft()
        previewView.invalidate()
    }

    private fun updateTargetTabsUi() {
        val dp = resources.displayMetrics.density
        val accent = ContextCompat.getColor(this, R.color.music_accent)
        fun styleTab(tv: TextView, active: Boolean) {
            tv.setTextColor(if (active) Color.WHITE else Color.parseColor("#9A96A8"))
            tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            tv.background = if (active) {
                GradientDrawable().apply {
                    cornerRadius = 9 * dp
                    setColor(accent)
                }
            } else {
                null
            }
        }
        styleTab(btnTabHome, activeTarget == WallpaperLayoutTarget.HOME)
        styleTab(btnTabLock, activeTarget == WallpaperLayoutTarget.LOCK)
    }

    /** ロック画面レイアウト → ホーム画面レイアウトへのトランジションをプレビュー再生する */
    private fun playMorphPreview() {
        morphAnimator?.cancel()
        val lockLayout = MusicWallpaperLayoutStore.activeLockLayout.value
        val homeLayout = MusicWallpaperLayoutStore.activeLayout.value
        morphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 550L
            interpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                morphPreviewLayout = MusicWallpaperLayout.lerp(lockLayout, homeLayout, t)
                previewView.invalidate()
                if (t >= 1f) {
                    morphPreviewLayout = null
                }
            }
            start()
        }
    }

    private fun observeLivePreview() {
        lifecycleScope.launch {
            launch { MusicPlayerController.state.collect { previewView.invalidate() } }
            launch { MusicLibraryStore.snapshot.collect { previewView.invalidate() } }
            launch { MusicWallpaperLayoutStore.activeLayout.collect { previewView.invalidate() } }
            launch { MusicWallpaperLayoutStore.activeLockLayout.collect { previewView.invalidate() } }
            launch { MusicAudioVisualizer.active.collect { previewView.invalidate() } }
        }
    }

    private fun updateDraft(next: MusicWallpaperLayout) {
        morphPreviewLayout = null
        draft = next
        presets = MusicWallpaperLayoutStore.saveLayoutToPreset(this, next, activeTarget)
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
                draft = MusicWallpaperLayoutStore.selectPreset(
                    this@MusicWallpaperDesignerActivity,
                    chosen.id,
                    activeTarget
                )
                syncControlsFromDraft()
                previewView.invalidate()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun syncControlsFromDraft() {
        bindingUi = true
        spinBgStyle.setSelection(MusicBackgroundStyle.entries.indexOf(draft.backgroundStyle).coerceAtLeast(0))
        switchVisualizer.isChecked = draft.showVisualizer
        seekVizHeight.setProgress(((draft.visualizerHeight - 0.4f) * 100f).toInt())
        seekArtScale.setProgress(((draft.artScale - 0.40f) * 100f).toInt())
        seekArtX.setProgress(((draft.artCenterX - 0.15f) * 100f).toInt())
        seekArtY.setProgress(((draft.artCenterY - 0.18f) * 100f).toInt())
        seekCorner.setProgress(draft.cornerRadiusDp.toInt())
        seekShadowAlpha.setProgress((draft.artShadowAlpha * 100f).toInt())
        seekShadowX.setProgress(((draft.artShadowOffsetX * 1000f) + 40f).toInt())
        seekShadowY.setProgress(((draft.artShadowOffsetY * 1000f) + 40f).toInt())
        seekControlsX.setProgress(((draft.controlsCenterX - 0.20f) * 100f).toInt())
        seekControlsY.setProgress(((draft.controlsY - 0.20f) * 100f).toInt())
        seekControlsMarginX.setProgress(((draft.controlsMarginX - 0.04f) * 100f).toInt())
        switchPaletteIcon.isChecked = draft.showPaletteIcon
        seekPaletteX.setProgress(((draft.paletteX - 0.10f) * 100f).toInt())
        seekPaletteY.setProgress(((draft.paletteY - 0.05f) * 100f).toInt())
        switchSfxEnabled.isChecked = draft.sfxEnabled
        seekSfxVolume.setProgress((draft.sfxVolume * 100f).toInt())
        bindingUi = false
        updateBgStyleUi()
    }

    private fun updateBgStyleUi() {
        val isFluid = draft.backgroundStyle == MusicBackgroundStyle.FLUID_GRADIENT
        bgColorIconSection.visibility = if (isFluid) View.GONE else View.VISIBLE
        btnBgColor.visibility = if (isFluid) View.GONE else View.VISIBLE
        if (isFluid && switchPaletteIcon.isChecked) {
            bindingUi = true
            switchPaletteIcon.isChecked = false
            bindingUi = false
        }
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
                val created = MusicWallpaperLayoutStore.addPreset(this, input.text.toString(), draft, activeTarget)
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
                presets = MusicWallpaperLayoutStore.saveLayoutToPreset(this, draft, activeTarget)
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
                presets = MusicWallpaperLayoutStore.deletePreset(this, draft.id, activeTarget)
                draft = MusicWallpaperLayoutStore.getActiveLayout(this, activeTarget)
                bindPresetSpinner(draft.id)
                syncControlsFromDraft()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun buildSegmentTab(label: String, dp: Float, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13.5f
        gravity = Gravity.CENTER
        setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        setOnClickListener { onClick() }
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

    private fun resetChipButton(dp: Float, onReset: () -> Unit): TextView = TextView(this).apply {
        text = "↺"
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#B8B4C6"))
        background = GradientDrawable().apply {
            cornerRadius = 8 * dp
            setColor(0xFF262330.toInt())
        }
        val w = (32 * dp).toInt()
        val h = (28 * dp).toInt()
        layoutParams = LinearLayout.LayoutParams(w, h).apply {
            marginStart = (8 * dp).toInt()
        }
        contentDescription = "Reset to default"
        setOnClickListener { onReset() }
    }

    private fun addLabeledSwitch(
        parent: LinearLayout,
        label: String,
        dp: Float,
        onToggle: (Boolean) -> Unit,
        onReset: () -> Unit
    ): SwitchMaterial {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sw = SwitchMaterial(this).apply {
            text = label
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnCheckedChangeListener { _, checked ->
                if (!bindingUi) {
                    onToggle(checked)
                }
            }
        }
        row.addView(sw)
        row.addView(resetChipButton(dp, onReset))
        parent.addView(row)
        return sw
    }

    private fun addBgStyleSelector(
        parent: LinearLayout,
        dp: Float,
        onSelect: (MusicBackgroundStyle) -> Unit,
        onReset: () -> Unit
    ): Spinner {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
        }
        val options = MusicBackgroundStyle.entries
        val spinner = Spinner(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, (42 * dp).toInt(), 1f)
            setBackgroundColor(Color.parseColor("#25212B"))
            adapter = ArrayAdapter(
                this@MusicWallpaperDesignerActivity,
                android.R.layout.simple_spinner_item,
                options.map { it.label }
            ).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (bindingUi) {
                        return
                    }
                    val chosen = options.getOrNull(pos) ?: return
                    onSelect(chosen)
                }

                override fun onNothingSelected(p: AdapterView<*>?) = Unit
            }
        }
        row.addView(spinner)
        row.addView(resetChipButton(dp, onReset))
        parent.addView(row)
        return spinner
    }

    private fun addLabeledSlider(
        parent: LinearLayout,
        label: String,
        minDisplay: Int,
        maxDisplay: Int,
        unit: String,
        dp: Float,
        onChange: (Int) -> Unit,
        onReset: () -> Unit
    ): SliderControl {
        val range = (maxDisplay - minDisplay).coerceAtLeast(1)
        val formatValue: (Int) -> String = { progress ->
            val v = minDisplay + progress
            if (unit.isEmpty()) v.toString() else "$v$unit"
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * dp).toInt(), 0, (2 * dp).toInt())
        }
        headerRow.addView(TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor("#CAC4D0"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })

        lateinit var control: SliderControl
        val tvValue = TextView(this).apply {
            text = formatValue(0)
            textSize = 12f
            setTextColor(Color.parseColor("#D0BCFF"))
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 8 * dp
                setColor(0xFF262330.toInt())
                setStroke((1 * dp).toInt(), 0x33D0BCFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (28 * dp).toInt()
            ).apply {
                marginStart = (8 * dp).toInt()
            }
            setOnClickListener {
                showNumericInputDialog(
                    title = label,
                    currentDisplay = minDisplay + control.seekBar.progress,
                    minDisplay = minDisplay,
                    maxDisplay = maxDisplay,
                    unit = unit
                ) { entered ->
                    val newProgress = (entered - minDisplay).coerceIn(0, range)
                    control.setProgress(newProgress)
                    onChange(newProgress)
                }
            }
        }
        headerRow.addView(tvValue)
        headerRow.addView(resetChipButton(dp, onReset))
        parent.addView(headerRow)

        val sb = SeekBar(this).apply {
            max = range
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    tvValue.text = formatValue(progress)
                    if (fromUser && !bindingUi) {
                        onChange(progress)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        parent.addView(sb)
        control = SliderControl(sb, tvValue, formatValue)
        return control
    }

    private fun showNumericInputDialog(
        title: String,
        currentDisplay: Int,
        minDisplay: Int,
        maxDisplay: Int,
        unit: String,
        onConfirm: (Int) -> Unit
    ) {
        val unitLabel = if (unit.isEmpty()) "" else " $unit"
        val allowNegative = minDisplay < 0
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or
                (if (allowNegative) InputType.TYPE_NUMBER_FLAG_SIGNED else 0)
            setText(currentDisplay.toString())
            setSelection(text.length)
            hint = "$minDisplay ~ $maxDisplay$unitLabel"
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(pad, (8 * resources.displayMetrics.density).toInt(), pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("Range: $minDisplay ~ $maxDisplay$unitLabel")
            .setView(container)
            .setPositiveButton("OK") { _, _ ->
                val parsed = input.text?.toString()?.trim()?.toIntOrNull()
                if (parsed == null) {
                    Toast.makeText(this, "Enter a valid number", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                onConfirm(parsed.coerceIn(minDisplay, maxDisplay))
            }
            .setNegativeButton("Cancel", null)
            .show()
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
            val active = morphPreviewLayout ?: draft
            val keepGoing = if (active.showVisualizer) {
                MusicAudioVisualizer.sampleInto(previewBands)
            } else {
                false
            }
            renderer.draw(
                canvas = canvas,
                state = MusicPlayerController.state.value,
                library = MusicLibraryStore.snapshot.value,
                layout = active,
                visualizerBands = previewBands,
                renderMode = if (morphPreviewLayout != null) RenderCacheMode.DIRECT else RenderCacheMode.CACHED
            )
            if (keepGoing || active.backgroundStyle == MusicBackgroundStyle.FLUID_GRADIENT) {
                postInvalidateOnAnimation()
            }
        }

        fun releaseRenderer() {
            renderer.release()
        }
    }
}
