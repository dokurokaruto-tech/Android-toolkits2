package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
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
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 楽曲単位の統合管理画面（Apple Music 風）。
 * 曲名・アーティスト・アルバム・ジャケット・タグ・Google Drive 上書き同期、
 * 先頭無音スキップ時間、および一曲リピート時の任意区間シームレスループ（Jump At → Rewind To）を一画面で管理する。
 */
class MusicTrackDetailActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_TRACK_ID = "extra_music_track_id"
        private const val SEEK_MAX = 1000
        private const val TEST_LEAD_MS = 3_000L
        private const val MICRO_STEP_MS = 10L
        private const val FINE_STEP_MS = 100L
        private const val MIN_LOOP_SPAN_MS = 200L

        fun createIntent(context: Context, trackId: String): Intent =
            Intent(context, MusicTrackDetailActivity::class.java).apply {
                putExtra(EXTRA_TRACK_ID, trackId)
            }
    }

    private enum class SaveMode {
        LOCAL_ONLY,
        LOCAL_AND_DRIVE
    }

    private enum class UiBusyState {
        IDLE,
        BUSY
    }

    private enum class ChipStyle {
        NORMAL,
        ACCENT
    }

    private lateinit var originalTrack: MusicTrack
    private var pendingCoverBytes: ByteArray? = null
    private val selectedTags = LinkedHashMap<String, String>()
    private var introSkipMs: Long = 0L
    private var introSkipUserEdited: Boolean = false
    private var introSkipAnalyzing: Boolean = false
    private var pausedMainPlayerForCue: Boolean = false
    private var loopEnabled: Boolean = false
    private var loopStartMs: Long = 0L
    private var loopEndMs: Long = 0L
    private var draggingSeek = false
    private var waveformTarget: WaveformTarget = WaveformTarget.INTRO_SKIP
    private var latestPlaybackPosMs: Long = 0L
    private var waveformAccentColor: Int = Color.parseColor("#FF4F87")
    private val instantCuePlayer = MusicInstantCuePlayer()

    private lateinit var ivArt: ImageView
    private lateinit var waveformView: MusicWaveformTimelineView
    private lateinit var tvWaveformZoom: TextView
    private lateinit var tvWaveformHint: TextView
    private val waveformTargetChips = LinkedHashMap<WaveformTarget, TextView>()
    private lateinit var ivPlaceholder: ImageView
    private lateinit var etTitle: EditText
    private lateinit var etArtist: EditText
    private lateinit var etAlbum: EditText
    private lateinit var chipGroupTags: ChipGroup
    private lateinit var tvTagPoolEmpty: TextView
    private lateinit var tvAutoTags: TextView
    private lateinit var switchLoop: SwitchMaterial
    private lateinit var loopControlsContainer: View
    private lateinit var btnPreviewPlay: ImageButton
    private lateinit var seekPreview: SeekBar
    private lateinit var tvPreviewTime: TextView
    private lateinit var tvIntroSkipVal: TextView
    private lateinit var tvLoopEndVal: TextView
    private lateinit var tvLoopStartVal: TextView
    private lateinit var layoutBusy: View
    private lateinit var tvBusyMsg: TextView
    private lateinit var btnSaveTop: TextView
    private lateinit var btnSaveLocal: MaterialButton
    private lateinit var btnSyncDrive: MaterialButton

    private val coverPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) {
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            val bytes = MusicTrackEditor.readImageBytes(this@MusicTrackDetailActivity, uri)
            if (bytes == null) {
                Toast.makeText(this@MusicTrackDetailActivity, "Failed to load image", Toast.LENGTH_SHORT).show()
                return@launch
            }
            pendingCoverBytes = bytes
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@launch
            ivPlaceholder.visibility = View.GONE
            ivArt.visibility = View.VISIBLE
            ivArt.setImageBitmap(bmp)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        MusicLibraryStore.ensureLoaded(this)

        val trackId = intent.getStringExtra(EXTRA_TRACK_ID)
        val found = MusicLibraryStore.snapshot.value.tracks.firstOrNull { it.id == trackId }
        if (found == null) {
            Toast.makeText(this, "Song not found", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        originalTrack = found
        selectedTags.clear()
        for (t in found.tags) {
            val clean = t.trim()
            if (clean.isNotEmpty()) {
                selectedTags[clean.lowercase()] = clean
            }
        }
        introSkipMs = found.leadingSilenceMs.coerceAtLeast(0L)
        introSkipUserEdited = false
        introSkipAnalyzing = found.leadingSilenceMs < 0L
        loopEnabled = found.loopEnabled
        loopStartMs = found.loopStartMs.coerceAtLeast(0L)
        loopEndMs = if (found.loopEndMs > 0L) {
            found.loopEndMs
        } else {
            found.durationMs.coerceAtLeast(0L)
        }

        val root = buildUi()
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        bindInitialData()
        loadIntroSkipIfNeeded()
        loadWaveformAsync()
        observePlayback()
    }

    override fun onPause() {
        instantCuePlayer.stop()
        super.onPause()
    }

    override fun onDestroy() {
        instantCuePlayer.release()
        super.onDestroy()
    }

    private fun buildUi(): View {
        val dp = resources.displayMetrics.density
        val accent = ContextCompat.getColor(this, R.color.music_accent)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0E0D12.toInt())
        }

        // トップバー
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
        }
        val btnCancel = TextView(this).apply {
            text = "Cancel"
            textSize = 15.5f
            setTextColor(Color.parseColor("#9A96A8"))
            setPadding((6 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            setOnClickListener { finish() }
        }
        val tvHeader = TextView(this).apply {
            text = "Song Info"
            textSize = 17.5f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnSaveTop = TextView(this).apply {
            text = "Save"
            textSize = 15.5f
            setTextColor(accent)
            setTypeface(typeface, Typeface.BOLD)
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt())
            setOnClickListener { executeSave(SaveMode.LOCAL_ONLY) }
        }
        topBar.addView(btnCancel)
        topBar.addView(tvHeader)
        topBar.addView(btnSaveTop)
        root.addView(topBar)

        root.addView(divider(dp))

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (16 * dp).toInt(), (18 * dp).toInt(), (36 * dp).toInt())
        }
        scroll.addView(content)
        root.addView(scroll)

        // ジャケットヒーロー（大きく表示し、タップで編集メニューを開く）
        val artSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, (4 * dp).toInt(), 0, (10 * dp).toInt())
        }
        val heroSide = minOf(
            (resources.displayMetrics.widthPixels * 0.72f).toInt(),
            (300 * dp).toInt()
        )
        val artBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(heroSide, heroSide)
            background = GradientDrawable().apply {
                cornerRadius = 18 * dp
                setColor(0xFF1F1D28.toInt())
            }
            clipToOutline = true
            isClickable = true
            isFocusable = true
            setOnClickListener { showArtworkMenu() }
        }
        ivPlaceholder = ImageView(this).apply {
            val s = (76 * dp).toInt()
            layoutParams = FrameLayout.LayoutParams(s, s, Gravity.CENTER)
            setImageResource(R.drawable.ic_home_music)
            setColorFilter(Color.parseColor("#8E8A9B"))
        }
        ivArt = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        artBox.addView(ivPlaceholder)
        artBox.addView(ivArt)
        artSection.addView(artBox)
        content.addView(artSection)

        // メタデータカード
        content.addView(sectionHeader("INFO", dp))
        val infoCard = cardBox(dp)
        etTitle = addField(infoCard, "Title", "Song title", dp)
        etArtist = addField(infoCard, "Artist", "Artist name", dp)
        etAlbum = addField(infoCard, "Album", "Album name", dp)
        content.addView(infoCard)

        // タグカード（この楽曲が持つタグのみ表示。+ New Tag からプール選択・新規追加）
        content.addView(sectionHeader("TAGS", dp))
        val tagCard = cardBox(dp)
        val tagHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, (8 * dp).toInt())
        }
        tagHeaderRow.addView(TextView(this).apply {
            text = "Assigned Tags (tap to remove)"
            textSize = 12f
            setTextColor(Color.parseColor("#9A96A8"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        tagHeaderRow.addView(TextView(this).apply {
            text = "+ New Tag"
            textSize = 13f
            setTextColor(accent)
            setTypeface(typeface, Typeface.BOLD)
            setPadding((10 * dp).toInt(), (4 * dp).toInt(), (2 * dp).toInt(), (4 * dp).toInt())
            setOnClickListener { openTagSelector() }
        })
        tagCard.addView(tagHeaderRow)

        chipGroupTags = ChipGroup(this).apply {
            chipSpacingHorizontal = (6 * dp).toInt()
            chipSpacingVertical = (6 * dp).toInt()
        }
        tagCard.addView(chipGroupTags)

        tvTagPoolEmpty = TextView(this).apply {
            text = "No tags assigned. Tap + New Tag to add."
            textSize = 12.5f
            setTextColor(Color.parseColor("#7D798A"))
            setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
            visibility = View.GONE
        }
        tagCard.addView(tvTagPoolEmpty)

        tvAutoTags = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#8E8A9B"))
            setPadding(0, (10 * dp).toInt(), 0, 0)
        }
        tagCard.addView(tvAutoTags)
        content.addView(tagCard)

        // 再生タイミング・先頭スキップ・シームレスループカード
        content.addView(sectionHeader("PLAYBACK & SEAMLESS LOOP", dp))
        val loopCard = cardBox(dp)

        // 試聴ミニプレイヤー（先頭スキップ・ループ両方で共通利用）
        val auditionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 10 * dp
                setColor(0xFF252330.toInt())
            }
            setPadding((8 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
        }
        btnPreviewPlay = ImageButton(this).apply {
            val s = (40 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(s, s)
            setBackgroundColor(Color.TRANSPARENT)
            setImageResource(R.drawable.ic_music_play)
            setColorFilter(accent)
            contentDescription = "Play or pause"
            setOnClickListener { toggleAuditionTrack() }
        }
        seekPreview = SeekBar(this).apply {
            max = SEEK_MAX
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) {
                        return
                    }
                    val dur = resolveTrackDurationMs()
                    val ms = (dur * progress) / SEEK_MAX
                    tvPreviewTime.text = "${formatMs(ms)} / ${formatMs(dur)}"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    draggingSeek = true
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    draggingSeek = false
                    val dur = resolveTrackDurationMs()
                    val ms = (dur * (sb?.progress ?: 0)) / SEEK_MAX
                    if (isAuditioningThisTrack()) {
                        MusicPlayerController.seekTo(ms)
                    }
                }
            })
        }
        tvPreviewTime = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#CAC4D0"))
            text = "0:00.00 / 0:00.00"
        }
        auditionRow.addView(btnPreviewPlay)
        auditionRow.addView(seekPreview)
        auditionRow.addView(tvPreviewTime)
        loopCard.addView(auditionRow)

        // ズーム対応・音声波形タイムライン（タップで秒数指定）
        waveformAccentColor = accent
        waveformTargetChips.clear()
        val waveHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * dp).toInt() }
        }
        val targetDefs = listOf(
            WaveformTarget.INTRO_SKIP to "Skip",
            WaveformTarget.LOOP_START to "Loop A",
            WaveformTarget.LOOP_END to "Loop B",
            WaveformTarget.PLAYHEAD to "Seek"
        )
        for ((target, label) in targetDefs) {
            val chip = TextView(this).apply {
                text = label
                textSize = 11f
                setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (5 * dp).toInt() }
                setOnClickListener {
                    selectWaveformTarget(target, focusIfZoomed = true)
                }
            }
            waveformTargetChips[target] = chip
            waveHeaderRow.addView(chip)
        }
        waveHeaderRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        val btnZoomOut = TextView(this).apply {
            text = "−"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = 6 * dp
                setColor(0xFF2B2838.toInt())
            }
            layoutParams = LinearLayout.LayoutParams((26 * dp).toInt(), (24 * dp).toInt()).apply {
                marginEnd = (4 * dp).toInt()
            }
            setOnClickListener { waveformView.zoomBy(0.5f) }
        }
        tvWaveformZoom = TextView(this).apply {
            text = "1.0x"
            textSize = 11f
            setTextColor(Color.parseColor("#CAC4D0"))
            gravity = Gravity.CENTER
            setPadding((4 * dp).toInt(), 0, (4 * dp).toInt(), 0)
            setOnClickListener { waveformView.resetZoom() }
        }
        val btnZoomIn = TextView(this).apply {
            text = "+"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = 6 * dp
                setColor(0xFF2B2838.toInt())
            }
            layoutParams = LinearLayout.LayoutParams((26 * dp).toInt(), (24 * dp).toInt()).apply {
                marginStart = (4 * dp).toInt()
            }
            setOnClickListener { waveformView.zoomBy(2f) }
        }
        waveHeaderRow.addView(btnZoomOut)
        waveHeaderRow.addView(tvWaveformZoom)
        waveHeaderRow.addView(btnZoomIn)
        loopCard.addView(waveHeaderRow)

        waveformView = MusicWaveformTimelineView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (124 * dp).toInt()
            ).apply { topMargin = (6 * dp).toInt() }
            setAccentColor(accent)
            onTimestampSelected = { target, ms -> applyWaveformTimestamp(target, ms) }
            onZoomChanged = { factor ->
                tvWaveformZoom.text = if (factor >= 10f) {
                    "%.0fx".format(factor)
                } else {
                    "%.1fx".format(factor)
                }
            }
        }
        loopCard.addView(waveformView)

        tvWaveformHint = TextView(this).apply {
            text = "波形タップで秒数指定・ピンチでズーム（倍率タップで全体表示）"
            textSize = 10.5f
            setTextColor(Color.parseColor("#8E8A9B"))
            setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
        }
        loopCard.addView(tvWaveformHint)
        selectWaveformTarget(WaveformTarget.INTRO_SKIP, focusIfZoomed = false)

        // 先頭無音スキップ（Intro Skip）コントロール
        tvIntroSkipVal = addTimePointRow(
            parent = loopCard,
            label = "Intro Skip (Leading Silence)",
            accent = accent,
            dp = dp,
            onDelta = { delta -> adjustIntroSkip(delta) },
            onCaptureNow = { captureCurrentForSkip() }
        )

        val skipActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * dp).toInt()
                bottomMargin = (12 * dp).toInt()
            }
        }
        val btnTestSkip = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Test Skip"
            isAllCaps = false
            setTextColor(accent)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * dp).toInt()
            }
            setOnClickListener { testIntroSkip() }
        }
        val btnAutoSkip = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Auto Detect"
            isAllCaps = false
            setTextColor(Color.parseColor("#CAC4D0"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { autoDetectIntroSkip() }
        }
        skipActionsRow.addView(btnTestSkip)
        skipActionsRow.addView(btnAutoSkip)
        loopCard.addView(skipActionsRow)

        loopCard.addView(divider(dp))

        switchLoop = SwitchMaterial(this).apply {
            text = "Enable Custom Loop (Repeat One)"
            setTextColor(Color.WHITE)
            textSize = 14.5f
            setPadding(0, (8 * dp).toInt(), 0, 0)
            setOnCheckedChangeListener { _, checked ->
                loopEnabled = checked
                loopControlsContainer.visibility = if (checked) View.VISIBLE else View.GONE
                syncWaveformMarkers()
            }
        }
        loopCard.addView(switchLoop)

        val loopContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (4 * dp).toInt(), 0, 0)
        }
        loopControlsContainer = loopContainer
        loopCard.addView(loopContainer)

        // Jump At (Loop End) コントロール
        tvLoopEndVal = addTimePointRow(
            parent = loopContainer,
            label = "Jump At (Loop End)",
            accent = accent,
            dp = dp,
            onDelta = { delta -> adjustLoopEnd(delta) },
            onCaptureNow = { captureCurrentForEnd() }
        )

        // Rewind To (Loop Start) コントロール
        tvLoopStartVal = addTimePointRow(
            parent = loopContainer,
            label = "Rewind To (Loop Start)",
            accent = accent,
            dp = dp,
            onDelta = { delta -> adjustLoopStart(delta) },
            onCaptureNow = { captureCurrentForStart() }
        )

        val btnTestLoop = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Test Loop (-3s)"
            isAllCaps = false
            setTextColor(accent)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (12 * dp).toInt() }
            setOnClickListener { testCustomLoop() }
        }
        loopContainer.addView(btnTestLoop)
        content.addView(loopCard)

        // 進捗表示
        val busyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (14 * dp).toInt(), 0, 0)
            visibility = View.GONE
        }
        busyRow.addView(ProgressBar(this).apply {
            val s = (20 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(s, s)
        })
        tvBusyMsg = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding((10 * dp).toInt(), 0, 0, 0)
        }
        busyRow.addView(tvBusyMsg)
        layoutBusy = busyRow
        content.addView(busyRow)

        // 保存 & Drive 同期ボタン
        btnSaveLocal = MaterialButton(this).apply {
            text = "Save to Device"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (50 * dp).toInt()
            ).apply { topMargin = (18 * dp).toInt() }
            setOnClickListener { executeSave(SaveMode.LOCAL_ONLY) }
        }
        content.addView(btnSaveLocal)

        btnSyncDrive = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Save & Sync to Google Drive"
            isAllCaps = false
            setTextColor(accent)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (50 * dp).toInt()
            ).apply { topMargin = (10 * dp).toInt() }
            setOnClickListener {
                val (url, token) = MusicLibraryStore.loadDriveSyncConfig(this@MusicTrackDetailActivity)
                if (url.isBlank() || token.isBlank()) {
                    MusicTrackEditDialog.showDriveConfigDialog(this@MusicTrackDetailActivity) {
                        executeSave(SaveMode.LOCAL_AND_DRIVE)
                    }
                    return@setOnClickListener
                }
                executeSave(SaveMode.LOCAL_AND_DRIVE)
            }
        }
        content.addView(btnSyncDrive)

        val tvGasConfig = TextView(this).apply {
            text = "Drive Sync Settings (GAS)"
            textSize = 12f
            setTextColor(Color.parseColor("#8E8A9B"))
            gravity = Gravity.END
            setPadding((6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { MusicTrackEditDialog.showDriveConfigDialog(this@MusicTrackDetailActivity) }
        }
        content.addView(tvGasConfig)

        return root
    }

    private fun bindInitialData() {
        MusicArtworkBinder.bind(ivArt, ivPlaceholder, originalTrack.artPath, originalTrack.thumbPath)
        etTitle.setText(originalTrack.title)
        etArtist.setText(originalTrack.artist)
        etAlbum.setText(originalTrack.album)
        renderTagChips()

        val autoTags = originalTrack.autoTags()
        tvAutoTags.text = if (autoTags.isNotEmpty()) {
            "Auto tags: " + autoTags.joinToString(" ") { "#$it" }
        } else {
            "Auto tags: None"
        }

        switchLoop.isChecked = loopEnabled
        loopControlsContainer.visibility = if (loopEnabled) View.VISIBLE else View.GONE
        refreshLoopLabels()
    }

    private fun observePlayback() {
        lifecycleScope.launch {
            MusicPlayerController.state.collect { st ->
                val isThis = st.currentTrack?.id == originalTrack.id
                btnPreviewPlay.setImageResource(
                    if (isThis && st.isPlaying) R.drawable.ic_music_pause else R.drawable.ic_music_play
                )
                val dur = if (isThis && st.durationMs > 0L) st.durationMs else originalTrack.durationMs
                val pos = if (isThis) st.positionMs else 0L
                latestPlaybackPosMs = pos
                syncWaveformMarkers(dur)
                if (!draggingSeek) {
                    tvPreviewTime.text = "${formatMs(pos)} / ${formatMs(dur)}"
                    seekPreview.progress = if (dur > 0L) {
                        ((pos * SEEK_MAX) / dur).toInt().coerceIn(0, SEEK_MAX)
                    } else {
                        0
                    }
                }
            }
        }
    }

    private fun toggleAuditionTrack() {
        instantCuePlayer.stop()
        if (isAuditioningThisTrack()) {
            MusicPlayerController.togglePlayPause(this)
            return
        }
        val latest = MusicLibraryStore.snapshot.value.tracks.firstOrNull { it.id == originalTrack.id }
            ?: originalTrack
        MusicPlayerController.playQueue(this, listOf(latest), startIndex = 0)
    }

    private fun testCustomLoop() {
        instantCuePlayer.stop()
        if (loopEndMs <= loopStartMs + 200L) {
            Toast.makeText(this, "Loop End must be after Loop Start", Toast.LENGTH_SHORT).show()
            return
        }
        loopEnabled = true
        switchLoop.isChecked = true
        MusicLibraryStore.updateTrackLoop(this, originalTrack.id, true, loopStartMs, loopEndMs)

        val latest = MusicLibraryStore.snapshot.value.tracks.firstOrNull { it.id == originalTrack.id }
            ?: originalTrack.copy(loopEnabled = true, loopStartMs = loopStartMs, loopEndMs = loopEndMs)
        val previewStart = (loopEndMs - TEST_LEAD_MS).coerceIn(loopStartMs, (loopEndMs - 200L).coerceAtLeast(loopStartMs))
        MusicPlayerController.auditionCustomLoop(this, latest, previewStart)
    }

    private fun loadIntroSkipIfNeeded() {
        if (!introSkipAnalyzing) {
            return
        }
        lifecycleScope.launch {
            val file = File(originalTrack.localPath)
            val detected = withContext(Dispatchers.IO) {
                MusicLeadingSilenceAnalyzer.analyzeFile(file, originalTrack.durationMs)
            }
            introSkipAnalyzing = false
            if (!introSkipUserEdited) {
                introSkipMs = detected
                MusicLibraryStore.updateLeadingSilence(
                    this@MusicTrackDetailActivity,
                    originalTrack.id,
                    detected
                )
            }
            refreshLoopLabels()
        }
    }

    private fun adjustIntroSkip(deltaMs: Long) {
        introSkipUserEdited = true
        introSkipAnalyzing = false
        introSkipMs = MusicLeadingSilencePolicy.clampEditableSkipMs(
            candidateMs = introSkipMs + deltaMs,
            durationMs = resolveTrackDurationMs()
        )
        refreshLoopLabels()
    }

    private fun captureCurrentForSkip() {
        if (!isAuditioningThisTrack()) {
            Toast.makeText(this, "Play the song to capture position", Toast.LENGTH_SHORT).show()
            return
        }
        introSkipUserEdited = true
        introSkipAnalyzing = false
        val pos = MusicPlayerController.getLivePositionMs()
        introSkipMs = MusicLeadingSilencePolicy.clampEditableSkipMs(
            candidateMs = pos,
            durationMs = resolveTrackDurationMs()
        )
        refreshLoopLabels()
    }

    private fun testIntroSkip() {
        if (instantCuePlayer.canTrigger(introSkipMs)) {
            if (MusicPlayerController.state.value.isPlaying) {
                pausedMainPlayerForCue = true
            }
            MusicPlayerController.pauseImmediately()
            if (instantCuePlayer.trigger(introSkipMs)) {
                return
            }
        }
        pausedMainPlayerForCue = false
        val latest = MusicLibraryStore.snapshot.value.tracks.firstOrNull { it.id == originalTrack.id }
            ?: originalTrack
        val previewTrack = latest.copy(leadingSilenceMs = introSkipMs)
        MusicPlayerController.auditionFromExactMs(this, previewTrack, introSkipMs)
    }

    private fun autoDetectIntroSkip() {
        introSkipAnalyzing = true
        refreshLoopLabels()
        lifecycleScope.launch {
            val file = File(originalTrack.localPath)
            val detected = withContext(Dispatchers.IO) {
                MusicLeadingSilenceAnalyzer.analyzeFile(file, resolveTrackDurationMs())
            }
            introSkipAnalyzing = false
            introSkipUserEdited = true
            introSkipMs = detected
            refreshLoopLabels()
        }
    }

    private fun adjustLoopStart(deltaMs: Long) {
        val dur = resolveTrackDurationMs().coerceAtLeast(1000L)
        loopStartMs = (loopStartMs + deltaMs).coerceIn(0L, (loopEndMs - MIN_LOOP_SPAN_MS).coerceAtLeast(0L))
        if (loopEndMs > dur && dur > 0L) {
            loopEndMs = dur
        }
        refreshLoopLabels()
    }

    private fun adjustLoopEnd(deltaMs: Long) {
        val dur = resolveTrackDurationMs().coerceAtLeast(loopStartMs + 500L)
        loopEndMs = (loopEndMs + deltaMs).coerceIn(loopStartMs + MIN_LOOP_SPAN_MS, dur)
        refreshLoopLabels()
    }

    private fun captureCurrentForStart() {
        if (!isAuditioningThisTrack()) {
            Toast.makeText(this, "Play the song to capture position", Toast.LENGTH_SHORT).show()
            return
        }
        val pos = MusicPlayerController.getLivePositionMs()
        loopStartMs = pos
        if (loopEndMs <= loopStartMs + MIN_LOOP_SPAN_MS) {
            loopEndMs = resolveTrackDurationMs().coerceAtLeast(loopStartMs + 1000L)
        }
        refreshLoopLabels()
    }

    private fun captureCurrentForEnd() {
        if (!isAuditioningThisTrack()) {
            Toast.makeText(this, "Play the song to capture position", Toast.LENGTH_SHORT).show()
            return
        }
        val pos = MusicPlayerController.getLivePositionMs()
        loopEndMs = pos.coerceAtLeast(loopStartMs + MIN_LOOP_SPAN_MS)
        refreshLoopLabels()
    }

    private fun refreshLoopLabels() {
        tvIntroSkipVal.text = if (introSkipAnalyzing) {
            "Analyzing..."
        } else {
            MusicLeadingSilencePolicy.formatSkipSeconds(introSkipMs)
        }
        tvLoopEndVal.text = formatMs(loopEndMs)
        tvLoopStartVal.text = formatMs(loopStartMs)
        syncWaveformMarkers()
    }

    private fun loadWaveformAsync() {
        waveformView.setLoading(true)
        val file = File(originalTrack.localPath)
        lifecycleScope.launch {
            val pcm = MusicInstantCuePlayer.decodeHeadPcm(file)
            instantCuePlayer.load(pcm)
        }
        lifecycleScope.launch {
            val dur = resolveTrackDurationMs()
            val peaks = MusicWaveformExtractor.extractPeaks(file, dur)
            waveformView.setWaveform(dur, peaks)
            syncWaveformMarkers(dur)
        }
    }

    private fun selectWaveformTarget(target: WaveformTarget, focusIfZoomed: Boolean) {
        waveformTarget = target
        val dp = resources.displayMetrics.density
        for ((key, chip) in waveformTargetChips) {
            val selected = key == target
            val activeBg = when (key) {
                WaveformTarget.INTRO_SKIP -> 0xFF0277BD.toInt()
                WaveformTarget.LOOP_START -> 0xFF2E7D32.toInt()
                WaveformTarget.LOOP_END -> 0xFFD84315.toInt()
                WaveformTarget.PLAYHEAD -> waveformAccentColor
            }
            chip.background = GradientDrawable().apply {
                cornerRadius = 6 * dp
                setColor(if (selected) activeBg else 0xFF252330.toInt())
            }
            chip.setTextColor(if (selected) Color.WHITE else Color.parseColor("#B5B0C2"))
            chip.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        waveformView.setActiveTarget(target)
        if (focusIfZoomed) {
            waveformView.focusOnActiveTarget()
        }
    }

    private fun applyWaveformTimestamp(target: WaveformTarget, ms: Long) {
        when (target) {
            WaveformTarget.PLAYHEAD -> {
                instantCuePlayer.stop()
                latestPlaybackPosMs = ms
                if (isAuditioningThisTrack()) {
                    MusicPlayerController.seekTo(ms)
                } else {
                    val latest = MusicLibraryStore.snapshot.value.tracks.firstOrNull { it.id == originalTrack.id }
                        ?: originalTrack
                    MusicPlayerController.auditionFromExactMs(this, latest, ms)
                }
                syncWaveformMarkers()
            }
            WaveformTarget.INTRO_SKIP -> {
                introSkipUserEdited = true
                introSkipAnalyzing = false
                introSkipMs = MusicLeadingSilencePolicy.clampEditableSkipMs(
                    candidateMs = ms,
                    durationMs = resolveTrackDurationMs()
                )
                refreshLoopLabels()
            }
            WaveformTarget.LOOP_START -> {
                if (!loopEnabled) {
                    loopEnabled = true
                    switchLoop.isChecked = true
                    loopControlsContainer.visibility = View.VISIBLE
                }
                val dur = resolveTrackDurationMs().coerceAtLeast(1000L)
                loopStartMs = ms.coerceIn(0L, (loopEndMs - MIN_LOOP_SPAN_MS).coerceAtLeast(0L))
                if (loopEndMs > dur && dur > 0L) {
                    loopEndMs = dur
                }
                refreshLoopLabels()
            }
            WaveformTarget.LOOP_END -> {
                if (!loopEnabled) {
                    loopEnabled = true
                    switchLoop.isChecked = true
                    loopControlsContainer.visibility = View.VISIBLE
                }
                val dur = resolveTrackDurationMs().coerceAtLeast(loopStartMs + 500L)
                loopEndMs = ms.coerceIn(loopStartMs + MIN_LOOP_SPAN_MS, dur)
                refreshLoopLabels()
            }
        }
    }

    private fun syncWaveformMarkers(durationOverrideMs: Long? = null) {
        if (!::waveformView.isInitialized) {
            return
        }
        val dur = (durationOverrideMs ?: resolveTrackDurationMs()).coerceAtLeast(1L)
        waveformView.updateMarkers(
            durationMs = dur,
            playheadMs = latestPlaybackPosMs,
            introSkipMs = introSkipMs,
            loopEnabled = loopEnabled,
            loopStartMs = loopStartMs,
            loopEndMs = loopEndMs
        )
    }

    private fun executeSave(mode: SaveMode) {
        val title = etTitle.text?.toString().orEmpty().trim()
        val artist = etArtist.text?.toString().orEmpty().trim()
        val album = etAlbum.text?.toString().orEmpty().trim()
        val customTags = selectedTags.values.toList()

        if (title.isEmpty()) {
            Toast.makeText(this, "Enter a song title", Toast.LENGTH_SHORT).show()
            return
        }
        if (loopEnabled && loopEndMs <= loopStartMs + 200L) {
            Toast.makeText(this, "Loop End must be after Loop Start", Toast.LENGTH_SHORT).show()
            return
        }

        val previousTitle = originalTrack.title
        val originalSkipMs = originalTrack.leadingSilenceMs
        val introSkipChanged = introSkipUserEdited ||
            (originalSkipMs < 0L && !introSkipAnalyzing) ||
            (originalSkipMs >= 0L && introSkipMs != originalSkipMs)
        val metaOrCoverChanged = title != originalTrack.title ||
            artist != originalTrack.artist ||
            album != originalTrack.album ||
            pendingCoverBytes != null

        instantCuePlayer.stop()
        setBusy(UiBusyState.BUSY, "Saving to device...")
        lifecycleScope.launch {
            try {
                val trackId: String
                if (metaOrCoverChanged) {
                    val result = MusicTrackEditor.saveEdits(
                        context = this@MusicTrackDetailActivity,
                        track = originalTrack,
                        newTitle = title,
                        newArtist = artist,
                        newAlbum = album,
                        newCoverRawBytes = pendingCoverBytes
                    )
                    trackId = result.track.id
                } else {
                    trackId = originalTrack.id
                }
                MusicLibraryStore.updateTrackTags(this@MusicTrackDetailActivity, trackId, customTags)
                MusicLibraryStore.updateTrackLoop(
                    this@MusicTrackDetailActivity,
                    trackId,
                    loopEnabled,
                    loopStartMs,
                    loopEndMs
                )
                if (introSkipChanged || originalSkipMs >= 0L) {
                    MusicLibraryStore.updateLeadingSilence(
                        context = this@MusicTrackDetailActivity,
                        trackId = trackId,
                        leadingSilenceMs = introSkipMs,
                        mode = if (introSkipChanged) SilenceUpdateMode.USER_EDIT else SilenceUpdateMode.AUTO_DETECT
                    )
                }
                withContext(Dispatchers.IO) {
                    MusicLibraryStore.flushPersistNow()
                }
                MusicPlayerController.syncLibrary(MusicLibraryStore.snapshot.value.tracks)
                if (pausedMainPlayerForCue) {
                    pausedMainPlayerForCue = false
                    if (!MusicPlayerController.state.value.isPlaying) {
                        MusicPlayerController.togglePlayPause(applicationContext)
                    }
                }

                val needDriveSync = mode == SaveMode.LOCAL_AND_DRIVE &&
                    (pendingCoverBytes != null || title != previousTitle)
                if (!needDriveSync) {
                    val msg = if (pendingCoverBytes != null) {
                        "ジャケットとメタデータを保存しました（音声ファイル変更なし）"
                    } else {
                        "ライブラリへ保存しました（音声ファイル変更なし）"
                    }
                    Toast.makeText(this@MusicTrackDetailActivity, msg, Toast.LENGTH_SHORT).show()
                    finish()
                    return@launch
                }

                setBusy(UiBusyState.BUSY, "Syncing to Google Drive...")
                val latestTrack = MusicLibraryStore.snapshot.value.tracks
                    .firstOrNull { it.id == trackId } ?: originalTrack
                val remoteName = MusicTrackEditor.overwriteOnDrive(
                    context = this@MusicTrackDetailActivity,
                    track = latestTrack,
                    previousTitle = previousTitle
                )
                CloudDirtyTracker.clearItem(
                    this@MusicTrackDetailActivity,
                    SyncDomain.MUSIC,
                    "track:$trackId"
                )
                Toast.makeText(this@MusicTrackDetailActivity, "Drive へ反映しました: $remoteName", Toast.LENGTH_LONG).show()
                finish()
            } catch (e: Exception) {
                setBusy(UiBusyState.IDLE, "")
                Toast.makeText(this@MusicTrackDetailActivity, e.message ?: "Failed to save", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setBusy(state: UiBusyState, message: String) {
        val busy = state == UiBusyState.BUSY
        layoutBusy.visibility = if (busy) View.VISIBLE else View.GONE
        tvBusyMsg.text = message
        btnSaveTop.isEnabled = !busy
        btnSaveLocal.isEnabled = !busy
        btnSyncDrive.isEnabled = !busy
    }

    /** この楽曲が持っているタグのみチップ表示する（タップで解除） */
    private fun renderTagChips() {
        chipGroupTags.removeAllViews()
        val dp = resources.displayMetrics.density
        val accent = ContextCompat.getColor(this, R.color.music_accent)
        val snap = MusicLibraryStore.snapshot.value

        val assigned = selectedTags.values.sortedWith(
            compareByDescending<String> { snap.isFavoriteTag(it) }
                .thenBy { it.lowercase() }
        )
        tvTagPoolEmpty.visibility = if (assigned.isEmpty()) View.VISIBLE else View.GONE

        for (tag in assigned) {
            val key = tag.lowercase()
            val isFav = snap.isFavoriteTag(tag)
            val prefix = if (isFav) "★ " else ""
            val pill = TextView(this).apply {
                text = "$prefix#$tag  ×"
                textSize = 13.5f
                setTextColor(Color.WHITE)
                setPadding((12 * dp).toInt(), (7 * dp).toInt(), (10 * dp).toInt(), (7 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 16 * dp
                    setColor(accent)
                }
                setOnClickListener {
                    selectedTags.remove(key)
                    renderTagChips()
                }
            }
            chipGroupTags.addView(pill)
        }
    }

    /** + New Tag タップ時に既存タグプール（お気に入り優先）から選択・新規作成するモーダルを開く */
    private fun showArtworkMenu() {
        val options = arrayOf(
            "Search Artwork (iTunes)",
            "Choose from Local Files"
        )
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Artwork")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> openItunesArtworkPicker()
                    1 -> coverPicker.launch("image/*")
                }
            }
            .show()
    }

    private fun openItunesArtworkPicker() {
        val current = originalTrack.copy(
            title = etTitle.text?.toString()?.trim()?.ifEmpty { originalTrack.title } ?: originalTrack.title,
            artist = etArtist.text?.toString()?.trim()?.ifEmpty { originalTrack.artist } ?: originalTrack.artist
        )
        MusicCoverManagerSheet.showForTrack(this, current) { chosen ->
            val refreshed = MusicLibraryStore.snapshot.value.tracks.firstOrNull { it.id == originalTrack.id }
            if (refreshed != null) {
                originalTrack = refreshed
                pendingCoverBytes = null
                MusicArtworkBinder.bind(ivArt, ivPlaceholder, refreshed.artPath, refreshed.thumbPath)
            }
            showItunesMetadataConfirmDialog(chosen)
        }
    }

    private data class ItunesMetadataDiffField(
        val label: String,
        val beforeValue: String,
        val afterValue: String,
        val targetEdit: EditText,
        var selected: Boolean = true
    )

    private fun showItunesMetadataConfirmDialog(candidate: ItunesCoverCandidate) {
        if (isFinishing || isDestroyed) {
            return
        }
        val currentTitle = etTitle.text?.toString()?.trim().orEmpty()
        val currentArtist = etArtist.text?.toString()?.trim().orEmpty()
        val currentAlbum = etAlbum.text?.toString()?.trim().orEmpty()

        val candidateTitle = candidate.title.trim()
        val candidateArtist = candidate.artist.trim()
        val candidateAlbum = candidate.album.trim()

        val fields = mutableListOf<ItunesMetadataDiffField>()
        if (candidateTitle.isNotEmpty() && candidateTitle != currentTitle) {
            fields += ItunesMetadataDiffField("TITLE", currentTitle, candidateTitle, etTitle)
        }
        if (candidateArtist.isNotEmpty() && candidateArtist != currentArtist) {
            fields += ItunesMetadataDiffField("ARTIST", currentArtist, candidateArtist, etArtist)
        }
        if (candidateAlbum.isNotEmpty() && candidateAlbum != currentAlbum) {
            fields += ItunesMetadataDiffField("ALBUM", currentAlbum, candidateAlbum, etAlbum)
        }
        if (fields.isEmpty()) {
            return
        }

        val dp = resources.displayMetrics.density
        val accent = ContextCompat.getColor(this, R.color.music_accent)
        val sheet = BottomSheetDialog(
            this,
            com.google.android.material.R.style.Theme_Material3_Dark_BottomSheetDialog
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFF14121B.toInt())
                cornerRadii = floatArrayOf(22 * dp, 22 * dp, 22 * dp, 22 * dp, 0f, 0f, 0f, 0f)
            }
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (24 * dp).toInt())
        }

        // 上部グラバー
        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams((36 * dp).toInt(), (5 * dp).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (14 * dp).toInt()
            }
            background = GradientDrawable().apply {
                cornerRadius = 3 * dp
                setColor(0xFF4A4658.toInt())
            }
        })

        // ヘッダー（適用済みジャケットサムネイル＋タイトル）
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (14 * dp).toInt()
            }
        }
        val thumbSize = (46 * dp).toInt()
        val thumbBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize).apply {
                marginEnd = (12 * dp).toInt()
            }
            background = GradientDrawable().apply {
                cornerRadius = 10 * dp
                setColor(0xFF23202E.toInt())
            }
            clipToOutline = true
        }
        val ivThumb = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        val ivThumbPlaceholder = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            gravity = Gravity.CENTER
            text = "♪"
            textSize = 18f
            setTextColor(0xFF7B778B.toInt())
        }
        thumbBox.addView(ivThumbPlaceholder)
        thumbBox.addView(ivThumb)
        MusicArtworkBinder.bind(ivThumb, ivThumbPlaceholder, originalTrack.artPath, originalTrack.thumbPath)
        header.addView(thumbBox)

        val headerTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerTextCol.addView(TextView(this).apply {
            text = "Apply iTunes Info"
            textSize = 17.5f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
        })
        headerTextCol.addView(TextView(this).apply {
            text = "Tap a card to include or exclude each change"
            textSize = 12.5f
            setTextColor(0xFF9A96A8.toInt())
            setPadding(0, (2 * dp).toInt(), 0, 0)
        })
        header.addView(headerTextCol)
        root.addView(header)

        // フッターの適用ボタン参照（チェック変更時に件数を更新）
        lateinit var btnApply: TextView
        fun refreshApplyButton() {
            val count = fields.count { it.selected }
            btnApply.text = when (count) {
                0 -> "Select Fields"
                1 -> "Apply 1 Field"
                else -> "Apply $count Fields"
            }
            btnApply.isEnabled = count > 0
            btnApply.alpha = if (count > 0) 1f else 0.42f
        }

        // 各項目の Before → After カード一覧
        val cardsScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val cardsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        cardsScroll.addView(cardsContainer)

        fields.forEach { field ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (10 * dp).toInt()
                }
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            }

            // 上段: フィールド名 + チェック丸バッジ
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * dp).toInt()
                }
            }
            val tvLabel = TextView(this).apply {
                text = field.label
                textSize = 11f
                letterSpacing = 0.08f
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val checkBadge = TextView(this).apply {
                val size = (22 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size)
                gravity = Gravity.CENTER
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
            }
            topRow.addView(tvLabel)
            topRow.addView(checkBadge)
            card.addView(topRow)

            // 中段: Before 行
            val beforeRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (6 * dp).toInt()
                }
            }
            val tvBeforeTag = TextView(this).apply {
                text = "Before"
                textSize = 10.5f
                setTextColor(0xFF9A96A8.toInt())
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    cornerRadius = 6 * dp
                    setColor(0xFF2B2738.toInt())
                }
                setPadding((7 * dp).toInt(), (2 * dp).toInt(), (7 * dp).toInt(), (2 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    (52 * dp).toInt(),
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * dp).toInt()
                }
            }
            val tvBeforeVal = TextView(this).apply {
                text = field.beforeValue.ifEmpty { "(empty)" }
                textSize = 13.5f
                setTextColor(if (field.beforeValue.isEmpty()) 0xFF6E6A7D.toInt() else 0xFFA29EB2.toInt())
                if (field.beforeValue.isEmpty()) {
                    setTypeface(typeface, Typeface.ITALIC)
                }
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            beforeRow.addView(tvBeforeTag)
            beforeRow.addView(tvBeforeVal)
            card.addView(beforeRow)

            // 下段: After 行
            val afterRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvAfterTag = TextView(this).apply {
                text = "After"
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding((7 * dp).toInt(), (2 * dp).toInt(), (7 * dp).toInt(), (2 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    (52 * dp).toInt(),
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * dp).toInt()
                }
            }
            val tvAfterVal = TextView(this).apply {
                text = field.afterValue
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            afterRow.addView(tvAfterTag)
            afterRow.addView(tvAfterVal)
            card.addView(afterRow)

            fun updateCardVisual() {
                val active = field.selected
                card.background = GradientDrawable().apply {
                    cornerRadius = 14 * dp
                    setColor(if (active) 0xFF211E2D.toInt() else 0xFF191722.toInt())
                    setStroke(
                        (if (active) 1.5f else 1f).let { (it * dp).toInt().coerceAtLeast(1) },
                        if (active) accent else 0xFF2E2B3B.toInt()
                    )
                }
                tvLabel.setTextColor(if (active) accent else 0xFF7E7A8F.toInt())
                checkBadge.text = if (active) "✓" else ""
                checkBadge.setTextColor(Color.WHITE)
                checkBadge.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (active) {
                        setColor(accent)
                    } else {
                        setColor(Color.TRANSPARENT)
                        setStroke((1.5f * dp).toInt().coerceAtLeast(1), 0xFF565266.toInt())
                    }
                }
                if (field.beforeValue.isNotEmpty()) {
                    tvBeforeVal.paintFlags = if (active) {
                        tvBeforeVal.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                    } else {
                        tvBeforeVal.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
                    }
                }
                tvAfterTag.setTextColor(if (active) accent else 0xFF7E7A8F.toInt())
                tvAfterTag.background = GradientDrawable().apply {
                    cornerRadius = 6 * dp
                    setColor(if (active) ((accent and 0x00FFFFFF) or 0x26000000) else 0xFF262332.toInt())
                }
                tvAfterVal.setTextColor(if (active) Color.WHITE else 0xFF8A869B.toInt())
                card.alpha = if (active) 1f else 0.72f
            }

            updateCardVisual()
            card.setOnClickListener {
                field.selected = !field.selected
                updateCardVisual()
                refreshApplyButton()
            }
            cardsContainer.addView(card)
        }
        root.addView(cardsScroll)

        // フッターボタン（Artwork Only / Apply N Fields）
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * dp).toInt()
            }
        }
        val btnKeepOnly = TextView(this).apply {
            text = "Artwork Only"
            textSize = 14.5f
            setTextColor(0xFFC8C4D6.toInt())
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(0xFF252232.toInt())
            }
            setPadding(0, (13 * dp).toInt(), 0, (13 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (10 * dp).toInt()
            }
            setOnClickListener { sheet.dismiss() }
        }
        btnApply = TextView(this).apply {
            textSize = 14.5f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(accent)
            }
            setPadding(0, (13 * dp).toInt(), 0, (13 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f)
            setOnClickListener {
                var appliedCount = 0
                fields.forEach { field ->
                    if (field.selected) {
                        field.targetEdit.setText(field.afterValue)
                        appliedCount++
                    }
                }
                sheet.dismiss()
                if (appliedCount > 0) {
                    Toast.makeText(
                        this@MusicTrackDetailActivity,
                        "Filled $appliedCount field(s) from iTunes (tap Save to commit)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        refreshApplyButton()
        footer.addView(btnKeepOnly)
        footer.addView(btnApply)
        root.addView(footer)

        sheet.setContentView(root)
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true
        sheet.show()
    }

    private fun openTagSelector() {
        val excluded = buildSet {
            add(originalTrack.title.trim().lowercase())
            originalTrack.autoTags().forEach { add(it.lowercase()) }
        }
        MusicTagPickerSheet.showForTrackTags(
            context = this,
            initialSelected = selectedTags.values.toList(),
            excludedLower = excluded
        ) { chosen ->
            selectedTags.clear()
            for (tag in chosen) {
                val clean = tag.trim()
                if (clean.isNotEmpty()) {
                    selectedTags[clean.lowercase()] = clean
                }
            }
            renderTagChips()
        }
    }

    private fun isAuditioningThisTrack(): Boolean =
        MusicPlayerController.state.value.currentTrack?.id == originalTrack.id

    private fun resolveTrackDurationMs(): Long {
        val st = MusicPlayerController.state.value
        if (st.currentTrack?.id == originalTrack.id && st.durationMs > 0L) {
            return st.durationMs
        }
        return originalTrack.durationMs
    }

    private fun formatMs(ms: Long): String =
        MusicLeadingSilencePolicy.formatTimeHundredths(ms)

    private fun sectionHeader(title: String, dp: Float): TextView = TextView(this).apply {
        text = title
        textSize = 11.5f
        setTextColor(Color.parseColor("#8E8A9B"))
        setTypeface(typeface, Typeface.BOLD)
        setPadding((4 * dp).toInt(), (18 * dp).toInt(), 0, (6 * dp).toInt())
    }

    private fun cardBox(dp: Float): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = 14 * dp
            setColor(0xFF1A1922.toInt())
        }
        setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
    }

    private fun addField(parent: LinearLayout, label: String, hintText: String, dp: Float): EditText {
        parent.addView(TextView(this).apply {
            text = label
            textSize = 11.5f
            setTextColor(Color.parseColor("#9A96A8"))
            setPadding(0, (6 * dp).toInt(), 0, 0)
        })
        val et = EditText(this).apply {
            hint = hintText
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#676473"))
            textSize = 15f
            setSingleLine(true)
        }
        parent.addView(et)
        return et
    }

    private fun addTimePointRow(
        parent: LinearLayout,
        label: String,
        accent: Int,
        dp: Float,
        onDelta: (Long) -> Unit,
        onCaptureNow: () -> Unit
    ): TextView {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (12 * dp).toInt(), 0, (4 * dp).toInt())
        }
        val tvLabel = TextView(this).apply {
            text = label
            textSize = 12.5f
            setTextColor(Color.parseColor("#CAC4D0"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvVal = TextView(this).apply {
            text = "0:00.00"
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        }
        header.addView(tvLabel)
        header.addView(tvVal)
        parent.addView(header)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun chipBtn(text: String, style: ChipStyle, onClick: () -> Unit): TextView = TextView(this).apply {
            val isAccent = style == ChipStyle.ACCENT
            this.text = text
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTextColor(if (isAccent) Color.WHITE else Color.parseColor("#E6E1E5"))
            background = GradientDrawable().apply {
                cornerRadius = 8 * dp
                setColor(if (isAccent) accent else 0xFF2B2838.toInt())
            }
            setPadding((4 * dp).toInt(), (7 * dp).toInt(), (4 * dp).toInt(), (7 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (5 * dp).toInt()
            }
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { onClick() }
        }
        btnRow.addView(chipBtn("-0.1s", ChipStyle.NORMAL) { onDelta(-FINE_STEP_MS) })
        btnRow.addView(chipBtn("-0.01s", ChipStyle.NORMAL) { onDelta(-MICRO_STEP_MS) })
        btnRow.addView(chipBtn("+0.01s", ChipStyle.NORMAL) { onDelta(MICRO_STEP_MS) })
        btnRow.addView(chipBtn("+0.1s", ChipStyle.NORMAL) { onDelta(FINE_STEP_MS) })
        btnRow.addView(chipBtn("Now", ChipStyle.ACCENT, onCaptureNow))
        parent.addView(btnRow)
        return tvVal
    }

    private fun divider(dp: Float): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (1 * dp).toInt().coerceAtLeast(1)
        )
        setBackgroundColor(0x22FFFFFF)
    }
}
