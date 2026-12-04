package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class ImageTagEditorActivity : AppCompatActivity() {

    private var imageEntry: ImageEntry? = null
    private var imageSet: ImageSet? = null
    private var selectedUris: ArrayList<String>? = null
    
    private lateinit var btnDirectDescription: Button
    private val selectedTags = mutableSetOf<String>()
    private val initialEffectiveTags = mutableSetOf<String>()
    
    private val coroutineScope = CoroutineScope(Dispatchers.Main + Job())
    
    private var isImageMode = true
    private var isNewSetMode = false
    private var isBatchMode = false
    private var isGeneratedDraft = false
    private var currentSourceKind = WallpaperSourceKind.IMAGES
    private var selectedDateFromMs: Long? = null
    private var selectedDateToMs: Long? = null

    private companion object {
        const val LOCKED_SECTION_ALPHA = 0.36f
        const val ACTIVE_SECTION_ALPHA = 1.0f
        const val THREE_BTN_CORNER_DP = 14
        const val THREE_BTN_STROKE_DP = 2
        const val THREE_BTN_ICON_DP = 22
        const val THREE_BTN_ICON_GAP_DP = 10
        const val THREE_BTN_PAD_H_DP = 14
        const val THREE_BTN_PAD_V_DP = 11
        const val THREE_BTN_MARGIN_V_DP = 6
        const val THREE_BTN_TEXT_SP = 13f
        const val THREE_ON_BG_HEX = "#223C40"
        const val THREE_ON_STROKE_HEX = "#A6F0E4"
        const val THREE_OFF_BG_HEX = "#25232A"
        const val THREE_OFF_STROKE_HEX = "#D0BCFF"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_image_tag_editor)

        val uriString = intent.getStringExtra("IMAGE_URI")
        val setName = intent.getStringExtra("SET_NAME")
        selectedUris = intent.getStringArrayListExtra("SELECTED_URIS")
        isNewSetMode = intent.getBooleanExtra("CREATE_NEW_SET", false)
        
        DataManager.loadData(this)
        TagManager.loadTags(this)

        if (selectedUris != null) {
            isBatchMode = true
            isImageMode = true
            
            val allSelectedEntries = DataManager.allImages.filter { 
                selectedUris!!.contains(it.uri.toString()) 
            }
            
            if (allSelectedEntries.isNotEmpty()) {
                imageEntry = allSelectedEntries[0]
                
                val common = TagManager.getEffectiveTags(allSelectedEntries[0].tags).toMutableSet()
                for (i in 1 until allSelectedEntries.size) {
                    common.retainAll(TagManager.getEffectiveTags(allSelectedEntries[i].tags))
                }
                selectedTags.addAll(common)
                initialEffectiveTags.addAll(common)
            }
        } else if (uriString != null) {
            isImageMode = true
            val uri = Uri.parse(uriString)
            val thumbnail = intent.getStringExtra("THUMBNAIL_URI")?.let(Uri::parse)
            imageEntry = DataManager.allImages.find { it.uri.toString() == uri.toString() }
            if (imageEntry == null) {
                isGeneratedDraft = true
                imageEntry = GeneratedImageDraftStore.entryFor(this, uri, thumbnail)
            }
            val effective = TagManager.getEffectiveTags(imageEntry!!.tags)
            selectedTags.addAll(effective)
            initialEffectiveTags.addAll(effective)
        } else if (setName != null) {
            isImageMode = false
            imageSet = DataManager.imageSetList.find { it.name == setName }
            if (imageSet == null) {
                Toast.makeText(this, "セットが見つかりません。", Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            currentSourceKind = imageSet!!.sourceKind
            selectedDateFromMs = imageSet!!.dateFromMs
            selectedDateToMs = imageSet!!.dateToMs
            selectedTags.addAll(imageSet!!.targetTags)
        } else if (isNewSetMode) {
            isImageMode = false
            imageSet = ImageSet("")
            currentSourceKind = WallpaperSourceKind.IMAGES
            selectedDateFromMs = null
            selectedDateToMs = null
        } else {
            finish()
            return
        }

        setupUI()
    }

    private fun setupUI() {
        val tvTitle = findViewById<TextView>(R.id.tv_title)
        val ivPreview = findViewById<ImageView>(R.id.iv_editor_preview)
        val rvTags = findViewById<RecyclerView>(R.id.rv_tag_picker)
        val btnAddTag = findViewById<Button>(R.id.btn_add_new_tag)
        val btnSave = findViewById<Button>(R.id.btn_save)
        val btnCancel = findViewById<Button>(R.id.btn_cancel)
        btnDirectDescription = findViewById(R.id.btn_direct_description)
        val headerContainer = findViewById<LinearLayout>(R.id.header_container)

        var nameInput: EditText? = null
        var radioGroup: RadioGroup? = null
        var cbActive: CheckBox? = null
        var usageRadioGroup: RadioGroup? = null
        var threeJsButton: AppCompatButton? = null
        var musicButton: AppCompatButton? = null

        if (isImageMode) {
            if (isBatchMode) {
                tvTitle.text = "一括属性編集 (${selectedUris?.size}枚)"
                findViewById<TextView>(R.id.tv_image_info).text = "共通属性を編集（自動付与分も含む）"
                btnDirectDescription.visibility = View.GONE
            } else {
                tvTitle.text = "画像属性の編集"
            }
            
            if (imageEntry != null) {
                val previewUri = imageEntry!!.thumbnailUri ?: imageEntry!!.uri
                Glide.with(this)
                    .load(previewUri)
                    .diskCacheStrategy(ImageStoragePolicy.glideDiskCache(previewUri, DiskCacheStrategy.ALL))
                    .centerCrop()
                    .into(ivPreview)
            }
        } else {
            tvTitle.text = if (isNewSetMode) "新しいイメージセットを作成" else "イメージセットの編集"
            findViewById<View>(R.id.card_image_preview).visibility = View.GONE
            findViewById<View>(R.id.image_info_layout).visibility = View.GONE
            btnDirectDescription.visibility = View.GONE
            
            val isAutoNamed = imageSet!!.isAutoGenerated || imageSet!!.name.isEmpty()

            nameInput = EditText(this).apply {
                hint = "セット名を入力...（空欄なら自動生成）"
                setText(if (isAutoNamed) "" else imageSet!!.name)
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
                id = View.generateViewId()
            }
            headerContainer.addView(nameInput)

            cbActive = CheckBox(this).apply {
                text = "このセットをアクティブにする"
                setTextColor(Color.WHITE)
                isChecked = imageSet?.isActive ?: true
                setPadding(0, 16, 0, 8)
            }
            headerContainer.addView(cbActive)

            threeJsButton = createThreeJsButton()
            headerContainer.addView(threeJsButton)

            musicButton = createThreeJsButton()
            headerContainer.addView(musicButton)

            radioGroup = RadioGroup(this).apply {
                orientation = RadioGroup.VERTICAL
                setPadding(0, 8, 0, 16)
                id = View.generateViewId()
            }
            val rbAny = RadioButton(this).apply {
                text = "いずれかのタグが一致 (OR検索)"
                setTextColor(Color.WHITE)
                id = View.generateViewId()
            }
            val rbAll = RadioButton(this).apply {
                text = "すべてのタグが一致 (AND検索)"
                setTextColor(Color.WHITE)
                id = View.generateViewId()
            }
            radioGroup.addView(rbAny)
            radioGroup.addView(rbAll)
            if (imageSet!!.matchMode == MatchMode.ALL) rbAll.isChecked = true else rbAny.isChecked = true
            headerContainer.addView(radioGroup)

            val tvUsageLabel = TextView(this).apply {
                text = "適用対象の属性"
                setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                textSize = 14f
                setPadding(0, 16, 0, 8)
            }
            headerContainer.addView(tvUsageLabel)

            usageRadioGroup = RadioGroup(this).apply {
                orientation = RadioGroup.VERTICAL
                setPadding(0, 8, 0, 16)
                id = View.generateViewId()
            }
            val rbBoth = RadioButton(this).apply {
                text = "両方 (ホームスクリーン & キャラチャット)"
                setTextColor(Color.WHITE)
                id = View.generateViewId()
            }
            val rbHomescreen = RadioButton(this).apply {
                text = "ホームスクリーン専用"
                setTextColor(Color.WHITE)
                id = View.generateViewId()
            }
            val rbChat = RadioButton(this).apply {
                text = "キャラチャット専用"
                setTextColor(Color.WHITE)
                id = View.generateViewId()
            }
            usageRadioGroup!!.addView(rbBoth)
            usageRadioGroup!!.addView(rbHomescreen)
            usageRadioGroup!!.addView(rbChat)

            when (imageSet!!.usage) {
                ImageSetUsage.BOTH -> rbBoth.isChecked = true
                ImageSetUsage.HOMESCREEN -> rbHomescreen.isChecked = true
                ImageSetUsage.CHAT -> rbChat.isChecked = true
            }
            headerContainer.addView(usageRadioGroup)
            headerContainer.addView(createDateRangeRow())

            radioGroup.setOnCheckedChangeListener { _, _ ->
                updateAutoName(nameInput, radioGroup)
            }
            
            updateAutoName(nameInput, radioGroup)
        }

        btnDirectDescription.setOnClickListener {
            imageEntry?.let { showDirectDescriptionDialog(it) }
        }

        val pickerAdapter = CategorizedTagPickerAdapter(selectedTags) { _, _ ->
            if (!isImageMode) {
                updateAutoName(nameInput, radioGroup)
            }
        }

        val layoutManager = GridLayoutManager(this, 3)
        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return if (pickerAdapter.getItemViewType(position) == 0) 3 else 1
            }
        }
        rvTags.layoutManager = layoutManager
        rvTags.adapter = pickerAdapter
        pickerAdapter.refreshItems(this)

        if (!isImageMode) {
            threeJsButton?.setOnClickListener {
                currentSourceKind = ThreeJsPolicy.toggledKind(currentSourceKind)
                applySourceKindUi(threeJsButton, musicButton, radioGroup, nameInput, rvTags, pickerAdapter)
            }
            musicButton?.setOnClickListener {
                currentSourceKind = ThreeJsPolicy.toggledMusicKind(currentSourceKind)
                applySourceKindUi(threeJsButton, musicButton, radioGroup, nameInput, rvTags, pickerAdapter)
            }
            applySourceKindUi(threeJsButton, musicButton, radioGroup, nameInput, rvTags, pickerAdapter)
        }

        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            0
        ) {
            override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                return if (pickerAdapter.isDraggable(viewHolder.adapterPosition)) {
                    makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0)
                } else {
                    makeMovementFlags(0, 0)
                }
            }
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                return pickerAdapter.moveItem(viewHolder.adapterPosition, target.adapterPosition, this@ImageTagEditorActivity)
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                pickerAdapter.syncTagsToManager(this@ImageTagEditorActivity)
            }
        })
        touchHelper.attachToRecyclerView(rvTags)

        btnAddTag.setOnClickListener {
            val input = EditText(this).apply {
                hint = "新しいタグを入力..."
                setTextColor(Color.WHITE)
            }
            AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                .setTitle("新しいタグを作成")
                .setView(input)
                .setPositiveButton("作成") { _, _ ->
                    val newTag = input.text.toString().trim()
                    if (newTag.isNotEmpty()) {
                        TagManager.addTag(this@ImageTagEditorActivity, newTag)
                        pickerAdapter.refreshItems(this)
                        Toast.makeText(this, "「$newTag」を追加しました。", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }

        btnSave.setOnClickListener {
            if (isBatchMode) {
                val urisToEdit = selectedUris ?: emptyList<String>()
                val tagsToAdd = selectedTags - initialEffectiveTags
                val tagsToRemove = initialEffectiveTags - selectedTags

                urisToEdit.forEach { uriStr ->
                    val entry = DataManager.findImageByUri(uriStr) ?: return@forEach
                    TagManager.autoRegisterUniformImpliedTags(this, entry.tags, tagsToAdd)

                    val currentEffective = TagManager.getEffectiveTags(entry.tags).toMutableSet()
                    currentEffective.addAll(tagsToAdd)
                    currentEffective.removeAll(tagsToRemove)

                    val minimized = TagManager.minimizeTags(currentEffective)
                    entry.tags.clear()
                    entry.tags.addAll(minimized)
                }
                if (!DataManager.saveData(this)) {
                    Toast.makeText(this, "保存できなかったわ。もう一度試してみて。", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
            } else if (isImageMode) {
                val liveEntry = DataManager.findImageByUri(imageEntry?.uri?.toString()) ?: imageEntry
                if (liveEntry == null) {
                    Toast.makeText(this, "画像データが見つからないから保存できなかったわ。", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val tagsToAdd = selectedTags - initialEffectiveTags
                TagManager.autoRegisterUniformImpliedTags(this, liveEntry.tags, tagsToAdd)

                val minimized = TagManager.minimizeTags(selectedTags)
                liveEntry.tags.clear()
                liveEntry.tags.addAll(minimized)
                imageEntry = liveEntry
                val saved = if (isGeneratedDraft || DataManager.findImageByUri(liveEntry.uri.toString()) == null) {
                    GeneratedImageDraftStore.save(this, liveEntry.uri, liveEntry)
                    true
                } else {
                    DataManager.saveData(this)
                }
                if (!saved) {
                    Toast.makeText(this, "保存できなかったわ。もう一度試してみて。", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
            } else {
                val oldName = intent.getStringExtra("SET_NAME") ?: ""
                var newName = nameInput?.text?.toString()?.trim() ?: ""
                val isAutoGeneratedNow = newName.isEmpty()

                if (isAutoGeneratedNow) {
                    newName = when (currentSourceKind) {
                        WallpaperSourceKind.THREE_JS -> ThreeJsPolicy.suggestAutoSetName(
                            DataManager.imageSetList.map { it.name }.toSet(),
                            oldName.ifEmpty { null }
                        )
                        WallpaperSourceKind.MUSIC -> ThreeJsPolicy.suggestMusicSetName(
                            DataManager.imageSetList.map { it.name }.toSet(),
                            oldName.ifEmpty { null }
                        )
                        WallpaperSourceKind.IMAGES -> generateAutoName(radioGroup)
                    }
                }

                if (newName.isEmpty()) {
                    Toast.makeText(this, "セット名を入力するか、タグを一つ以上選んでね！", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                val currentMatchMode = if (radioGroup?.checkedRadioButtonId == radioGroup?.getChildAt(1)?.id) MatchMode.ALL else MatchMode.ANY

                val selectedUsage = when (usageRadioGroup?.checkedRadioButtonId) {
                    usageRadioGroup?.getChildAt(1)?.id -> ImageSetUsage.HOMESCREEN
                    usageRadioGroup?.getChildAt(2)?.id -> ImageSetUsage.CHAT
                    else -> ImageSetUsage.BOTH
                }

                if (currentSourceKind == WallpaperSourceKind.IMAGES) {
                    val tempSet = ImageSet(
                        name = newName,
                        matchMode = currentMatchMode,
                        usage = selectedUsage,
                        dateFromMs = selectedDateFromMs,
                        dateToMs = selectedDateToMs
                    ).apply {
                        targetTags.addAll(selectedTags)
                    }
                    val matchedImages = tempSet.filterImages(DataManager.allImages)
                    if (matchedImages.isEmpty()) {
                        Toast.makeText(this, "警告: この条件だと画像が0枚になります。タグや期間を見直してください。", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                }

                if ((isNewSetMode || oldName != newName) && DataManager.imageSetList.any { it.name == newName }) {
                    Toast.makeText(this, "「$newName」はもうあるみたいよ。別の名前にしてみて！", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                imageSet!!.name = newName
                imageSet!!.matchMode = currentMatchMode
                imageSet!!.targetTags.clear()
                if (currentSourceKind == WallpaperSourceKind.IMAGES) {
                    imageSet!!.targetTags.addAll(selectedTags)
                }
                imageSet!!.isAutoGenerated = isAutoGeneratedNow
                imageSet!!.isActive = cbActive?.isChecked ?: true
                imageSet!!.usage = selectedUsage
                imageSet!!.sourceKind = currentSourceKind
                imageSet!!.dateFromMs = if (currentSourceKind == WallpaperSourceKind.IMAGES) selectedDateFromMs else null
                imageSet!!.dateToMs = if (currentSourceKind == WallpaperSourceKind.IMAGES) selectedDateToMs else null

                if (isNewSetMode) {
                    DataManager.imageSetList.add(imageSet!!)
                }
                
                if (!DataManager.saveData(this)) {
                    Toast.makeText(this, "保存できなかったわ。もう一度試してみて。", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }

                val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)

                if (oldName.isNotEmpty() && oldName != newName) {
                    val oldWorkKey = ThreeJsPolicy.prefKeyForAlbum(oldName)
                    val savedWorkId = settingsPrefs.getString(oldWorkKey, null)
                    if (savedWorkId != null) {
                        settingsPrefs.edit()
                            .putString(ThreeJsPolicy.prefKeyForAlbum(newName), savedWorkId)
                            .apply()
                    }
                }
                
                if (settingsPrefs.getString("active_album_name", "") == oldName) {
                    val oldIndex = settingsPrefs.getInt("last_index_for_album_$oldName", 0)
                    settingsPrefs.edit()
                        .putString("active_album_name", newName)
                        .putInt("last_index_for_album_$newName", oldIndex)
                        .apply()
                }

                if (settingsPrefs.getString("active_album_name_homescreen", "") == oldName) {
                    val oldIndex = settingsPrefs.getInt("last_index_for_album_$oldName", 0)
                    settingsPrefs.edit()
                        .putString("active_album_name_homescreen", newName)
                        .putInt("last_index_for_album_$newName", oldIndex)
                        .apply()
                }

                if (settingsPrefs.getString("active_album_name_chat", "") == oldName) {
                    val oldIndex = settingsPrefs.getInt("last_index_for_album_$oldName", 0)
                    settingsPrefs.edit()
                        .putString("active_album_name_chat", newName)
                        .putInt("last_index_for_album_$newName", oldIndex)
                        .apply()
                }
            }
            
            val changedIntent = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED").apply {
                setPackage(packageName)
            }
            sendBroadcast(changedIntent)
            val successMsg = when {
                isBatchMode -> "${selectedUris?.size}枚の属性を一括更新したわよ！"
                isNewSetMode -> "新しいセットを作ったわ！"
                else -> "保存しました！"
            }
            Toast.makeText(this, successMsg, Toast.LENGTH_SHORT).show()
            finish()
        }

        btnCancel.setOnClickListener {
            finish()
        }
    }

    private enum class DateBound {
        START,
        END
    }

    private fun createDateRangeRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 4, 0, 8)
        }
        val btnFrom = AppCompatButton(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2B2930"))
        }
        val tvWave = TextView(this).apply {
            text = " 〜 "
            setTextColor(Color.LTGRAY)
            textSize = 13f
        }
        val btnTo = AppCompatButton(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2B2930"))
        }
        val btnClear = AppCompatButton(this).apply {
            text = "解除"
            textSize = 11f
            setTextColor(Color.parseColor("#FCA5A5"))
            setBackgroundColor(Color.TRANSPARENT)
        }

        fun refreshLabels() {
            btnFrom.text = selectedDateFromMs?.let { "📅 ${ImageTimestampPolicy.formatDisplayDate(it)}" } ?: "📅 開始日"
            btnTo.text = selectedDateToMs?.let { "📅 ${ImageTimestampPolicy.formatDisplayDate(it)}" } ?: "📅 終了日"
            btnClear.visibility = if (selectedDateFromMs != null || selectedDateToMs != null) View.VISIBLE else View.GONE
        }

        fun pickDate(bound: DateBound) {
            val cal = java.util.Calendar.getInstance()
            val seed = if (bound == DateBound.START) selectedDateFromMs else selectedDateToMs
            if (seed != null) {
                cal.timeInMillis = seed
            }
            android.app.DatePickerDialog(
                this,
                { _, year, month, day ->
                    if (bound == DateBound.START) {
                        selectedDateFromMs = ImageTimestampPolicy.startOfDayMs(year, month, day)
                    } else {
                        selectedDateToMs = ImageTimestampPolicy.endOfDayMs(year, month, day)
                    }
                    refreshLabels()
                },
                cal.get(java.util.Calendar.YEAR),
                cal.get(java.util.Calendar.MONTH),
                cal.get(java.util.Calendar.DAY_OF_MONTH)
            ).show()
        }

        btnFrom.setOnClickListener { pickDate(DateBound.START) }
        btnTo.setOnClickListener { pickDate(DateBound.END) }
        btnClear.setOnClickListener {
            selectedDateFromMs = null
            selectedDateToMs = null
            refreshLabels()
        }
        refreshLabels()

        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        row.addView(btnFrom, lp)
        row.addView(tvWave)
        row.addView(btnTo, lp)
        row.addView(btnClear)
        return row
    }

    private fun generateAutoName(radioGroup: RadioGroup?): String {
        if (selectedTags.isEmpty()) {
            val from = selectedDateFromMs?.let(ImageTimestampPolicy::formatDisplayDate)
            val to = selectedDateToMs?.let(ImageTimestampPolicy::formatDisplayDate)
            if (from != null || to != null) {
                return "${from ?: ""}〜${to ?: ""}"
            }
        }
        if (selectedTags.isEmpty()) return ""
        val joiner = if (radioGroup?.checkedRadioButtonId == radioGroup?.getChildAt(1)?.id) "＋" else " または "
        
        val allTagsOrdered = TagManager.categories.flatMap { it.tags }
        val priorityMap = allTagsOrdered.withIndex().associate { it.value to it.index }
        val sortedTags = selectedTags.toList().sortedBy { priorityMap[it] ?: Int.MAX_VALUE }
        
        return sortedTags.map { "#$it" }.joinToString(joiner)
    }

    // Theme.TagEditorOverlay inherits from Theme.AppCompat, so avoid MaterialButton here.
    private fun createThreeJsButton(): AppCompatButton {
        val density = resources.displayMetrics.density
        val padH = (THREE_BTN_PAD_H_DP * density).toInt()
        val padV = (THREE_BTN_PAD_V_DP * density).toInt()
        return AppCompatButton(this, null, 0).apply {
            id = View.generateViewId()
            isAllCaps = false
            isClickable = true
            isFocusable = true
            minHeight = 0
            minimumHeight = 0
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textSize = THREE_BTN_TEXT_SP
            compoundDrawablePadding = (THREE_BTN_ICON_GAP_DP * density).toInt()
            setPadding(padH, padV, padH, padV)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (THREE_BTN_MARGIN_V_DP * density).toInt()
                bottomMargin = (THREE_BTN_MARGIN_V_DP * density).toInt()
            }
        }
    }

    private fun styleThreeJsButton(button: AppCompatButton, kind: WallpaperSourceKind) {
        val density = resources.displayMetrics.density
        val count = ThreeJsWorkStore.workCount(this)
        val isThreeOn = kind == WallpaperSourceKind.THREE_JS

        val bgColor = if (isThreeOn) {
            Color.parseColor(THREE_ON_BG_HEX)
        } else {
            Color.parseColor(THREE_OFF_BG_HEX)
        }
        val strokeColor = if (isThreeOn) {
            Color.parseColor(THREE_ON_STROKE_HEX)
        } else {
            Color.parseColor(THREE_OFF_STROKE_HEX)
        }
        val textColor = if (isThreeOn) {
            strokeColor
        } else {
            Color.WHITE
        }

        button.text = if (isThreeOn) {
            "three.js 作品モード: ON（登録${count}作品・タグ選択無効）"
        } else {
            "three.js の作品を表示する（登録${count}作品）"
        }
        button.setTextColor(textColor)
        button.backgroundTintList = null
        button.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = THREE_BTN_CORNER_DP * density
            setColor(bgColor)
            setStroke((THREE_BTN_STROKE_DP * density).toInt(), strokeColor)
        }

        val iconPx = (THREE_BTN_ICON_DP * density).toInt()
        val rawIcon = ContextCompat.getDrawable(this, R.drawable.ic_three_js_cube)?.mutate()
        if (rawIcon != null) {
            val wrapped = DrawableCompat.wrap(rawIcon)
            if (isThreeOn) {
                DrawableCompat.setTint(wrapped, strokeColor)
            } else {
                DrawableCompat.setTintList(wrapped, null)
            }
            wrapped.setBounds(0, 0, iconPx, iconPx)
            button.setCompoundDrawablesRelative(wrapped, null, null, null)
        }
    }

    private fun styleMusicButton(button: AppCompatButton, kind: WallpaperSourceKind) {
        val density = resources.displayMetrics.density
        MusicLibraryStore.ensureLoaded(this)
        val count = MusicLibraryStore.snapshot.value.tracks.size
        val isMusicOn = kind == WallpaperSourceKind.MUSIC

        val bgColor = if (isMusicOn) {
            Color.parseColor("#2A1D3D")
        } else {
            Color.parseColor(THREE_OFF_BG_HEX)
        }
        val strokeColor = if (isMusicOn) {
            Color.parseColor("#D0BCFF")
        } else {
            Color.parseColor(THREE_OFF_STROKE_HEX)
        }
        val textColor = if (isMusicOn) strokeColor else Color.WHITE

        button.text = if (isMusicOn) {
            "ミュージック壁紙モード: ON（${count}曲・タグ選択無効）"
        } else {
            "ミュージック再生画面を壁紙にする（${count}曲）"
        }
        button.setTextColor(textColor)
        button.backgroundTintList = null
        button.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = THREE_BTN_CORNER_DP * density
            setColor(bgColor)
            setStroke((THREE_BTN_STROKE_DP * density).toInt(), strokeColor)
        }

        val iconPx = (THREE_BTN_ICON_DP * density).toInt()
        val rawIcon = ContextCompat.getDrawable(this, R.drawable.ic_home_music)?.mutate()
        if (rawIcon != null) {
            val wrapped = DrawableCompat.wrap(rawIcon)
            DrawableCompat.setTint(wrapped, if (isMusicOn) strokeColor else Color.WHITE)
            wrapped.setBounds(0, 0, iconPx, iconPx)
            button.setCompoundDrawablesRelative(wrapped, null, null, null)
        }
    }

    // Lock tag controls and match mode whenever a special mode (Three.js / Music) is enabled on the edited set.
    private fun applySourceKindUi(
        threeJsButton: AppCompatButton?,
        musicButton: AppCompatButton?,
        radioGroup: RadioGroup?,
        nameInput: EditText?,
        rvTags: RecyclerView,
        pickerAdapter: CategorizedTagPickerAdapter
    ) {
        val tagState = ThreeJsPolicy.tagSelectionStateFor(currentSourceKind)
        val tagsEnabled = tagState == TagSelectionState.ENABLED

        if (threeJsButton != null) {
            styleThreeJsButton(threeJsButton, currentSourceKind)
        }
        if (musicButton != null) {
            styleMusicButton(musicButton, currentSourceKind)
        }

        pickerAdapter.updateSelectionState(tagState)
        rvTags.isEnabled = tagsEnabled
        rvTags.alpha = if (tagsEnabled) {
            ACTIVE_SECTION_ALPHA
        } else {
            LOCKED_SECTION_ALPHA
        }

        if (radioGroup != null) {
            radioGroup.alpha = if (tagsEnabled) {
                ACTIVE_SECTION_ALPHA
            } else {
                LOCKED_SECTION_ALPHA
            }
            for (i in 0 until radioGroup.childCount) {
                radioGroup.getChildAt(i)?.isEnabled = tagsEnabled
            }
        }

        updateAutoName(nameInput, radioGroup)
    }

    private fun updateAutoName(nameInput: EditText?, radioGroup: RadioGroup?) {
        if (nameInput == null) {
            return
        }
        if (currentSourceKind == WallpaperSourceKind.THREE_JS) {
            nameInput.hint = "例: ${ThreeJsPolicy.DEFAULT_SET_BASE_NAME}（空欄なら自動生成）"
            return
        }
        if (currentSourceKind == WallpaperSourceKind.MUSIC) {
            nameInput.hint = "例: ${ThreeJsPolicy.MUSIC_DEFAULT_SET_BASE_NAME}（空欄なら自動生成）"
            return
        }
        val autoName = generateAutoName(radioGroup)
        if (autoName.isNotEmpty()) {
            nameInput.hint = "例: $autoName"
        } else {
            nameInput.hint = "セット名を入力...（空欄なら自動生成）"
        }
    }

    private fun showDirectDescriptionDialog(entry: ImageEntry) {
        val inflater = LayoutInflater.from(this)
        val dialogView = inflater.inflate(R.layout.dialog_image_description, null)
        
        val etDesc = dialogView.findViewById<EditText>(R.id.et_prompt_input)
        val tvDialogTitle = dialogView.findViewById<TextView>(R.id.tv_editor_title)
        val etTagName = dialogView.findViewById<EditText>(R.id.et_tag_name)
        val btnAi = dialogView.findViewById<Button>(R.id.btn_ai_generate)
        val btnSave = dialogView.findViewById<Button>(R.id.btn_save)
        val btnCancel = dialogView.findViewById<Button>(R.id.btn_cancel)
        val tvCounter = dialogView.findViewById<TextView>(R.id.tv_counter)

        // 不要な要素を完全に消去するわよ！
        dialogView.findViewById<View>(R.id.btn_migrate)?.visibility = View.GONE
        dialogView.findViewById<View>(R.id.btn_delete)?.visibility = View.GONE
        dialogView.findViewById<View>(R.id.btn_link_local_card)?.visibility = View.GONE
        dialogView.findViewById<View>(R.id.tv_local_card_status)?.visibility = View.GONE
        etTagName?.visibility = View.GONE
        // 「タグ名」の入力欄ごと消しちゃうわ
        (etTagName?.parent as? View)?.visibility = View.GONE

        // --- AI設定セクションの追加 ---
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val aiConfigLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 16, 0, 16)
        }

        // プロファイル選択
        val profilesJson = prefs.getString("ai_system_prompt_profiles", null)
        val profiles = mutableListOf<JSONObject>()
        if (profilesJson != null) {
            val arr = JSONArray(profilesJson)
            for (i in 0 until arr.length()) profiles.add(arr.getJSONObject(i))
        }
        if (profiles.isEmpty()) {
            profiles.add(JSONObject().apply { 
                put("name", "標準説明生成")
                put("content", "あなたはAIキャラクターチャットのコンテキスト設計におけるスペシャリストです。渡された画像のタグ情報を元に、そのキャラクターの見た目、性格、設定、またはこの画像が示すシチュエーションを300文字から500文字以内で詳しく説明してください。出力は純粋な説明文のみにしてください。") 
            })
        }

        var selectedSystemPrompt = profiles.first().getString("content")

        val btnProfile = Button(this).apply {
            background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            text = "プロファイル: ${profiles.first().getString("name")}"
            setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
            textSize = 12f
            setOnClickListener {
                val names = profiles.map { it.getString("name") }.toTypedArray()
                AlertDialog.Builder(context, R.style.Theme_Kennys_dokidoki_wallpaper)
                    .setTitle("AI指示プロファイル選択")
                    .setItems(names) { _, which ->
                        val selected = profiles[which]
                        text = "プロファイル: ${selected.getString("name")}"
                        selectedSystemPrompt = selected.getString("content")
                    }.show()
            }
        }
        aiConfigLayout.addView(btnProfile)

        val btnProvider = Button(this).apply {
            // スタイルは直接指定できないから、見た目を整えるわよ
            background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            val current = prefs.getString("chat_cloud_provider", "GROK") ?: "GROK"
            text = "プロバイダー: $current"
            setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
            textSize = 12f
            setOnClickListener {
                val providers = arrayOf("GROK", "OPENROUTER")
                AlertDialog.Builder(context, R.style.Theme_Kennys_dokidoki_wallpaper)
                    .setTitle("AIプロバイダー選択")
                    .setItems(providers) { _, which ->
                        val selected = providers[which]
                        text = "プロバイダー: $selected"
                        prefs.edit().putString("chat_cloud_provider", selected).apply()
                    }.show()
            }
        }
        aiConfigLayout.addView(btnProvider)

        val tvStatus = TextView(this).apply {
            text = "AI生成の準備完了"
            setTextColor(Color.GRAY)
            textSize = 12f
            gravity = android.view.Gravity.CENTER
            setPadding(0, 8, 0, 8)
        }
        aiConfigLayout.addView(tvStatus)

        // 文章欄の直前に設定をねじ込む。AIボタンはラベル横にある。
        val promptField = dialogView.findViewById<View>(R.id.et_prompt_input)
        val fieldLayout = promptField?.parent as? View
        val column = fieldLayout?.parent as? LinearLayout
        if (column != null && fieldLayout != null) {
            column.addView(aiConfigLayout, column.indexOfChild(fieldLayout))
        } else {
            (btnAi?.parent as? LinearLayout)?.addView(aiConfigLayout, (btnAi.parent as LinearLayout).indexOfChild(btnAi))
        }

        tvDialogTitle?.text = "画像個別プロンプト"
        etDesc?.setText(TavernCardParser.cleanDescriptionText(entry.description))
        etDesc?.hint = "この画像自体の説明や、チャットでの振る舞いを入力してね。"
        
        val dialog = AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setView(dialogView)
            .create()

        fun updateCounter(text: String) {
            val chars = text.length
            val tokens = TagManager.estimateTokenCount(text)
            tvCounter?.text = "$chars 文字 | 約 $tokens トークン"
        }
        etDesc?.text?.toString()?.let { updateCounter(it) }

        etDesc?.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateCounter(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        btnAi?.setOnClickListener {
            generateDescriptionAi(entry, etDesc ?: return@setOnClickListener, tvStatus, selectedSystemPrompt)
        }

        btnSave?.setOnClickListener {
            val liveEntry = DataManager.findImageByUri(entry.uri.toString()) ?: entry
            val originalMeta = TavernCardParser.getTavernMeta(liveEntry.description)
            val newText = etDesc?.text?.toString()?.trim() ?: ""
            if (newText.isEmpty()) {
                liveEntry.description = null
            } else {
                if (originalMeta != null) {
                    liveEntry.description = "$newText\n\n<TavernMeta>\n$originalMeta\n</TavernMeta>"
                } else {
                    liveEntry.description = newText
                }
            }
            imageEntry = liveEntry
            if (isGeneratedDraft || DataManager.findImageByUri(liveEntry.uri.toString()) == null) {
                GeneratedImageDraftStore.save(this, liveEntry.uri, liveEntry)
            } else if (!DataManager.saveData(this)) {
                Toast.makeText(this, "保存できなかったわ。もう一度試してみて。", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            Toast.makeText(this, "設定を反映させたわよ！", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        btnCancel?.setOnClickListener { dialog.dismiss() }
        
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
    }

    private fun generateDescriptionAi(entry: ImageEntry, targetEditText: EditText, statusTextView: TextView, systemPrompt: String) {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val provider = prefs.getString("chat_cloud_provider", "GROK") ?: "GROK"
        
        statusTextView.text = "AIが思考中...（プロンプト構築中）"
        statusTextView.setTextColor(android.graphics.Color.parseColor("#FFCC00"))

        coroutineScope.launch(Dispatchers.IO) {
            try {
                var reply = ""
                val effectiveTags = TagManager.getEffectiveTags(selectedTags).joinToString(", ")
                val userText = "現在のタグ: $effectiveTags\n指示: この画像に相応しい詳細なキャラクター説明文を作成して。"

                withContext(Dispatchers.Main) { statusTextView.text = "画像を変換中..." }
                val imageBase64 = encodeImageToBase64(entry.uri)
                
                withContext(Dispatchers.Main) { statusTextView.text = "APIリクエスト送信中 ($provider)..." }

                if (provider == "OPENROUTER") {
                    val apiKey = OpenRouterManager.getActiveApiKey(this@ImageTagEditorActivity)
                    if (apiKey == null) {
                        throw Exception("OpenRouterのAPI Keyが設定されてないわよ！")
                    }
                    val modelName = prefs.getString("chat_openrouter_model", "deepseek/deepseek-v4-flash:free") ?: "deepseek/deepseek-v4-flash:free"
                    withContext(Dispatchers.Main) { statusTextView.text = "OpenRouter応答待機中 ($modelName)..." }

                    val url = URL("https://openrouter.ai/api/v1/chat/completions")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Authorization", "Bearer $apiKey")
                        setRequestProperty("Content-Type", "application/json")
                        connectTimeout = 30000
                        readTimeout = 30000
                        doOutput = true
                    }
                    
                    val userContent = JSONArray().apply {
                        put(JSONObject().apply { put("type", "text"); put("text", userText) })
                        if (imageBase64 != null) {
                            put(JSONObject().apply {
                                put("type", "image_url")
                                put("image_url", JSONObject().apply {
                                    put("url", "data:image/jpeg;base64,$imageBase64")
                                })
                            })
                        }
                    }

                    val messages = JSONArray().apply {
                        put(JSONObject().apply { put("role", "system"); put("content", systemPrompt) })
                        put(JSONObject().apply { put("role", "user"); put("content", userContent) })
                    }
                    val requestBody = JSONObject().apply {
                        put("model", modelName)
                        put("messages", messages)
                    }
                    OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(requestBody.toString()) }
                    
                    if (conn.responseCode == 200) {
                        val response = conn.inputStream.bufferedReader().use { it.readText() }
                        reply = JSONObject(response).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
                        OpenRouterManager.countFreeUsage(this@ImageTagEditorActivity, apiKey, modelName)
                    } else {
                        val error = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP ${conn.responseCode}"
                        throw Exception("OpenRouter Error: $error")
                    }
                    conn.disconnect()
                } else {
                    val xaiApiKey = prefs.getString("xai_api_key", "")?.trim() ?: ""
                    if (xaiApiKey.isEmpty()) {
                        throw Exception("xAI (Grok) のAPI Keyが設定されてないわよ！")
                    }
                    withContext(Dispatchers.Main) { statusTextView.text = "Grok応答待機中..." }
                    
                    val apiKey = if (xaiApiKey.startsWith("xai-")) xaiApiKey else "xai-$xaiApiKey"
                    val url = URL("https://api.x.ai/v1/chat/completions")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Authorization", "Bearer $apiKey")
                        setRequestProperty("Content-Type", "application/json")
                        connectTimeout = 30000
                        readTimeout = 30000
                        doOutput = true
                    }
                    
                    val userContent = JSONArray().apply {
                        put(JSONObject().apply { put("type", "text"); put("text", userText) })
                        if (imageBase64 != null) {
                            put(JSONObject().apply {
                                put("type", "image_url")
                                put("image_url", JSONObject().apply {
                                    put("url", "data:image/jpeg;base64,$imageBase64")
                                })
                            })
                        }
                    }

                    val messages = JSONArray().apply {
                        put(JSONObject().apply { put("role", "system"); put("content", systemPrompt) })
                        put(JSONObject().apply { put("role", "user"); put("content", userContent) })
                    }
                    val requestBody = JSONObject().apply {
                        put("model", "grok-4-1-fast-non-reasoning")
                        put("messages", messages)
                    }
                    OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(requestBody.toString()) }
                    
                    if (conn.responseCode == 200) {
                        val response = conn.inputStream.bufferedReader().use { it.readText() }
                        reply = JSONObject(response).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
                    } else {
                        val error = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP ${conn.responseCode}"
                        throw Exception("Grok Error: $error")
                    }
                    conn.disconnect()
                }

                if (reply.isNotEmpty()) {
                    withContext(Dispatchers.Main) { 
                        targetEditText.setText(reply)
                        statusTextView.text = "生成成功！✨"
                        statusTextView.setTextColor(android.graphics.Color.parseColor("#00FF00"))
                        Toast.makeText(this@ImageTagEditorActivity, "AIが素晴らしい説明を考えてくれたわ！", Toast.LENGTH_SHORT).show() 
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { 
                    statusTextView.text = "エラー: ${e.message}"
                    statusTextView.setTextColor(android.graphics.Color.parseColor("#F2B8B5"))
                    Toast.makeText(this@ImageTagEditorActivity, "AIがちょっと迷子になっちゃったみたい...", Toast.LENGTH_SHORT).show() 
                }
            }
        }
    }

    private fun encodeImageToBase64(uri: Uri): String? {
        return try {
            val bitmap = BitmapFactory.decodeStream(contentResolver.openInputStream(uri))
            val outputStream = ByteArrayOutputStream()
            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, outputStream)
            Base64.encodeToString(outputStream.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) { null }
    }
}
