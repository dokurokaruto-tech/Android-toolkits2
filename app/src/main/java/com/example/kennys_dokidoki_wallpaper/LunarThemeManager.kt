package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale

enum class ThemeTargetSection(
    val key: String,
    val label: String,
    val defaultTitle: String,
    val defaultDesc: String,
    val accentHex: String
) {
    VISUAL(
        key = "visual",
        label = "ビジュアル",
        defaultTitle = "標準ビジュアルUI",
        defaultDesc = "アプリ内蔵の高速グリッド＆セット一覧",
        accentHex = "#FA2D48"
    ),
    MUSIC(
        key = "music",
        label = "音楽",
        defaultTitle = "LunarTune 標準UI",
        defaultDesc = "Apple Music調のネイティブプレーヤー",
        accentHex = "#FF6B8A"
    ),
    DIARY(
        key = "diary",
        label = "日記",
        defaultTitle = "標準カレンダー日記",
        defaultDesc = "軽量ネイティブのカレンダースタイル",
        accentHex = "#5AC8FA"
    )
}

data class LunarThemeMeta(
    val id: String,
    val name: String,
    val description: String,
    val version: String,
    val orientation: String,
    val supports: Set<String>,
    val previewFilePath: String?,
    val updatedAtMs: Long
) {
    val hasVisualTheme: Boolean
        get() = ThemeTargetSection.VISUAL.key in supports

    fun supportsSection(section: ThemeTargetSection): Boolean = section.key in supports
}

data class ThemeSyncResult(
    val syncedThemeCount: Int,
    val message: String
)

/**
 * Google Drive の `My digital record/themes/<theme_id>/` を端末へ同期し、
 * ビジュアル・音楽・日記それぞれのUIテーマを個別に選択・管理するマネージャー。
 */
internal object LunarThemeManager {

    const val THEME_ID_DEFAULT = "default"
    private const val PREFS_NAME = "lunar_theme_prefs"
    private const val LEGACY_KEY_ACTIVE_VISUAL = "active_visual_theme"
    private const val KEY_ACTIVE_PREFIX = "active_theme_"
    private const val KEY_DESK_PINS_JSON = "desk_pins_json"
    private const val THEMES_DIR_NAME = "lunar_themes"
    private const val DIR_THEMES_DRIVE = "themes"

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private fun themesRootDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, THEMES_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun getSectionThemeDir(context: Context, themeId: String, section: ThemeTargetSection): File {
        val safeId = sanitizeSegment(themeId)
        return File(File(themesRootDir(context), safeId), section.key)
    }

    fun getVisualThemeDir(context: Context, themeId: String): File =
        getSectionThemeDir(context, themeId, ThemeTargetSection.VISUAL)

    fun getActiveThemeId(context: Context, section: ThemeTargetSection): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = KEY_ACTIVE_PREFIX + section.key
        val stored = prefs.getString(key, null)?.trim()
        if (!stored.isNullOrEmpty()) {
            return stored
        }
        if (section == ThemeTargetSection.VISUAL) {
            val legacy = prefs.getString(LEGACY_KEY_ACTIVE_VISUAL, null)?.trim()
            if (!legacy.isNullOrEmpty()) {
                prefs.edit().putString(key, legacy).apply()
                return legacy
            }
        }
        return THEME_ID_DEFAULT
    }

    fun setActiveThemeId(context: Context, section: ThemeTargetSection, themeId: String) {
        val clean = themeId.trim().ifEmpty { THEME_ID_DEFAULT }
        val editor = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        editor.putString(KEY_ACTIVE_PREFIX + section.key, clean)
        if (section == ThemeTargetSection.VISUAL) {
            editor.putString(LEGACY_KEY_ACTIVE_VISUAL, clean)
        }
        editor.apply()
    }

    fun getActiveVisualThemeId(context: Context): String =
        getActiveThemeId(context, ThemeTargetSection.VISUAL)

    fun setActiveVisualThemeId(context: Context, themeId: String) =
        setActiveThemeId(context, ThemeTargetSection.VISUAL, themeId)

    /**
     * 有効なカスタムビジュアルテーマ（index.html が端末内に存在）が選択されているか判定する。
     */
    fun hasActiveVisualTheme(context: Context): Boolean {
        val activeId = getActiveThemeId(context, ThemeTargetSection.VISUAL)
        if (activeId == THEME_ID_DEFAULT) return false
        val indexFile = File(getVisualThemeDir(context, activeId), "index.html")
        return indexFile.isFile && indexFile.length() > 0L
    }

    fun getActiveThemeMeta(context: Context, section: ThemeTargetSection = ThemeTargetSection.VISUAL): LunarThemeMeta? {
        val activeId = getActiveThemeId(context, section)
        if (activeId == THEME_ID_DEFAULT) return null
        return listInstalledThemes(context).firstOrNull { it.id == activeId }
    }

    fun buildActiveThemeSummary(context: Context): String {
        val installed = listInstalledThemes(context).associateBy { it.id }
        fun shortLabel(section: ThemeTargetSection): String {
            val id = getActiveThemeId(context, section)
            if (id == THEME_ID_DEFAULT) return "標準"
            val meta = installed[id]
            return if (meta != null && meta.supportsSection(section)) meta.name else "標準"
        }
        return "ビジュアル: ${shortLabel(ThemeTargetSection.VISUAL)} / 音楽: ${shortLabel(ThemeTargetSection.MUSIC)} / 日記: ${shortLabel(ThemeTargetSection.DIARY)}"
    }

    fun listInstalledThemes(context: Context): List<LunarThemeMeta> {
        val root = themesRootDir(context)
        val dirs = root.listFiles { f -> f.isDirectory }
            .orEmpty()
            .sortedBy { it.name.lowercase(Locale.US) }

        return dirs.mapNotNull { dir ->
            val metaFile = File(dir, "theme.json")
            val parsed = runCatching {
                if (metaFile.isFile) JSONObject(metaFile.readText(Charsets.UTF_8)) else JSONObject()
            }.getOrDefault(JSONObject())

            val detectedSupports = mutableSetOf<String>()
            ThemeTargetSection.entries.forEach { sec ->
                val secDir = File(dir, sec.key)
                val idx = File(secDir, "index.html")
                val cfg = File(secDir, "theme.json")
                if ((idx.isFile && idx.length() > 0L) || (cfg.isFile && cfg.length() > 0L)) {
                    detectedSupports.add(sec.key)
                }
            }
            val jsonSupports = parsed.optJSONArray("supports")
            if (jsonSupports != null && detectedSupports.isEmpty()) {
                for (i in 0 until jsonSupports.length()) {
                    val s = jsonSupports.optString(i, "").trim().lowercase(Locale.US)
                    if (s.isNotEmpty()) detectedSupports.add(s)
                }
            }
            if (detectedSupports.isEmpty() && !metaFile.isFile) {
                return@mapNotNull null
            }

            val previewFile = findPreviewImage(dir)
            val id = dir.name
            LunarThemeMeta(
                id = id,
                name = parsed.optString("name", "").trim().ifEmpty { id },
                description = parsed.optString("description", "").trim()
                    .ifEmpty { "Google Drive から同期されたカスタムテーマ" },
                version = parsed.optString("version", "1.0").trim().ifEmpty { "1.0" },
                orientation = parsed.optString("orientation", "portrait").trim().ifEmpty { "portrait" },
                supports = detectedSupports,
                previewFilePath = previewFile?.absolutePath,
                updatedAtMs = maxOf(metaFile.lastModified(), previewFile?.lastModified() ?: 0L)
            )
        }
    }

    private fun findPreviewImage(themeDir: File): File? {
        val candidates = listOf("preview.jpg", "preview.jpeg", "preview.png", "preview.webp", "thumb.jpg", "thumb.png")
        candidates.forEach { name ->
            val f = File(themeDir, name)
            if (f.isFile && f.length() > 0L) return f
        }
        return null
    }

    fun getDeskPinsJson(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_DESK_PINS_JSON, "{}")?.takeIf { it.isNotBlank() } ?: "{}"
    }

    fun saveDeskPin(context: Context, slotKey: String, imageIndex: Int) {
        val cleanKey = slotKey.trim()
        if (cleanKey.isEmpty()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val obj = runCatching { JSONObject(getDeskPinsJson(context)) }.getOrDefault(JSONObject())
        if (imageIndex < 0) {
            obj.remove(cleanKey)
        } else {
            obj.put(cleanKey, imageIndex)
        }
        prefs.edit().putString(KEY_DESK_PINS_JSON, obj.toString()).apply()
    }

    suspend fun syncThemesFromDrive(
        context: Context,
        onStatus: ((String) -> Unit)? = null
    ): ThemeSyncResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 同期設定（GAS URL / トークン）が未設定です。設定 → クラウド連携から接続してください。")
        }
        val rootFolderId = DriveRootResolver.getRootFolderId(app)
            ?: throw IOException("My digital record フォルダが未設定です。設定 → クラウド連携から選択してください。")

        onStatus?.invoke("Drive セッションに接続中...")
        DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            onStatus?.invoke("themes フォルダを確認中...")
            val themesFolderId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken = session.accessToken,
                parentFolderId = rootFolderId,
                defaultName = DIR_THEMES_DRIVE,
                aliasNames = listOf("Themes", "themes", "lunar_themes")
            )
            if (themesFolderId.isBlank()) {
                throw IOException("themes フォルダの解決に失敗しました。")
            }

            onStatus?.invoke("テーマ一覧を取得中...")
            val themeFolders = GoogleDriveClient.listSubfoldersDirect(session.accessToken, themesFolderId)
            val rootDir = themesRootDir(app)
            if (themeFolders.isEmpty()) {
                return@withValidSession ThemeSyncResult(
                    syncedThemeCount = 0,
                    message = "Drive の themes フォルダにテーマがまだありません"
                )
            }

            val syncedIds = mutableSetOf<String>()
            var syncedCount = 0
            val supportedSubNames = ThemeTargetSection.entries.map { it.key }.toSet()

            themeFolders.sortedBy { it.second.lowercase(Locale.US) }.forEachIndexed { idx, (folderId, rawName) ->
                val themeId = sanitizeSegment(rawName)
                if (themeId.isEmpty() || themeId == THEME_ID_DEFAULT) return@forEachIndexed

                onStatus?.invoke("同期中 (${idx + 1}/${themeFolders.size}): $rawName")
                val localThemeDir = File(rootDir, themeId)
                if (!localThemeDir.exists()) localThemeDir.mkdirs()

                // テーマ直下の JSON およびプレビュー画像を取得
                val topFiles = GoogleDriveClient.listFolderFilesDirect(session.accessToken, folderId)
                topFiles.forEach { (fileName, fileId) ->
                    val safeName = sanitizeSegment(fileName)
                    when {
                        isSupportedTextAsset(fileName) -> {
                            val text = GoogleDriveClient.downloadFileTextDirect(session.accessToken, fileId)
                            File(localThemeDir, safeName).writeText(text, Charsets.UTF_8)
                        }
                        isSupportedImageAsset(fileName) -> {
                            GoogleDriveClient.downloadFileDirect(
                                accessToken = session.accessToken,
                                fileId = fileId,
                                destFile = File(localThemeDir, safeName)
                            )
                        }
                    }
                }

                // visual / music / diary サブフォルダを取得
                val subFolders = GoogleDriveClient.listSubfoldersDirect(session.accessToken, folderId)
                subFolders.forEach { (subId, subRawName) ->
                    val subKey = subRawName.trim().lowercase(Locale.US)
                    if (subKey !in supportedSubNames) return@forEach
                    val localSubDir = File(localThemeDir, subKey)
                    if (!localSubDir.exists()) localSubDir.mkdirs()

                    val subFiles = GoogleDriveClient.listFolderFilesDirect(session.accessToken, subId)
                    val remoteNames = mutableSetOf<String>()
                    subFiles.forEach { (fileName, fileId) ->
                        val safeName = sanitizeSegment(fileName)
                        when {
                            isSupportedTextAsset(fileName) -> {
                                remoteNames.add(safeName)
                                val text = GoogleDriveClient.downloadFileTextDirect(session.accessToken, fileId)
                                File(localSubDir, safeName).writeText(text, Charsets.UTF_8)
                            }
                            isSupportedImageAsset(fileName) -> {
                                remoteNames.add(safeName)
                                GoogleDriveClient.downloadFileDirect(
                                    accessToken = session.accessToken,
                                    fileId = fileId,
                                    destFile = File(localSubDir, safeName)
                                )
                            }
                        }
                    }
                    localSubDir.listFiles()?.forEach { f ->
                        if (f.isFile && f.name !in remoteNames) {
                            f.delete()
                        }
                    }
                }

                syncedIds.add(themeId)
                syncedCount++
            }

            // Drive から削除されたテーマフォルダを掃除
            rootDir.listFiles { f -> f.isDirectory }.orEmpty().forEach { localDir ->
                if (localDir.name !in syncedIds) {
                    localDir.deleteRecursively()
                }
            }

            // 各セクションの選択中テーマが消えていれば標準へ戻す
            ThemeTargetSection.entries.forEach { sec ->
                val cur = getActiveThemeId(app, sec)
                if (cur != THEME_ID_DEFAULT && cur !in syncedIds) {
                    setActiveThemeId(app, sec, THEME_ID_DEFAULT)
                }
            }

            ThemeSyncResult(
                syncedThemeCount = syncedCount,
                message = "${syncedCount}件のテーマを Drive から同期しました"
            )
        }
    }

    /**
     * ビジュアル・音楽・日記ごとに個別選択できるフルスクリーンテーマ選択シート。
     * 横1列に2つの大きな縦長サムネイルカードを並べて表示する。
     */
    fun showThemePickerDialog(
        context: Context,
        initialSection: ThemeTargetSection = ThemeTargetSection.VISUAL,
        onThemeChanged: (() -> Unit)? = null
    ) {
        val bgMain = Color.parseColor("#0B0B0D")
        val bgCard = Color.parseColor("#18181D")
        val borderColor = Color.parseColor("#2A2A32")
        val accentPink = Color.parseColor("#FA2D48")
        val accentCyan = Color.parseColor("#5AC8FA")
        val textPrimary = Color.parseColor("#F5F5F7")
        val textSecondary = Color.parseColor("#8E8E93")

        fun dp(v: Int): Int =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()

        fun roundedBg(fill: Int, radiusDp: Int, strokeDp: Int = 0, strokeColor: Int = Color.TRANSPARENT): GradientDrawable {
            return GradientDrawable().apply {
                cornerRadius = dp(radiusDp).toFloat()
                setColor(fill)
                if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
            }
        }

        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.apply {
            statusBarColor = bgMain
            navigationBarColor = bgMain
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgMain)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // Top Bar
        val navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(6))
        }
        navBar.addView(TextView(context).apply {
            text = "‹ 閉じる"
            textSize = 16f
            setTextColor(accentPink)
            setPadding(dp(4), dp(6), dp(12), dp(6))
            setOnClickListener { dialog.dismiss() }
        })
        navBar.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        val syncBtn = TextView(context).apply {
            text = "↻ Drive同期"
            textSize = 13f
            setTextColor(Color.parseColor("#06131A"))
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            background = roundedBg(accentCyan, 18)
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        navBar.addView(syncBtn)
        root.addView(navBar)

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(32))
        }
        body.addView(TextView(context).apply {
            text = "テーマ・UIプリセット"
            textSize = 26f
            setTextColor(textPrimary)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            setPadding(dp(4), 0, dp(4), 0)
        })
        val statusText = TextView(context).apply {
            text = "画面ごとに好きなデザインを個別に選べます"
            textSize = 13f
            setTextColor(textSecondary)
            setPadding(dp(4), dp(3), dp(4), dp(14))
        }
        body.addView(statusText)

        // セクション切替タブ（ビジュアル / 音楽 / 日記）
        var currentSection = initialSection
        val tabBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg(Color.parseColor("#141418"), 16, 1, borderColor)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(16)
            }
        }
        val tabViews = mutableMapOf<ThemeTargetSection, TextView>()
        val gridContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 画面幅から 2列縦長サムネの高さ（アスペクト比 約 3:4.2）を算出
        val screenWidthPx = context.resources.displayMetrics.widthPixels
        val cardWidthPx = ((screenWidthPx - dp(16) * 2 - dp(12)) / 2).coerceAtLeast(dp(130))
        val thumbHeightPx = (cardWidthPx * 1.42f).toInt()

        fun createPortraitThemeCard(
            section: ThemeTargetSection,
            themeId: String,
            title: String,
            subtitle: String,
            badge: String,
            previewImagePath: String?,
            selected: Boolean,
            onSelect: () -> Unit
        ): LinearLayout {
            val sectionAccent = Color.parseColor(section.accentHex)
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(
                    fill = if (selected) Color.parseColor("#221720") else bgCard,
                    radiusDp = 20,
                    strokeDp = if (selected) 2 else 1,
                    strokeColor = if (selected) sectionAccent else borderColor
                )
                clipToPadding = false
                setPadding(dp(8), dp(8), dp(8), dp(12))

                // 大きな縦長サムネイル枠
                val thumbFrame = FrameLayout(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        thumbHeightPx
                    )
                    background = roundedBg(Color.parseColor("#111018"), 14)
                    clipToOutline = true
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                        }
                    }
                }

                val bmp = previewImagePath?.let { path ->
                    runCatching { BitmapFactory.decodeFile(path) }.getOrNull()
                }
                if (bmp != null) {
                    thumbFrame.addView(ImageView(context).apply {
                        setImageBitmap(bmp)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    })
                } else {
                    thumbFrame.addView(
                        ThemePreviewCanvasView(context, section, themeId, sectionAccent).apply {
                            layoutParams = FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        }
                    )
                }

                // 右上ステータスバッジ
                thumbFrame.addView(TextView(context).apply {
                    text = if (selected) "✓ 使用中" else badge
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                    background = roundedBg(
                        if (selected) sectionAccent else Color.parseColor("#B814141C"),
                        11
                    )
                    setPadding(dp(9), dp(4), dp(9), dp(4))
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.END
                    ).apply {
                        topMargin = dp(8)
                        marginEnd = dp(8)
                    }
                })
                addView(thumbFrame)

                // 下部タイトル＆説明
                addView(TextView(context).apply {
                    text = title
                    textSize = 14.5f
                    setTextColor(textPrimary)
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(4), dp(10), dp(4), 0)
                })
                addView(TextView(context).apply {
                    text = subtitle
                    textSize = 11.5f
                    setTextColor(textSecondary)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(4), dp(3), dp(4), 0)
                })

                setOnClickListener { onSelect() }
            }
        }

        fun updateTabStyles() {
            ThemeTargetSection.entries.forEach { sec ->
                val tv = tabViews[sec] ?: return@forEach
                val active = sec == currentSection
                tv.setTextColor(if (active) Color.WHITE else textSecondary)
                tv.setTypeface(Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL))
                tv.background = if (active) {
                    roundedBg(Color.parseColor(sec.accentHex), 12)
                } else {
                    null
                }
            }
        }

        fun rebuildGrid() {
            updateTabStyles()
            gridContainer.removeAllViews()

            val activeId = getActiveThemeId(context, currentSection)
            val matchingThemes = listInstalledThemes(context)
                .filter { it.supportsSection(currentSection) }

            data class CardItem(
                val id: String,
                val title: String,
                val desc: String,
                val badge: String,
                val previewPath: String?
            )

            val cards = mutableListOf(
                CardItem(
                    id = THEME_ID_DEFAULT,
                    title = currentSection.defaultTitle,
                    desc = currentSection.defaultDesc,
                    badge = "内蔵",
                    previewPath = null
                )
            )
            matchingThemes.forEach { t ->
                cards.add(
                    CardItem(
                        id = t.id,
                        title = t.name,
                        desc = t.description,
                        badge = "v${t.version}",
                        previewPath = t.previewFilePath
                    )
                )
            }

            // 横1列に2つずつ並べる
            val gapPx = dp(12)
            var idx = 0
            while (idx < cards.size) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = gapPx
                    }
                }
                val left = cards[idx]
                row.addView(
                    createPortraitThemeCard(
                        section = currentSection,
                        themeId = left.id,
                        title = left.title,
                        subtitle = left.desc,
                        badge = left.badge,
                        previewImagePath = left.previewPath,
                        selected = activeId == left.id
                    ) {
                        setActiveThemeId(context, currentSection, left.id)
                        rebuildGrid()
                        onThemeChanged?.invoke()
                        Toast.makeText(
                            context,
                            "${currentSection.label}を「${left.title}」に設定しました",
                            Toast.LENGTH_SHORT
                        ).show()
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = gapPx / 2
                        }
                    }
                )

                if (idx + 1 < cards.size) {
                    val right = cards[idx + 1]
                    row.addView(
                        createPortraitThemeCard(
                            section = currentSection,
                            themeId = right.id,
                            title = right.title,
                            subtitle = right.desc,
                            badge = right.badge,
                            previewImagePath = right.previewPath,
                            selected = activeId == right.id
                        ) {
                            setActiveThemeId(context, currentSection, right.id)
                            rebuildGrid()
                            onThemeChanged?.invoke()
                            Toast.makeText(
                                context,
                                "${currentSection.label}を「${right.title}」に設定しました",
                                Toast.LENGTH_SHORT
                            ).show()
                        }.apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginStart = gapPx / 2
                            }
                        }
                    )
                } else {
                    row.addView(View(context).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                            marginStart = gapPx / 2
                        }
                    })
                }
                gridContainer.addView(row)
                idx += 2
            }

            if (matchingThemes.isEmpty()) {
                gridContainer.addView(TextView(context).apply {
                    text = "「${currentSection.label}」向けのカスタムテーマはまだ Drive にありません。\nMy digital record/themes/<テーマ名>/${currentSection.key}/ を追加して「↻ Drive同期」するとここに表示されます。"
                    textSize = 12.5f
                    setTextColor(textSecondary)
                    setPadding(dp(6), dp(4), dp(6), dp(8))
                })
            }
        }

        ThemeTargetSection.entries.forEach { sec ->
            val tv = TextView(context).apply {
                text = sec.label
                textSize = 13.5f
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    currentSection = sec
                    rebuildGrid()
                }
            }
            tabViews[sec] = tv
            tabBar.addView(tv)
        }

        body.addView(tabBar)
        body.addView(gridContainer)
        rebuildGrid()

        var isSyncing = false
        syncBtn.setOnClickListener {
            if (isSyncing) return@setOnClickListener
            isSyncing = true
            syncBtn.text = "同期中..."
            syncBtn.alpha = 0.65f
            syncScope.launch {
                try {
                    val result = syncThemesFromDrive(context) { msg ->
                        statusText.text = msg
                    }
                    rebuildGrid()
                    statusText.text = result.message
                    onThemeChanged?.invoke()
                    Toast.makeText(context, result.message, Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    val msg = e.message ?: "テーマの同期に失敗しました"
                    statusText.text = msg
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                } finally {
                    isSyncing = false
                    syncBtn.text = "↻ Drive同期"
                    syncBtn.alpha = 1f
                }
            }
        }

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            addView(body)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(scroll)
        dialog.setContentView(root)
        dialog.show()
    }

    private fun sanitizeSegment(name: String): String {
        return name.trim()
            .replace("/", "_")
            .replace("\\", "_")
            .replace("..", "")
    }

    private fun isSupportedTextAsset(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.US)
        return lower.endsWith(".html") ||
            lower.endsWith(".htm") ||
            lower.endsWith(".js") ||
            lower.endsWith(".mjs") ||
            lower.endsWith(".css") ||
            lower.endsWith(".json") ||
            lower.endsWith(".svg")
    }

    private fun isSupportedImageAsset(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.US)
        return lower.endsWith(".png") ||
            lower.endsWith(".jpg") ||
            lower.endsWith(".jpeg") ||
            lower.endsWith(".webp")
    }
}

/**
 * プレビュー画像が同梱されていないテーマ向けに、
 * 各画面・テーマの世界観がひと目で伝わる縦長サムネイルを描画するカスタムビュー。
 */
private class ThemePreviewCanvasView(
    context: Context,
    private val section: ThemeTargetSection,
    private val themeId: String,
    private val accentColor: Int
) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        when {
            themeId == "night_desk" -> drawNightDeskPreview(canvas, w, h)
            section == ThemeTargetSection.VISUAL -> drawDefaultVisualPreview(canvas, w, h)
            section == ThemeTargetSection.MUSIC -> drawDefaultMusicPreview(canvas, w, h)
            section == ThemeTargetSection.DIARY -> drawDefaultDiaryPreview(canvas, w, h)
        }
    }

    private fun drawNightDeskPreview(canvas: Canvas, w: Float, h: Float) {
        // 夜空グラデーション
        paint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0xFF0E1329.toInt(), 0xFF231836.toInt(), 0xFF3E2014.toInt()),
            floatArrayOf(0f, 0.56f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null

        // 窓枠と三日月
        paint.color = 0xFF151F42.toInt()
        rect.set(w * 0.14f, h * 0.10f, w * 0.86f, h * 0.48f)
        canvas.drawRoundRect(rect, w * 0.04f, w * 0.04f, paint)

        // 暖色フェアリーライトの点
        paint.color = 0xFFFFE4A1.toInt()
        for (i in 0..5) {
            val t = i / 5f
            val lx = w * (0.20f + t * 0.60f)
            val ly = h * (0.16f + kotlin.math.sin(t * Math.PI).toFloat() * 0.06f)
            canvas.drawCircle(lx, ly, w * 0.018f, paint)
        }

        // 窓辺の3連ミニカード
        for (i in 0..2) {
            val cx = w * (0.26f + i * 0.24f)
            paint.color = 0xFF2B2240.toInt()
            rect.set(cx - w * 0.08f, h * 0.34f, cx + w * 0.08f, h * 0.47f)
            canvas.drawRoundRect(rect, w * 0.02f, w * 0.02f, paint)
            paint.color = if (i == 1) 0xFFF4B860.toInt() else 0xFF7B93E8.toInt()
            rect.inset(w * 0.015f, w * 0.015f)
            canvas.drawRoundRect(rect, w * 0.015f, w * 0.015f, paint)
        }

        // 木目デスク面
        paint.color = 0xFF4A2515.toInt()
        canvas.drawRect(0f, h * 0.54f, w, h, paint)

        // 中央の紫バインダー＋金の三日月
        paint.color = 0xFF341236.toInt()
        rect.set(w * 0.24f, h * 0.59f, w * 0.76f, h * 0.92f)
        canvas.drawRoundRect(rect, w * 0.04f, w * 0.04f, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = w * 0.012f
        paint.color = 0x88F4C670.toInt()
        rect.inset(w * 0.03f, w * 0.03f)
        canvas.drawRoundRect(rect, w * 0.025f, w * 0.025f, paint)
        paint.style = Paint.Style.FILL

        val moonCx = w * 0.50f
        val moonCy = h * 0.72f
        val moonR = w * 0.095f
        paint.color = 0xFFF4C670.toInt()
        canvas.drawCircle(moonCx, moonCy, moonR, paint)
        paint.color = 0xFF341236.toInt()
        canvas.drawCircle(moonCx + moonR * 0.36f, moonCy - moonR * 0.16f, moonR * 0.86f, paint)

        // 左の暖色ランプ光
        paint.color = 0x44FFD28A
        canvas.drawCircle(w * 0.16f, h * 0.56f, w * 0.20f, paint)
    }

    private fun drawDefaultVisualPreview(canvas: Canvas, w: Float, h: Float) {
        paint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(0xFF1A1922.toInt(), 0xFF101016.toInt()),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null

        val cols = 2
        val rows = 3
        val pad = w * 0.10f
        val gap = w * 0.06f
        val cellW = (w - pad * 2 - gap) / cols
        val cellH = (h * 0.72f - gap * (rows - 1)) / rows
        val topY = h * 0.18f
        val colors = intArrayOf(0xFF2D2A3E.toInt(), 0xFF3A2838.toInt(), 0xFF233240.toInt(), 0xFF382F28.toInt(), 0xFF2A263C.toInt(), 0xFF2E3632.toInt())
        var idx = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val x = pad + c * (cellW + gap)
                val y = topY + r * (cellH + gap)
                paint.color = colors[idx++ % colors.size]
                rect.set(x, y, x + cellW, y + cellH)
                canvas.drawRoundRect(rect, w * 0.045f, w * 0.045f, paint)
            }
        }
    }

    private fun drawDefaultMusicPreview(canvas: Canvas, w: Float, h: Float) {
        paint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0xFF2A1420.toInt(), 0xFF121018.toInt()),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null

        // アルバムアート風スクエア
        paint.color = 0xFF3B1E2E.toInt()
        val artSize = w * 0.66f
        val artLeft = (w - artSize) / 2f
        val artTop = h * 0.18f
        rect.set(artLeft, artTop, artLeft + artSize, artTop + artSize)
        canvas.drawRoundRect(rect, w * 0.07f, w * 0.07f, paint)

        // 再生バー＋ボタン
        paint.color = 0x44FFFFFF
        rect.set(w * 0.17f, h * 0.72f, w * 0.83f, h * 0.74f)
        canvas.drawRoundRect(rect, w * 0.01f, w * 0.01f, paint)
        paint.color = accentColor
        rect.set(w * 0.17f, h * 0.72f, w * 0.56f, h * 0.74f)
        canvas.drawRoundRect(rect, w * 0.01f, w * 0.01f, paint)

        canvas.drawCircle(w * 0.50f, h * 0.84f, w * 0.085f, paint)
    }

    private fun drawDefaultDiaryPreview(canvas: Canvas, w: Float, h: Float) {
        paint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0xFF142230.toInt(), 0xFF101218.toInt()),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null

        // カレンダーグリッド風
        val pad = w * 0.14f
        val cell = (w - pad * 2) / 5f
        val startY = h * 0.24f
        for (r in 0 until 4) {
            for (c in 0 until 5) {
                val cx = pad + c * cell + cell * 0.5f
                val cy = startY + r * cell + cell * 0.5f
                paint.color = if (r == 1 && c == 3) accentColor else 0x33FFFFFF
                canvas.drawCircle(cx, cy, cell * 0.28f, paint)
            }
        }
        // 下部ノートライン
        paint.color = 0x26FFFFFF
        for (i in 0..2) {
            val y = h * (0.72f + i * 0.065f)
            rect.set(pad, y, w - pad * (1f + i * 0.25f), y + h * 0.022f)
            canvas.drawRoundRect(rect, w * 0.015f, w * 0.015f, paint)
        }
    }
}
