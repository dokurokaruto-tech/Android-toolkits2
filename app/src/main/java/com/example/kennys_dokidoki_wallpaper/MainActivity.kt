package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import java.io.FileInputStream
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.button.MaterialButton
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.random.Random

class MainActivity : AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener {

    /** アプリが所有していない画像もOSの承認ダイアログで削除するための仕掛け */
    private val imageDeletionRequester = ImageDeletionRequester(this)

    private lateinit var allImagesAdapter: AllImagesAdapter
    private lateinit var imageSetAdapter: ImageSetAdapter
    private lateinit var tagPromptAdapter: TagPromptAdapter
    private lateinit var promptCardAdapter: PromptCardAdapter
    private lateinit var presetAdapter: PresetAdapter
    private lateinit var baseModelAdapter: BaseModelAdapter
    private var switchingBaseModel = false
    private lateinit var settingsLayout: LinearLayout
    private lateinit var layoutBuilder: View
    private lateinit var builderScroll: NestedScrollView
    private lateinit var promptBuilderAppleUi: PromptBuilderAppleUi
    private lateinit var recyclerViewAllImages: RecyclerView
    private lateinit var recyclerViewSets: RecyclerView
    private lateinit var recyclerViewTagPrompts: RecyclerView
    private lateinit var recyclerViewPromptCards: RecyclerView
    private lateinit var recyclerViewPresets: RecyclerView
    private lateinit var fabAdd: FloatingActionButton
    private lateinit var fabAddPromptCategory: FloatingActionButton
    private lateinit var bottomNavVisual: BottomNavigationView
    private var syncingBottomNav = false
    private lateinit var selectedStripAdapter: SelectedCardStripAdapter
    private lateinit var selectedStrip: CollapsibleCardStrip
    private var isStripCollapsed = false
    private lateinit var recyclerSelectedCards: RecyclerView
    private var lastStripPad = -1
    private lateinit var btnUndo: View
    private lateinit var btnRedo: View
    private lateinit var generationRing: ProgressRingView
    private lateinit var generationOverallRing: ProgressRingView

    // ===== プロンプトビルダーの undo/redo =====
    private data class BuilderSnapshot(
        val selectionLevels: Map<String, Int>,
        val randomEnabledCategories: Set<String>,
        val randomizerIncludedIds: Set<String>,
        val genWidth: Int,
        val genHeight: Int,
        val genSteps: Int,
        val genBatchCount: Int,
        val genSampler: String
    )
    private val builderHistory = mutableListOf<BuilderSnapshot>()
    private var builderHistoryCursor = -1
    private var suspendBuilderHistory = false
    private var builderSelectionUiRefreshPosted = false

    private lateinit var selectionActionBar: LinearLayout
    private lateinit var tvSelectionCount: TextView
    private lateinit var allImagesActionBar: LinearLayout
    private lateinit var imageSetsActionBar: LinearLayout
    private lateinit var cbShowTags: CheckBox
    private lateinit var btnVisualCloudSync: View
    private lateinit var ivVisualCloudIcon: ImageView
    private lateinit var pbVisualCloudLoading: ProgressBar
    private lateinit var tvVisualCloudBadge: TextView

    private enum class VisualCloudBtnState {
        IDLE,
        SCANNING,
        HAS_CHANGES,
        UP_TO_DATE
    }

    private var visualCloudState: VisualCloudBtnState = VisualCloudBtnState.IDLE
    private var cachedVisualScan: VisualDiffScanResult? = null
    private lateinit var btnSortDirection: ImageButton
    private lateinit var tvFilterCount: TextView
    private lateinit var btnGenerateConcatenatedTop: MaterialButton
    private lateinit var btnViewGenerated: Button
    private lateinit var btnRestorePip: Button
    private lateinit var btnSwitchColumns: Button
    private val pipPresenceListener: (Boolean) -> Unit = {
        runOnUiThread { syncBuilderRestorePipButton() }
    }

    // Generation Settings Views
    private lateinit var tvSettingResolution: TextView
    private lateinit var tvSettingSteps: TextView
    private lateinit var tvSettingBatch: TextView
    private lateinit var tvSettingSampler: TextView

    // Generation Settings Values
    private var genWidth = 720
    private var genHeight = 1280
    private var genSteps = 20
    private var genBatchCount = 1
    private var genSampler = "Euler a"

    // いま出している機能。ボトムメニューの代わりに状態をここで持つ
    private var currentSectionId: Int = R.id.nav_all_images
    private var currentFilterTarget: String? = null
    private var currentFilterHas: Boolean = true
    private var isSortAscending: Boolean = true
    private var promptCardColumnCount = 2

    private var tempCardThumbnailUri: Uri? = null
    private var ivDialogThumbnailPreview: ImageView? = null

    private lateinit var promptItemTouchHelper: ItemTouchHelper
    private lateinit var presetItemTouchHelper: ItemTouchHelper

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.action == MotionEvent.ACTION_DOWN) {
            val intent = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_SHOW_SET_NAME")
            intent.setPackage(packageName)
            sendBroadcast(intent)
        }
        return super.dispatchTouchEvent(ev)
    }

    private val pickImagesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val data = result.data
            val urisString = data?.getStringArrayListExtra("selected_uris")
            if (urisString.isNullOrEmpty()) {
                return@registerForActivityResult
            }
            lifecycleScope.launch(Dispatchers.IO) {
                var addedCount = 0
                val newlyAdded = ArrayList<ImageEntry>()
                for (uriStr in urisString) {
                    val srcUri = Uri.parse(uriStr)
                    val managedUri = ManagedVisualStorage.copyIntoManagedDir(this@MainActivity, srcUri) ?: continue
                    val managedStr = managedUri.toString()
                    if (DataManager.allImages.none { it.uri.toString() == managedStr }) {
                        val entry = ImageEntry(managedUri)
                        DataManager.allImages.add(entry)
                        newlyAdded.add(entry)
                        addedCount++
                    }
                }
                if (newlyAdded.isNotEmpty()) {
                    PngPromptTagExtractor.enrichEmptyEntries(this@MainActivity, newlyAdded)
                }
                if (addedCount > 0) {
                    DataManager.saveData(this@MainActivity)
                }
                withContext(Dispatchers.Main) {
                    allImagesAdapter.notifyDataSetChanged()
                    if (addedCount > 0) {
                        Toast.makeText(
                            this@MainActivity,
                            "${addedCount}枚を MyDigitalRecord へコピーして追加しました",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    private val importTavernCardLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri = result.data?.data
            if (uri != null) {
                processImportedTavernCard(uri)
            }
        }
    }

    private val civitaiBrowserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            refreshBaseModels(silent = true)
        }
    }

    private fun processImportedTavernCard(sourceUri: Uri) {
        try {
            val inputStream = contentResolver.openInputStream(sourceUri)
            if (inputStream == null) {
                Toast.makeText(this, "ファイルを開けなかったわ。", Toast.LENGTH_SHORT).show()
                return
            }

            val json = TavernCardParser.parsePng(inputStream)
            if (json == null) {
                AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                    .setTitle("インポート失敗")
                    .setMessage("選択したPNG画像からキャラクター情報（Tavern/Chub仕様）が見つからなかったわ。通常の画像としてアルバムに追加する？")
                    .setPositiveButton("通常の画像として追加") { _, _ ->
                        val localUri = TavernCardParser.copyUriToLocalFiles(this, sourceUri, "imported_image", "png") ?: sourceUri
                        if (DataManager.allImages.none { it.uri.toString() == localUri.toString() }) {
                            DataManager.allImages.add(ImageEntry(localUri))
                            DataManager.saveData(this)
                            applyQuickFilter()
                            Toast.makeText(this, "通常の画像として追加したわよ！", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
                return
            }

            val charData = TavernCardParser.extractCharacterData(json)

            // ここで編集ダイアログを表示するわよ！
            CharacterImportEditor.showImportEditorDialog(this, charData) { editedCharData ->
                val formattedText = TavernCardParser.formatDescriptionText(editedCharData)
                val localUri = TavernCardParser.copyUriToLocalFiles(this, sourceUri, "tavern_character", "png") ?: sourceUri

                val newEntry = ImageEntry(
                    uri = localUri,
                    description = formattedText
                )

                // 「chub」タグを自動付与して、タグが存在しない場合は「その他」に自動生成するわ♡
                TagManager.addTag(this, "chub")
                newEntry.tags.add("chub")

                if (DataManager.allImages.none { it.uri.toString() == localUri.toString() }) {
                    DataManager.allImages.add(newEntry)
                    DataManager.saveData(this)
                    applyQuickFilter()

                    AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                        .setTitle("🎭 キャラクターインポート完了")
                        .setMessage("『${editedCharData.name}』のインポートに成功したわよ！\n\n【最初のセリフ】:\n${editedCharData.firstMes.ifEmpty { "（未設定）" }}\n\nチャット画面を開くと、このセリフから会話がスタートするわ☆")
                        .setPositiveButton("チャットを開始") { _, _ ->
                            val intent = Intent(this, ChatOverlayActivity::class.java).apply {
                                putExtra("IMAGE_URI", localUri.toString())
                            }
                            startActivity(intent)
                        }
                        .setNegativeButton("一覧に戻る", null)
                        .show()
                } else {
                    Toast.makeText(this, "このキャラクター画像は既に登録されているわ。", Toast.LENGTH_SHORT).show()
                }
            }

        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "エラーが発生しました: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showAddImageOptionsDialog() {
        val options = arrayOf(
            "🖼️ ギャラリーから画像を選択 (通常)",
            "📁 フォルダから一括取り込み（サブフォルダ含む）",
            "🎭 Chub / Tavern キャラカードをインポート (PNG)",
            "🌐 Chub.ai から直接インポート (アプリ内ブラウザ)",
            getString(R.string.concierge_menu_ask)
        )
        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("画像の追加方法を選択")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val intent = Intent(this, CustomFilePickerActivity::class.java)
                        pickImagesLauncher.launch(intent)
                    }
                    1 -> pickRecursiveImportFolderLauncher.launch(null)
                    2 -> {
                        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "image/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                        }
                        importTavernCardLauncher.launch(intent)
                    }
                    3 -> {
                        val intent = Intent(this, ChubBrowserActivity::class.java)
                        startActivity(intent)
                    }
                    4 -> JevConciergeDialog.show(this, ConciergeEntry.ALL_IMAGES, conciergeHost())
                }
            }
            .show()
    }

    /** 采配コンシェルジュの実行口。適用・選択・遷移はメインスレッドで受ける */
    private fun conciergeHost(): ConciergeHost = object : ConciergeHost {
        override fun refreshBuilder() {
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            notifyLiveBatchBuilderChanged()
        }

        override fun refreshTags() {
            tagPromptAdapter.refreshItemsFromManager()
            applyQuickFilter()
        }

        override fun applyPreset(preset: Preset) {
            this@MainActivity.applyPreset(preset)
        }

        override fun selectCards(ids: Collection<String>, mode: CardSelectionMode) {
            val valid = ids.filter { id ->
                PromptCardManager.promptCards.any { it.id == id }
            }.toSet()
            val replace = mode == CardSelectionMode.REPLACE
            if (replace && valid.isEmpty()) {
                return
            }
            val changed = mutableSetOf<String>()
            if (replace) {
                changed += PromptCardManager.selectionLevels.keys
                PromptCardManager.selectionLevels.clear()
            }
            valid.forEach {
                if (PromptCardManager.selectionLevels.put(it, 1) != 1) {
                    changed += it
                }
            }
            if (changed.isEmpty()) {
                return
            }
            PromptCardManager.saveInteractiveState(this@MainActivity)
            changed.forEach { promptCardAdapter.notifyCardChanged(it) }
            val hasSelection = PromptCardManager.selectionLevels.isNotEmpty() ||
                PromptCardManager.randomEnabledCategories.isNotEmpty()
            btnGenerateConcatenatedTop.isEnabled = hasSelection
            btnGenerateConcatenatedTop.alpha = if (hasSelection) 1.0f else 0.5f
            scheduleBuilderSelectionUiRefresh()
        }

        override fun filterImages(tag: String) {
            showSection(R.id.nav_all_images)
            currentFilterTarget = tag
            currentFilterHas = true
            applyQuickFilter()
            Toast.makeText(this@MainActivity, "タグ『$tag』で絞り込みました。", Toast.LENGTH_SHORT).show()
        }

        override fun startGeneration() {
            showSection(R.id.nav_builder)
            btnGenerateConcatenatedTop.performClick()
        }

        override fun selectionSnapshot(): Map<String, Int> =
            PromptCardManager.selectionLevels.toMap()

        override fun restoreSelection(levels: Map<String, Int>) {
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(levels)
            PromptCardManager.saveInteractiveState(this@MainActivity)
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            updateSelectedCardStrip()
            commitBuilderState()
        }

        override fun builderSnapshot(): ConciergeBuilderState = ConciergeBuilderState(
            selection = PromptCardManager.selectionLevels.toMap(),
            random = PromptCardManager.randomEnabledCategories.toSet(),
            width = genWidth,
            height = genHeight,
            steps = genSteps,
            batch = genBatchCount,
            sampler = genSampler
        )

        override fun restoreBuilder(state: ConciergeBuilderState) {
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(state.selection)
            PromptCardManager.randomEnabledCategories.clear()
            PromptCardManager.randomEnabledCategories.addAll(state.random)
            genWidth = state.width
            genHeight = state.height
            genSteps = state.steps
            genBatchCount = state.batch
            genSampler = state.sampler
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putInt("gen_width", genWidth)
                .putInt("gen_height", genHeight)
                .putInt("gen_steps", genSteps)
                .putInt("gen_batch_count", genBatchCount)
                .putString("gen_sampler", genSampler)
                .apply()
            updateGenSettingsUI()
            PromptCardManager.saveCards(this@MainActivity)
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            updateSelectedCardStrip()
            commitBuilderState()
        }

        override fun filterSnapshot(): ConciergeFilterState =
            ConciergeFilterState(currentFilterTarget, currentFilterHas)

        override fun setFilter(target: String?, has: Boolean) {
            showSection(R.id.nav_all_images)
            currentFilterTarget = target
            currentFilterHas = has
            applyQuickFilter()
        }

        override fun openBulkThumbnails(kind: ThumbKind, category: String, onDone: (Int) -> Unit) {
            if (kind == ThumbKind.CARD) {
                val cards = PromptCardManager.promptCards.filter { it.category == category }
                if (cards.isEmpty()) {
                    Toast.makeText(this@MainActivity, "このカテゴリーには対象がありません。", Toast.LENGTH_SHORT).show()
                    onDone(0)
                    return
                }
                BulkThumbnailDialog.show(
                    this@MainActivity,
                    "カードの一括サムネイル",
                    cards.map { BulkThumbnailPickerPolicy.entry(it.id, it.label, it.thumbnailUri?.toString()) }
                ) { ids ->
                    val items = cards.filter { it.id in ids.toSet() }.map { card ->
                        val (prompt, negative) = getConcatenatedPromptForCard(card.mainPrompt, card.negativePrompt)
                        ThumbnailBindPolicy.Item(
                            ThumbnailBindPolicy.Target.card(card.id),
                            thumbnailRequest(prompt, negative)
                        )
                    }
                    onDone(if (ThumbnailGenerationCoordinator.start(this@MainActivity, items)) ids.size else 0)
                }
            } else {
                val presets = PresetManager.presets.filter { it.category == category }
                if (presets.isEmpty()) {
                    Toast.makeText(this@MainActivity, "このカテゴリーには対象がありません。", Toast.LENGTH_SHORT).show()
                    onDone(0)
                    return
                }
                BulkThumbnailDialog.show(
                    this@MainActivity,
                    "プリセットの一括サムネイル",
                    presets.map { BulkThumbnailPickerPolicy.entry(it.id, it.name, it.thumbnailUri?.toString()) }
                ) { ids ->
                    val items = presets.filter { it.id in ids.toSet() }.mapNotNull { preset ->
                        val request = thumbnailRequestForPreset(preset) ?: return@mapNotNull null
                        ThumbnailBindPolicy.Item(ThumbnailBindPolicy.Target.preset(preset.id), request)
                    }
                    if (items.isEmpty()) {
                        Toast.makeText(this@MainActivity, "カードもランダム対象も無い。", Toast.LENGTH_SHORT).show()
                        onDone(0)
                        return@show
                    }
                    onDone(if (ThumbnailGenerationCoordinator.start(this@MainActivity, items)) ids.size else 0)
                }
            }
        }
    }

    private val pickCardThumbnailLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri = result.data?.data
            if (uri != null) {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                tempCardThumbnailUri = uri
                loadThumbnailPreview(uri)
            }
        }
    }

    /**
     * 編集ダイアログのサムネイルプレビューを更新する。
     * 画像本来の比率を保ったまま表示するため、リアル画像を読み込むときは
     * ImageView に設定された tint を解除する（かけたままだと単色化されてしまう）。
     * 画像がないときはギャラリーアイコンを淡色で表示する。
     */
    private fun loadThumbnailPreview(uri: Uri?) {
        val iv = ivDialogThumbnailPreview ?: return
        if (uri != null) {
            iv.imageTintList = null
            Glide.with(this)
                .load(uri)
                .diskCacheStrategy(ImageStoragePolicy.glideDiskCache(uri))
                .into(iv)
        } else {
            iv.setImageResource(android.R.drawable.ic_menu_gallery)
            iv.imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#CAC4D0"))
        }
    }

    private val pickSaveFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, 
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            prefs.edit().putString("gen_save_folder_uri", uri.toString()).apply()
            Toast.makeText(this, "保存先フォルダーを設定しました。", Toast.LENGTH_SHORT).show()
            updateSaveFolderDisplay()
        }
    }

    private val pickThumbnailSaveFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, 
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            prefs.edit().putString("gen_thumbnail_save_folder_uri", uri.toString()).apply()
            Toast.makeText(this, "サムネイルの保存先を設定しました。", Toast.LENGTH_SHORT).show()
            updateSaveFolderDisplay()
        }
    }

    private val pickRelinkFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) {
            return@registerForActivityResult
        }
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        runRelinkFromTree(uri)
    }

    private val pickRecursiveImportFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) {
            return@registerForActivityResult
        }
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        runRecursiveFolderImport(uri)
    }

    private val relinkMediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.any { it }) {
            executeMediaStoreRelink()
        } else {
            Toast.makeText(this, "画像へのアクセス権限が必要です。", Toast.LENGTH_LONG).show()
        }
    }

    private val mediaRenameWriteRequestLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            runTimestampRename(RenamePromptMode.SKIP_PROMPT)
        } else {
            Toast.makeText(this, "リネームの変更許可がキャンセルされました。", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickDbJsonLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            runMigration(uri)
        }
    }

    private val createBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { outputStream ->
                    if (BackupManager.exportBackup(this, outputStream)) {
                        Toast.makeText(this, "バックアップを保存したわよ！✨", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "バックアップの保存に失敗したわ…", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                Toast.makeText(this, "エラーが発生したわ: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                .setTitle("復元の確認")
                .setMessage("選択したファイルから復元しますか？\n現在の全てのタグ、画像、プロンプト、プリセットなどのデータが上書きされるわよ！")
                .setPositiveButton("復元する") { _, _ ->
                    try {
                        contentResolver.openInputStream(uri)?.use { inputStream ->
                            if (BackupManager.importBackup(this, inputStream)) {
                                TagManager.loadTags(this, forceReload = true)
                                DataManager.loadData(this, forceReload = true)
                                PromptCardManager.loadCards(this)
                                PresetManager.loadPresets(this)
                                
                                tagPromptAdapter.refreshItemsFromManager()
                                allImagesAdapter.notifyDataSetChanged()
                                applyQuickFilter()
                                
                                Toast.makeText(this, "データを復元したわよ！復活！✨", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(this, "データの復元に失敗したわ…", Toast.LENGTH_LONG).show()
                            }
                        }
                    } catch (e: Exception) {
                        Toast.makeText(this, "エラーが発生したわ: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
    }

    private var tvSaveFolderDisplay: TextView? = null
    private var tvThumbFolderDisplay: TextView? = null
    private var tvThreePowerSummary: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TagManager.loadTags(this)
        PromptCardManager.loadCards(this)
        PresetManager.loadPresets(this)
        
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        isSortAscending = settingsPrefs.getBoolean("sort_ascending", true)
        promptCardColumnCount = settingsPrefs.getInt("prompt_card_columns", 2)
        
        genWidth = settingsPrefs.getInt("gen_width", 720)
        genHeight = settingsPrefs.getInt("gen_height", 1280)
        genSteps = settingsPrefs.getInt("gen_steps", 20)
        genBatchCount = settingsPrefs.getInt("gen_batch_count", 1)
        genSampler = settingsPrefs.getString("gen_sampler", "Euler a") ?: "Euler a"
        
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        setupUI()
        showSection(sectionIdFrom(intent))
        observeGenerationProgress()
        // アプリを閉じている間もPC側で続いたジョブへ再接続する。
        // 問い合わせが終わるまで生成ボタンを新規受付に使わせず、二重送信を防ぐ。
        if (GenerationAgentClient.hasPendingJob(this)) {
            GenerationProgressManager.startGeneration(
                batchMode = true,
                total = 1,
                silent = false
            )
            if (!GenerationProgressActivity.isPipActive &&
                !GenerationPipExpandPolicy.shouldSuppressPipRelaunch()
            ) {
                startActivity(Intent(this, GenerationProgressActivity::class.java))
            }
        }
        ThumbnailGenerationCoordinator.ensureWatching(this)
        // 生成ジョブの有無や以前の「聞いた」記録は見ない。
        // いまホーム壁紙でなければ、インストール直後の最初の画面で必ず出す。
        window.decorView.post { WallpaperSetupCoordinator.offerIfNeeded(this) }

        getSharedPreferences("wallpaper_prefs", Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(this)
        getSharedPreferences("settings", Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(this)
        
        updateActiveImageHighlight()

        // 画像一覧の読み込み・サムネ復旧・自動バックアップは画面表示を止めないよう裏スレッドで実行する
        lifecycleScope.launch(Dispatchers.IO) {
            val loadedNow = !DataManager.isLoaded
            if (loadedNow) {
                DataManager.loadData(this@MainActivity)
            }
            runCatching { ThumbnailLocalCache.adoptExisting(this@MainActivity) }
            runCatching { BackupManager.initializeLastKnownCounts(this@MainActivity) }
            runCatching { BackupManager.createAutoBackup(this@MainActivity) }
            if (loadedNow) {
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        refreshAllUI()
                        updateActiveImageHighlight()
                    }
                }
            }
        }
        window.decorView.post { maybePromptDriveVaultSyncOnStartup() }
    }

    private fun observeGenerationProgress() {
        lifecycleScope.launch {
            GenerationProgressManager.state.collect { state ->
                runOnUiThread {
                if (state.isGenerating) {
                    // 生成中は割り込み・停止メニューを開く。
                    btnGenerateConcatenatedTop.text = "生成操作"
                    btnGenerateConcatenatedTop.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#FF3366"))

                    // 通常画像だけでなく、プロンプトカード／プリセットカードの
                    // サムネイル生成(silent)でも同じ角丸プログレスバーを表示する。
                    // silent はPiPを出さないという意味であり、トップバーの進捗は隠さない。
                    if (::generationRing.isInitialized && ::generationOverallRing.isInitialized) {
                        val current = GenerationRingProgressPolicy.currentImage(
                            state.currentImageProgress.takeIf { it > 0f || state.completedCount > 0 },
                            state.progress,
                            state.completedCount,
                            state.totalBatch
                        )
                        val overall = GenerationRingProgressPolicy.overall(
                            state.completedCount,
                            state.totalBatch,
                            current
                        )
                        generationRing.visibility = View.VISIBLE
                        generationOverallRing.visibility = View.VISIBLE
                        generationRing.setProgress(current)
                        generationOverallRing.setProgress(overall)
                        syncGenerationRing()
                    }

                    // PiPが閉じてる時だけ復活ボタンを出すわよ。
                    // ただしサムネイル生成(silent)ではPiP画面がないので出さない
                    // （これを出すとトップバーのボタンが詰まってタイトル/生成ボタンが縦長になる）。
                    syncBuilderRestorePipButton()
                } else {
                    btnGenerateConcatenatedTop.text = "生成"
                    btnGenerateConcatenatedTop.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#D0BCFF"))
                    if (::generationRing.isInitialized) {
                        generationRing.visibility = View.GONE
                        generationRing.setProgress(0f)
                    }
                    if (::generationOverallRing.isInitialized) {
                        generationOverallRing.visibility = View.GONE
                        generationOverallRing.setProgress(0f)
                    }
                    syncBuilderRestorePipButton()
                }
                }
            }
        }
        handleChatConciergeExtras(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra(HomeSection.EXTRA_KEY) || intent.hasExtra(EXTRA_SECTION_ID)) {
            showSection(sectionIdFrom(intent))
        }
        handleChatConciergeExtras(intent)
    }

    /** チャット画面のコンシェルジュからの依頼。生成開始と画像絞り込みを受け付ける */
    private fun handleChatConciergeExtras(intent: Intent?) {
        if (intent == null) {
            return
        }
        if (intent.getBooleanExtra("concierge_auto_generate", false)) {
            intent.removeExtra("concierge_auto_generate")
            showSection(R.id.nav_builder)
            btnGenerateConcatenatedTop.post { btnGenerateConcatenatedTop.performClick() }
        }
        if (intent.hasExtra("concierge_filter_apply")) {
            intent.removeExtra("concierge_filter_apply")
            val tag = intent.getStringExtra("concierge_filter_tag")
            intent.removeExtra("concierge_filter_tag")
            showSection(R.id.nav_all_images)
            currentFilterTarget = tag
            currentFilterHas = tag != null
            applyQuickFilter()
            if (tag != null) {
                Toast.makeText(this, "タグ『$tag』で絞り込みました。", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        getSharedPreferences("wallpaper_prefs", Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(this)
        getSharedPreferences("settings", Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(this)
        GenerationPipPresence.removeListener(pipPresenceListener)
    }

    override fun onResume() {
        super.onResume()
        TagManager.loadTags(this)
        if (!DataManager.isLoaded) {
            lifecycleScope.launch(Dispatchers.IO) {
                DataManager.loadData(this@MainActivity)
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        refreshAllUI()
                        updateActiveImageHighlight()
                    }
                }
            }
        }
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        genWidth = settingsPrefs.getInt("gen_width", 720)
        genHeight = settingsPrefs.getInt("gen_height", 1280)
        genSteps = settingsPrefs.getInt("gen_steps", 20)
        genBatchCount = settingsPrefs.getInt("gen_batch_count", 1)
        genSampler = settingsPrefs.getString("gen_sampler", "Euler a") ?: "Euler a"
        updateGenSettingsUI()
        tvThreePowerSummary?.text = ThreeJsPowerStore.buildSummaryText(this)
        applyQuickFilter()
        imageSetAdapter.notifyDataSetChanged()
        tagPromptAdapter.refreshItemsFromManager()
        presetAdapter.updateList(PresetManager.presets)
        promptCardAdapter.updateList(PromptCardManager.promptCards)
        updateSelectedCardStrip()
        syncBuilderRestorePipButton()
        resumePendingCivitaiImport()
        applyPendingBuilderCardSet()
    }

    /** 閲覧画面で確定したカード構成を受け取り、今のセットを上書きする。 */
    private fun applyPendingBuilderCardSet() {
        val request = BuilderCardSetHandoff.consume() ?: return
        val available = PromptCardManager.promptCards.mapTo(mutableSetOf()) { it.id }
        val selection = BuilderCardSetApplyPolicy.selectionFor(request.source, request.mode, available)
        val randomCategories = BuilderCardSetApplyPolicy.randomCategoriesFor(request.source, request.mode)
        if (selection.isEmpty() && randomCategories.isEmpty()) {
            Toast.makeText(this, BuilderCardSetApplyPolicy.EMPTY_CARDS, Toast.LENGTH_LONG).show()
            return
        }
        suspendBuilderHistory = true
        try {
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(selection)
            // そのまま復원은当たりを固定選択にし分類をオフ、ランダマイザー再現は
            // 分類をオンのまま残し当たったカードだけ次の抽選に任せ直す。
            PromptCardManager.randomEnabledCategories.clear()
            PromptCardManager.randomEnabledCategories.addAll(randomCategories)
            PromptCardManager.saveInteractiveState(this)
            showSection(R.id.nav_builder)
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            updateSelectedCardStrip()
        } finally {
            suspendBuilderHistory = false
        }
        commitBuilderState()
        refreshPresetMatchHighlight(forceRebind = true)
        Toast.makeText(
            this,
            BuilderCardSetApplyPolicy.appliedLabel(selection.size, randomCategories),
            Toast.LENGTH_SHORT
        ).show()
    }

    // An import interrupted by app kill completes here: PC kept downloading.
    private fun resumePendingCivitaiImport() {
        val pending = CivitaiImportStore.loadPending(this)
        if (pending == null) {
            CivitaiImportStore.takeLastError(this)?.let {
                Toast.makeText(this, "前回のインポートは失敗: $it", Toast.LENGTH_LONG).show()
            }
            return
        }
        lifecycleScope.launch {
            val done = try {
                CivitaiImportFinalizer.awaitAndFinalize(this@MainActivity, pending, null)
            } catch (_: Exception) {
                null
            }
            if (done == true) {
                promptCardAdapter.updateList(PromptCardManager.promptCards)
                Toast.makeText(this@MainActivity, "インポート完了: ${pending.label}", Toast.LENGTH_LONG).show()
            } else if (done == false) {
                CivitaiImportStore.takeLastError(this@MainActivity)?.let {
                    Toast.makeText(this@MainActivity, "インポート失敗: $it", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        val watchKeys = listOf("all_images", "image_sets", DataManager.KEY_REVISION, "tag_prompts", "active_image_index", "active_album_name", "show_tags_on_thumbnail", "sort_ascending")
        if (key in watchKeys) {
            runOnUiThread {
                if (!DataManager.isLoaded) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        DataManager.loadData(this@MainActivity)
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed) {
                                updateActiveImageHighlight()
                                applyQuickFilter()
                                imageSetAdapter.notifyDataSetChanged()
                            }
                        }
                    }
                }
                TagManager.loadTags(this)
                if (key == "sort_ascending") {
                    isSortAscending = sharedPreferences?.getBoolean("sort_ascending", true) ?: true
                    updateSortDirectionIcon()
                }
                updateActiveImageHighlight()
                applyQuickFilter()
                imageSetAdapter.notifyDataSetChanged()
                tagPromptAdapter.refreshItemsFromManager()
            }
        }
    }

    private fun updateActiveImageHighlight() {
        if (!::allImagesAdapter.isInitialized) return
        val home = DataManager.getActiveWallpaperImage(this, forChat = false)
        val chat = DataManager.getActiveWallpaperImage(this, forChat = true)
        allImagesAdapter.homeImageUri = home?.uri?.toString()
        allImagesAdapter.chatImageUri = chat?.uri?.toString()
        allImagesAdapter.activeImageUri = home?.uri?.toString() ?: chat?.uri?.toString()
        
        if (::recyclerViewAllImages.isInitialized) {
            recyclerViewAllImages.invalidateItemDecorations()
        }
    }

    private fun setupUI() {
        fabAdd = findViewById(R.id.fab_add_album)
        recyclerViewAllImages = findViewById(R.id.recycler_view_all_images)
        recyclerViewSets = findViewById(R.id.recycler_view_sets)
        recyclerViewTagPrompts = findViewById(R.id.recycler_view_tag_prompts)
        layoutBuilder = findViewById(R.id.layout_builder)
        builderScroll = findViewById(R.id.builder_scroll)
        recyclerViewPromptCards = findViewById(R.id.recycler_view_prompt_cards)
        recyclerViewPresets = findViewById(R.id.recycler_view_presets)
        fabAddPromptCategory = findViewById(R.id.fab_add_prompt_category)
        bottomNavVisual = findViewById(R.id.bottom_nav_visual)
        // ルートViewでシステムバー下余白を適用済みなので、ボトムバー側の二重余白を防ぐ。
        ViewCompat.setOnApplyWindowInsetsListener(bottomNavVisual) { v, insets ->
            v.setPadding(0, 0, 0, 0)
            insets
        }
        bottomNavVisual.setOnItemSelectedListener { item ->
            if (syncingBottomNav || item.itemId == currentSectionId) {
                return@setOnItemSelectedListener true
            }
            showSection(item.itemId)
            true
        }
        
        selectionActionBar = findViewById(R.id.selection_action_bar)
        tvSelectionCount = findViewById(R.id.tv_selection_count)
        allImagesActionBar = findViewById(R.id.all_images_action_bar)
        val visualThemeBtn = TextView(this).apply {
            text = "テーマ"
            textSize = 12f
            setTextColor(Color.parseColor("#F5F5F7"))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            val dp = resources.displayMetrics.density
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(Color.parseColor("#2A2238"))
                setStroke((1f * dp).toInt().coerceAtLeast(1), Color.parseColor("#6B5B8A"))
            }
            setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (6 * dp).toInt()
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            setOnClickListener {
                LunarThemeManager.showThemePickerDialog(this@MainActivity) {
                    SettingsHubBuilder.refreshRootView(settingsLayout)
                    if (LunarThemeManager.hasActiveVisualTheme(this@MainActivity)) {
                        startActivity(Intent(this@MainActivity, VisualThemeActivity::class.java))
                    }
                }
            }
        }
        allImagesActionBar.addView(visualThemeBtn)
        imageSetsActionBar = findViewById(R.id.image_sets_action_bar)

        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)

        cbShowTags = findViewById(R.id.cb_show_tags)
        btnVisualCloudSync = findViewById(R.id.btn_visual_cloud_sync)
        ivVisualCloudIcon = findViewById(R.id.iv_visual_cloud_icon)
        pbVisualCloudLoading = findViewById(R.id.pb_visual_cloud_loading)
        tvVisualCloudBadge = findViewById(R.id.tv_visual_cloud_badge)
        tvVisualCloudBadge.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 10f * resources.displayMetrics.density
            setColor(Color.parseColor("#FA2D48"))
        }
        renderVisualCloudBtn(VisualCloudBtnState.IDLE)
        btnVisualCloudSync.setOnClickListener { onVisualCloudSyncClicked() }
        lifecycleScope.launch {
            VisualCloudDiffSync.sessionState.collect { st ->
                if (st.running) {
                    renderVisualCloudBtn(VisualCloudBtnState.SCANNING)
                } else if (!st.completedSummary.isNullOrBlank()) {
                    val summary = VisualCloudDiffSync.consumeCompletedSummary()
                    if (!summary.isNullOrBlank()) {
                        Toast.makeText(this@MainActivity, summary, Toast.LENGTH_LONG).show()
                    }
                    cachedVisualScan = null
                    refreshAllUI()
                    val remainingDirty = CloudDirtyTracker.visualCount.value
                    if (remainingDirty > 0) {
                        renderVisualCloudBtn(VisualCloudBtnState.HAS_CHANGES, changeCount = remainingDirty)
                    } else {
                        renderVisualCloudBtn(VisualCloudBtnState.UP_TO_DATE)
                    }
                }
            }
        }
        CloudDirtyTracker.init(this)
        lifecycleScope.launch {
            CloudDirtyTracker.visualCount.collect { dirtyCount ->
                if (VisualCloudDiffSync.isSyncRunning() || visualCloudState == VisualCloudBtnState.SCANNING) {
                    return@collect
                }
                if (dirtyCount > 0) {
                    cachedVisualScan = null
                    renderVisualCloudBtn(VisualCloudBtnState.HAS_CHANGES, changeCount = dirtyCount)
                } else if (cachedVisualScan == null && visualCloudState == VisualCloudBtnState.HAS_CHANGES) {
                    renderVisualCloudBtn(VisualCloudBtnState.IDLE)
                }
            }
        }
        btnSortDirection = findViewById(R.id.btn_sort_direction)
        tvFilterCount = findViewById(R.id.tv_filter_count)
        btnGenerateConcatenatedTop = findViewById(R.id.btn_generate_concatenated_top)
        btnViewGenerated = findViewById(R.id.btn_view_generated)
        btnRestorePip = findViewById(R.id.btn_restore_pip)
        btnSwitchColumns = findViewById(R.id.btn_switch_columns)

        btnViewGenerated.setOnClickListener {
            // 日付選択を独立Activityとして保持することで、画像一覧への遷移時や
            // 戻る時にプロンプトビルダーが一瞬露出するのを防ぐ。
            startActivity(Intent(this, GeneratedFolderPickerActivity::class.java))
        }
        btnRestorePip.setOnClickListener {
            val intent = Intent(this, GenerationProgressActivity::class.java)
            intent.flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            startActivity(intent)
        }
        GenerationPipPresence.addListener(pipPresenceListener)
        syncBuilderRestorePipButton()

        tvSettingResolution = findViewById(R.id.btn_setting_resolution)
        tvSettingSteps = findViewById(R.id.btn_setting_steps)
        tvSettingBatch = findViewById(R.id.btn_setting_batch)
        tvSettingSampler = findViewById(R.id.btn_setting_sampler)
        
        updateGenSettingsUI()

        findViewById<View>(R.id.btn_setting_resolution).setOnClickListener { showGenSettingDialog(BuilderGenSettingPolicy.Kind.RESOLUTION) }
        findViewById<View>(R.id.btn_setting_steps).setOnClickListener { showGenSettingDialog(BuilderGenSettingPolicy.Kind.STEPS) }
        findViewById<View>(R.id.btn_setting_batch).setOnClickListener { showGenSettingDialog(BuilderGenSettingPolicy.Kind.BATCH) }
        findViewById<View>(R.id.btn_setting_sampler).setOnClickListener { showGenSettingDialog(BuilderGenSettingPolicy.Kind.SAMPLER) }
        findViewById<View>(R.id.btn_reset_builder).setOnClickListener { showResetBuilderDialog() }

        cbShowTags.isChecked = settingsPrefs.getBoolean("show_tags_on_thumbnail", true)
        cbShowTags.setOnCheckedChangeListener { _, isChecked ->
            settingsPrefs.edit().putBoolean("show_tags_on_thumbnail", isChecked).apply()
            allImagesAdapter.notifyDataSetChanged()
        }

        updateSortDirectionIcon()
        btnSortDirection.setOnClickListener {
            isSortAscending = !isSortAscending
            settingsPrefs.edit().putBoolean("sort_ascending", isSortAscending).apply()
            updateSortDirectionIcon()
            applyQuickFilter()
        }

        findViewById<Button>(R.id.btn_quick_sort).setOnClickListener {
            showQuickSortDialog()
        }

        allImagesAdapter = AllImagesAdapter(
            images = DataManager.allImages,
            onImageClick = { entry, _ ->
                val intent = Intent(this, ChatOverlayActivity::class.java).apply {
                    putExtra("IMAGE_URI", entry.uri.toString())
                }
                startActivity(intent)
            },
            onDeleteClick = { entry, position ->
                AlertDialog.Builder(this)
                    .setTitle("画像の削除")
                    .setMessage("選択した画像をどうしますか？")
                    .setPositiveButton("リストから外す") { _, _ ->
                        GeneratedImageDraftStore.deleteImageAndMaybeChat(this, entry.uri)
                        DataManager.allImages.remove(entry)
                        DataManager.saveData(this)
                        applyQuickFilter()
                        Toast.makeText(this, "リストから除外しました。", Toast.LENGTH_SHORT).show()
                    }
                    .setNeutralButton("ファイルごと削除") { _, _ ->
                        imageDeletionRequester.request(listOf(entry)) { outcome ->
                            if (outcome.deleted.isNotEmpty()) {
                                GeneratedImageDraftStore.deleteImageAndMaybeChat(this, entry.uri)
                                DataManager.allImages.remove(entry)
                                DataManager.saveData(this)
                                applyQuickFilter()
                                Toast.makeText(this, "ファイルを削除しました。", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(
                                    this,
                                    ImageDeleteReportPolicy.singleFailure(outcome.userDeclined),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            },
            onEditTagsClick = { entry ->
                val intent = Intent(this, ImageTagEditorActivity::class.java)
                intent.putExtra("IMAGE_URI", entry.uri.toString())
                startActivity(intent)
            },
            onSelectionModeChanged = { isSelectionMode ->
                if (isSelectionMode) {
                    selectionActionBar.visibility = View.VISIBLE
                    allImagesActionBar.visibility = View.GONE
                    fabAdd.visibility = View.GONE
                    fabAddPromptCategory.visibility = View.GONE
                } else {
                    selectionActionBar.visibility = View.GONE
                    updateFabVisibility(currentSectionId)
                    if (recyclerViewAllImages.visibility == View.VISIBLE) {
                        allImagesActionBar.visibility = View.VISIBLE
                    }
                }
            },
            onSelectionCountChanged = { count ->
                tvSelectionCount.text = "${count}件選択中"
            }
        )
        recyclerViewAllImages.layoutManager = GridLayoutManager(this, 3)
        recyclerViewAllImages.adapter = allImagesAdapter
        recyclerViewAllImages.addItemDecoration(CurrentWallpaperIndicatorDecoration(
            getCurrentIndex = { allImagesAdapter.getActiveImageIndex() },
            getItemCount = { allImagesAdapter.itemCount }
        ))
        
        FastScrollHelper.attach(recyclerViewAllImages)
        FastScrollHelper.attach(recyclerViewSets)
        applyQuickFilter()

        imageSetAdapter = ImageSetAdapter(DataManager.imageSetList)
        recyclerViewSets.layoutManager = GridLayoutManager(this, 2)
        recyclerViewSets.adapter = imageSetAdapter
        
        val setTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0
        ) {
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                val fromPos = viewHolder.adapterPosition
                val toPos = target.adapterPosition
                java.util.Collections.swap(DataManager.imageSetList, fromPos, toPos)
                imageSetAdapter.notifyItemMoved(fromPos, toPos)
                return true
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                DataManager.saveData(this@MainActivity)
            }
        })
        setTouchHelper.attachToRecyclerView(recyclerViewSets)

        tagPromptAdapter = TagPromptAdapter(
            items = mutableListOf(),
            onTagClick = { clickedTag ->
                val intent = Intent(this, TagPromptEditorActivity::class.java)
                intent.putExtra("TAG_NAME", clickedTag)
                startActivity(intent)
            },
            onCategoryClick = { categoryName ->
                showCategoryOptionsDialog(categoryName)
            }
        )
        
        val tagLayoutManager = GridLayoutManager(this, 3)
        tagLayoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return if (tagPromptAdapter.getItemViewType(position) == 0) 3 else 1
            }
        }
        recyclerViewTagPrompts.layoutManager = tagLayoutManager
        recyclerViewTagPrompts.adapter = tagPromptAdapter
        
        val tagTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 
            0
        ) {
            override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                val pos = viewHolder.adapterPosition
                if (tagPromptAdapter.getItemViewType(pos) == 0) return makeMovementFlags(0, 0)
                return if (tagPromptAdapter.moveItem(pos, pos)) {
                    super.getMovementFlags(recyclerView, viewHolder)
                } else {
                    makeMovementFlags(0, 0)
                }
            }
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                return tagPromptAdapter.moveItem(viewHolder.adapterPosition, target.adapterPosition)
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                tagPromptAdapter.syncTagsToManager(this@MainActivity)
            }
        })
        tagTouchHelper.attachToRecyclerView(recyclerViewTagPrompts)

        setupSettingsLayout()

        fabAdd.setOnClickListener {
            if (recyclerViewAllImages.visibility == View.VISIBLE) {
                showAddImageOptionsDialog()
            } else if (recyclerViewSets.visibility == View.VISIBLE) {
                val options = arrayOf("新しいセットを作る", getString(R.string.concierge_menu_ask))
                AlertDialog.Builder(this)
                    .setTitle("追加する方法を選んでね")
                    .setItems(options) { _, which ->
                        when (which) {
                            0 -> {
                                val intent = Intent(this, ImageTagEditorActivity::class.java)
                                intent.putExtra("CREATE_NEW_SET", true)
                                startActivity(intent)
                            }
                            else -> JevConciergeDialog.show(this, ConciergeEntry.SETS, conciergeHost())
                        }
                    }
                    .show()
            } else if (recyclerViewTagPrompts.visibility == View.VISIBLE) {
                val options = arrayOf("新しいジャンル（カテゴリー）", "新しいタグ", "Jevでカードとタグを一括生成", getString(R.string.concierge_menu_ask))
                AlertDialog.Builder(this)
                    .setTitle("新しく作るものを選んでね")
                    .setItems(options) { _, which ->
                        when (which) {
                            0 -> showAddCategoryDialog()
                            1 -> showAddTagDialog()
                            2 -> launchJevElementDialog()
                            3 -> JevConciergeDialog.show(this, ConciergeEntry.TAGS, conciergeHost())
                        }
                    }
                    .show()
            }
        }

        findViewById<ImageButton>(R.id.btn_selection_delete).setOnClickListener {
            val selectedEntries = allImagesAdapter.getSelectedEntries()
            if (selectedEntries.isEmpty()) return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("一括削除")
                .setMessage("${selectedEntries.size}件の画像をどうしますか？")
                .setPositiveButton("リストから外す") { _, _ ->
                    selectedEntries.forEach { GeneratedImageDraftStore.deleteImageAndMaybeChat(this, it.uri) }
                    DataManager.allImages.removeAll(selectedEntries)
                    DataManager.saveData(this)
                    allImagesAdapter.stopSelectionMode()
                    applyQuickFilter()
                    Toast.makeText(this, "${selectedEntries.size}件をリストから除外しました。", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("ファイルごと全て削除") { _, _ ->
                    imageDeletionRequester.request(selectedEntries) { outcome ->
                        outcome.deleted.forEach { GeneratedImageDraftStore.deleteImageAndMaybeChat(this, it.uri) }
                        // 実際に消せた分だけをリストから除去する（失敗分は残す）
                        if (outcome.deleted.isNotEmpty()) {
                            DataManager.allImages.removeAll(outcome.deleted)
                            DataManager.saveData(this)
                        }
                        allImagesAdapter.stopSelectionMode()
                        applyQuickFilter()
                        Toast.makeText(
                            this,
                            ImageDeleteReportPolicy.summary(outcome.deleted.size, outcome.failed.size),
                            if (outcome.failed.isEmpty()) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                        ).show()
                    }
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
        findViewById<ImageButton>(R.id.btn_selection_close).setOnClickListener { allImagesAdapter.stopSelectionMode() }
        findViewById<Button>(R.id.btn_select_all).setOnClickListener { allImagesAdapter.selectAll() }
        findViewById<ImageButton>(R.id.btn_selection_tag).setOnClickListener { showBatchTagPicker() }
        findViewById<ImageButton>(R.id.btn_selection_inspect).setOnClickListener { showInspectionCategorySelector() }

        // --- Prompt-Builder (生成) の初期化 ---
        promptCardAdapter = PromptCardAdapter(
            cards = PromptCardManager.promptCards,
            onSelectionChanged = {
                // CardViewHolder has already painted the new overlay synchronously.
                // Tiny-state persistence and list/history/preset work run after this frame,
                // so the tap never waits behind JSON or RecyclerView rebinding.
                val hasSelection = PromptCardManager.selectionLevels.isNotEmpty() ||
                    PromptCardManager.randomEnabledCategories.isNotEmpty()
                btnGenerateConcatenatedTop.isEnabled = hasSelection
                btnGenerateConcatenatedTop.alpha = if (hasSelection) 1.0f else 0.5f
                scheduleBuilderSelectionUiRefresh()
            },
            onLongClick = { card ->
                showEditPromptCardDialog(card)
            },
            onAddNewClick = { category ->
                showEditPromptCardDialog(null, category)
            },
            onCategorySettingsClick = { category ->
                showPromptCategorySettingsDialog(category)
            },
            onRandomToggleClick = { category ->
                PromptCardManager.toggleRandom(this, category)
                val isRandom = PromptCardManager.randomEnabledCategories.contains(category)
                Toast.makeText(this, "『$category』のランダム選択を${if (isRandom) "オン" else "オフ"}にしました。", Toast.LENGTH_SHORT).show()
                val hasSelection = PromptCardManager.selectionLevels.isNotEmpty() ||
                    PromptCardManager.randomEnabledCategories.isNotEmpty()
                btnGenerateConcatenatedTop.isEnabled = hasSelection
                btnGenerateConcatenatedTop.alpha = if (hasSelection) 1.0f else 0.5f
                scheduleBuilderSelectionUiRefresh()
            },
            onStartDrag = { viewHolder ->
                promptItemTouchHelper.startDrag(viewHolder)
            }
        )
        
        updateColumnSwitchButton()
        btnSwitchColumns.setOnClickListener {
            promptCardColumnCount = if (promptCardColumnCount >= 4) 2 else promptCardColumnCount + 1
            updateColumnSwitchButton()
            (recyclerViewPromptCards.layoutManager as GridLayoutManager).spanCount = promptCardColumnCount
            (recyclerViewPresets.layoutManager as GridLayoutManager).apply {
                spanCount = promptCardColumnCount
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int): Int = presetAdapter.getSpanSize(position, promptCardColumnCount)
                }
            }
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putInt("prompt_card_columns", promptCardColumnCount).apply()
        }
        
        val builderLayoutManager = GridLayoutManager(this, promptCardColumnCount)
        builderLayoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return promptCardAdapter.getSpanSize(position, promptCardColumnCount)
            }
        }
        recyclerViewPromptCards.layoutManager = builderLayoutManager
        recyclerViewPromptCards.isNestedScrollingEnabled = false
        recyclerViewPromptCards.adapter = promptCardAdapter

        promptItemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                return if (viewHolder is PromptCardAdapter.HeaderViewHolder) {
                    makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
                } else {
                    makeMovementFlags(0, 0)
                }
            }
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                return if (target is PromptCardAdapter.HeaderViewHolder) {
                    promptCardAdapter.moveCategory(viewHolder.adapterPosition, target.adapterPosition)
                } else {
                    false
                }
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                PromptCardManager.saveCards(this@MainActivity)
                recyclerView.post {
                    promptCardAdapter.updateList(PromptCardManager.promptCards)
                }
            }
        })
        promptItemTouchHelper.attachToRecyclerView(recyclerViewPromptCards)

        presetAdapter = PresetAdapter(
            presets = PresetManager.presets,
            onPresetClick = { preset -> applyPreset(preset) },
            onPresetLongClick = { preset -> showEditPresetDialog(preset) },
            onAddNewClick = { category -> showAddPresetDialog(category) },
            onCategorySettingsClick = { category ->
                showPresetCategorySettingsDialog(category)
            },
            onStartDrag = { viewHolder ->
                presetItemTouchHelper.startDrag(viewHolder)
            }
        )
        val presetLayoutManager = GridLayoutManager(this, promptCardColumnCount)
        presetLayoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = presetAdapter.getSpanSize(position, promptCardColumnCount)
        }
        recyclerViewPresets.layoutManager = presetLayoutManager
        recyclerViewPresets.isNestedScrollingEnabled = false
        recyclerViewPresets.adapter = presetAdapter

        baseModelAdapter = BaseModelAdapter(
            { name -> selectBaseModel(name) },
            { name -> showEditBaseModelDialog(name) }
        )
        findViewById<RecyclerView>(R.id.recycler_view_models).apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            isNestedScrollingEnabled = false
            adapter = baseModelAdapter
        }
        findViewById<View>(R.id.btn_refresh_models).setOnClickListener {
            refreshBaseModels(silent = false)
        }
        refreshPresetMatchHighlight()
        ThumbnailBinder.addListener { target, _ ->
            when (target.kind) {
                ThumbnailBindPolicy.KIND_CARD -> {
                    if (::promptCardAdapter.isInitialized) {
                        promptCardAdapter.notifyCardChanged(target.id)
                    }
                    if (::selectedStripAdapter.isInitialized) {
                        updateSelectedCardStrip()
                    }
                }
                ThumbnailBindPolicy.KIND_PRESET -> {
                    if (::presetAdapter.isInitialized) {
                        presetAdapter.notifyPresetChanged(target.id)
                    }
                }
            }
        }

        presetItemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                return if (viewHolder is PresetAdapter.HeaderViewHolder) {
                    makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
                } else {
                    makeMovementFlags(0, 0)
                }
            }
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                return if (target is PresetAdapter.HeaderViewHolder) {
                    presetAdapter.moveCategory(viewHolder.adapterPosition, target.adapterPosition)
                } else {
                    false
                }
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                PresetManager.savePresets(this@MainActivity)
                recyclerView.post {
                    presetAdapter.updateList(PresetManager.presets)
                }
            }
        })
        presetItemTouchHelper.attachToRecyclerView(recyclerViewPresets)
        // 選択中カードの横スクロールストリップ（画面下部常駐）
        recyclerSelectedCards = findViewById(R.id.recycler_selected_cards)
        selectedStripAdapter = SelectedCardStripAdapter(this, { card ->
            if (isStripCollapsed) return@SelectedCardStripAdapter
            PromptCardManager.selectionLevels.remove(card.id)
            promptCardAdapter.notifyCardChanged(card.id)
            val hasSelection = PromptCardManager.selectionLevels.isNotEmpty() ||
                PromptCardManager.randomEnabledCategories.isNotEmpty()
            btnGenerateConcatenatedTop.isEnabled = hasSelection
            btnGenerateConcatenatedTop.alpha = if (hasSelection) 1f else 0.5f
            scheduleBuilderSelectionUiRefresh()
        }, { card ->
            scrollToCardInBuilder(card)
        })
        recyclerSelectedCards.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        recyclerSelectedCards.adapter = selectedStripAdapter
        // レイアウト確定（画面幅が分かったタイミング）でも中央寄せを再計算
        recyclerSelectedCards.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            centerSelectedStrip()
        }

        selectedStrip = findViewById(R.id.layout_selected_strip)
        isStripCollapsed = BuilderStripStatePolicy.isCollapsed(
            settingsPrefs.getBoolean(BuilderStripStatePolicy.KEY_COLLAPSED, false)
        )
        selectedStrip.onCollapsedChanged = { collapsed ->
            isStripCollapsed = collapsed
            settingsPrefs.edit().putBoolean(BuilderStripStatePolicy.KEY_COLLAPSED, collapsed).apply()
        }
        selectedStrip.applyCollapsed(isStripCollapsed, animate = false)
        promptBuilderAppleUi = PromptBuilderAppleUi(
            activity = this,
            builderRoot = layoutBuilder,
            builderScroll = builderScroll,
            recyclerPromptCards = recyclerViewPromptCards,
            selectedStrip = selectedStrip,
            stripHeader = findViewById(R.id.builder_strip_header),
            onRefreshModels = { refreshBaseModels(silent = false) },
            onGenSettingsChanged = {
                val sp = getSharedPreferences("settings", Context.MODE_PRIVATE)
                genWidth = sp.getInt("gen_width", BuilderGenSettingPolicy.DEFAULT_WIDTH)
                genHeight = sp.getInt("gen_height", BuilderGenSettingPolicy.DEFAULT_HEIGHT)
                genSteps = sp.getInt("gen_steps", BuilderGenSettingPolicy.DEFAULT_STEPS)
                genBatchCount = sp.getInt("gen_batch_count", BuilderGenSettingPolicy.DEFAULT_BATCH)
                genSampler = sp.getString("gen_sampler", BuilderGenSettingPolicy.DEFAULT_SAMPLER)
                    ?: BuilderGenSettingPolicy.DEFAULT_SAMPLER
                updateGenSettingsUI()
                commitBuilderState()
            },
            onRequestGenerate = { btnGenerateConcatenatedTop.performClick() },
            onRequestReset = { showResetBuilderDialog() },
            onCardListChanged = {
                promptCardAdapter.updateList(PromptCardManager.promptCards)
                updateSelectedCardStrip()
            }
        )
        promptBuilderAppleUi.attach()
        updateSelectedCardStrip()

        // undo/redo ボタン
        btnUndo = findViewById(R.id.btn_undo)
        btnRedo = findViewById(R.id.btn_redo)
        btnUndo.setOnClickListener { undoBuilder() }
        btnRedo.setOnClickListener { redoBuilder() }
        // 初期状態を履歴の起点にする（最初のundoはここへ戻る）
        builderHistory.clear()
        builderHistory.add(captureBuilderSnapshot())
        builderHistoryCursor = 0
        updateUndoRedoButtons()

        val ringHost = findViewById<GenerationButtonHost>(R.id.generate_button_host)
        generationOverallRing = ProgressRingView(this).apply {
            isClickable = false
            isFocusable = false
            visibility = View.GONE
            elevation = 7f * resources.displayMetrics.density
            setProgressColor(GenerationRingProgressPolicy.OUTER_COLOR)
            setTrackColor(GenerationRingProgressPolicy.OUTER_TRACK_COLOR)
        }
        generationRing = ProgressRingView(this).apply {
            isClickable = false
            isFocusable = false
            visibility = View.GONE
            elevation = 8f * resources.displayMetrics.density
            setProgressColor(GenerationRingProgressPolicy.INNER_COLOR)
            setTrackColor(GenerationRingProgressPolicy.INNER_TRACK_COLOR)
        }
        ringHost.addView(generationOverallRing)
        ringHost.addView(generationRing)
        btnGenerateConcatenatedTop.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            syncGenerationRing()
        }
        btnGenerateConcatenatedTop.post { syncGenerationRing() }

        btnGenerateConcatenatedTop.isEnabled = PromptCardManager.randomEnabledCategories.isNotEmpty() || promptCardAdapter.getSelectedCardsWithLevels().isNotEmpty()
        btnGenerateConcatenatedTop.alpha = if (btnGenerateConcatenatedTop.isEnabled) 1.0f else 0.5f
        btnGenerateConcatenatedTop.setOnClickListener {
            if (GenerationProgressManager.state.value.isGenerating || GenerationAgentClient.hasPendingJob(this) ||
                GenerationAgentClient.hasPendingInsertion(this)
            ) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("生成中の操作")
                    .setItems(arrayOf("現在の設定で1枚を次に生成", "この1枚で終了", "今すぐ中断")) { _, action ->
                        when (action) {
                            0 -> queueBuilderNext()
                            1 -> GenerationProgressManager.shouldStopGracefully = true
                            2 -> GenerationProgressManager.shouldInterrupt = true
                        }
                    }
                    .show()
                return@setOnClickListener
            }

            // 押した瞬間の枚数でPCへ載せる。未着手の枚は、あとからビルダーを変えたら差し替える。
            val startSnapshot = GeneratedImageTagBinding.snapshotAtStart(
                selected = promptCardAdapter.getSelectedCardsWithLevels(),
                roster = PromptCardManager.promptCards.toList(),
                randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
                randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
                width = genWidth,
                height = genHeight,
                steps = genSteps,
                sampler = genSampler,
                batchCount = genBatchCount
            )
            val preparedImages = GeneratedImageTagBinding.buildPreparedImages(
                startSnapshot,
                chance = { Random.nextInt(100) },
                pickIndex = { size -> Random.nextInt(size) }
            )
            val totalImages = preparedImages.size

            // 先に全枚数分のプロンプトを確定し、一括でPCへ渡す。これによりアプリを
            // 閉じても、指定枚数がPCの永続キューに残って最後まで生成される。
            GenerationProgressManager.startGeneration(batchMode = true, total = totalImages.coerceAtLeast(1))
            startActivity(Intent(this, GenerationProgressActivity::class.java))

            lifecycleScope.launch {
                val requests = preparedImages.map { prepared ->
                    AgentGenerationRequest(
                        prompt = prepared.prompt,
                        negativePrompt = prepared.negativePrompt,
                        width = startSnapshot.width,
                        height = startSnapshot.height,
                        steps = startSnapshot.steps,
                        samplerName = startSnapshot.sampler,
                        tags = TagManager.minimizeTags(prepared.tags.toSet()).toList(),
                        cardStates = prepared.cardStates,
                        randomPickedIds = prepared.randomPickedIds,
                        randomEnabledCategories = prepared.randomEnabledCategories
                    )
                }

                if (requests.isEmpty()) {
                    GenerationProgressManager.endGeneration(force = true)
                    Toast.makeText(this@MainActivity, "生成できるプロンプトがありません。", Toast.LENGTH_LONG).show()
                    return@launch
                }

                val probe = GenerationAgentClient.probe(this@MainActivity)
                if (probe.code == AgentConnectionClassifier.OK ||
                    probe.code == AgentConnectionClassifier.SD_DOWN
                ) {
                    if (probe.code == AgentConnectionClassifier.SD_DOWN) {
                        Toast.makeText(
                            this@MainActivity,
                            "エージェントには届いたがSDが応答していない。キューには載せる。",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    try {
                        val accepted = GenerationAgentClient.submit(this@MainActivity, requests)
                        LiveBatchCoordinator.recordInitial(
                            accepted.id,
                            preparedImages,
                            LiveBatchPromptPolicy.fingerprint(startSnapshot)
                        )
                        notifyLiveBatchBuilderChanged()
                        val completed = GenerationAgentClient.monitor(this@MainActivity, accepted)
                        val preparedForUrls = LiveBatchCoordinator.currentPrepared().ifEmpty { preparedImages }
                        val tagsByUrl = GeneratedImageTagBinding.tagsForCompletedUrls(completed.legacyImageUrls, preparedForUrls).toMap()
                        val cardsByUrl = GeneratedImageTagBinding.cardStatesForCompletedUrls(completed.legacyImageUrls, preparedForUrls).toMap()
                        completed.legacyImageUrls.forEachIndexed { order, url ->
                            val prepared = GeneratedImageTagBinding.taskIndexFromUrl(url)
                                ?.let { preparedForUrls.getOrNull(it - 1) }
                                ?: preparedForUrls.getOrNull(order)
                            GeneratedImageDraftStore.seedGeneratedSource(
                                this@MainActivity,
                                Uri.parse(url),
                                tagsByUrl[url] ?: prepared?.tags.orEmpty(),
                                cardsByUrl[url] ?: prepared?.cardStates.orEmpty(),
                                prepared?.width?.takeIf { it > 0 } ?: startSnapshot.width,
                                prepared?.height?.takeIf { it > 0 } ?: startSnapshot.height,
                                prepared?.steps?.takeIf { it > 0 } ?: startSnapshot.steps,
                                prepared?.sampler?.takeIf { it.isNotBlank() } ?: startSnapshot.sampler,
                                prepared?.prompt,
                                prepared?.randomPickedIds.orEmpty(),
                                prepared?.randomEnabledCategories.orEmpty()
                            )
                        }
                        Toast.makeText(
                            this@MainActivity,
                            "PC生成完了: ${completed.completed}/${completed.total}枚（閲覧から確認できます）",
                            Toast.LENGTH_LONG
                        ).show()
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        GenerationProgressManager.endGeneration(force = true)
                        Log.e("Generation", "PC agent job failed", error)
                        AgentConnectionUi.showDiagnosis(
                            this@MainActivity,
                            AgentConnectionLog.last ?: AgentConnectionClassifier.fromException(error),
                            "PC生成エージェントとの通信に失敗"
                        )
                    }
                } else {
                    // PC保存を唯一の生成経路にする。エージェント不在時に端末へ
                    // フォールバック保存すると、ユーザーの保存方針に反するため生成しない。
                    GenerationProgressManager.endGeneration(force = true)
                    AgentConnectionUi.showDiagnosis(
                        this@MainActivity,
                        probe,
                        "PC生成エージェントに接続できない"
                    )
                }
            }
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_add_preset_inline).setOnClickListener {
            showAddPresetCategoryDialog()
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_add_category_inline).setOnClickListener {
            showAddPromptCategoryDialog()
        }
        fabAddPromptCategory.setOnClickListener {
            val options = arrayOf("Civitaiブラウザでモデルを探す", "Jevでカードとタグを一括生成", getString(R.string.concierge_menu_ask))
            AlertDialog.Builder(this)
                .setTitle("追加する方法を選んでね")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> civitaiBrowserLauncher.launch(Intent(this, CivitaiBrowserActivity::class.java))
                        1 -> launchJevElementDialog()
                        else -> JevConciergeDialog.show(this, ConciergeEntry.BUILDER, conciergeHost())
                    }
                }
                .show()
        }
    }

    private fun queueBuilderNext() {
        val snapshot = GeneratedImageTagBinding.snapshotAtStart(
            selected = promptCardAdapter.getSelectedCardsWithLevels(),
            roster = PromptCardManager.promptCards.toList(),
            randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
            randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
            width = genWidth, height = genHeight, steps = genSteps,
            sampler = genSampler, batchCount = 1
        )
        val prepared = GeneratedImageTagBinding.buildPreparedImages(
            snapshot, chance = { Random.nextInt(100) }, pickIndex = { Random.nextInt(it) }
        )
        ImageGenerationCoordinator.start(this, LiveBatchCoordinator.requestsFromPrepared(prepared))
    }

    private fun updateFabVisibility(itemId: Int) {
        fabAdd.visibility = View.GONE
        fabAddPromptCategory.visibility = View.GONE
        when (itemId) {
            R.id.nav_all_images, R.id.nav_sets, R.id.nav_tag_prompts -> {
                fabAdd.visibility = View.VISIBLE
            }
            R.id.nav_builder -> {
                fabAddPromptCategory.visibility = View.VISIBLE
            }
        }
    }

    private fun refreshBaseModels(silent: Boolean) {
        if (!::baseModelAdapter.isInitialized) {
            return
        }
        lifecycleScope.launch {
            try {
                BaseModelManager.load(this@MainActivity)
                baseModelAdapter.submit(BaseModelManager.models, BaseModelManager.activeName)
            } catch (error: Exception) {
                if (!silent) {
                    Toast.makeText(this@MainActivity, "モデル一覧の取得に失敗: ${error.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun selectBaseModel(name: String) {
        if (switchingBaseModel || BaseModelManager.activeName == name) {
            return
        }
        switchingBaseModel = true
        baseModelAdapter.submit(BaseModelManager.models, name)
        Toast.makeText(this, "ベースモデルを切り替え中...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                val switched = BaseModelManager.select(this@MainActivity, name)
                baseModelAdapter.submit(BaseModelManager.models, BaseModelManager.activeName)
                if (switched != null) {
                    Toast.makeText(this@MainActivity, "切り替えました: ${BaseModelManager.displayName(switched)}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@MainActivity, "切り替えに失敗しました。", Toast.LENGTH_SHORT).show()
                }
            } catch (error: Exception) {
                baseModelAdapter.submit(BaseModelManager.models, BaseModelManager.activeName)
                Toast.makeText(this@MainActivity, "切り替えに失敗: ${error.message}", Toast.LENGTH_SHORT).show()
            } finally {
                switchingBaseModel = false
            }
        }
    }

    private fun showEditPresetDialog(preset: Preset) {
        val (_, dialogView) = Md3PopupDialog.inflate(this, R.layout.dialog_edit_prompt_card)
        val etCategory = dialogView.findViewById<AutoCompleteTextView>(R.id.et_card_category)
        val etLabel = dialogView.findViewById<EditText>(R.id.et_card_label)
        val etMainPrompt = dialogView.findViewById<EditText>(R.id.et_main_prompt)
        val etNegativePrompt = dialogView.findViewById<EditText>(R.id.et_negative_prompt)
        val tvAppliedTags = dialogView.findViewById<TextView>(R.id.tv_applied_tags_display)
        val btnEditAppliedTags = dialogView.findViewById<Button>(R.id.btn_edit_applied_tags)
        ivDialogThumbnailPreview = dialogView.findViewById(R.id.iv_card_thumbnail_preview)
        val btnPickThumbnail = dialogView.findViewById<Button>(R.id.btn_pick_card_thumbnail)
        val btnGenerateThumbnail = dialogView.findViewById<Button>(R.id.btn_generate_card_thumbnail)
        val btnAiConvertPrompt = dialogView.findViewById<View>(R.id.btn_ai_convert_prompt_card)
        val btnDelete = dialogView.findViewById<Button>(R.id.btn_delete_card)
        val btnCancel = dialogView.findViewById<Button>(R.id.btn_cancel_edit)
        val btnSave = dialogView.findViewById<Button>(R.id.btn_save_card)
        val tvTitle = dialogView.findViewById<TextView>(R.id.tv_dialog_title)

        tvTitle.text = "プリセットの編集"
        etLabel.hint = "プリセット名"
        bindPresetCategoryPicker(etCategory, preset.category)
        etLabel.setText(preset.name)
        
        // プリセットの場合は個別のプロンプト編集は隠す（カードの組み合わせだからね）
        etMainPrompt.visibility = View.GONE
        dialogView.findViewById<View>(R.id.tv_main_prompt_label).visibility = View.GONE
        dialogView.findViewById<View>(R.id.til_main_prompt).visibility = View.GONE
        btnAiConvertPrompt.visibility = View.GONE
        etNegativePrompt.visibility = View.GONE
        dialogView.findViewById<View>(R.id.tv_negative_prompt_label).visibility = View.GONE
        dialogView.findViewById<View>(R.id.til_negative_prompt).visibility = View.GONE
        dialogView.findViewById<View>(R.id.ll_applied_tags_block).visibility = View.GONE
        tvAppliedTags.visibility = View.GONE
        btnEditAppliedTags.visibility = View.GONE
        dialogView.findViewById<View>(R.id.ll_randomizer_block).visibility = View.GONE

        val btnOverwriteSelection = dialogView.findViewById<Button>(R.id.btn_overwrite_preset_selection)
        btnOverwriteSelection.visibility = View.VISIBLE
        btnOverwriteSelection.text = PresetSavePolicy.OVERWRITE_BUTTON_LABEL

        tempCardThumbnailUri = preset.thumbnailUri
        loadThumbnailPreview(preset.thumbnailUri)
        btnDelete.visibility = View.VISIBLE

        val previewListener = ThumbnailBinder.Listener { target, uri ->
            if (target.kind == ThumbnailBindPolicy.KIND_PRESET && target.id == preset.id) {
                tempCardThumbnailUri = uri
                loadThumbnailPreview(uri)
            }
        }
        ThumbnailBinder.addListener(previewListener)

        btnGenerateThumbnail.setOnClickListener {
            val request = thumbnailRequestForPreset(preset)
            if (request == null) {
                Toast.makeText(this, "カードもランダム対象も無い。", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ThumbnailGenerationCoordinator.start(
                this,
                listOf(ThumbnailBindPolicy.Item(ThumbnailBindPolicy.Target.preset(preset.id), request))
            )
        }

        val dialog = Md3PopupDialog.show(this, dialogView)
        dialog.setOnDismissListener { ThumbnailBinder.removeListener(previewListener) }

        btnPickThumbnail.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
            }
            pickCardThumbnailLauncher.launch(intent)
        }

        btnOverwriteSelection.setOnClickListener {
            PresetManager.overwriteSelection(
                this,
                preset,
                PromptCardManager.selectionLevels.toMap(),
                PromptCardManager.randomEnabledCategories.toSet()
            )
            presetAdapter.updateList(PresetManager.presets)
            refreshPresetMatchHighlight(forceRebind = true)
            Toast.makeText(
                this,
                "いま選んでいるカード ${preset.activePromptStates.size} 枚を反映した。",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnDelete.setOnClickListener {
            AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                .setTitle("プリセットの削除")
                .setMessage("プリセット『${preset.name}』を削除しますか？")
                .setPositiveButton("削除") { _, _ ->
                    PresetManager.deletePreset(this, preset)
                    presetAdapter.updateList(PresetManager.presets)
                    dialog.dismiss()
                }
                .setNegativeButton("キャンセル", null).show()
        }

        btnCancel.setOnClickListener { dialog.dismiss() }

        btnSave.setOnClickListener {
            val label = etLabel.text.toString().trim()
            val category = etCategory.text.toString().trim().ifEmpty { "未分類" }
            if (label.isEmpty()) {
                Toast.makeText(this, "名称を入力してください。", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            preset.name = label
            preset.category = category
            preset.thumbnailUri = ThumbnailBinder.resolveForSave(
                this,
                ThumbnailBindPolicy.KIND_PRESET,
                preset.id,
                tempCardThumbnailUri
            )
            PresetManager.savePresets(this)
            presetAdapter.updateList(PresetManager.presets)
            dialog.dismiss()
        }
    }

    private fun showEditBaseModelDialog(modelName: String) {
        val (_, dialogView) = Md3PopupDialog.inflate(this, R.layout.dialog_edit_prompt_card)
        val etLabel = dialogView.findViewById<EditText>(R.id.et_card_label)
        val etMainPrompt = dialogView.findViewById<EditText>(R.id.et_main_prompt)
        val etNegativePrompt = dialogView.findViewById<EditText>(R.id.et_negative_prompt)
        val tvAppliedTags = dialogView.findViewById<TextView>(R.id.tv_applied_tags_display)
        val btnEditAppliedTags = dialogView.findViewById<Button>(R.id.btn_edit_applied_tags)
        ivDialogThumbnailPreview = dialogView.findViewById(R.id.iv_card_thumbnail_preview)
        val btnPickThumbnail = dialogView.findViewById<Button>(R.id.btn_pick_card_thumbnail)
        val btnGenerateThumbnail = dialogView.findViewById<Button>(R.id.btn_generate_card_thumbnail)
        val btnAiConvertPrompt = dialogView.findViewById<View>(R.id.btn_ai_convert_prompt_card)
        val btnDelete = dialogView.findViewById<Button>(R.id.btn_delete_card)
        val btnCancel = dialogView.findViewById<Button>(R.id.btn_cancel_edit)
        val btnSave = dialogView.findViewById<Button>(R.id.btn_save_card)
        val tvTitle = dialogView.findViewById<TextView>(R.id.tv_dialog_title)

        tvTitle.text = "ベースモデルの編集"
        etLabel.setText(BaseModelManager.displayName(modelName))
        etLabel.isEnabled = false

        // A base model only carries a thumbnail; everything else stays hidden.
        dialogView.findViewById<View>(R.id.til_card_category).visibility = View.GONE
        etMainPrompt.visibility = View.GONE
        dialogView.findViewById<View>(R.id.tv_main_prompt_label).visibility = View.GONE
        dialogView.findViewById<View>(R.id.til_main_prompt).visibility = View.GONE
        btnAiConvertPrompt.visibility = View.GONE
        etNegativePrompt.visibility = View.GONE
        dialogView.findViewById<View>(R.id.tv_negative_prompt_label).visibility = View.GONE
        dialogView.findViewById<View>(R.id.til_negative_prompt).visibility = View.GONE
        dialogView.findViewById<View>(R.id.ll_applied_tags_block).visibility = View.GONE
        tvAppliedTags.visibility = View.GONE
        btnEditAppliedTags.visibility = View.GONE
        dialogView.findViewById<View>(R.id.ll_randomizer_block).visibility = View.GONE
        btnGenerateThumbnail.visibility = View.GONE
        dialogView.findViewById<Button>(R.id.btn_overwrite_preset_selection).visibility = View.GONE

        tempCardThumbnailUri = BaseModelManager.thumbnailFor(modelName)?.let { Uri.parse(it) }
        if (tempCardThumbnailUri != null) {
            loadThumbnailPreview(tempCardThumbnailUri)
        } else {
            showBaseModelPcPreview(modelName)
        }

        val dialog = Md3PopupDialog.show(this, dialogView)

        btnPickThumbnail.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
            }
            pickCardThumbnailLauncher.launch(intent)
        }

        // No model to delete here; the red button clears back to the PC image.
        btnDelete.visibility = View.VISIBLE
        btnDelete.text = "サムネイルをクリア"
        btnDelete.setOnClickListener {
            tempCardThumbnailUri = null
            showBaseModelPcPreview(modelName)
        }

        btnCancel.setOnClickListener { dialog.dismiss() }

        btnSave.setOnClickListener {
            BaseModelManager.setThumbnail(this, modelName, tempCardThumbnailUri?.toString())
            baseModelAdapter.submit(BaseModelManager.models, BaseModelManager.activeName)
            dialog.dismiss()
        }
    }

    private fun showBaseModelPcPreview(modelName: String) {
        val iv = ivDialogThumbnailPreview ?: return
        iv.imageTintList = null
        Glide.with(this)
            .load(GenerationAgentClient.checkpointPreviewUrl(this, modelName))
            .error(android.R.drawable.ic_menu_gallery)
            .centerCrop()
            .into(iv)
    }

    private fun scheduleBuilderSelectionUiRefresh() {
        if (builderSelectionUiRefreshPosted || !::recyclerViewPromptCards.isInitialized) return
        builderSelectionUiRefreshPosted = true
        recyclerViewPromptCards.postOnAnimation {
            builderSelectionUiRefreshPosted = false
            if (isFinishing || isDestroyed) return@postOnAnimation
            PromptCardManager.saveInteractiveState(this)
            promptCardAdapter.notifyHeadersChanged()
            updateSelectedCardStrip()
            commitBuilderState()
        }
    }

    private fun updateSelectedCardStrip() {
        if (::promptBuilderAppleUi.isInitialized) promptBuilderAppleUi.refreshState()
        val selected = promptCardAdapter.getSelectedCardsWithLevels()
        // カテゴリーの並び順(categoryOrder)に準じてソート。
        // カテゴリーを移動させたら、その中のカードも一緒に移動する。
        val catIdx = PromptCardManager.categoryOrder.withIndex().associate { it.value to it.index }
        val cardIdx = PromptCardManager.promptCards.withIndex().associate { it.value.id to it.index }
        val sorted = selected.sortedWith(
            compareBy(
                { catIdx[it.first.category] ?: Int.MAX_VALUE },
                { cardIdx[it.first.id] ?: Int.MAX_VALUE }
            )
        )
        selectedStripAdapter.update(sorted)
        centerSelectedStrip()
        if (::selectedStrip.isInitialized) selectedStrip.refreshPeek()
        if (::btnGenerateConcatenatedTop.isInitialized) {
            val hasSelection = sorted.isNotEmpty() || PromptCardManager.randomEnabledCategories.isNotEmpty()
            btnGenerateConcatenatedTop.isEnabled = hasSelection
            btnGenerateConcatenatedTop.alpha = if (hasSelection) 1.0f else 0.5f
        }
    }

    /**
     * 下部の選択中カードストリップを中央寄せする。
     * カード幅は固定(80dp)で隣接マージン6dp。コンテンツ幅が画面幅未満のときは
     * 左右に均等なパディングを入れて中央に寄せる。1枚ならど真ん中。
     * 画面幅を超えるときはパディング0（通常の左詰めスクロール）。
     */
    private fun centerSelectedStrip() {
        val rv = recyclerSelectedCards
        val viewport = rv.width
        if (viewport <= 0) return
        val count = selectedStripAdapter.itemCount
        val density = resources.displayMetrics.density
        val contentWidth = (count * 80 + (count - 1).coerceAtLeast(0) * 6) * density
        val pad = if (count == 0 || contentWidth >= viewport) 0 else ((viewport - contentWidth) / 2).toInt()
        if (pad != lastStripPad) {
            lastStripPad = pad
            rv.setPadding(pad, 0, pad, 0)
            rv.clipToPadding = false
        }
    }

    /**
     * 選択中カードストリップの長押し：プロンプトビルダー内のそのカードの場所まで
     * アニメーション付きでスクロールする。カードのカテゴリーが折りたたまれていれば
     * 先に展開する。
     */
    private fun scrollToCardInBuilder(card: PromptCard) {
        val category = card.category
        if (PromptCardManager.collapsedCategories.contains(category)) {
            PromptCardManager.toggleCollapsed(this, category)
            promptCardAdapter.updateList(PromptCardManager.promptCards)
        }
        recyclerViewPromptCards.post { tryScrollToCard(card.id, 0) }
    }

    private fun tryScrollToCard(cardId: String, attempts: Int) {
        val rv = recyclerViewPromptCards
        val pos = promptCardAdapter.findPositionOfCard(cardId)
        if (pos < 0) return
        val lm = rv.layoutManager as? LinearLayoutManager ?: return
        val itemView = lm.findViewByPosition(pos)
        if (itemView == null) {
            // カテゴリー展開直後などレイアウト前なら次フレームで再試行（無限ループ防止）
            if (attempts < 8) rv.post { tryScrollToCard(cardId, attempts + 1) }
            return
        }
        // ストリップのオーバーレイに隠れないよう、ビューポート上から1/4の位置に来るようスクロール
        val viewport = builderScroll.height
        val offset = (viewport / 4).coerceAtLeast(0)
        val target = (rv.top + itemView.top - offset).coerceAtLeast(0)
        builderScroll.smoothScrollTo(0, target)
    }

    // ===== プロンプトビルダーの undo/redo 実装 =====

    /** 現在のビルダー状態（選択・ランダム・生成設定）のスナップショットを撮る。 */
    private fun captureBuilderSnapshot(): BuilderSnapshot = BuilderSnapshot(
        selectionLevels = PromptCardManager.selectionLevels.toMap(),
        randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
        randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
        genWidth = genWidth,
        genHeight = genHeight,
        genSteps = genSteps,
        genBatchCount = genBatchCount,
        genSampler = genSampler
    )

    /**
     * 現在の状態を履歴に確定する。各種操作の完了時に呼ぶ。
     * redo 可能な分は破棄し、上限を超えた古い履歴は切り捨てる。
     */
    private fun refreshPresetMatchHighlight(forceRebind: Boolean = false) {
        if (!::presetAdapter.isInitialized) return
        val availableCardIds = PromptCardManager.promptCards.mapTo(mutableSetOf()) { it.id }
        val matchingIds = PresetManager.presets.asSequence()
            .filter { preset ->
                PresetMatchPolicy.matches(
                    preset = preset,
                    selectionLevels = PromptCardManager.selectionLevels,
                    randomEnabledCategories = PromptCardManager.randomEnabledCategories,
                    width = genWidth,
                    height = genHeight,
                    steps = genSteps,
                    batchCount = genBatchCount,
                    sampler = genSampler,
                    availableCardIds = availableCardIds
                )
            }
            .map { it.id }
            .toSet()
        presetAdapter.updateMatchingPresetIds(matchingIds, forceRebind)
    }

    private fun commitBuilderState() {
        if (suspendBuilderHistory) return
        if (builderHistoryCursor < builderHistory.size - 1) {
            builderHistory.subList(builderHistoryCursor + 1, builderHistory.size).clear()
        }
        builderHistory.add(captureBuilderSnapshot())
        builderHistoryCursor = builderHistory.size - 1
        while (builderHistory.size > 100) {
            builderHistory.removeAt(0)
            builderHistoryCursor--
        }
        updateUndoRedoButtons()
        refreshPresetMatchHighlight()
        notifyLiveBatchBuilderChanged()
    }

    /** スナップショットの状態をビルダーに復元する（履歴への追記はしない）。 */
    private fun applyBuilderSnapshot(s: BuilderSnapshot) {
        suspendBuilderHistory = true
        try {
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(s.selectionLevels)
            PromptCardManager.randomEnabledCategories.clear()
            PromptCardManager.randomEnabledCategories.addAll(s.randomEnabledCategories)
            PromptCardManager.randomizerIncludedIds.clear()
            PromptCardManager.randomizerIncludedIds.addAll(s.randomizerIncludedIds)
            genWidth = s.genWidth
            genHeight = s.genHeight
            genSteps = s.genSteps
            genBatchCount = s.genBatchCount
            genSampler = s.genSampler
            PromptCardManager.saveCards(this)
            saveGenSettings()
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            updateSelectedCardStrip()
        } finally {
            suspendBuilderHistory = false
        }
        updateUndoRedoButtons()
        refreshPresetMatchHighlight()
        notifyLiveBatchBuilderChanged()
    }

    private fun liveBuilderSnapshot(batchCount: Int): GeneratedImageTagBinding.Snapshot {
        val selected = if (::promptCardAdapter.isInitialized) {
            promptCardAdapter.getSelectedCardsWithLevels()
        } else {
            emptyList()
        }
        return GeneratedImageTagBinding.snapshotAtStart(
            selected = selected,
            roster = PromptCardManager.promptCards.toList(),
            randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
            randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
            width = genWidth,
            height = genHeight,
            steps = genSteps,
            sampler = genSampler,
            batchCount = batchCount
        )
    }

    private fun notifyLiveBatchBuilderChanged() {
        LiveBatchCoordinator.scheduleFromBuilder(this) { pending -> liveBuilderSnapshot(pending) }
    }

    private fun undoBuilder() {
        if (builderHistoryCursor <= 0) return
        builderHistoryCursor--
        applyBuilderSnapshot(builderHistory[builderHistoryCursor])
        Toast.makeText(this, "元に戻しました", Toast.LENGTH_SHORT).show()
    }

    private fun redoBuilder() {
        if (builderHistoryCursor >= builderHistory.size - 1) return
        builderHistoryCursor++
        applyBuilderSnapshot(builderHistory[builderHistoryCursor])
        Toast.makeText(this, "やり直しました", Toast.LENGTH_SHORT).show()
    }

    private fun updateColumnSwitchButton() {
        if (!::btnSwitchColumns.isInitialized) return
        btnSwitchColumns.contentDescription = "カードの列数（いま ${promptCardColumnCount} 列）"
    }

    private fun updateUndoRedoButtons() {
        if (!::btnUndo.isInitialized || !::btnRedo.isInitialized) return
        val canUndo = builderHistoryCursor > 0
        val canRedo = builderHistoryCursor in 0..(builderHistory.size - 2)
        btnUndo.isEnabled = canUndo
        btnUndo.alpha = if (canUndo) 1f else 0.35f
        btnRedo.isEnabled = canRedo
        btnRedo.alpha = if (canRedo) 1f else 0.35f
    }

    private fun syncGenerationRing() {
        if (!::generationRing.isInitialized || !::generationOverallRing.isInitialized) return
        val btn = btnGenerateConcatenatedTop
        if (btn.width == 0 || btn.height == 0) return
        val density = resources.displayMetrics.density
        val stroke = GenerationRingProgressPolicy.STROKE_DP * density
        val nested = GenerationRingLayoutPolicy.nested(
            buttonWidth = btn.width,
            buttonHeight = btn.height,
            insetLeft = 0,
            insetTop = btn.insetTop,
            insetRight = 0,
            insetBottom = btn.insetBottom,
            buttonCornerRadius = btn.cornerRadius.toFloat(),
            strokeWidth = stroke,
            gap = GenerationRingProgressPolicy.GAP_DP * density
        )
        applyRingSpec(generationRing, nested.inner, stroke)
        applyRingSpec(generationOverallRing, nested.outer, stroke)
    }

    private fun applyRingSpec(
        ring: ProgressRingView,
        spec: GenerationRingLayoutPolicy.Spec,
        stroke: Float
    ) {
        ring.setStrokeWidth(stroke)
        ring.setCornerRadius(spec.cornerRadius)
        val lp = ring.layoutParams
        if (lp is FrameLayout.LayoutParams) {
            lp.width = spec.width
            lp.height = spec.height
            lp.leftMargin = spec.left
            lp.topMargin = spec.top
            lp.gravity = android.view.Gravity.NO_GRAVITY
            ring.layoutParams = lp
        } else {
            ring.layoutParams = FrameLayout.LayoutParams(spec.width, spec.height).apply {
                leftMargin = spec.left
                topMargin = spec.top
            }
        }
    }

    private fun bindPresetCategoryPicker(field: AutoCompleteTextView, selected: String) {
        bindCategoryDropdown(
            field,
            PresetSavePolicy.selectableCategories(PresetManager.categoryOrder + listOf(selected)),
            selected.ifBlank { PresetSavePolicy.defaultCategory(PresetManager.categoryOrder) }
        )
    }

    private fun bindPromptCardCategoryPicker(field: AutoCompleteTextView, selected: String) {
        bindCategoryDropdown(
            field,
            CategoryPickerPolicy.selectable(PromptCardManager.categoryOrder, selected),
            selected
        )
    }

    private fun bindCategoryDropdown(
        field: AutoCompleteTextView,
        categories: List<String>,
        selected: String
    ) {
        val options = CategoryPickerPolicy.selectable(categories, selected)
        val current = CategoryPickerPolicy.defaultSelected(options, selected)
        field.inputType = android.text.InputType.TYPE_NULL
        field.keyListener = null
        field.isCursorVisible = false
        field.threshold = Int.MAX_VALUE
        field.setAdapter(ArrayAdapter(field.context, android.R.layout.simple_list_item_1, options))
        field.setText(current, false)
        field.setOnClickListener { field.showDropDown() }
        field.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) field.showDropDown()
        }
    }

    private fun syncBuilderRestorePipButton() {
        if (!::btnRestorePip.isInitialized) return
        val state = GenerationProgressManager.state.value
        btnRestorePip.visibility = if (
            GenerationPipExpandPolicy.shouldShowBuilderRestorePip(
                isGenerating = state.isGenerating,
                silent = state.silent,
                pipActive = GenerationPipPresence.isActive
            )
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun showAddPresetDialog(initialCategory: String? = null) {
        val (_, dialogView) = Md3PopupDialog.inflate(this, R.layout.dialog_edit_prompt_card)
        val etName = dialogView.findViewById<EditText>(R.id.et_card_label)
        val etCategory = dialogView.findViewById<AutoCompleteTextView>(R.id.et_card_category)
        val btnCancel = dialogView.findViewById<Button>(R.id.btn_cancel_edit)
        val btnSave = dialogView.findViewById<Button>(R.id.btn_save_card)
        dialogView.findViewById<View>(R.id.et_main_prompt).visibility = View.GONE
        dialogView.findViewById<View>(R.id.tv_main_prompt_label).visibility = View.GONE
        dialogView.findViewById<View>(R.id.til_main_prompt).visibility = View.GONE
        dialogView.findViewById<View>(R.id.btn_ai_convert_prompt_card).visibility = View.GONE
        dialogView.findViewById<View>(R.id.et_negative_prompt).visibility = View.GONE
        dialogView.findViewById<View>(R.id.tv_negative_prompt_label).visibility = View.GONE
        dialogView.findViewById<View>(R.id.til_negative_prompt).visibility = View.GONE
        dialogView.findViewById<View>(R.id.btn_pick_card_thumbnail).visibility = View.GONE
        dialogView.findViewById<View>(R.id.btn_generate_card_thumbnail).visibility = View.GONE
        dialogView.findViewById<View>(R.id.tv_thumbnail_label).visibility = View.GONE
        dialogView.findViewById<View>(R.id.iv_card_thumbnail_preview).visibility = View.GONE
        dialogView.findViewById<View>(R.id.ll_applied_tags_block).visibility = View.GONE
        dialogView.findViewById<View>(R.id.ll_randomizer_block).visibility = View.GONE
        dialogView.findViewById<View>(R.id.btn_overwrite_preset_selection).visibility = View.GONE
        dialogView.findViewById<View>(R.id.btn_delete_card).visibility = View.GONE
        dialogView.findViewById<TextView>(R.id.tv_dialog_title).text = "現在の状態をプリセット保存"
        etName.hint = "プリセット名"
        etName.setText(PresetSavePolicy.defaultName(genWidth, genHeight))
        bindPresetCategoryPicker(
            etCategory,
            PresetSavePolicy.saveDialogCategory(initialCategory, PresetManager.categoryOrder)
        )
        val dialog = Md3PopupDialog.show(this, dialogView)
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            val name = etName.text.toString().trim()
            val category = etCategory.text.toString().trim()
                .ifEmpty { PresetSavePolicy.defaultCategory(PresetManager.categoryOrder) }
            if (name.isEmpty()) {
                Toast.makeText(this, "名称を入力してください。", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val preset = Preset(
                id = UUID.randomUUID().toString(),
                name = name,
                category = category,
                activePromptStates = PromptCardManager.selectionLevels.toMap(),
                width = genWidth,
                height = genHeight,
                steps = genSteps,
                batchCount = genBatchCount,
                sampler = genSampler,
                randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet()
            )
            PresetManager.addPreset(this, preset)
            presetAdapter.updateList(PresetManager.presets)
            Toast.makeText(this, "プリセットを保存しました。", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
    }

    private fun applyPreset(preset: Preset) {
        suspendBuilderHistory = true
        try {
            val availableCardIds = PromptCardManager.promptCards.mapTo(mutableSetOf()) { it.id }
            PromptCardManager.selectionLevels.clear()
            // 削除済みカードの古いIDがプリセットに残っていても、現在利用できる
            // カードだけを適用する。適用直後に一致判定が崩れる原因を除く。
            PromptCardManager.selectionLevels.putAll(
                preset.activePromptStates.filterKeys { it in availableCardIds }
            )
            PromptCardManager.randomEnabledCategories.clear()
            PromptCardManager.randomEnabledCategories.addAll(preset.randomEnabledCategories)
            genWidth = preset.width
            genHeight = preset.height
            genSteps = preset.steps
            genBatchCount = preset.batchCount
            genSampler = preset.sampler

            saveGenSettings()
            PromptCardManager.saveCards(this)
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            updateSelectedCardStrip()
        } finally {
            suspendBuilderHistory = false
        }
        commitBuilderState()
        // RecyclerViewのクリック処理が完了した次フレームでも再同期し、
        // pressed状態や再bindのタイミングで枠が消えるのを防止する。
        refreshPresetMatchHighlight(forceRebind = true)
        recyclerViewPresets.post { refreshPresetMatchHighlight(forceRebind = true) }
        Toast.makeText(this, "プリセット『${preset.name}』を適用しました。", Toast.LENGTH_SHORT).show()
    }

    private fun showAddPresetCategoryDialog() {
        val input = EditText(this).apply { hint = "例：ポートレート、夜"; setTextColor(Color.WHITE) }
        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle(PresetSavePolicy.ADD_CATEGORY_LABEL)
            .setView(input)
            .setPositiveButton("追加") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) {
                    PresetManager.addCategory(this, text)
                    presetAdapter.updateList(PresetManager.presets)
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showAddPromptCategoryDialog() {
        val input = EditText(this).apply { hint = "例：ポーズ、背景など"; setTextColor(Color.WHITE) }
        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("新しいカテゴリーを追加")
            .setView(input)
            .setPositiveButton("追加") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) {
                    PromptCardManager.addCategory(this, text)
                    promptCardAdapter.updateList(PromptCardManager.promptCards)
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showPromptCategorySettingsDialog(category: String) {
        CategorySettingsDialog.show(
            activity = this,
            category = category,
            title = "カテゴリーの設定",
            deleteMessage = "カテゴリー『$category』および含まれるすべてのカードを削除します。よろしいですか？",
            onSave = { newName ->
                PromptCardManager.renameCategory(this, category, newName)
                promptCardAdapter.updateList(PromptCardManager.promptCards)
                notifyLiveBatchBuilderChanged()
            },
            onDelete = {
                PromptCardManager.deleteCategory(this, category)
                promptCardAdapter.updateList(PromptCardManager.promptCards)
                notifyLiveBatchBuilderChanged()
            },
            onBulkThumbnails = { showBulkThumbnailGenerationDialog(category) }
        )
    }

    private fun getConcatenatedPromptForCard(targetMainPrompt: String, targetNegativePrompt: String): Pair<String, String> {
        val baseSelectedWithLevels = promptCardAdapter.getSelectedCardsWithLevels()
        val allAppliedPrompts = baseSelectedWithLevels.toMutableList()
        
        val finalMainPrompt = (allAppliedPrompts.map { (card, level) ->
            when (level) {
                2 -> "(${card.mainPrompt}:1.2)"
                3 -> "(${card.mainPrompt}:1.6)"
                else -> card.mainPrompt
            }
        } + targetMainPrompt).filter { it.isNotEmpty() }.joinToString(", ").trim()
        
        val finalNegativePrompt = (allAppliedPrompts.map { it.first.negativePrompt } + targetNegativePrompt)
            .filter { it.isNotEmpty() }.distinct().joinToString(", ").trim()
            
        return finalMainPrompt to finalNegativePrompt
    }

    private fun showBulkThumbnailGenerationDialog(category: String) {
        val cards = PromptCardManager.promptCards.filter { it.category == category }
        BulkThumbnailDialog.show(
            activity = this,
            title = "カードの一括サムネイル",
            entries = cards.map { BulkThumbnailPickerPolicy.entry(it.id, it.label, it.thumbnailUri?.toString()) }
        ) { ids ->
            val selected = cards.filter { it.id in ids.toSet() }
            val items = selected.map { card ->
                val (p, np) = getConcatenatedPromptForCard(card.mainPrompt, card.negativePrompt)
                ThumbnailBindPolicy.Item(
                    ThumbnailBindPolicy.Target.card(card.id),
                    thumbnailRequest(p, np)
                )
            }
            ThumbnailGenerationCoordinator.start(this, items)
        }
    }

    private fun showBulkPresetThumbnailGenerationDialog(category: String) {
        val presets = PresetManager.presets.filter { it.category == category }
        BulkThumbnailDialog.show(
            activity = this,
            title = "プリセットの一括サムネイル",
            entries = presets.map { BulkThumbnailPickerPolicy.entry(it.id, it.name, it.thumbnailUri?.toString()) }
        ) { ids ->
            val selected = presets.filter { it.id in ids.toSet() }
            val items = selected.mapNotNull { preset ->
                val request = thumbnailRequestForPreset(preset) ?: return@mapNotNull null
                ThumbnailBindPolicy.Item(ThumbnailBindPolicy.Target.preset(preset.id), request)
            }
            if (items.isEmpty()) {
                Toast.makeText(this, "カードもランダム対象も無い。", Toast.LENGTH_SHORT).show()
                return@show
            }
            ThumbnailGenerationCoordinator.start(this, items)
        }
    }

    private fun thumbnailRequestForPreset(preset: Preset): AgentGenerationRequest? =
        PresetThumbnailPromptPolicy.request(
            preset = preset,
            roster = PromptCardManager.promptCards.toList(),
            randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
            chance = { Random.nextInt(100) },
            pickIndex = { size -> Random.nextInt(size) }
        )

    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            startActivity(intent)
        }
    }

    private fun showPresetCategorySettingsDialog(category: String) {
        CategorySettingsDialog.show(
            activity = this,
            category = category,
            title = "プリセット分類の設定",
            deleteMessage = "カテゴリー『$category』および含まれるすべてのプリセットを削除します。よろしいですか？",
            onSave = { newName ->
                PresetManager.renameCategory(this, category, newName)
                presetAdapter.updateList(PresetManager.presets)
            },
            onDelete = {
                PresetManager.deleteCategory(this, category)
                presetAdapter.updateList(PresetManager.presets)
            },
            onBulkThumbnails = { showBulkPresetThumbnailGenerationDialog(category) }
        )
    }

    private fun updateGenSettingsUI() {
        tvSettingResolution.text = previewOf(BuilderGenSettingPolicy.Kind.RESOLUTION)
        tvSettingSteps.text = previewOf(BuilderGenSettingPolicy.Kind.STEPS)
        tvSettingBatch.text = previewOf(BuilderGenSettingPolicy.Kind.BATCH)
        tvSettingSampler.text = previewOf(BuilderGenSettingPolicy.Kind.SAMPLER)
    }

    private fun previewOf(kind: BuilderGenSettingPolicy.Kind): String =
        BuilderGenSettingPolicy.preview(kind, builderGenSettings())

    private fun saveGenSettings() {
        getSharedPreferences("settings", Context.MODE_PRIVATE).edit().apply {
            putInt("gen_width", genWidth)
            putInt("gen_height", genHeight)
            putInt("gen_steps", genSteps)
            putInt("gen_batch_count", genBatchCount)
            putString("gen_sampler", genSampler)
        }.apply()
        updateGenSettingsUI()
        // ユーザーによる設定変更なら履歴へ。復元/プリセット適用/リセット中は suspend されており無視される。
        commitBuilderState()
    }

    /** Builder 上部4ボタン共通のポップアップ。スワイプと数値入力を同じ画面で扱う。 */
    private fun showGenSettingDialog(kind: BuilderGenSettingPolicy.Kind) {
        GenSettingDialog.show(this, kind, builderGenSettings()) { settings ->
            genWidth = settings.width
            genHeight = settings.height
            genSteps = settings.steps
            genBatchCount = settings.batch
            genSampler = settings.sampler
            saveGenSettings()
        }
    }

    private fun builderGenSettings(): BuilderGenSettingPolicy.Settings =
        BuilderGenSettingPolicy.Settings(genWidth, genHeight, genSteps, genBatchCount, genSampler)

    private fun showEditPromptCardDialog(card: PromptCard?, initialCategory: String = "未分類") {
        val (_, dialogView) = Md3PopupDialog.inflate(this, R.layout.dialog_edit_prompt_card)
        val etCategory = dialogView.findViewById<AutoCompleteTextView>(R.id.et_card_category)
        val etLabel = dialogView.findViewById<EditText>(R.id.et_card_label)
        val etMainPrompt = dialogView.findViewById<EditText>(R.id.et_main_prompt)
        val etNegativePrompt = dialogView.findViewById<EditText>(R.id.et_negative_prompt)
        val tvAppliedTags = dialogView.findViewById<TextView>(R.id.tv_applied_tags_display)
        val btnEditAppliedTags = dialogView.findViewById<Button>(R.id.btn_edit_applied_tags)
        ivDialogThumbnailPreview = dialogView.findViewById(R.id.iv_card_thumbnail_preview)
        val btnPickThumbnail = dialogView.findViewById<Button>(R.id.btn_pick_card_thumbnail)
        val btnGenerateThumbnail = dialogView.findViewById<Button>(R.id.btn_generate_card_thumbnail)
        val btnAiConvertPrompt = dialogView.findViewById<View>(R.id.btn_ai_convert_prompt_card)
        val btnDelete = dialogView.findViewById<Button>(R.id.btn_delete_card)
        val btnCancel = dialogView.findViewById<Button>(R.id.btn_cancel_edit)
        val btnSave = dialogView.findViewById<Button>(R.id.btn_save_card)

        val cbUseRandomizer = dialogView.findViewById<android.widget.CompoundButton>(R.id.cb_use_individual_randomizer)
        val llRandomizerSettings = dialogView.findViewById<LinearLayout>(R.id.ll_randomizer_settings)
        val etRandomProbability = dialogView.findViewById<android.widget.TextView>(R.id.et_random_probability)
        val sbRandomProbability = dialogView.findViewById<com.google.android.material.slider.Slider>(R.id.sb_random_probability)

        val tempAppliedTags = mutableSetOf<String>()
        var boundCardId = card?.id

        if (card != null) {
            bindPromptCardCategoryPicker(etCategory, card.category)
            etLabel.setText(card.label)
            etMainPrompt.setText(card.mainPrompt)
            etNegativePrompt.setText(card.negativePrompt)
            tempAppliedTags.addAll(card.appliedTags)
            tempCardThumbnailUri = card.thumbnailUri
            loadThumbnailPreview(card.thumbnailUri)
            cbUseRandomizer.isChecked = card.useIndividualRandomizer
            etRandomProbability.setText(card.randomizerProbability.toString())
            sbRandomProbability.value = card.randomizerProbability.toFloat()
            btnDelete.visibility = View.VISIBLE
        } else {
            bindPromptCardCategoryPicker(etCategory, initialCategory)
            tempCardThumbnailUri = null
            loadThumbnailPreview(null)
            cbUseRandomizer.isChecked = false
            etRandomProbability.setText("50")
            sbRandomProbability.value = 50f
        }

        llRandomizerSettings.visibility = if (cbUseRandomizer.isChecked) View.VISIBLE else View.GONE
        cbUseRandomizer.setOnCheckedChangeListener { _, isChecked ->
            llRandomizerSettings.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        sbRandomProbability.addOnChangeListener { slider, value, fromUser ->
            if (fromUser) {
                etRandomProbability.text = value.toInt().toString()
            }
        }



        fun updateAppliedTagsDisplay() {
            if (tempAppliedTags.isEmpty()) {
                tvAppliedTags.text = "なし"
                tvAppliedTags.setTextColor(Color.GRAY)
            } else {
                tvAppliedTags.text = tempAppliedTags.joinToString(", ")
                tvAppliedTags.setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
            }
        }
        updateAppliedTagsDisplay()

        btnEditAppliedTags.setOnClickListener {
            val pickerDialogView = LayoutInflater.from(this).inflate(R.layout.dialog_tag_picker, null)
            val rvTags = pickerDialogView.findViewById<RecyclerView>(R.id.recycler_view_tags)
            val btnDone = pickerDialogView.findViewById<Button>(R.id.btn_dialog_done)
            val pickerAdapter = CategorizedTagPickerAdapter(tempAppliedTags) { _, _ -> }
            rvTags.layoutManager = GridLayoutManager(this, 3)
            rvTags.adapter = pickerAdapter
            pickerAdapter.refreshItems(this)
            val pickerDialog = AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper).setView(pickerDialogView).create()
            btnDone.setOnClickListener { updateAppliedTagsDisplay(); pickerDialog.dismiss() }
            pickerDialog.show()
        }

        btnAiConvertPrompt.setOnClickListener {
            PromptCardAiDialog(this).show(
                cardLabel = etLabel.text.toString(),
                existingMain = etMainPrompt.text.toString(),
                existingNegative = etNegativePrompt.text.toString()
            ) { converted ->
                etMainPrompt.setText(converted.mainPrompt)
                etNegativePrompt.setText(converted.negativePrompt)
            }
        }

        val previewListener = ThumbnailBinder.Listener { target, uri ->
            if (target.kind == ThumbnailBindPolicy.KIND_CARD && target.id == boundCardId) {
                tempCardThumbnailUri = uri
                loadThumbnailPreview(uri)
            }
        }
        ThumbnailBinder.addListener(previewListener)

        btnGenerateThumbnail.setOnClickListener {
            val pMain = etMainPrompt.text.toString().trim()
            val pNeg = etNegativePrompt.text.toString().trim()
            if (pMain.isEmpty()) {
                Toast.makeText(this, "プロンプトを入力してください。", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (boundCardId == null) boundCardId = UUID.randomUUID().toString()
            val (p, np) = getConcatenatedPromptForCard(pMain, pNeg)
            ThumbnailGenerationCoordinator.start(
                this,
                listOf(
                    ThumbnailBindPolicy.Item(
                        ThumbnailBindPolicy.Target.card(boundCardId!!),
                        thumbnailRequest(p, np)
                    )
                )
            )
        }

        val dialog = Md3PopupDialog.show(this, dialogView)
        val editorKey = card?.id ?: UUID.randomUUID().toString()
        dialogView.findViewById<View>(R.id.btn_card_concierge).apply {
            visibility = View.VISIBLE
            setOnClickListener {
                ConciergeEditorDialog.show(this@MainActivity, read = {
                    if (dialog.isShowing) {
                        ConciergeEditorPolicy.Draft(
                            editorKey, ConciergeEditorPolicy.Kind.CARD,
                            "${etCategory.text} / ${etLabel.text}",
                            etMainPrompt.text.toString(), etNegativePrompt.text.toString()
                        )
                    } else {
                        null
                    }
                }, apply = { draft ->
                    etMainPrompt.setText(draft.main)
                    etNegativePrompt.setText(draft.negative)
                })
            }
        }

        dialog.setOnDismissListener { ThumbnailBinder.removeListener(previewListener) }

        btnPickThumbnail.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
            }
            pickCardThumbnailLauncher.launch(intent)
        }

        btnDelete.setOnClickListener {
            if (card != null) {
                PromptCardManager.deleteCard(this, card)
                promptCardAdapter.updateList(PromptCardManager.promptCards)
                notifyLiveBatchBuilderChanged()
                dialog.dismiss()
            }
        }

        btnCancel.setOnClickListener { dialog.dismiss() }

        btnSave.setOnClickListener {
            val label = etLabel.text.toString().trim()
            val category = etCategory.text.toString().trim().ifEmpty { "未分類" }
            if (label.isEmpty()) {
                Toast.makeText(this, "ラベルを入力してね", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (card == null) {
                val newId = boundCardId ?: UUID.randomUUID().toString()
                val newCard = PromptCard(
                    id = newId,
                    label = label,
                    mainPrompt = etMainPrompt.text.toString().trim(),
                    negativePrompt = etNegativePrompt.text.toString().trim(),
                    thumbnailUri = ThumbnailBinder.resolveForSave(
                        this,
                        ThumbnailBindPolicy.KIND_CARD,
                        newId,
                        tempCardThumbnailUri
                    ),
                    category = category,
                    appliedTags = tempAppliedTags,
                    useIndividualRandomizer = cbUseRandomizer.isChecked,
                    randomizerProbability = sbRandomProbability.value.toInt()
                )
                PromptCardManager.addCard(this, newCard)
            } else {
                card.label = label
                card.category = category
                card.mainPrompt = etMainPrompt.text.toString().trim()
                card.negativePrompt = etNegativePrompt.text.toString().trim()
                card.thumbnailUri = ThumbnailBinder.resolveForSave(
                    this,
                    ThumbnailBindPolicy.KIND_CARD,
                    card.id,
                    tempCardThumbnailUri
                )
                card.appliedTags.clear()
                card.appliedTags.addAll(tempAppliedTags)
                card.useIndividualRandomizer = cbUseRandomizer.isChecked
                card.randomizerProbability = sbRandomProbability.value.toInt()
                PromptCardManager.saveCards(this)
            }
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            notifyLiveBatchBuilderChanged()
            dialog.dismiss()
        }
    }

    private fun showResetBuilderDialog() {
        val prefs = getSharedPreferences("reset_builder_prefs", Context.MODE_PRIVATE)
        val resetSettings = prefs.getBoolean("reset_gen_settings", true)
        val resetSelection = prefs.getBoolean("reset_card_selection", true)
        val resetRandomOn = prefs.getBoolean("reset_random_on_off", true)
        val resetRandomInclusion = prefs.getBoolean("reset_random_inclusion", true)

        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 32, 64, 32)
            
            val cbSettings = CheckBox(context).apply { text = "生成設定のリセット"; isChecked = resetSettings; setTextColor(Color.WHITE) }
            val cbSelection = CheckBox(context).apply { text = "選択中のカードをクリア"; isChecked = resetSelection; setTextColor(Color.WHITE) }
            val cbRandomOn = CheckBox(context).apply { text = "ランダマイザーのON/OFFを解除"; isChecked = resetRandomOn; setTextColor(Color.WHITE) }
            val cbRandomInclusion = CheckBox(context).apply { text = "ランダマイザーの個別指定をクリア"; isChecked = resetRandomInclusion; setTextColor(Color.WHITE) }
            
            addView(cbSettings)
            addView(cbSelection)
            addView(cbRandomOn)
            addView(cbRandomInclusion)
        }

        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("一括リセット")
            .setView(dialogView)
            .setPositiveButton("実行") { _, _ ->
                val cbSettings = (dialogView.getChildAt(0) as CheckBox).isChecked
                val cbSelection = (dialogView.getChildAt(1) as CheckBox).isChecked
                val cbRandomOn = (dialogView.getChildAt(2) as CheckBox).isChecked
                val cbRandomInclusion = (dialogView.getChildAt(3) as CheckBox).isChecked

                prefs.edit().apply {
                    putBoolean("reset_gen_settings", cbSettings)
                    putBoolean("reset_card_selection", cbSelection)
                    putBoolean("reset_random_on_off", cbRandomOn)
                    putBoolean("reset_random_inclusion", cbRandomInclusion)
                }.apply()

                suspendBuilderHistory = true
                try {
                    if (cbSettings) {
                        genWidth = 720
                        genHeight = 1280
                        genSteps = 20
                        genBatchCount = 1
                        genSampler = "Euler a"
                        saveGenSettings()
                    }
                    if (cbSelection) {
                        PromptCardManager.selectionLevels.clear()
                    }
                    if (cbRandomOn) {
                        PromptCardManager.randomEnabledCategories.clear()
                    }
                    if (cbRandomInclusion) {
                        PromptCardManager.randomizerIncludedIds.clear()
                        PromptCardManager.promptCards.forEach {
                            it.useIndividualRandomizer = false
                            it.randomizerProbability = 50
                        }
                    }

                    if (cbSelection || cbRandomOn || cbRandomInclusion) {
                        PromptCardManager.saveCards(this)
                        promptCardAdapter.updateList(PromptCardManager.promptCards)
                        updateSelectedCardStrip()
                    }
                } finally {
                    suspendBuilderHistory = false
                }
                commitBuilderState()
                Toast.makeText(this, "リセットが完了しました。", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }




    private fun thumbnailRequest(
        prompt: String,
        negativePrompt: String,
        steps: Int = 20,
        sampler: String = "Euler a"
    ): AgentGenerationRequest = AgentGenerationRequest(
        prompt = prompt,
        negativePrompt = negativePrompt,
        width = 1080,
        height = 1920,
        steps = steps,
        samplerName = sampler,
        purpose = "thumbnail"
    )

    private fun showGenerationErrorDialog() {
        val errorText = StabilityManager.lastErrorText()
        // 自動でクリップボードにもコピー
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("gen_error", errorText))
        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("画像生成エラー")
            .setMessage(errorText)
            .setPositiveButton("閉じる", null)
            .setNegativeButton("コピー") { _, _ ->
                clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("gen_error", errorText))
                Toast.makeText(this, "エラー文をコピーしました", Toast.LENGTH_SHORT).show()
            }
            .create()
        dialog.show()
        // メッセージ部分をスクロール＆選択可能に
        dialog.findViewById<android.widget.TextView>(android.R.id.message)?.apply {
            setTextIsSelectable(true)
            textSize = 12f
        }
    }

    override fun onBackPressed() {
        if (allImagesAdapter.isSelectionMode) {
            allImagesAdapter.stopSelectionMode()
        } else if (currentFilterTarget != null) {
            currentFilterTarget = null
            applyQuickFilter()
        } else {
            super.onBackPressed()
        }
    }

    private fun showInspectionCategorySelector() {
        val selectedEntries = allImagesAdapter.getSelectedEntries()
        if (selectedEntries.isEmpty()) return

        val categoryNames = TagManager.categories.map { it.name }.toTypedArray()
        val prefs = getSharedPreferences("inspection_prefs", Context.MODE_PRIVATE)

        val dialogView = layoutInflater.inflate(R.layout.dialog_inspection_setup, null)
        val llCategories = dialogView.findViewById<LinearLayout>(R.id.ll_categories)
        val cbForceInspection = dialogView.findViewById<CheckBox>(R.id.cb_force_inspection)
        val rgForceBehavior = dialogView.findViewById<android.widget.RadioGroup>(R.id.rg_force_behavior)

        val checkBoxes = mutableListOf<CheckBox>()
        for (categoryName in categoryNames) {
            val cb = CheckBox(this).apply {
                text = categoryName
                setTextColor(Color.WHITE)
                isChecked = prefs.getBoolean("inspect_cat_$categoryName", true)
            }
            checkBoxes.add(cb)
            llCategories.addView(cb)
        }

        cbForceInspection.isChecked = prefs.getBoolean("force_inspection", false)
        rgForceBehavior.visibility = if (cbForceInspection.isChecked) View.VISIBLE else View.GONE
        rgForceBehavior.check(prefs.getInt("force_behavior_id", R.id.rb_behavior_overwrite))

        cbForceInspection.setOnCheckedChangeListener { _, isChecked ->
            rgForceBehavior.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        AlertDialog.Builder(this)
            .setView(dialogView)
            .setPositiveButton("検査開始") { _, _ ->
                val targetCategories = ArrayList<String>()
                for (i in checkBoxes.indices) {
                    val isChecked = checkBoxes[i].isChecked
                    val catName = categoryNames[i]
                    prefs.edit().putBoolean("inspect_cat_$catName", isChecked).apply()
                    if (isChecked) targetCategories.add(catName)
                }
                if (targetCategories.isEmpty()) {
                    Toast.makeText(this, "検査項目を選択してください。", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                prefs.edit().putBoolean("force_inspection", cbForceInspection.isChecked).apply()
                prefs.edit().putInt("force_behavior_id", rgForceBehavior.checkedRadioButtonId).apply()
                val behaviorMode = when (rgForceBehavior.checkedRadioButtonId) {
                    R.id.rb_behavior_overwrite -> 0
                    R.id.rb_behavior_select -> 1
                    R.id.rb_behavior_keep -> 2
                    else -> 0
                }
                val uris = ArrayList(selectedEntries.map { it.uri.toString() })
                val intent = Intent(this, InspectionActivity::class.java).apply {
                    putStringArrayListExtra("IMAGE_URIS", uris)
                    putStringArrayListExtra("TARGET_CATEGORIES", targetCategories)
                    putExtra("FORCE_INSPECTION", cbForceInspection.isChecked)
                    putExtra("FORCE_BEHAVIOR_MODE", behaviorMode)
                }
                startActivity(intent)
                allImagesAdapter.stopSelectionMode()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun updateSortDirectionIcon() {
        btnSortDirection.setImageResource(if (isSortAscending) android.R.drawable.arrow_up_float else android.R.drawable.arrow_down_float)
    }



    /** カルーセルホームや壁紙メニューが指定した機能。専用画面を持つ機能はここには来ない */
    private fun sectionIdFrom(intent: Intent): Int {
        val explicit = intent.getIntExtra(EXTRA_SECTION_ID, 0)
        if (explicit != 0) {
            return explicit
        }
        return HomeSection.of(intent.getStringExtra(HomeSection.EXTRA_KEY)).navId ?: R.id.nav_all_images
    }

    /** 画面の切り替えはここに集約し、ビジュアル配下の4画面ではボトムメニューを同期する */
    private fun showSection(sectionId: Int) {
        currentSectionId = sectionId
        if (sectionId != R.id.nav_all_images && allImagesAdapter.isSelectionMode) {
            allImagesAdapter.stopSelectionMode()
        }
        syncBottomNav(sectionId)
        recyclerViewAllImages.visibility = View.GONE
        recyclerViewSets.visibility = View.GONE
        recyclerViewTagPrompts.visibility = View.GONE
        layoutBuilder.visibility = View.GONE
        settingsLayout.visibility = View.GONE
        updateFabVisibility(sectionId)
        allImagesActionBar.visibility = View.GONE
        imageSetsActionBar.visibility = View.GONE
        when (sectionId) {
            R.id.nav_all_images -> {
                recyclerViewAllImages.visibility = View.VISIBLE
                allImagesActionBar.visibility = if (!allImagesAdapter.isSelectionMode) View.VISIBLE else View.GONE
                applyQuickFilter() 
            }
            R.id.nav_sets -> {
                recyclerViewSets.visibility = View.VISIBLE
                imageSetsActionBar.visibility = View.VISIBLE
            }
            R.id.nav_tag_prompts -> {
                recyclerViewTagPrompts.visibility = View.VISIBLE
                tagPromptAdapter.refreshItemsFromManager()
            }
            R.id.nav_builder -> {
                layoutBuilder.visibility = View.VISIBLE
                syncBuilderRestorePipButton()
                if (::promptBuilderAppleUi.isInitialized) {
                    promptBuilderAppleUi.refreshState()
                    promptBuilderAppleUi.probeActiveEngine(showToast = false)
                }
                refreshBaseModels(silent = true)
            }
            R.id.nav_settings -> {
                SettingsHubBuilder.refreshRootView(settingsLayout)
                settingsLayout.visibility = View.VISIBLE
            }
        }
    }

    /** ビジュアル配下の4画面でのみボトムメニューを表示し、選択タブを同期する */
    private fun syncBottomNav(sectionId: Int) {
        val isVisualSection = sectionId in VISUAL_SECTION_IDS
        bottomNavVisual.visibility = if (isVisualSection) View.VISIBLE else View.GONE
        if (!isVisualSection || bottomNavVisual.selectedItemId == sectionId) {
            return
        }
        syncingBottomNav = true
        try {
            bottomNavVisual.selectedItemId = sectionId
        } finally {
            syncingBottomNav = false
        }
    }

    private fun showAddCategoryDialog() {
        val input = EditText(this).apply { hint = "新しいジャンル名を入力" }
        AlertDialog.Builder(this).setTitle("新しいジャンルを追加").setView(input).setPositiveButton("追加") { _, _ ->
            val text = input.text.toString().trim()
            if (text.isNotEmpty()) { TagManager.addCategory(this, text); tagPromptAdapter.refreshItemsFromManager(); applyQuickFilter() }
        }.setNegativeButton("キャンセル", null).show()
    }

    private fun showAddTagDialog() {
        val input = EditText(this).apply { hint = "新しいタグ名を入力" }
        AlertDialog.Builder(this).setTitle("新しいタグを追加").setView(input).setPositiveButton("追加") { _, _ ->
            val text = input.text.toString().trim()
            if (text.isNotEmpty()) { TagManager.addTag(this, text); tagPromptAdapter.refreshItemsFromManager(); applyQuickFilter() }
        }.setNegativeButton("キャンセル", null).show()
    }

    // --- Jevによるカード＋タグの一括生成 ---

    private var jevJob: Job? = null
    private var jevRunId = 0

    private fun launchJevElementDialog() {
        if (!TagManager.isLoaded) {
            Toast.makeText(this, "タグを読み込み中です。表示を切り替えてからもう一度開いてください。", Toast.LENGTH_SHORT).show()
            return
        }
        JevElementService.ensureCategories(this)
        val firstCatalog = JevElementService.catalog()
        if (firstCatalog.cards.isEmpty() || firstCatalog.tags.isEmpty()) {
            Toast.makeText(this, "カードとタグのカテゴリーが必要です。", Toast.LENGTH_SHORT).show()
            return
        }

        val (_, view) = Md3PopupDialog.inflate(this, R.layout.dialog_jev_element)
        val etCommand = view.findViewById<EditText>(R.id.et_jev_command)
        val etCardName = view.findViewById<EditText>(R.id.et_jev_card_name)
        val ddCardCategory = view.findViewById<AutoCompleteTextView>(R.id.dd_jev_card_category)
        val ddTagCategory = view.findViewById<AutoCompleteTextView>(R.id.dd_jev_tag_category)
        val etMainPrompt = view.findViewById<EditText>(R.id.et_jev_main_prompt)
        val etNegativePrompt = view.findViewById<EditText>(R.id.et_jev_negative_prompt)
        val etChatInstruction = view.findViewById<EditText>(R.id.et_jev_chat_instruction)
        val tilCommand = view.findViewById<TextInputLayout>(R.id.til_jev_command)
        val progress = view.findViewById<LinearProgressIndicator>(R.id.jev_progress)
        val tvStatus = view.findViewById<TextView>(R.id.tv_jev_status)
        val btnSettings = view.findViewById<MaterialButton>(R.id.btn_jev_open_settings)
        val btnGenerate = view.findViewById<MaterialButton>(R.id.btn_jev_generate)
        val btnSave = view.findViewById<MaterialButton>(R.id.btn_jev_save)
        val btnCancel = view.findViewById<MaterialButton>(R.id.btn_jev_cancel)

        // 既存のカテゴリーからのみ選べるようにする
        ddCardCategory.setAdapter(
            ArrayAdapter(view.context, android.R.layout.simple_list_item_1, firstCatalog.cards))
        ddTagCategory.setAdapter(
            ArrayAdapter(view.context, android.R.layout.simple_list_item_1, firstCatalog.tags))

        // コマンドの先頭行を名前の初期値にする。手で編集した欄は追従しない。
        var applyingCommand = false
        var elementNameEdited = false
        etCommand.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(editable: Editable?) {
                val base = editable.toString().lineSequence()
                    .firstOrNull { it.isNotBlank() }?.trim()?.take(JevElementPolicy.MAX_NAME).orEmpty()
                applyingCommand = true
                if (!elementNameEdited) {
                    etCardName.setText(base)
                }
                applyingCommand = false
            }
        })
        etCardName.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(editable: Editable?) {
                if (!applyingCommand) elementNameEdited = true
            }
        })

        val dialog = Md3PopupDialog.show(this, view)
        dialog.setOnDismissListener {
            jevJob?.cancel()
            jevJob = null
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSettings.setOnClickListener { showJevSettingsDialog() }

        btnGenerate.setOnClickListener {
            val word = etCommand.text.toString().trim()
            if (word.isEmpty()) {
                tilCommand.error = "追加したい要素を書いてください（例：笑顔）"
                return@setOnClickListener
            }
            tilCommand.error = null
            jevJob?.cancel()
            btnGenerate.isEnabled = false
            btnSave.isEnabled = false
            progress.visibility = View.VISIBLE
            tvStatus.text = "既存カテゴリーへの割り当てを判断中…"
            val runId = ++jevRunId
            jevJob = lifecycleScope.launch {
                try {
                    val key = OpenRouterManager.getActiveApiKey(this@MainActivity)
                        ?: throw IllegalStateException("OpenRouter APIキーが未設定です。設定画面の『AIのAPI Keyを設定』から登録してください。")
                    val settings = JevElementService.settings(this@MainActivity)
                    val catalog = JevElementService.catalog()
                    val (cardCategory, tagCategory) = JevElementService.decide(
                        settings.endpoint, key, word, catalog, settings.jev)
                    tvStatus.text = "画像用・会話用の文章を生成中…"
                    val text = JevElementService.write(
                        JevElementClient.CHAT_ENDPOINT, key, word, settings.writer, settings.instruction)

                    applyJevChoice(ddCardCategory, cardCategory)
                    applyJevChoice(ddTagCategory, tagCategory)
                    etMainPrompt.setText(text.main)
                    etNegativePrompt.setText(text.negative)
                    etChatInstruction.setText(text.chat)
                    tvStatus.text = "Jevの判断: カード「${cardCategory.name ?: "未判定"}」${jevRate(cardCategory)}・" +
                        "タグ「${tagCategory.name ?: "未判定"}」${jevRate(tagCategory)}\n" +
                        "違う場合は上のカテゴリー欄を開いて選び直し、内容を確認して保存してください。"
                    btnSave.isEnabled = true
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.e("MainActivity", "Jev element generation failed", error)
                    tvStatus.text = "失敗: ${error.message}"
                } finally {
                    // 新しい実行に置き換わった後は、その表示を上書きしない
                    if (runId == jevRunId) {
                        progress.visibility = View.GONE
                        btnGenerate.isEnabled = true
                    }
                }
            }
        }

        btnSave.setOnClickListener {
            val cardCategory = ddCardCategory.text.toString().trim()
            val tagCategory = ddTagCategory.text.toString().trim()
            if (cardCategory.isEmpty() || tagCategory.isEmpty()) {
                tvStatus.text = "カードとタグのカテゴリーを両方選んでください。"
                return@setOnClickListener
            }
            val draft = ElementDraft(
                name = etCardName.text.toString().trim(),
                cardCategory = cardCategory,
                tagCategory = ddTagCategory.text.toString().trim(),
                text = ElementText(
                    main = etMainPrompt.text.toString().trim(),
                    negative = etNegativePrompt.text.toString().trim(),
                    chat = etChatInstruction.text.toString().trim()))
            btnSave.isEnabled = false
            progress.visibility = View.VISIBLE
            tvStatus.text = "保存中…"
            val runId = ++jevRunId
            jevJob = lifecycleScope.launch {
                try {
                    JevElementService.persist(this@MainActivity, draft)
                    val saved = draft.name
                    promptCardAdapter.updateList(PromptCardManager.promptCards)
                    if (::tagPromptAdapter.isInitialized) {
                        tagPromptAdapter.refreshItemsFromManager()
                        applyQuickFilter()
                    }
                    dialog.dismiss()
                    Toast.makeText(this@MainActivity, "『$saved』を保存しました。生成で使うときはカードを選択してください。", Toast.LENGTH_LONG).show()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (runId == jevRunId) {
                        Log.e("MainActivity", "Jev element persist failed", error)
                        tvStatus.text = "保存に失敗: ${error.message}"
                        progress.visibility = View.GONE
                        btnSave.isEnabled = true
                    }
                }
            }
        }
    }

    private fun applyJevChoice(drop: AutoCompleteTextView, choice: ElementCategory) {
        if (choice.name == null) {
            drop.setText("", false)
            return
        }
        drop.setText(choice.name, false)
    }

    private fun jevRate(choice: ElementCategory): String =
        choice.probability?.let { "（確度${(it * 100).toInt()}%）" } ?: ""

    private fun showJevSettingsDialog() {
        val (_, view) = Md3PopupDialog.inflate(this, R.layout.dialog_jev_settings)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val etEndpoint = view.findViewById<EditText>(R.id.et_jev_endpoint)
        val etJevModel = view.findViewById<EditText>(R.id.et_jev_model)
        val etWriter = view.findViewById<EditText>(R.id.et_jev_writer)
        val etInstruction = view.findViewById<EditText>(R.id.et_jev_instruction)
        val tvError = view.findViewById<TextView>(R.id.tv_jev_settings_error)

        etEndpoint.setText(prefs.getString("jev_endpoint", null) ?: JevElementPolicy.DEFAULT_ENDPOINT)
        etJevModel.setText(prefs.getString("jev_model", null) ?: JevElementPolicy.DEFAULT_JEV)
        etWriter.setText(prefs.getString("jev_writer_model", null) ?: JevElementPolicy.DEFAULT_WRITER)
        etInstruction.setText(prefs.getString("jev_writer_instruction", null)
            ?: JevElementPolicy.DEFAULT_INSTRUCTION)

        val dialog = Md3PopupDialog.show(this, view)
        view.findViewById<MaterialButton>(R.id.btn_pick_jev).setOnClickListener {
            JevModelPicker.show(this, "判断モデル（Jev）", etJevModel.text.toString().trim()) { id ->
                etJevModel.setText(id)
            }
        }
        view.findViewById<MaterialButton>(R.id.btn_pick_writer).setOnClickListener {
            JevModelPicker.show(this, "文章生成用LLM", etWriter.text.toString().trim()) { id ->
                etWriter.setText(id)
            }
        }
        view.findViewById<MaterialButton>(R.id.btn_jev_default).setOnClickListener {
            etEndpoint.setText(JevElementPolicy.DEFAULT_ENDPOINT)
            etJevModel.setText(JevElementPolicy.DEFAULT_JEV)
            etWriter.setText(JevElementPolicy.DEFAULT_WRITER)
            etInstruction.setText(JevElementPolicy.DEFAULT_INSTRUCTION)
            tvError.visibility = View.GONE
        }
        view.findViewById<MaterialButton>(R.id.btn_jev_settings_cancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<MaterialButton>(R.id.btn_jev_settings_save).setOnClickListener {
            val instruction = etInstruction.text.toString().trim()
            if (instruction.isEmpty()) {
                tvError.text = "自動生成に使う指示書を空にはできません。"
                tvError.visibility = View.VISIBLE
                return@setOnClickListener
            }
            try {
                val endpoint = JevElementPolicy.endpoint(etEndpoint.text.toString())
                val jevModel = JevElementPolicy.model(etJevModel.text.toString())
                val writer = JevElementPolicy.writer(etWriter.text.toString())
                prefs.edit()
                    .putString("jev_endpoint", endpoint)
                    .putString("jev_model", jevModel)
                    .putString("jev_writer_model", writer)
                    .putString("jev_writer_instruction", instruction)
                    .apply()
                Toast.makeText(this, "Jevの接続設定を保存しました。", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            } catch (error: IllegalArgumentException) {
                tvError.text = error.message
                tvError.visibility = View.VISIBLE
            }
        }
    }

    private fun showCategoryOptionsDialog(categoryName: String) {
        val options = arrayOf(
            "✨ AI召喚用文章を一括生成",
            "名前の変更",
            "統一規格（親カテゴリー）の設定",
            "上へ移動",
            "下へ移動",
            "削除する"
        )
        AlertDialog.Builder(this).setTitle(categoryName).setItems(options) { _, which ->
            when (which) {
                0 -> {
                    TagBulkAiGeneratorDialog(this, categoryName) {
                        tagPromptAdapter.refreshItemsFromManager()
                    }.show()
                }
                1 -> {
                    val input = EditText(this).apply { setText(categoryName) }
                    AlertDialog.Builder(this).setTitle("名前の変更").setView(input).setPositiveButton("保存") { _, _ ->
                        TagManager.renameCategory(this, categoryName, input.text.toString().trim())
                        tagPromptAdapter.refreshItemsFromManager(); applyQuickFilter()
                    }.show()
                }
                2 -> showSetParentCategoryDialog(categoryName)
                3 -> { TagManager.moveCategoryUp(this, categoryName); tagPromptAdapter.refreshItemsFromManager() }
                4 -> { TagManager.moveCategoryDown(this, categoryName); tagPromptAdapter.refreshItemsFromManager() }
                5 -> {
                    val category = TagManager.categories.find { it.name == categoryName }
                    if (category != null && category.tags.isNotEmpty()) {
                        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                            .setTitle("⚠️ 削除できません")
                            .setMessage("カテゴリー『$categoryName』内にはまだ ${category.tags.size} 個のタグが存在しているわ！\n危険だから削除は許可しないわよ。削除する前に中のタグを全部別のカテゴリーに移動させてね！")
                            .setPositiveButton("わかった", null)
                            .show()
                    } else {
                        TagManager.deleteCategory(this, categoryName)
                        tagPromptAdapter.refreshItemsFromManager()
                        applyQuickFilter()
                    }
                }
            }
        }.show()
    }

    private fun showSetParentCategoryDialog(categoryName: String) {
        val otherCategories = TagManager.categories.map { it.name }.toMutableList()
        otherCategories.remove(categoryName)
        otherCategories.add(0, "(設定しない/オフ)")
        AlertDialog.Builder(this).setTitle("『$categoryName』の親カテゴリーを選択").setItems(otherCategories.toTypedArray()) { _, which ->
            val selected = if (which == 0) null else otherCategories[which]
            TagManager.setParentCategory(this, categoryName, selected)
            tagPromptAdapter.refreshItemsFromManager()
        }.show()
    }

    private fun showBatchTagPicker() {
        val selectedEntries = allImagesAdapter.getSelectedEntries()
        if (selectedEntries.isEmpty()) return
        val uris = ArrayList(selectedEntries.map { it.uri.toString() })
        startActivity(Intent(this, ImageTagEditorActivity::class.java).apply { putStringArrayListExtra("SELECTED_URIS", uris) })
        allImagesAdapter.stopSelectionMode()
    }

    private fun createSettingsRow(titleText: String, subTitleText: String? = null, onClick: () -> Unit): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32); isClickable = true
            val outValue = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
            setBackgroundResource(outValue.resourceId)
            addView(TextView(this@MainActivity).apply { text = titleText; setTextColor(android.graphics.Color.parseColor("#D0BCFF")); textSize = 16f })
            if (subTitleText != null) {
                addView(TextView(this@MainActivity).apply { 
                    if (titleText.contains("取り込む画像")) {
                        tvSaveFolderDisplay = this
                    }
                    if (titleText.contains("サムネイルの画像")) {
                        tvThumbFolderDisplay = this
                    }
                    if (titleText.contains("three.js の省電力")) {
                        tvThreePowerSummary = this
                    }
                    text = subTitleText; setTextColor(Color.GRAY); textSize = 12f 
                })
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createThreeJsSettingsFrame(): View {
        val density = resources.displayMetrics.density
        val strokePx = (1f * density).toInt().coerceAtLeast(1)
        val marginV = (8f * density).toInt()
        val headerPadH = (16f * density).toInt()
        val headerPadTop = (12f * density).toInt()

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, marginV, 0, marginV)
            }
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(Color.parseColor("#13121C"))
                setStroke(strokePx, Color.parseColor("#2E2842"))
            }
            addView(
                TextView(this@MainActivity).apply {
                    text = "three.js の設定"
                    textSize = 11.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(Color.parseColor("#9E92C4"))
                    setPadding(headerPadH, headerPadTop, headerPadH, 0)
                }
            )
            addView(
                createSettingsRow("three.js の管理", "作品のサムネイル一覧・名前とJSONの編集・ファイル追加・Web探索") {
                    startActivity(Intent(this@MainActivity, ThreeJsManagerActivity::class.java))
                }
            )
            addView(
                View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        strokePx
                    )
                    setBackgroundColor(Color.parseColor("#242034"))
                }
            )
            addView(
                createSettingsRow(
                    "three.js の省電力・動作設定",
                    ThreeJsPowerStore.buildSummaryText(this@MainActivity)
                ) {
                    startActivity(Intent(this@MainActivity, ThreeJsPowerSettingsActivity::class.java))
                }
            )
        }
    }

    /** アプリ全体（音楽・壁紙・チャット・日記）のクラウド連携と共通保存先をまとめる総合設定枠 */
    private fun createCloudAndStorageSettingsFrame(): LinearLayout {
        val density = resources.displayMetrics.density
        val marginV = (6 * density).toInt()
        val strokePx = (1 * density).toInt().coerceAtLeast(1)
        val headerPadH = (14 * density).toInt()
        val headerPadTop = (10 * density).toInt()
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(this)
        val folder = MusicLibraryStore.snapshot.value.driveFolders.firstOrNull()
        val driveSummary = if (url.isNotBlank() && token.isNotBlank()) {
            val folderText = folder?.name ?: "フォルダ未選択"
            "連携済み・音楽フォルダ: $folderText"
        } else {
            "未設定（タップして GAS URL・トークン・Drive フォルダを設定）"
        }
        val storageSummary = PersistentStorageResolver.getStatusSummary(this)
        val storageModeLabel = when (storageSummary.mode) {
            StorageLocationMode.AUTO -> "自動検出"
            StorageLocationMode.INTERNAL -> "内部ストレージ"
            StorageLocationMode.SD_CARD -> "SDカード"
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, marginV, 0, marginV)
            }
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(Color.parseColor("#13121C"))
                setStroke(strokePx, Color.parseColor("#2E2842"))
            }
            addView(
                TextView(this@MainActivity).apply {
                    text = "クラウド同期・保存先（アプリ全体共通）"
                    textSize = 11.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(Color.parseColor("#D0BCFF"))
                    setPadding(headerPadH, headerPadTop, headerPadH, 0)
                }
            )
            addView(
                createSettingsRow("☁️ Google Drive 総合連携設定", driveSummary) {
                    AppCloudSyncSettingsDialog.show(this@MainActivity) {
                        refreshAllUI()
                    }
                }
            )
            addView(
                View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        strokePx
                    )
                    setBackgroundColor(Color.parseColor("#242034"))
                }
            )
            addView(
                createSettingsRow(
                    "💾 保存先ストレージ・移住設定（音楽 / イラスト個別）",
                    PersistentStorageResolver.buildShortSummary(this@MainActivity)
                ) {
                    PersistentStorageResolver.showSettingsDialog(this@MainActivity) {
                        refreshAllUI()
                    }
                }
            )
            addView(
                View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        strokePx
                    )
                    setBackgroundColor(Color.parseColor("#242034"))
                }
            )
            addView(
                createSettingsRow(
                    "📦 Google Drive クラウド Vault（一括保存・復元）",
                    "全画像・タグ・チャット・日記・音楽スナップショットの一括保存と復元"
                ) {
                    showDriveBackupMenuDialog()
                }
            )
        }
    }

    private fun setupSettingsLayout() {
        settingsLayout = SettingsHubBuilder.buildRootView(this) { buildSettingsCategories() }
        findViewById<android.widget.FrameLayout>(R.id.nav_host_content).addView(settingsLayout)
        settingsLayout.visibility = View.GONE
    }

    /** 総合設定の全項目を 6 カテゴリ（2列の大きなアイコンカード）へ統合・整理して構築する */
    private fun buildSettingsCategories(): List<SettingsCategorySpec> {
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(this)
        val rootFolder = DriveRootResolver.getRootFolder(this)
        val cloudSubtitle = when {
            url.isBlank() || token.isBlank() -> "未接続"
            rootFolder != null -> "${rootFolder.second} 連携済み"
            else -> "親フォルダ未選択"
        }
        val storageSubtitle = PersistentStorageResolver.buildShortSummary(this)
        val autoBackupCount = BackupManager.getAutoBackupList(this).size

        return listOf(
            SettingsCategorySpec(
                title = "クラウド連携",
                subtitle = cloudSubtitle,
                iconRes = R.drawable.ic_settings_cloud,
                accentColor = SettingsHubBuilder.ACCENT_CLOUD,
                rows = {
                    val (u, t) = MusicLibraryStore.loadDriveSyncConfig(this)
                    val rf = DriveRootResolver.getRootFolder(this)
                    val summary = if (u.isNotBlank() && t.isNotBlank()) {
                        "親フォルダ: ${rf?.second ?: "未選択"}"
                    } else {
                        "GAS URL・トークン・My digital record フォルダを設定"
                    }
                    listOf(
                        SettingsRowSpec("Google Drive 総合設定", summary) {
                            AppCloudSyncSettingsDialog.show(this) {
                                refreshAllUI()
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec(
                            "この端末の設定・マルチ端末分離",
                            DeviceProfileStore.buildShortSummary(this)
                        ) {
                            DeviceProfileStore.showDeviceSettingsDialog(this) {
                                refreshAllUI()
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec(
                            "クラウド Vault 一括保存・復元",
                            "全画像・タグ・AIチャット・日記・音楽スナップショットの保存と復元"
                        ) {
                            showDriveBackupMenuDialog()
                        }
                    )
                }
            ),
            SettingsCategorySpec(
                title = "ストレージ・保存先",
                subtitle = storageSubtitle,
                iconRes = R.drawable.ic_settings_storage,
                accentColor = SettingsHubBuilder.ACCENT_STORAGE,
                rows = {
                    val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                    val currentFolderUri = prefs.getString("gen_save_folder_uri", null)
                    val importFolderName = if (currentFolderUri != null) {
                        DocumentFile.fromTreeUri(this, Uri.parse(currentFolderUri))?.name ?: "設定済み"
                    } else {
                        "未設定（タップして選択）"
                    }
                    listOf(
                        SettingsRowSpec(
                            "音楽 / イラストの保存先と移住",
                            PersistentStorageResolver.buildShortSummary(this)
                        ) {
                            PersistentStorageResolver.showSettingsDialog(this) {
                                refreshAllUI()
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec("取り込み画像の保存先フォルダ", importFolderName) {
                            pickSaveFolderLauncher.launch(null)
                        },
                        SettingsRowSpec(
                            "サムネイルの保存先と容量上限",
                            "端末に残す圧縮サムネイルの保存先（本体 / SD）と上限"
                        ) {
                            showThumbnailStorageDialog()
                        }
                    )
                }
            ),
            SettingsCategorySpec(
                title = "AI・モデル",
                subtitle = "APIキー・プロンプト・ローカルLLM",
                iconRes = R.drawable.ic_settings_ai,
                accentColor = SettingsHubBuilder.ACCENT_AI,
                rows = {
                    listOf(
                        SettingsRowSpec("AI API Key の設定", "Gemini / OpenRouter などの API キー管理") {
                            showApiKeyDialog()
                        },
                        SettingsRowSpec("システムプロンプトの編集", "AI への基本指示をカスタマイズ") {
                            showAiPromptDialog()
                        },
                        SettingsRowSpec("ローカル LLM モデルの管理", "端末内モデルのダウンロード・切替") {
                            startActivity(Intent(this, LocalModelActivity::class.java))
                        },
                        SettingsRowSpec(
                            "エラー時の自動再試行回数",
                            ChatGenerationManager.formatAutoRetriesSummary(this)
                        ) {
                            ChatGenerationManager.showAutoRetryCountDialog(this) {
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        }
                    )
                }
            ),
            SettingsCategorySpec(
                title = "操作・3D表示",
                subtitle = "テーマ・タップ操作・three.js",
                iconRes = R.drawable.ic_settings_controls,
                accentColor = SettingsHubBuilder.ACCENT_CONTROLS,
                rows = {
                    listOf(
                        SettingsRowSpec(
                            "テーマ・UIプリセット",
                            LunarThemeManager.buildActiveThemeSummary(this)
                        ) {
                            LunarThemeManager.showThemePickerDialog(this) {
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec("タップ操作のカスタム設定", "壁紙タップ時のアクションを割り当て") {
                            startActivity(Intent(this, TapSettingsActivity::class.java))
                        },
                        SettingsRowSpec(
                            "three.js の管理",
                            "作品のサムネイル一覧・名前と JSON の編集・ファイル追加・Web 探索"
                        ) {
                            startActivity(Intent(this, ThreeJsManagerActivity::class.java))
                        },
                        SettingsRowSpec(
                            "three.js の省電力・動作設定",
                            ThreeJsPowerStore.buildSummaryText(this)
                        ) {
                            startActivity(Intent(this, ThreeJsPowerSettingsActivity::class.java))
                        },
                        SettingsRowSpec(
                            "バッテリー最適化の除外設定",
                            "バックグラウンド処理の安定動作のため「制限なし」を推奨"
                        ) {
                            requestIgnoreBatteryOptimizations()
                        }
                    )
                }
            ),
            SettingsCategorySpec(
                title = "PC生成連携",
                subtitle = "サーバー接続・タグ復元・ログ",
                iconRes = R.drawable.ic_settings_pc,
                accentColor = SettingsHubBuilder.ACCENT_PC,
                rows = {
                    listOf(
                        SettingsRowSpec("PC 生成エージェントの接続設定", "URL / API キー / 接続テスト") {
                            showServerUrlDialog()
                        },
                        SettingsRowSpec(
                            "PC から画像タグ・迷子タグを一括復元",
                            "PC の生成履歴と端末内画像を照合してタグを自動復元"
                        ) {
                            runPcTagRestore()
                        },
                        SettingsRowSpec("PC 接続の失敗ログ", "原因コードと確認手順を表示・コピー") {
                            AgentConnectionUi.showLog(this)
                        }
                    )
                }
            ),
            SettingsCategorySpec(
                title = "データ整備・復元",
                subtitle = "自動保存 ${autoBackupCount}件・再紐づけ・救出",
                iconRes = R.drawable.ic_settings_data,
                accentColor = SettingsHubBuilder.ACCENT_DATA,
                rows = {
                    val backups = BackupManager.getAutoBackupList(this)
                    listOf(
                        SettingsRowSpec(
                            "自動バックアップから復元",
                            "自動保存された履歴 (${backups.size}件) から過去のデータを復元"
                        ) {
                            showAutoRestoreDialog()
                        },
                        SettingsRowSpec(
                            "画像の再紐づけ（サムネイル修復）",
                            "Download や SD カードから参照切れ画像を一括修復"
                        ) {
                            showImageRelinkDialog()
                        },
                        SettingsRowSpec(
                            "作成日時先頭のファイル名へ整理",
                            "端末内画像を YYYYMMDD_HHmmss_... 形式へ統一"
                        ) {
                            runTimestampRename()
                        },
                        SettingsRowSpec(
                            "迷子のタグを救出する",
                            "画像やプロンプトカードに残っている未登録タグを復旧"
                        ) {
                            val count = TagManager.resurrectHiddenTags(this)
                            if (count > 0) {
                                Toast.makeText(this, "${count}個のタグを復旧しました", Toast.LENGTH_LONG).show()
                                refreshAllUI()
                            } else {
                                Toast.makeText(this, "未登録の迷子タグは見つかりませんでした", Toast.LENGTH_SHORT).show()
                            }
                        },
                        SettingsRowSpec(
                            "属性整合性モニターの設定",
                            "指定したカテゴリーのタグ欠落を警告"
                        ) {
                            showIntegrityMonitorSettings()
                        },
                        SettingsRowSpec(
                            "外部データのインポート (db.json)",
                            "db.json からプロンプトカード・プリセットを移行"
                        ) {
                            AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                                .setTitle("データのインポート")
                                .setMessage("db.json からデータを移行します。現在のプロンプトカード、プリセットは上書きされます。よろしいですか？")
                                .setPositiveButton("実行") { _, _ -> pickDbJsonLauncher.launch("*/*") }
                                .setNegativeButton("キャンセル", null)
                                .show()
                        }
                    )
                }
            )
        )
    }

    private fun showImageRelinkDialog() {
        val options = arrayOf(
            "端末メディアから自動再紐づけ（Download / SDカード一括・推奨）",
            "フォルダを選んで再紐づけ（SD card/picture/Android-toolkits 等）"
        )
        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("画像の再紐づけ（サムネイル修復）")
            .setItems(options) { _, which ->
                if (which == 0) {
                    runRelinkFromMediaStore()
                } else {
                    pickRelinkFolderLauncher.launch(null)
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun runRelinkFromTree(treeUri: Uri) {
        Toast.makeText(this, "フォルダ内をスキャンして再紐づけ中...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val report = ImageRelinkManager.relinkFromTree(this@MainActivity, treeUri)
            showRelinkReport(report)
        }
    }

    private fun runRelinkFromMediaStore() {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES)
        } else {
            arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            relinkMediaPermissionLauncher.launch(missing.toTypedArray())
            return
        }
        executeMediaStoreRelink()
    }

    private fun executeMediaStoreRelink() {
        Toast.makeText(this, "端末メディアから再紐づけ中...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val report = ImageRelinkManager.relinkFromMediaStore(this@MainActivity)
            showRelinkReport(report)
        }
    }

    private fun runPcTagRestore() {
        PcTagRestoreDialog(this) {
            refreshAllUI()
        }.show()
    }

    private enum class RenamePromptMode {
        PROMPT_IF_NEEDED,
        SKIP_PROMPT
    }

    private fun runTimestampRename(mode: RenamePromptMode = RenamePromptMode.PROMPT_IF_NEEDED) {
        Toast.makeText(this, "作成日時の取得とファイル名整理を実行中...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val report = ImageRelinkManager.renameDeviceImagesByTimestamp(this@MainActivity)
            refreshAllUI()

            if (mode == RenamePromptMode.PROMPT_IF_NEEDED &&
                report.needsWritePermissionUris.isNotEmpty() &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            ) {
                val batch = report.needsWritePermissionUris.take(300)
                val pi = android.provider.MediaStore.createWriteRequest(contentResolver, batch)
                mediaRenameWriteRequestLauncher.launch(
                    androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build()
                )
                return@launch
            }

            val msg = buildString {
                appendLine("対象画像: ${report.totalChecked} 枚")
                appendLine("作成日時先頭へリネーム: ${report.renamedFiles} 枚")
                appendLine("すでに日時先頭: ${report.alreadyPrefixed} 枚")
                appendLine("作成日時を新規記録: ${report.timestampsIndexed} 枚")
                if (report.skippedNoTimestamp > 0) {
                    appendLine("作成時期不明のためスキップ: ${report.skippedNoTimestamp} 枚")
                }
                if (report.skippedProtected > 0 || report.needsWritePermissionUris.isNotEmpty()) {
                    val remain = report.skippedProtected + report.needsWritePermissionUris.size
                    append("権限待ち/リネーム不可: $remain 枚")
                }
            }.trim()
            AlertDialog.Builder(this@MainActivity, R.style.Theme_Kennys_dokidoki_wallpaper)
                .setTitle("作成日時ファイル名整理の結果")
                .setMessage(msg)
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun runRecursiveFolderImport(treeUri: Uri) {
        Toast.makeText(this, "サブフォルダを含めて一括取り込み中...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val report = ImageRelinkManager.importFolderRecursive(this@MainActivity, treeUri)
            refreshAllUI()
            val msg = buildString {
                appendLine("検出したメディア: ${report.scannedFiles} 件")
                appendLine("新規追加: ${report.addedCount} 件")
                if (report.relinkedCount > 0) {
                    appendLine("既存参照切れの修復: ${report.relinkedCount} 件")
                }
                appendLine("重複スキップ: ${report.skippedDuplicateCount} 件")
                if (report.rescuedTags > 0) {
                    appendLine("迷子タグ救出: ${report.rescuedTags} 個")
                }
            }.trim()
            AlertDialog.Builder(this@MainActivity, R.style.Theme_Kennys_dokidoki_wallpaper)
                .setTitle("フォルダ一括取り込み結果")
                .setMessage(msg)
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun showRelinkReport(report: ImageRelinkReport) {
        refreshAllUI()
        val msg = buildString {
            appendLine("スキャンしたファイル: ${report.scannedFiles} 件")
            appendLine("画像再紐づけ成功: ${report.relinked} 件")
            appendLine("すでに有効な画像: ${report.alreadyValid} 件")
            if (report.relinkedCardThumbs > 0) {
                appendLine("プロンプトカードサムネ復活: ${report.relinkedCardThumbs} 件")
            }
            if (report.relinkedPresetThumbs > 0) {
                appendLine("プリセットサムネ復活: ${report.relinkedPresetThumbs} 件")
            }
            if (report.croppedCleared > 0) {
                appendLine("無効クロップ参照を修復: ${report.croppedCleared} 件")
            }
            appendLine("残り未紐づけ画像: ${report.stillBroken} 件")
            if (report.rescuedTags > 0) {
                appendLine("迷子タグ救出: ${report.rescuedTags} 個")
            }
        }.trim()

        val builder = AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("再紐づけ結果")
            .setMessage(msg)
            .setPositiveButton("閉じる", null)
        builder.setNeutralButton("別のフォルダも選ぶ") { _, _ ->
            pickRelinkFolderLauncher.launch(null)
        }
        builder.show()
    }

    private fun showDriveBackupMenuDialog() {
        DriveVaultDialog(this) {
            refreshAllUI()
        }.show()
    }

    private fun onVisualCloudSyncClicked() {
        if (VisualCloudDiffSync.isSyncRunning()) {
            openVisualCloudDialog()
            return
        }
        when (visualCloudState) {
            VisualCloudBtnState.IDLE -> startVisualCloudCheck()
            VisualCloudBtnState.SCANNING,
            VisualCloudBtnState.HAS_CHANGES,
            VisualCloudBtnState.UP_TO_DATE -> openVisualCloudDialog()
        }
    }

    private fun startVisualCloudCheck() {
        renderVisualCloudBtn(VisualCloudBtnState.SCANNING)
        lifecycleScope.launch {
            val scan = VisualCloudDiffSync.scanDiffs(this@MainActivity) {}
            if (!scan.errorMessage.isNullOrBlank()) {
                cachedVisualScan = null
                renderVisualCloudBtn(VisualCloudBtnState.IDLE)
                VisualCloudSyncDialog.show(
                    context = this@MainActivity,
                    preloadedScan = scan,
                    onSyncCompleted = {
                        cachedVisualScan = null
                        refreshAllUI()
                        renderVisualCloudBtn(VisualCloudBtnState.UP_TO_DATE)
                    }
                )
                return@launch
            }
            cachedVisualScan = scan
            if (scan.hasAnyDiff) {
                renderVisualCloudBtn(VisualCloudBtnState.HAS_CHANGES, changeCount = scan.items.size)
            } else {
                CloudDirtyTracker.clearAll(this@MainActivity, SyncDomain.VISUAL)
                renderVisualCloudBtn(VisualCloudBtnState.UP_TO_DATE)
            }
        }
    }

    private fun openVisualCloudDialog() {
        VisualCloudSyncDialog.show(
            context = this,
            preloadedScan = cachedVisualScan,
            onSyncCompleted = {
                cachedVisualScan = null
                refreshAllUI()
                val remainingDirty = CloudDirtyTracker.visualCount.value
                if (remainingDirty > 0) {
                    renderVisualCloudBtn(VisualCloudBtnState.HAS_CHANGES, changeCount = remainingDirty)
                } else {
                    renderVisualCloudBtn(VisualCloudBtnState.UP_TO_DATE)
                }
            }
        )
    }

    private fun renderVisualCloudBtn(state: VisualCloudBtnState, changeCount: Int = 0) {
        visualCloudState = state
        when (state) {
            VisualCloudBtnState.IDLE -> {
                pbVisualCloudLoading.visibility = View.GONE
                tvVisualCloudBadge.visibility = View.GONE
                ivVisualCloudIcon.visibility = View.VISIBLE
                ivVisualCloudIcon.setImageResource(R.drawable.ic_music_cloud)
                ivVisualCloudIcon.setColorFilter(Color.parseColor("#FA2D48"))
            }
            VisualCloudBtnState.SCANNING -> {
                ivVisualCloudIcon.visibility = View.GONE
                tvVisualCloudBadge.visibility = View.GONE
                pbVisualCloudLoading.visibility = View.VISIBLE
            }
            VisualCloudBtnState.HAS_CHANGES -> {
                pbVisualCloudLoading.visibility = View.GONE
                ivVisualCloudIcon.visibility = View.GONE
                tvVisualCloudBadge.visibility = View.VISIBLE
                tvVisualCloudBadge.text = changeCount.toString()
                tvVisualCloudBadge.scaleX = 0.7f
                tvVisualCloudBadge.scaleY = 0.7f
                tvVisualCloudBadge.animate().scaleX(1f).scaleY(1f).setDuration(180L).start()
            }
            VisualCloudBtnState.UP_TO_DATE -> {
                pbVisualCloudLoading.visibility = View.GONE
                tvVisualCloudBadge.visibility = View.GONE
                ivVisualCloudIcon.visibility = View.VISIBLE
                ivVisualCloudIcon.setImageResource(R.drawable.ic_md3_check)
                ivVisualCloudIcon.setColorFilter(Color.parseColor("#30D158"))
                ivVisualCloudIcon.scaleX = 0.7f
                ivVisualCloudIcon.scaleY = 0.7f
                ivVisualCloudIcon.animate().scaleX(1f).scaleY(1f).setDuration(180L).start()
            }
        }
    }

    private fun maybePromptDriveVaultSyncOnStartup() {
        DriveVaultDialog.showStartupPromptIfNeeded(this) {
            refreshAllUI()
        }
    }

    private fun showAutoRestoreDialog() {
        val files = BackupManager.getAutoBackupList(this)
        if (files.isEmpty()) {
            Toast.makeText(this, "自動バックアップ履歴が見つからないわ…", Toast.LENGTH_SHORT).show()
            return
        }
        
        val fileNames = files.map { file ->
            val formattedTime = try {
                val name = file.nameWithoutExtension.removePrefix("auto_backup_")
                val date = java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.getDefault()).parse(name)
                java.text.SimpleDateFormat("yyyy/MM/dd HH:mm:ss.SSS", java.util.Locale.getDefault()).format(date!!)
            } catch (e: Exception) {
                file.name
            }
            formattedTime
        }.toTypedArray()
        
        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("過去の状態を選択 (ロールバック)")
            .setItems(fileNames) { _, index ->
                val selectedFile = files[index]
                AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                    .setTitle("ロールバックの確認")
                    .setMessage("選択した日時の状態にタイムトラベルする？\n現在の全てのタグ、画像、プロンプトなどのデータが置き換わるわよ！")
                    .setPositiveButton("タイムトラベルする！") { _, _ ->
                        try {
                            java.io.FileInputStream(selectedFile).use { fis ->
                                if (BackupManager.importBackup(this, fis)) {
                                    TagManager.loadTags(this, forceReload = true)
                                    DataManager.loadData(this, forceReload = true)
                                    PromptCardManager.loadCards(this)
                                    PresetManager.loadPresets(this)
                                    
                                    BackupManager.initializeLastKnownCounts(this)
                                    refreshAllUI()
                                    
                                    Toast.makeText(this, "タイムトラベル成功よ！✨", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(this, "復元に失敗しちゃった…", Toast.LENGTH_LONG).show()
                                }
                            }
                        } catch (e: Exception) {
                            Toast.makeText(this, "エラーよ: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("やめておく", null)
                    .show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    fun refreshAllUI() {
        runOnUiThread {
            tagPromptAdapter.refreshItemsFromManager()
            allImagesAdapter.notifyDataSetChanged()
            imageSetAdapter.notifyDataSetChanged()
            presetAdapter.updateList(PresetManager.presets)
            applyQuickFilter()
        }
    }

    private fun showIntegrityMonitorSettings() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val monitoredCats = prefs.getStringSet("integrity_monitored_categories", emptySet()) ?: emptySet()
        val monitorImageDesc = prefs.getBoolean("integrity_monitor_image_description", false)

        val tagCats = TagManager.categories.map { it.name }
        val allItems = tagCats + listOf("画像個別プロンプト")
        val checkedItems = BooleanArray(allItems.size) { index ->
            if (index < tagCats.size) monitoredCats.contains(tagCats[index])
            else monitorImageDesc
        }

        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("属性整合性モニターの設定")
            .setMultiChoiceItems(allItems.toTypedArray(), checkedItems) { _, which, isChecked ->
                checkedItems[which] = isChecked
            }
            .setPositiveButton("保存") { _, _ ->
                val selectedCats = mutableSetOf<String>()
                var selectedImageDesc = false
                for (i in checkedItems.indices) {
                    if (checkedItems[i]) {
                        if (i < tagCats.size) selectedCats.add(tagCats[i])
                        else selectedImageDesc = true
                    }
                }
                prefs.edit()
                    .putStringSet("integrity_monitored_categories", selectedCats)
                    .putBoolean("integrity_monitor_image_description", selectedImageDesc)
                    .apply()
                Toast.makeText(this, "設定を保存しました。チャット画面で反映されるわよ！", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun runMigration(fileUri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val inputStream = contentResolver.openInputStream(fileUri)
                val jsonString = inputStream?.bufferedReader()?.use { it.readText() } ?: ""
                if (jsonString.isEmpty()) return@launch

                val root = JSONObject(jsonString)
                val idToCatName = mutableMapOf<String, String>()
                val newCards = mutableListOf<PromptCard>()
                val newCatOrder = mutableListOf<String>()
                
                val catsArray = root.getJSONArray("categories")
                for (i in 0 until catsArray.length()) {
                    val catObj = catsArray.getJSONObject(i)
                    val catName = catObj.getString("name")
                    val catId = catObj.getString("id")
                    idToCatName[catId] = catName
                    newCatOrder.add(catName)
                    
                    val promptsArray = catObj.getJSONArray("prompts")
                    for (j in 0 until promptsArray.length()) {
                        val pObj = promptsArray.getJSONObject(j)
                        val card = PromptCard(
                            id = pObj.getString("id"),
                            label = pObj.getString("label"),
                            mainPrompt = pObj.getString("mainPrompt"),
                            negativePrompt = pObj.getString("negativePrompt"),
                            thumbnailUri = null,
                            category = catName
                        )
                        val tagsArray = pObj.optJSONArray("appliedTags")
                        if (tagsArray != null) {
                            for (k in 0 until tagsArray.length()) {
                                card.appliedTags.add(tagsArray.getString(k))
                            }
                        }
                        newCards.add(card)
                    }
                }

                val newPresets = mutableListOf<Preset>()
                val newPresetCatOrder = mutableListOf<String>()
                val presetsArray = root.getJSONArray("presets")
                for (i in 0 until presetsArray.length()) {
                    val pSetObj = presetsArray.getJSONObject(i)
                    val pSetCatName = pSetObj.getString("name")
                    if (!newPresetCatOrder.contains(pSetCatName)) newPresetCatOrder.add(pSetCatName)
                    
                    val promptsInPreset = pSetObj.getJSONArray("prompts")
                    for (j in 0 until promptsInPreset.length()) {
                        val pObj = promptsInPreset.getJSONObject(j)
                        val settings = pObj.getJSONObject("settings")
                        val statesMap = mutableMapOf<String, Int>()
                        val activeStates = pObj.getJSONArray("activePromptStates")
                        for (k in 0 until activeStates.length()) {
                            val state = activeStates.getJSONArray(k)
                            statesMap[state.getString(0)] = state.getInt(1)
                        }

                        val randomCats = mutableSetOf<String>()
                        val catRandomStates = pObj.optJSONObject("categoryRandomizerStates")
                        catRandomStates?.keys()?.forEach { id ->
                            if (catRandomStates.getInt(id) == 2) {
                                idToCatName[id]?.let { randomCats.add(it) }
                            }
                        }

                        newPresets.add(Preset(
                            id = pObj.getString("id"),
                            name = pObj.optString("name", "Preset $j"),
                            category = pSetCatName,
                            activePromptStates = statesMap,
                            width = settings.optInt("resolutionWidth", 720),
                            height = settings.optInt("resolutionHeight", 1280),
                            steps = settings.optInt("steps", 20),
                            batchCount = 1,
                            sampler = settings.optString("sampler_index", "Euler a"),
                            randomEnabledCategories = randomCats
                        ))
                    }
                }

                withContext(Dispatchers.Main) {
                    PromptCardManager.promptCards.clear()
                    PromptCardManager.promptCards.addAll(newCards)
                    PromptCardManager.categoryOrder.clear()
                    PromptCardManager.categoryOrder.addAll(newCatOrder)
                    PromptCardManager.randomEnabledCategories.clear()
                    PromptCardManager.selectionLevels.clear()
                    
                    PresetManager.presets.clear()
                    PresetManager.presets.addAll(newPresets)
                    PresetManager.categoryOrder.clear()
                    PresetManager.categoryOrder.addAll(newPresetCatOrder)

                    PromptCardManager.saveCards(this@MainActivity)
                    PresetManager.savePresets(this@MainActivity)
                    
                    promptCardAdapter.updateList(PromptCardManager.promptCards)
                    presetAdapter.updateList(PresetManager.presets)
                    
                    Toast.makeText(this@MainActivity, "移行が完了しました。", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                Log.e("Migration", "Failed", e)
                withContext(Dispatchers.Main) { Toast.makeText(this@MainActivity, "移行に失敗しました。形式を確認してください。", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun updateSaveFolderDisplay() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        
        val currentFolderUri = prefs.getString("gen_save_folder_uri", null)
        tvSaveFolderDisplay?.text = if (currentFolderUri != null) {
            DocumentFile.fromTreeUri(this, Uri.parse(currentFolderUri))?.name ?: "設定済み"
        } else {
            "未設定 (タップして選択)"
        }

        val currentThumbFolderUri = prefs.getString("gen_thumbnail_save_folder_uri", null)
        tvThumbFolderDisplay?.text = if (currentThumbFolderUri != null) {
            DocumentFile.fromTreeUri(this, Uri.parse(currentThumbFolderUri))?.name ?: "設定済み"
        } else {
            "未設定 (タップして選択)"
        }
    }

    private fun showServerUrlDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
        }
        val urlInput = EditText(this).apply {
            setText(prefs.getString("remote_server_url", "") ?: "")
            hint = "PC画面の ANDROID APP URL を入力"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val altInput = EditText(this).apply {
            setText(prefs.getString("remote_server_url_alts", "") ?: "")
            hint = "例: http://100.x.x.x:3001"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val keyInput = EditText(this).apply {
            setText(prefs.getString("generation_agent_api_key", "") ?: "")
            hint = "APIキー（config.jsonで設定した場合のみ）"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        container.addView(TextView(this).apply { text = "主URL（LANの 192.168...）"; setTextColor(Color.LTGRAY) })
        container.addView(urlInput)
        container.addView(TextView(this).apply { text = "予備URL（黒い画面の Alternative / Tailscale 100.x）"; setTextColor(Color.LTGRAY) })
        container.addView(altInput)
        container.addView(TextView(this).apply { text = "APIキー（任意）"; setTextColor(Color.LTGRAY) })
        container.addView(keyInput)
        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("PC生成エージェント接続設定")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                saveAgentConnection(prefs, urlInput.text.toString(), altInput.text.toString(), keyInput.text.toString())
                Toast.makeText(this, "PC生成エージェントの接続設定を保存しました。", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("接続テスト") { _, _ ->
                saveAgentConnection(prefs, urlInput.text.toString(), altInput.text.toString(), keyInput.text.toString())
                lifecycleScope.launch {
                    val diagnosis = GenerationAgentClient.probe(this@MainActivity)
                    AgentConnectionUi.showDiagnosis(
                        this@MainActivity,
                        diagnosis,
                        if (diagnosis.code == AgentConnectionClassifier.OK) "接続テスト成功" else "接続テスト失敗"
                    )
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun saveAgentConnection(prefs: SharedPreferences, rawUrl: String, rawAlt: String, rawKey: String) {
        var url = rawUrl.trim()
        if (url.isNotEmpty() && !url.startsWith("http")) url = "http://$url"
        var alt = rawAlt.trim()
        if (alt.isNotEmpty() && !alt.startsWith("http")) alt = "http://$alt"
        prefs.edit()
            .putString("remote_server_url", url.removeSuffix("/"))
            .putString("remote_server_url_alts", alt.removeSuffix("/"))
            .putString("generation_agent_api_key", rawKey.trim())
            .apply()
    }

    private fun showThumbnailStorageDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val currentLocation = ThumbnailStoragePolicy.locationOf(
            prefs.getString(ThumbnailStoragePolicy.PREF_LOCATION, null)
        )
        val currentCapacity = ThumbnailStoragePolicy.capacityBytes(
            prefs.getLong(ThumbnailStoragePolicy.PREF_CAPACITY_BYTES, 0L)
        )
        val sd = ThumbnailLocalCache.sdCardDir(this)
        var chosenLocation = currentLocation
        var chosenCapacity = currentCapacity

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
        }

        container.addView(TextView(this).apply { text = "圧縮サムネイルの保存先"; setTextColor(Color.LTGRAY) })
        // M3 のラジオで統一。排他は RadioGroup に任せ、ボタン単位のリスナーは持たせない。
        val internalButton = com.google.android.material.radiobutton.MaterialRadioButton(this).apply {
            id = View.generateViewId()
            text = "本体ストレージ（アプリ内）"
        }
        val sdButton = com.google.android.material.radiobutton.MaterialRadioButton(this).apply {
            id = View.generateViewId()
            text = if (sd != null) "SDカード（${sd.absolutePath}）" else "SDカード（見つかりません）"
            isEnabled = sd != null
        }
        val locationGroup = RadioGroup(this)
        locationGroup.addView(internalButton)
        locationGroup.addView(sdButton)
        locationGroup.setOnCheckedChangeListener { _, checkedId ->
            chosenLocation = if (checkedId == sdButton.id) {
                ThumbnailStoragePolicy.Location.SD_CARD
            } else {
                ThumbnailStoragePolicy.Location.INTERNAL
            }
        }
        locationGroup.check(
            if (currentLocation == ThumbnailStoragePolicy.Location.SD_CARD) sdButton.id else internalButton.id
        )
        container.addView(locationGroup)

        container.addView(
            TextView(this).apply {
                text = "容量上限（超えたら古いサムネイルから削除）"
                setTextColor(Color.LTGRAY)
            }
        )
        val capacityGroup = RadioGroup(this)
        val capacityIds = mutableMapOf<Int, Long>()
        ThumbnailStoragePolicy.CAPACITY_CHOICES.forEach { bytes ->
            val button = com.google.android.material.radiobutton.MaterialRadioButton(this).apply {
                text = ThumbnailStoragePolicy.label(bytes)
            }
            capacityIds[button.id] = bytes
            capacityGroup.addView(button)
        }
        capacityGroup.setOnCheckedChangeListener { _, checkedId ->
            capacityIds[checkedId]?.let { chosenCapacity = it }
        }
        capacityIds.entries.firstOrNull { it.value == currentCapacity }
            ?.let { capacityGroup.check(it.key) }
        container.addView(capacityGroup)

        val usageView = TextView(this).apply { setTextColor(Color.GRAY); textSize = 12f }
        container.addView(usageView)
        lifecycleScope.launch(Dispatchers.IO) {
            val (bytes, count) = ThumbnailLocalCache.usage(applicationContext)
            val total = ThumbnailLocalCache.totalSavedBytes(applicationContext)
            withContext(Dispatchers.Main) {
                usageView.text =
                    "現在の使用量: %s（%d件）\n累計保存量: %s（削除しても減らない）".format(
                        ThumbnailStoragePolicy.usageLabel(bytes),
                        count,
                        ThumbnailStoragePolicy.usageLabel(total)
                    )
            }
        }

        container.addView(
            MaterialButton(this).apply {
                text = "保存フォルダの中身を見る"
                setOnClickListener {
                    startActivity(Intent(this@MainActivity, ThumbnailFolderActivity::class.java))
                }
            }
        )

        val dialog = AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("サムネイルの保存先と容量")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                prefs.edit()
                    .putString(ThumbnailStoragePolicy.PREF_LOCATION, chosenLocation.name)
                    .putLong(ThumbnailStoragePolicy.PREF_CAPACITY_BYTES, chosenCapacity)
                    .apply()
                lifecycleScope.launch(Dispatchers.IO) {
                    ThumbnailLocalCache.relocate(applicationContext)
                    ThumbnailLocalCache.prune(applicationContext)
                }
                val where = if (chosenLocation == ThumbnailStoragePolicy.Location.SD_CARD) {
                    "SDカード"
                } else {
                    "本体ストレージ"
                }
                Toast.makeText(
                    this,
                    "サムネイルの保存先を${where}・上限を${ThumbnailStoragePolicy.label(chosenCapacity)}にしたわ。",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("キャンセル", null)
            .setNeutralButton("サムネイルを削除", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                confirmThumbnailWipe(dialog)
            }
        }
        dialog.show()
    }

    private fun confirmThumbnailWipe(storageDialog: AlertDialog) {
        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("サムネイルを削除")
            .setMessage(
                "端末に保存した全サムネイル（カード・プリセット・閲覧キャッシュ）を削除する。\n\n" +
                    "削除後は表示時や次回起動時にPCから自動で取り直してまた保存する。\n" +
                    "PCに元データが無いサムネイルは戻らない。本当に削除するか？"
            )
            .setPositiveButton("削除する") { _, _ ->
                storageDialog.dismiss()
                lifecycleScope.launch(Dispatchers.IO) {
                    val deleted = ThumbnailLocalCache.wipeAll(applicationContext)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@MainActivity,
                            "サムネイル ${deleted}件を削除した。",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showApiKeyDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val input = EditText(this).apply { setText(prefs.getString("xai_api_key", "") ?: ""); hint = "xai- から始まるAPI Key"; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper).setTitle("API Keyの設定").setView(input).setPositiveButton("保存") { _, _ ->
            prefs.edit().putString("xai_api_key", input.text.toString().trim()).apply()
            Toast.makeText(this, "API Keyを保存しました。", Toast.LENGTH_SHORT).show()
        }.setNegativeButton("キャンセル", null).show()
    }

    private fun showAiPromptDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val defaultSystemPrompt = """
            あなたはAIキャラクターチャットのコンテキスト設計におけるスペシャリストです。
            このアプリは、複数の独立した『タグ』をパズルのように組み合わせることで一人のキャラクターを完成させる『非破壊적・プロシージャル・コンテキスト・システム』を採用しています。

            あなたの任務は、指定されたタグの要素を, 以下の制約を遵守しながらAIチャット内に正しく、かつ奥深く『召喚』するための指示書（プロンプト）を書き出すことです。

            【厳守すべき設計指針】
            1. **文字数と簡潔さ**: 300文字から500文字以内で簡潔に記述してください。ただし、その要素が正しく, かつ奥深くチャットの中に反映されるような密度の高い内容にしてください。
            2. **独立性の原則（カプセル化）**: 指定されたタグの 担当領域のみを記述してください。他の領域に干渉することは厳禁です。
            3. **肉体美と官能性の描写**: 身体部位や容姿に関する入力の場合、その質感、形状、魅力を官能적かつ詩的な語彙で描写し、キャラクター設定として汎用性の高い濃厚な内容にしてください。
            4. **直接的な召喚**: AIキャラクターがその設定を深く自己に刻み込み、なりきるための『純粋な設定文』のみを出力してください。挨拶や解説は一切不要です。
            5. **キャラの セリフへの影響防止**: キャラのセリフに直接的な影響を与えないため、例文（セリフ例）は作らないようにしてください。

            【出力例】
            ターゲットタグ: 「ドヤ顔」
            出力例:
            キャラクターは現在の状況と、今自分が身につけている格好に対して、絶対的な自信と強い満足感を抱いています。常に胸を張り、得意げで鼻高々な「ドヤ顔」を浮かべて会話をします。自分の魅力や、今のシチュエーションがいかに自分に有利で似合っているかを隠すことなく全面的にアピールします。会話の端々に「自分のすごさを分かってほしい」「褒められたい」という優越感や自己肯定感の高さがにじみ出ます。
        """.trimIndent()

        fun getProfiles(): MutableList<JSONObject> {
            val json = prefs.getString("ai_system_prompt_profiles", null)
            if (json == null) {
                val old = prefs.getString("ai_system_prompt", null)
                val initial = JSONObject().apply { 
                    put("name", "メイン")
                    put("content", old ?: defaultSystemPrompt) 
                }
                return mutableListOf(initial)
            }
            val arr = JSONArray(json)
            val list = mutableListOf<JSONObject>()
            for (i in 0 until arr.length()) list.add(arr.getJSONObject(i))
            return list
        }

        fun saveProfiles(list: List<JSONObject>) {
            val arr = JSONArray()
            list.forEach { arr.put(it) }
            prefs.edit().putString("ai_system_prompt_profiles", arr.toString()).apply()
        }

        val profiles = getProfiles()
        val names = profiles.map { it.getString("name") }.toTypedArray()

        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("AI指示プロファイル管理")
            .setItems(names) { _, which ->
                val profile = profiles[which]
                val editView = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(64, 32, 64, 32)
                    val etName = EditText(context).apply { 
                        setText(profile.getString("name"))
                        setTextColor(Color.WHITE)
                        hint = "プロファイル名"
                    }
                    val etContent = EditText(context).apply {
                        setText(profile.getString("content"))
                        setLines(12)
                        setTextColor(Color.WHITE)
                        gravity = android.view.Gravity.TOP
                        isSingleLine = false
                        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    }
                    addView(TextView(context).apply { text = "プロファイル名"; setTextColor(Color.GRAY) })
                    addView(etName)
                    addView(TextView(context).apply { text = "システムプロンプト内容"; setTextColor(Color.GRAY); setPadding(0, 32, 0, 0) })
                    addView(etContent)
                    tag = arrayOf(etName, etContent)
                }

                AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                    .setTitle("指示内容の編集")
                    .setView(editView)
                    .setPositiveButton("保存") { _, _ ->
                        val (en, ec) = editView.tag as Array<EditText>
                        profile.put("name", en.text.toString().trim())
                        profile.put("content", ec.text.toString().trim())
                        saveProfiles(profiles)
                        Toast.makeText(this, "保存したわよ！", Toast.LENGTH_SHORT).show()
                    }
                    .setNeutralButton("削除") { _, _ ->
                        if (profiles.size > 1) {
                            profiles.removeAt(which)
                            saveProfiles(profiles)
                            showAiPromptDialog()
                        } else {
                            Toast.makeText(this, "最後の1つは消せないわ！", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton("戻る") { _, _ -> showAiPromptDialog() }
                    .show()
            }
            .setPositiveButton("新規作成") { _, _ ->
                val addView = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(64, 32, 64, 32)
                    val etName = EditText(context).apply { hint = "例: 人物設定用"; setTextColor(Color.WHITE) }
                    val etContent = EditText(context).apply { 
                        setText(defaultSystemPrompt)
                        setLines(10); setTextColor(Color.WHITE)
                        gravity = android.view.Gravity.TOP; isSingleLine = false
                        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    }
                    addView(etName); addView(etContent)
                    tag = arrayOf(etName, etContent)
                }
                AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                    .setTitle("プロファイルの追加")
                    .setView(addView)
                    .setPositiveButton("追加") { _, _ ->
                        val (en, ec) = addView.tag as Array<EditText>
                        val newProfile = JSONObject().apply {
                            put("name", en.text.toString().trim().ifEmpty { "無題" })
                            put("content", ec.text.toString().trim())
                        }
                        profiles.add(newProfile)
                        saveProfiles(profiles)
                        showAiPromptDialog()
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun showQuickSortDialog() {
        val targets = mutableListOf<String>()
        targets.add("--- ジャンル ---"); TagManager.categories.forEach { targets.add("[ジャンル] ${it.name}") }
        targets.add("--- 個別タグ ---"); DataManager.allImages.flatMap { it.tags }.distinct().sorted().forEach { targets.add(it) }
        var selectedHasIdx = if (currentFilterHas) 0 else 1
        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 32, 48, 32)
            addView(TextView(this@MainActivity).apply { text = "ソート条件を選んでね"; setTextColor(Color.WHITE); setPadding(0, 0, 0, 24) })
            val btnTarget = Button(this@MainActivity).apply {
                text = currentFilterTarget ?: "ターゲットを選択..."; setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity).setTitle("ターゲットを選択").setItems(targets.toTypedArray()) { _, which ->
                        if (!targets[which].startsWith("---")) text = targets[which]
                    }.show()
                }
            }
            addView(btnTarget)
            addView(TextView(this@MainActivity).apply { text = "を"; setTextColor(Color.WHITE); gravity = android.view.Gravity.CENTER; setPadding(0, 16, 0, 16) })
            val conditionOptions = arrayOf("持っている", "持っていない")
            val btnCondition = Button(this@MainActivity).apply {
                text = conditionOptions[selectedHasIdx]; setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity).setTitle("条件を選択").setItems(conditionOptions) { _, which ->
                        selectedHasIdx = which; text = conditionOptions[which]
                    }.show()
                }
            }
            addView(btnCondition)
            addView(TextView(this@MainActivity).apply { text = "画像でソート"; setTextColor(Color.WHITE); gravity = android.view.Gravity.CENTER; setPadding(0, 16, 0, 0) })
        }
        AlertDialog.Builder(this).setView(dialogView).setPositiveButton("適用") { _, _ ->
            val targetText = (dialogView.getChildAt(1) as Button).text.toString()
            if (targetText != "ターゲットを選択...") { currentFilterTarget = targetText; currentFilterHas = selectedHasIdx == 0; applyQuickFilter() }
        }.setNeutralButton("フィルタ解除") { _, _ -> currentFilterTarget = null; applyQuickFilter() }.setNegativeButton("キャンセル", null).show()
    }

    private fun applyQuickFilter() {
        val target = currentFilterTarget
        val btnQuickSort = findViewById<Button>(R.id.btn_quick_sort)
        val home = DataManager.getActiveWallpaperImage(this, forChat = false)
        val chat = DataManager.getActiveWallpaperImage(this, forChat = true)
        if (target == null) {
            val sortedList = if (isSortAscending) DataManager.allImages.toList() else DataManager.allImages.reversed()
            val pinned = ImageListOrdering.pinToFront(sortedList, listOf(home, chat)) { it.uri.toString() }
            allImagesAdapter.updateList(pinned)
            btnQuickSort.text = "クイックソート"
            btnQuickSort.setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
            tvFilterCount.text = "${pinned.size} 枚"
            updateActiveImageHighlight()
            return
        }
        btnQuickSort.text = "フィルタ中: $target"
        btnQuickSort.setTextColor(android.graphics.Color.parseColor("#FFCC00"))
        val filteredList = if (target.startsWith("[ジャンル] ")) {
            val categoryTags = TagManager.categories.find { it.name == target.substringAfter("[ジャンル] ") }?.tags?.toSet() ?: emptySet()
            DataManager.allImages.filter { entry -> (entry.tags.any { it in categoryTags }) == currentFilterHas }
        } else {
            DataManager.allImages.filter { entry -> entry.tags.contains(target) == currentFilterHas }
        }
        val finalOrderedList = if (isSortAscending) filteredList else filteredList.reversed()
        val pinned = ImageListOrdering.pinToFront(finalOrderedList, listOf(home, chat)) { it.uri.toString() }
        allImagesAdapter.updateList(pinned)
        tvFilterCount.text = "${pinned.size} 枚"
        updateActiveImageHighlight()
    }

    companion object {
        const val EXTRA_SECTION_ID = "MAIN_SECTION_ID"

        private val VISUAL_SECTION_IDS = setOf(
            R.id.nav_all_images,
            R.id.nav_sets,
            R.id.nav_tag_prompts,
            R.id.nav_builder
        )
    }
}

/** TextWatcher の空実装。afterTextChanged だけ使う箇所のため。 */
private abstract class SimpleTextWatcher : TextWatcher {
    override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {}
}
