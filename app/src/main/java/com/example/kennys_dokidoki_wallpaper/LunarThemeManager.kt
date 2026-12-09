package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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

data class LunarThemeMeta(
    val id: String,
    val name: String,
    val description: String,
    val version: String,
    val orientation: String,
    val hasVisualTheme: Boolean,
    val updatedAtMs: Long
)

data class ThemeSyncResult(
    val syncedThemeCount: Int,
    val message: String
)

/**
 * Google Drive の `My digital record/themes/<theme_id>/` を端末へ同期し、
 * ビジュアル画面の UI テーマ（軽量デフォルト / Drive 同期済み 3D Web スキン）を管理する。
 */
internal object LunarThemeManager {

    const val THEME_ID_DEFAULT = "default"
    private const val PREFS_NAME = "lunar_theme_prefs"
    private const val KEY_ACTIVE_VISUAL_THEME = "active_visual_theme"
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

    fun getVisualThemeDir(context: Context, themeId: String): File {
        val safeId = sanitizeSegment(themeId)
        return File(File(themesRootDir(context), safeId), "visual")
    }

    fun getActiveVisualThemeId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_ACTIVE_VISUAL_THEME, THEME_ID_DEFAULT)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: THEME_ID_DEFAULT
    }

    fun setActiveVisualThemeId(context: Context, themeId: String) {
        val clean = themeId.trim().ifEmpty { THEME_ID_DEFAULT }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_VISUAL_THEME, clean)
            .apply()
    }

    /**
     * 有効なカスタムビジュアルテーマ（index.html が端末内に存在）が選択されているか判定する。
     */
    fun hasActiveVisualTheme(context: Context): Boolean {
        val activeId = getActiveVisualThemeId(context)
        if (activeId == THEME_ID_DEFAULT) return false
        val indexFile = File(getVisualThemeDir(context, activeId), "index.html")
        return indexFile.isFile && indexFile.length() > 0L
    }

    fun getActiveThemeMeta(context: Context): LunarThemeMeta? {
        val activeId = getActiveVisualThemeId(context)
        if (activeId == THEME_ID_DEFAULT) return null
        return listInstalledThemes(context).firstOrNull { it.id == activeId }
    }

    fun buildActiveThemeSummary(context: Context): String {
        val activeId = getActiveVisualThemeId(context)
        if (activeId == THEME_ID_DEFAULT) {
            return "現在: デフォルト（軽量ネイティブUI）"
        }
        val meta = listInstalledThemes(context).firstOrNull { it.id == activeId }
        return if (meta != null && meta.hasVisualTheme) {
            "現在: ${meta.name} (v${meta.version})"
        } else {
            "現在: デフォルト（テーマ未同期）"
        }
    }

    fun listInstalledThemes(context: Context): List<LunarThemeMeta> {
        val root = themesRootDir(context)
        val dirs = root.listFiles { f -> f.isDirectory }
            .orEmpty()
            .sortedBy { it.name.lowercase(Locale.US) }

        return dirs.mapNotNull { dir ->
            val visualIndex = File(File(dir, "visual"), "index.html")
            val metaFile = File(dir, "theme.json")
            if (!visualIndex.isFile && !metaFile.isFile) {
                return@mapNotNull null
            }
            val parsed = runCatching {
                if (metaFile.isFile) JSONObject(metaFile.readText(Charsets.UTF_8)) else JSONObject()
            }.getOrDefault(JSONObject())

            val id = dir.name
            LunarThemeMeta(
                id = id,
                name = parsed.optString("name", "").trim().ifEmpty { id },
                description = parsed.optString("description", "").trim()
                    .ifEmpty { "Google Drive から同期されたカスタムテーマ" },
                version = parsed.optString("version", "1.0").trim().ifEmpty { "1.0" },
                orientation = parsed.optString("orientation", "portrait").trim().ifEmpty { "portrait" },
                hasVisualTheme = visualIndex.isFile && visualIndex.length() > 0L,
                updatedAtMs = maxOf(visualIndex.lastModified(), metaFile.lastModified())
            )
        }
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

            themeFolders.sortedBy { it.second.lowercase(Locale.US) }.forEachIndexed { idx, (folderId, rawName) ->
                val themeId = sanitizeSegment(rawName)
                if (themeId.isEmpty() || themeId == THEME_ID_DEFAULT) return@forEachIndexed

                onStatus?.invoke("同期中 (${idx + 1}/${themeFolders.size}): $rawName")
                val localThemeDir = File(rootDir, themeId)
                if (!localThemeDir.exists()) localThemeDir.mkdirs()

                // テーマ直下の JSON 等を取得
                val topFiles = GoogleDriveClient.listFolderFilesDirect(session.accessToken, folderId)
                topFiles.forEach { (fileName, fileId) ->
                    if (isSupportedTextAsset(fileName)) {
                        val text = GoogleDriveClient.downloadFileTextDirect(session.accessToken, fileId)
                        File(localThemeDir, sanitizeSegment(fileName)).writeText(text, Charsets.UTF_8)
                    }
                }

                // visual サブフォルダを取得
                val subFolders = GoogleDriveClient.listSubfoldersDirect(session.accessToken, folderId)
                val visualSub = subFolders.firstOrNull { it.second.trim().equals("visual", ignoreCase = true) }
                if (visualSub != null) {
                    val localVisualDir = File(localThemeDir, "visual")
                    if (!localVisualDir.exists()) localVisualDir.mkdirs()

                    val visualFiles = GoogleDriveClient.listFolderFilesDirect(session.accessToken, visualSub.first)
                    val remoteVisualNames = mutableSetOf<String>()
                    visualFiles.forEach { (fileName, fileId) ->
                        if (isSupportedTextAsset(fileName)) {
                            val safeName = sanitizeSegment(fileName)
                            remoteVisualNames.add(safeName)
                            val text = GoogleDriveClient.downloadFileTextDirect(session.accessToken, fileId)
                            File(localVisualDir, safeName).writeText(text, Charsets.UTF_8)
                        }
                    }
                    // 消された古いファイルを掃除
                    localVisualDir.listFiles()?.forEach { f ->
                        if (f.isFile && f.name !in remoteVisualNames) {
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

            // 現在選択中のテーマが存在しなくなったらデフォルトへ戻す
            val current = getActiveVisualThemeId(app)
            if (current != THEME_ID_DEFAULT && current !in syncedIds) {
                setActiveVisualThemeId(app, THEME_ID_DEFAULT)
            }

            ThemeSyncResult(
                syncedThemeCount = syncedCount,
                message = "${syncedCount}件のテーマを Drive から同期しました"
            )
        }
    }

    /**
     * 設定画面やビジュアル画面から呼び出せるフルスクリーン風のダーク UI テーマ選択・同期シート。
     */
    fun showThemePickerDialog(
        context: Context,
        onThemeChanged: (() -> Unit)? = null
    ) {
        val bgMain = Color.parseColor("#0B0B0D")
        val bgCard = Color.parseColor("#18181B")
        val borderColor = Color.parseColor("#26262A")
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
            setPadding(dp(16), dp(12), dp(16), dp(8))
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
            setPadding(dp(20), dp(4), dp(20), dp(32))
        }
        body.addView(TextView(context).apply {
            text = "テーマ・UIプリセット"
            textSize = 26f
            setTextColor(textPrimary)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        })
        val statusText = TextView(context).apply {
            text = "My digital record/themes から同期したUIを切り替えられます"
            textSize = 13f
            setTextColor(textSecondary)
            setPadding(0, dp(4), 0, dp(18))
        }
        body.addView(statusText)

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listContainer)

        fun rebuildList() {
            listContainer.removeAllViews()
            val activeId = getActiveVisualThemeId(context)
            val themes = listInstalledThemes(context)

            fun addThemeCard(
                id: String,
                title: String,
                desc: String,
                badge: String,
                enabled: Boolean
            ) {
                val selected = activeId == id
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedBg(
                        fill = if (selected) Color.parseColor("#21161C") else bgCard,
                        radiusDp = 18,
                        strokeDp = if (selected) 2 else 1,
                        strokeColor = if (selected) accentPink else borderColor
                    )
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = dp(12)
                    }
                    alpha = if (enabled) 1f else 0.55f
                }

                val topRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                topRow.addView(TextView(context).apply {
                    text = title
                    textSize = 16f
                    setTextColor(textPrimary)
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                topRow.addView(TextView(context).apply {
                    text = if (selected) "使用中" else badge
                    textSize = 11.5f
                    setTextColor(if (selected) Color.WHITE else accentCyan)
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                    background = roundedBg(
                        if (selected) accentPink else Color.parseColor("#1D2A33"),
                        12
                    )
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                })
                card.addView(topRow)

                card.addView(TextView(context).apply {
                    text = desc
                    textSize = 12.5f
                    setTextColor(textSecondary)
                    setPadding(0, dp(6), 0, 0)
                })

                if (enabled) {
                    card.setOnClickListener {
                        setActiveVisualThemeId(context, id)
                        rebuildList()
                        onThemeChanged?.invoke()
                        Toast.makeText(context, "テーマを「$title」に切り替えました", Toast.LENGTH_SHORT).show()
                    }
                }
                listContainer.addView(card)
            }

            // 1. 組み込みデフォルト（軽量ネイティブUI）
            addThemeCard(
                id = THEME_ID_DEFAULT,
                title = "デフォルト（軽量ネイティブUI）",
                desc = "アプリ内蔵の高速グリッド＆一覧UI。カスタムテーマに問題が出たときもいつでもここに戻せます。",
                badge = "内蔵",
                enabled = true
            )

            // 2. Drive 同期済みテーマ
            if (themes.isEmpty()) {
                listContainer.addView(TextView(context).apply {
                    text = "まだ Drive から同期されたテーマがありません。\n右上の「↻ Drive同期」を押すと My digital record/themes から取得します。"
                    textSize = 13f
                    setTextColor(textSecondary)
                    setPadding(dp(6), dp(8), dp(6), dp(8))
                })
            } else {
                themes.forEach { t ->
                    addThemeCard(
                        id = t.id,
                        title = t.name,
                        desc = "${t.description}\n(ビジュアル対応 · v${t.version})",
                        badge = "3D / Web",
                        enabled = t.hasVisualTheme
                    )
                }
            }
        }

        rebuildList()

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
                    rebuildList()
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
}
