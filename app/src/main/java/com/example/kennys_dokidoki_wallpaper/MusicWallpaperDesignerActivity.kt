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
    private lateinit var seekVizHeight: SeekBar
    private lateinit var seekArtScale: SeekBar
    private lateinit var seekArtX: SeekBar
    private lateinit var seekArtY: SeekBar
    private lateinit var seekCorner: SeekBar
    private lateinit var seekShadowAlpha: SeekBar
    private lateinit var seekShadowX: SeekBar
    private lateinit var seekShadowY: SeekBar
    private lateinit var seekControlsX: SeekBar
    private lateinit var seekControlsY: SeekBar
    private lateinit var seekControlsMarginX: SeekBar
    private lateinit var switchPaletteIcon: SwitchMaterial
    private lateinit var seekPaletteX: SeekBar
    private lateinit var seekPaletteY: SeekBar
    private lateinit var spinSfxPlayPause: Spinner
    private lateinit var spinSfxPrevNext: Spinner
    private lateinit var spinSfxMode: Spinner
    private lateinit var spinSfxQueue: Spinner
    private lateinit var spinSfxQueueItem: Spinner
    private lateinit var spinSfxPalette: Spinner
    private lateinit var seekSfxVolume: SeekBar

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
            max = 180,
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
            max = 56,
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
            max = 70,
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
            max = 57,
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
            max = 32,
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
            max = 85,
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
            max = 80,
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
            max = 80,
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
            max = 60,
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
            max = 75,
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
            max = 26,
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
            max = 80,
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
            max = 89,
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(paletteY = 0.05f + p / 100f)) },
            onReset = {
                updateDraft(draft.copy(paletteY = defaults.paletteY))
                syncControlsFromDraft()
            }
        )
        panel.addView(bgColorIconSection)

        // ボタンタップ効果音設定（プリセットごとに保存・音量は全ボタン共通）
        panel.addView(sectionLabel("Button Tap Sounds", dp))
        seekSfxVolume = addLabeledSlider(
            parent = panel,
            label = "Tap Sound Volume",
            max = 100,
            dp = dp,
            onChange = { p -> updateDraft(draft.copy(sfxVolume = p / 100f)) },
            onReset = {
                updateDraft(draft.copy(sfxVolume = defaults.sfxVolume))
                syncControlsFromDraft()
            }
        )
        spinSfxPlayPause = addSoundSelector(
            parent = panel,
            label = "Play / Pause",
            dp = dp,
            onSelect = { s -> updateDraft(draft.copy(sfxPlayPause = s)) },
            onReset = {
                updateDraft(draft.copy(sfxPlayPause = defaults.sfxPlayPause))
                syncControlsFromDraft()
            }
        )
        spinSfxPrevNext = addSoundSelector(
            parent = panel,
            label = "Previous / Next",
            dp = dp,
            onSelect = { s -> updateDraft(draft.copy(sfxPrevNext = s)) },
            onReset = {
                updateDraft(draft.copy(sfxPrevNext = defaults.sfxPrevNext))
                syncControlsFromDraft()
            }
        )
        spinSfxMode = addSoundSelector(
            parent = panel,
            label = "Playback Mode",
            dp = dp,
            onSelect = { s -> updateDraft(draft.copy(sfxMode = s)) },
            onReset = {
                updateDraft(draft.copy(sfxMode = defaults.sfxMode))
                syncControlsFromDraft()
            }
        )
        spinSfxQueue = addSoundSelector(
            parent = panel,
            label = "Playing Next (Queue)",
            dp = dp,
            onSelect = { s -> updateDraft(draft.copy(sfxQueue = s)) },
            onReset = {
                updateDraft(draft.copy(sfxQueue = defaults.sfxQueue))
                syncControlsFromDraft()
            }
        )
        spinSfxQueueItem = addSoundSelector(
            parent = panel,
            label = "Playlist / List Buttons",
            dp = dp,
            onSelect = { s -> updateDraft(draft.copy(sfxQueueItem = s)) },
            onReset = {
                updateDraft(draft.copy(sfxQueueItem = defaults.sfxQueueItem))
                syncControlsFromDraft()
            }
        )
        spinSfxPalette = addSoundSelector(
            parent = panel,
            label = "Background Color Icon",
            dp = dp,
            onSelect = { s -> updateDraft(draft.copy(sfxPalette = s)) },
            onReset = {
                updateDraft(draft.copy(sfxPalette = defaults.sfxPalette))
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
        seekVizHeight.progress = ((draft.visualizerHeight - 0.4f) * 100f).toInt().coerceIn(0, 180)
        seekArtScale.progress = ((draft.artScale - 0.40f) * 100f).toInt().coerceIn(0, 56)
        seekArtX.progress = ((draft.artCenterX - 0.15f) * 100f).toInt().coerceIn(0, 70)
        seekArtY.progress = ((draft.artCenterY - 0.18f) * 100f).toInt().coerceIn(0, 57)
        seekCorner.progress = draft.cornerRadiusDp.toInt().coerceIn(0, 32)
        seekShadowAlpha.progress = (draft.artShadowAlpha * 100f).toInt().coerceIn(0, 85)
        seekShadowX.progress = ((draft.artShadowOffsetX * 1000f) + 40f).toInt().coerceIn(0, 80)
        seekShadowY.progress = ((draft.artShadowOffsetY * 1000f) + 40f).toInt().coerceIn(0, 80)
        seekControlsX.progress = ((draft.controlsCenterX - 0.20f) * 100f).toInt().coerceIn(0, 60)
        seekControlsY.progress = ((draft.controlsY - 0.20f) * 100f).toInt().coerceIn(0, 75)
        seekControlsMarginX.progress = ((draft.controlsMarginX - 0.04f) * 100f).toInt().coerceIn(0, 26)
        switchPaletteIcon.isChecked = draft.showPaletteIcon
        seekPaletteX.progress = ((draft.paletteX - 0.10f) * 100f).toInt().coerceIn(0, 80)
        seekPaletteY.progress = ((draft.paletteY - 0.05f) * 100f).toInt().coerceIn(0, 89)
        seekSfxVolume.progress = (draft.sfxVolume * 100f).toInt().coerceIn(0, 100)
        spinSfxPlayPause.setSelection(MusicTapSound.entries.indexOf(draft.sfxPlayPause).coerceAtLeast(0))
        spinSfxPrevNext.setSelection(MusicTapSound.entries.indexOf(draft.sfxPrevNext).coerceAtLeast(0))
        spinSfxMode.setSelection(MusicTapSound.entries.indexOf(draft.sfxMode).coerceAtLeast(0))
        spinSfxQueue.setSelection(MusicTapSound.entries.indexOf(draft.sfxQueue).coerceAtLeast(0))
        spinSfxQueueItem.setSelection(MusicTapSound.entries.indexOf(draft.sfxQueueItem).coerceAtLeast(0))
        spinSfxPalette.setSelection(MusicTapSound.entries.indexOf(draft.sfxPalette).coerceAtLeast(0))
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

    private fun addSoundSelector(
        parent: LinearLayout,
        label: String,
        dp: Float,
        onSelect: (MusicTapSound) -> Unit,
        onReset: () -> Unit
    ): Spinner {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (6 * dp).toInt(), 0, (4 * dp).toInt())
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 12.5f
            setTextColor(Color.parseColor("#CAC4D0"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val options = MusicTapSound.entries
        val spinner = Spinner(this).apply {
            layoutParams = LinearLayout.LayoutParams((124 * dp).toInt(), (38 * dp).toInt())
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
                    MusicTapSoundPlayer.play(this@MusicWallpaperDesignerActivity, chosen, draft.sfxVolume)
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
        max: Int,
        dp: Float,
        onChange: (Int) -> Unit,
        onReset: () -> Unit
    ): SeekBar {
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
        headerRow.addView(resetChipButton(dp, onReset))
        parent.addView(headerRow)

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
