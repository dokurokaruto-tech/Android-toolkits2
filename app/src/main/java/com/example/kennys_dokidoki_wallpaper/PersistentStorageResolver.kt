package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class StorageLocationMode(val wireName: String) {
    AUTO("auto"),
    INTERNAL("internal"),
    SD_CARD("sd_card");

    companion object {
        fun fromWire(raw: String?): StorageLocationMode = when (raw) {
            INTERNAL.wireName -> INTERNAL
            SD_CARD.wireName -> SD_CARD
            else -> AUTO
        }
    }
}

data class StorageStatusSummary(
    val mode: StorageLocationMode,
    val hasAllFilesAccess: Boolean,
    val activeRootDir: File,
    val internalRootDir: File,
    val sdCardRootDir: File?,
    val internalDataCount: Int,
    val sdCardDataCount: Int,
    val legacyAppDataCount: Int
)

/**
 * アンインストール後も残る共有外部ストレージ（内部ストレージ / SDカード）の固定フォルダ
 * `<VolumeRoot>/MyDigitalRecord/` を管理するストレージ抽象化層。
 *
 *   AUTO モード時は内部ストレージと SD カードの両方を検査し、
 *   既存コンテンツが存在するボリュームを自動判別して復元する。
 */
internal object PersistentStorageResolver {

    private const val PREFS_NAME = "persistent_storage_prefs"
    private const val KEY_MODE = "storage_location_mode"
    private const val APP_STORAGE_DIR_NAME = "MyDigitalRecord"
    private const val DIR_MUSIC = "music"
    private const val DIR_AUDIO = "audio"
    private const val DIR_ART = "art"
    private const val DIR_VISUAL = "visual"
    private const val DIR_IMAGES = "images"
    private const val DIR_THUMBS = "thumbnails"
    private const val DIR_VAULT = "vault"
    private const val FILE_VISUAL_DATA = "images_and_sets.json"
    private const val LEGACY_APP_DATA_DIR = "app_data"
    private const val LEGACY_VAULT_IMAGES = "vault_restored/images"
    private const val LEGACY_VAULT_THUMBS = "vault_restored/thumbnails"
    private const val LEGACY_MANIFEST = "drive_vault_manifest.json"
    private const val ANDROID_DATA_MARKER = "/Android/data/"

    fun getMode(context: Context): StorageLocationMode {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return StorageLocationMode.fromWire(prefs.getString(KEY_MODE, StorageLocationMode.AUTO.wireName))
    }

    fun setMode(context: Context, mode: StorageLocationMode) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_MODE, mode.wireName).apply()
        PersistentSyncConfigStore.saveCurrentConfig(app)
    }

    fun hasAllFilesAccess(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager()
        }
        return true
    }

    fun createAllFilesPermissionIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
        }
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
    }

    fun internalBaseDir(): File = File(Environment.getExternalStorageDirectory(), APP_STORAGE_DIR_NAME)

    fun sdCardBaseDir(context: Context): File? {
        val sdRoot = detectRemovableRoot(context.applicationContext) ?: return null
        return File(sdRoot, APP_STORAGE_DIR_NAME)
    }

    /** 現在の設定・権限・既存データに基づいてアクティブなベースディレクトリを返す */
    fun resolveBaseDir(context: Context): File {
        val app = context.applicationContext
        if (!hasAllFilesAccess()) {
            return app.filesDir
        }
        val internalDir = internalBaseDir()
        val sdDir = sdCardBaseDir(app)
        return when (getMode(app)) {
            StorageLocationMode.INTERNAL -> internalDir
            StorageLocationMode.SD_CARD -> sdDir ?: internalDir
            StorageLocationMode.AUTO -> selectAutoBaseDir(internalDir, sdDir)
        }
    }

    fun musicDir(context: Context): File =
        File(resolveBaseDir(context), DIR_MUSIC).apply { mkdirs() }

    fun musicAudioDir(context: Context): File = File(musicDir(context), DIR_AUDIO).apply { mkdirs() }

    fun musicArtDir(context: Context): File = File(musicDir(context), DIR_ART).apply { mkdirs() }

    fun visualImagesDir(context: Context): File =
        File(File(resolveBaseDir(context), DIR_VISUAL), DIR_IMAGES).apply { mkdirs() }

    fun visualThumbsDir(context: Context): File =
        File(File(resolveBaseDir(context), DIR_VISUAL), DIR_THUMBS).apply { mkdirs() }

    /** 壁紙の全画像・セット定義 JSON の永続パス（旧 filesDir にのみ存在すれば自動コピー移行する） */
    fun visualDataFile(context: Context): File {
        val app = context.applicationContext
        val targetDir = File(resolveBaseDir(app), DIR_VISUAL).apply { mkdirs() }
        val targetFile = File(targetDir, FILE_VISUAL_DATA)
        if (targetFile.isFile) {
            return targetFile
        }
        val legacyFile = File(File(app.filesDir, LEGACY_APP_DATA_DIR), FILE_VISUAL_DATA)
        if (legacyFile.isFile && targetFile.canonicalPath != legacyFile.canonicalPath) {
            runCatching { legacyFile.copyTo(targetFile, overwrite = false) }
        }
        return targetFile
    }

    fun vaultManifestFile(context: Context): File {
        val app = context.applicationContext
        val targetDir = File(resolveBaseDir(app), DIR_VAULT).apply { mkdirs() }
        val targetFile = File(targetDir, LEGACY_MANIFEST)
        if (targetFile.isFile) {
            return targetFile
        }
        val legacyFile = File(app.filesDir, LEGACY_MANIFEST)
        if (legacyFile.isFile && targetFile.canonicalPath != legacyFile.canonicalPath) {
            runCatching { legacyFile.copyTo(targetFile, overwrite = false) }
        }
        return targetFile
    }

    /**
     * 記録されていた絶対パスが消えている場合（再インストールやストレージ切替後）、
     * 現在の共有フォルダ配下の同名ファイルへ透過的に再解決する。
     */
    fun resolveExistingFile(recordedPath: String?, fallbackDir: File): File? {
        if (recordedPath.isNullOrBlank()) {
            return null
        }
        val direct = File(recordedPath)
        if (direct.isFile) {
            return direct
        }
        val byName = File(fallbackDir, direct.name)
        if (byName.isFile) {
            return byName
        }
        return null
    }

    fun getStatusSummary(context: Context): StorageStatusSummary {
        val app = context.applicationContext
        val internalDir = internalBaseDir()
        val sdDir = sdCardBaseDir(app)
        val hasAccess = hasAllFilesAccess()
        val active = resolveBaseDir(app)
        return StorageStatusSummary(
            mode = getMode(app),
            hasAllFilesAccess = hasAccess,
            activeRootDir = active,
            internalRootDir = internalDir,
            sdCardRootDir = sdDir,
            internalDataCount = if (hasAccess) countUserContentFiles(internalDir) else 0,
            sdCardDataCount = if (hasAccess && sdDir != null) countUserContentFiles(sdDir) else 0,
            legacyAppDataCount = countLegacyAppFiles(app)
        )
    }

    /** アプリ専用領域 (filesDir) に残っている既存コンテンツを現在の共有フォルダへ安全にコピー移行する */
    fun migrateLegacyAppData(context: Context): Int {
        val app = context.applicationContext
        if (!hasAllFilesAccess()) {
            return 0
        }
        val targetBase = resolveBaseDir(app)
        if (targetBase.canonicalPath == app.filesDir.canonicalPath) {
            return 0
        }
        var copied = 0
        copied += copyDirectoryMissing(
            src = File(app.filesDir, DIR_MUSIC),
            dst = File(targetBase, DIR_MUSIC)
        )
        copied += copyDirectoryMissing(
            src = File(app.filesDir, LEGACY_VAULT_IMAGES),
            dst = File(File(targetBase, DIR_VISUAL), DIR_IMAGES)
        )
        copied += copyDirectoryMissing(
            src = File(app.filesDir, LEGACY_VAULT_THUMBS),
            dst = File(File(targetBase, DIR_VISUAL), DIR_THUMBS)
        )
        val legacyManifest = File(app.filesDir, LEGACY_MANIFEST)
        val targetManifest = File(File(targetBase, DIR_VAULT), LEGACY_MANIFEST)
        if (legacyManifest.isFile && !targetManifest.exists()) {
            targetManifest.parentFile?.mkdirs()
            runCatching {
                legacyManifest.copyTo(targetManifest, overwrite = false)
                copied++
            }
        }
        val legacyVisualData = File(File(app.filesDir, LEGACY_APP_DATA_DIR), FILE_VISUAL_DATA)
        val targetVisualData = File(File(targetBase, DIR_VISUAL), FILE_VISUAL_DATA)
        if (legacyVisualData.isFile && !targetVisualData.exists()) {
            targetVisualData.parentFile?.mkdirs()
            runCatching {
                legacyVisualData.copyTo(targetVisualData, overwrite = false)
                copied++
            }
        }
        return copied
    }

    fun showSettingsDialog(context: Context, onChanged: () -> Unit = {}) {
        val summary = getStatusSummary(context)
        val dp = context.resources.displayMetrics.density
        val pad = (18 * dp).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * dp).toInt(), pad, 0)
        }

        val permText = TextView(context).apply {
            textSize = 13f
            if (summary.hasAllFilesAccess) {
                text = "● 外部ストレージアクセス許可済み\n現在の保存先: ${summary.activeRootDir.absolutePath}"
                setTextColor(Color.parseColor("#86EFAC"))
            } else {
                text = "● 外部ストレージアクセス未許可（現在はアプリ内領域へ保存中）\nアンインストール後もデータを残すには下のボタンから権限を許可してください。"
                setTextColor(Color.parseColor("#FCA5A5"))
            }
        }
        container.addView(permText)

        if (!summary.hasAllFilesAccess) {
            val btnPerm = MaterialButton(context).apply {
                text = "全ファイルアクセス権限を許可する"
                setOnClickListener {
                    runCatching { context.startActivity(createAllFilesPermissionIntent(context)) }
                }
            }
            container.addView(btnPerm)
        }

        val infoText = TextView(context).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#CAC4D0"))
            setPadding(0, (10 * dp).toInt(), 0, (6 * dp).toInt())
            val sdLabel = if (summary.sdCardRootDir != null) {
                "SDカード: ${summary.sdCardRootDir.absolutePath}（検出データ ${summary.sdCardDataCount} 件）"
            } else {
                "SDカード: 未検出"
            }
            text = "内部ストレージ: ${summary.internalRootDir.absolutePath}（検出データ ${summary.internalDataCount} 件）\n$sdLabel"
        }
        container.addView(infoText)

        val radioGroup = RadioGroup(context)
        val rbAuto = RadioButton(context).apply {
            id = 1
            text = "自動検出（おすすめ：既存データがある側を自動復元）"
        }
        val rbInternal = RadioButton(context).apply {
            id = 2
            text = "内部ストレージ (/MyDigitalRecord)"
        }
        val rbSd = RadioButton(context).apply {
            id = 3
            text = if (summary.sdCardRootDir != null) {
                "SDカード (/MyDigitalRecord)"
            } else {
                "SDカード（未挿入のため内部へフォールバック）"
            }
        }
        radioGroup.addView(rbAuto)
        radioGroup.addView(rbInternal)
        radioGroup.addView(rbSd)
        when (summary.mode) {
            StorageLocationMode.AUTO -> radioGroup.check(rbAuto.id)
            StorageLocationMode.INTERNAL -> radioGroup.check(rbInternal.id)
            StorageLocationMode.SD_CARD -> radioGroup.check(rbSd.id)
        }
        container.addView(radioGroup)

        if (summary.hasAllFilesAccess && summary.legacyAppDataCount > 0) {
            val btnMigrate = MaterialButton(context).apply {
                text = "旧アプリ内データ (${summary.legacyAppDataCount} 件) を共有フォルダへ移行"
                setOnClickListener {
                    isEnabled = false
                    text = "移行中..."
                    CoroutineScope(Dispatchers.Main.immediate).launch {
                        val moved = withContext(Dispatchers.IO) {
                            migrateLegacyAppData(context)
                        }
                        Toast.makeText(
                            context,
                            "${moved} 件のファイルを共有フォルダへ移行しました",
                            Toast.LENGTH_LONG
                        ).show()
                        MusicLibraryStore.reloadFromStorage(context)
                        DataManager.loadData(context, forceReload = true)
                        onChanged()
                        text = "移行完了 (${moved} 件)"
                    }
                }
            }
            container.addView(btnMigrate)
        }

        MaterialAlertDialogBuilder(context)
            .setTitle("コンテンツ保存先ストレージ設定")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val nextMode = when (radioGroup.checkedRadioButtonId) {
                    rbInternal.id -> StorageLocationMode.INTERNAL
                    rbSd.id -> StorageLocationMode.SD_CARD
                    else -> StorageLocationMode.AUTO
                }
                setMode(context, nextMode)
                MusicLibraryStore.reloadFromStorage(context)
                DataManager.loadData(context, forceReload = true)
                Toast.makeText(
                    context,
                    "保存先を更新しました: ${resolveBaseDir(context).absolutePath}",
                    Toast.LENGTH_LONG
                ).show()
                onChanged()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun selectAutoBaseDir(internalDir: File, sdDir: File?): File {
        if (sdDir == null) {
            return internalDir
        }
        val internalCount = countUserContentFiles(internalDir)
        val sdCount = countUserContentFiles(sdDir)
        if (sdCount > internalCount) {
            return sdDir
        }
        return internalDir
    }

    private fun detectRemovableRoot(app: Context): File? {
        val dirs = app.getExternalFilesDirs(null)
        val primaryPath = Environment.getExternalStorageDirectory().absolutePath
        for (dir in dirs) {
            if (dir == null) {
                continue
            }
            val fullPath = dir.absolutePath
            val markerIdx = fullPath.indexOf(ANDROID_DATA_MARKER)
            if (markerIdx <= 0) {
                continue
            }
            val rootPath = fullPath.substring(0, markerIdx)
            if (rootPath == primaryPath) {
                continue
            }
            val rootFile = File(rootPath)
            if (rootFile.isDirectory && rootFile.canRead()) {
                return rootFile
            }
        }
        return null
    }

    private fun hasMusicData(dir: File): Boolean {
        if (File(dir, "library.json").isFile) {
            return true
        }
        val audioDir = File(dir, DIR_AUDIO)
        return audioDir.isDirectory && (audioDir.listFiles()?.isNotEmpty() == true)
    }

    private fun countUserContentFiles(baseDir: File): Int {
        if (!baseDir.isDirectory) {
            return 0
        }
        var total = 0
        total += File(File(baseDir, DIR_MUSIC), DIR_AUDIO).listFiles()?.count { it.isFile } ?: 0
        total += File(File(baseDir, DIR_VISUAL), DIR_IMAGES).listFiles()?.count { it.isFile } ?: 0
        if (File(File(baseDir, DIR_MUSIC), "library.json").isFile) {
            total += 1
        }
        return total
    }

    private fun countLegacyAppFiles(app: Context): Int {
        var total = 0
        total += File(File(app.filesDir, DIR_MUSIC), DIR_AUDIO).listFiles()?.count { it.isFile } ?: 0
        total += File(app.filesDir, LEGACY_VAULT_IMAGES).listFiles()?.count { it.isFile } ?: 0
        return total
    }

    private fun copyDirectoryMissing(src: File, dst: File): Int {
        if (!src.isDirectory) {
            return 0
        }
        dst.mkdirs()
        var count = 0
        val children = src.listFiles() ?: return 0
        for (child in children) {
            val target = File(dst, child.name)
            if (child.isDirectory) {
                count += copyDirectoryMissing(child, target)
            } else if (child.isFile && !target.exists()) {
                runCatching {
                    child.copyTo(target, overwrite = false)
                    count++
                }
            }
        }
        return count
    }
}
