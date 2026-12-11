package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Terminal Storage Bridge のパス検証・カテゴリ分類・JSON パースを担う純粋ポリシー。
 * Android フレームワークに依存せず単体テスト可能。
 */
internal object TerminalBridgePolicy {

    const val MAX_INDEX_SINGLE_BYTES = 8 * 1024 * 1024 // 8MB 超なら 9MB 未満チャンクへ自動分割
    const val DEFAULT_CHUNK_MB = 9.0
    const val DUPLICATE_MIN_BYTES = 1024L * 1024L // 1MB 以上を重複候補の対象
    const val TRASH_DIR_NAME = ".lunarterminal-trash"

    private val BLOCKED_PREFIXES = listOf(
        "android/data",
        "android/obb",
        "android/media",
        ".lunarterminal-trash",
        ".git"
    )

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp", "dng", "avif")
    private val VIDEO_EXTS = setOf("mp4", "mkv", "mov", "avi", "webm", "m4v", "3gp", "ts")
    private val AUDIO_EXTS = setOf("mp3", "ogg", "flac", "wav", "m4a", "aac", "opus", "wma")
    private val DOC_EXTS = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "json", "xml", "epub")
    private val ARCHIVE_EXTS = setOf("zip", "7z", "rar", "tar", "gz", "bz2", "xz")
    private val APK_EXTS = setOf("apk", "apks", "xapk", "aab")

    fun classifyCategory(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return when (ext) {
            in IMAGE_EXTS -> "Images"
            in VIDEO_EXTS -> "Video"
            in AUDIO_EXTS -> "Audio"
            in DOC_EXTS -> "Documents"
            in ARCHIVE_EXTS -> "Archives"
            in APK_EXTS -> "Apps"
            else -> "Other"
        }
    }

    fun isImageFileName(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in IMAGE_EXTS
    }

    fun normalizeRelativePath(rawPath: String): String? {
        val cleaned = rawPath.trim()
            .replace('\\', '/')
            .removePrefix("/storage/emulated/0/")
            .removePrefix("/sdcard/")
            .trimStart('/')
        if (cleaned.isBlank()) return null
        val segments = cleaned.split('/')
        if (segments.any { it.isBlank() || it == "." || it == ".." }) return null
        val normalized = segments.joinToString("/")
        val lower = normalized.lowercase(Locale.US)
        if (BLOCKED_PREFIXES.any { lower == it || lower.startsWith("$it/") }) {
            return null
        }
        return normalized
    }

    fun resolveSafeFile(storageRoot: File, rawRelativePath: String): File? {
        val rel = normalizeRelativePath(rawRelativePath) ?: return null
        return try {
            val rootCanonical = storageRoot.canonicalFile
            val target = File(rootCanonical, rel).canonicalFile
            val rootPrefix = rootCanonical.path.trimEnd(File.separatorChar) + File.separator
            if (target.path.startsWith(rootPrefix)) target else null
        } catch (_: Exception) {
            null
        }
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L * 1024L ->
                String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
            safe >= 1024L * 1024L ->
                String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L ->
                String.format(Locale.US, "%.1f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    fun parseCleanupPlan(jsonText: String): TerminalCleanupPlan {
        val root = JSONObject(jsonText)
        val planId = root.optString("planId", "").ifBlank {
            "plan_${System.currentTimeMillis()}"
        }
        val title = root.optString("title", "クリーンアップ提案")
        val note = root.optString("note", "")
        val createdAtMs = root.optLong("createdAtMs", System.currentTimeMillis())
        val itemsArr = root.optJSONArray("items") ?: JSONArray()
        val items = mutableListOf<TerminalCleanupItem>()
        for (i in 0 until itemsArr.length()) {
            val obj = itemsArr.optJSONObject(i) ?: continue
            val rawPath = obj.optString("path", "")
            val safePath = normalizeRelativePath(rawPath) ?: continue
            items.add(
                TerminalCleanupItem(
                    relativePath = safePath,
                    reason = obj.optString("reason", "整理候補"),
                    sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                    category = obj.optString("category", classifyCategory(safePath))
                )
            )
        }
        return TerminalCleanupPlan(
            planId = planId,
            title = title,
            note = note,
            createdAtMs = createdAtMs,
            items = items
        )
    }

    fun parseInspectRequest(jsonText: String): TerminalInspectRequest {
        val root = JSONObject(jsonText)
        val requestId = root.optString("requestId", "").ifBlank {
            "inspect_${System.currentTimeMillis()}"
        }
        val itemsArr = root.optJSONArray("items") ?: JSONArray()
        val items = mutableListOf<TerminalInspectItem>()
        for (i in 0 until itemsArr.length()) {
            val obj = itemsArr.optJSONObject(i) ?: continue
            val safePath = normalizeRelativePath(obj.optString("path", "")) ?: continue
            val mode = obj.optString("mode", "auto").lowercase(Locale.US)
            items.add(
                TerminalInspectItem(
                    relativePath = safePath,
                    mode = mode,
                    maxSide = obj.optInt("maxSide", 1024).coerceIn(256, 2048)
                )
            )
        }
        return TerminalInspectRequest(requestId = requestId, items = items)
    }
}

data class TerminalStorageOverview(
    val totalBytes: Long,
    val freeBytes: Long,
    val usedBytes: Long,
    val lunarAppFilesBytes: Long,
    val lunarAppCacheBytes: Long,
    val lunarExternalFilesBytes: Long,
    val trashCount: Int,
    val trashBytes: Long
) {
    val usedPercent: Int
        get() = if (totalBytes <= 0L) 0 else ((usedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)

    val lunarTotalBytes: Long
        get() = lunarAppFilesBytes + lunarAppCacheBytes + lunarExternalFilesBytes
}

data class TerminalScanUploadResult(
    val scannedFiles: Int,
    val scannedDirs: Int,
    val totalScannedBytes: Long,
    val duplicateGroupCount: Int,
    val uploadedParts: Int,
    val drivePathLabel: String,
    val copyMessage: String
)

data class TerminalCleanupItem(
    val relativePath: String,
    val reason: String,
    val sizeBytes: Long,
    val category: String
)

data class TerminalCleanupPlan(
    val planId: String,
    val title: String,
    val note: String,
    val createdAtMs: Long,
    val items: List<TerminalCleanupItem>
)

data class TerminalInspectItem(
    val relativePath: String,
    val mode: String,
    val maxSide: Int
)

data class TerminalInspectRequest(
    val requestId: String,
    val items: List<TerminalInspectItem>
)

data class TerminalInboxStatus(
    val cleanupPlan: TerminalCleanupPlan?,
    val cleanupPlanFileId: String?,
    val inspectRequest: TerminalInspectRequest?,
    val inspectRequestFileId: String?
)

data class TerminalTrashItem(
    val id: String,
    val originalRelativePath: String,
    val trashedFileName: String,
    val sizeBytes: Long,
    val trashedAtMs: Long,
    val reason: String
)

data class TerminalCleanupApplyResult(
    val movedCount: Int,
    val skippedCount: Int,
    val reclaimedBytes: Long
)

data class TerminalInspectFulfillResult(
    val uploadedCount: Int,
    val skippedCount: Int,
    val copyMessage: String
)

internal object TerminalBridgePrefs {
    private const val PREF_NAME = "lunar_terminal_bridge_prefs"
    private const val KEY_ENABLED = "bridge_enabled"
    private const val KEY_LAST_SCAN_MS = "last_scan_ms"
    private const val KEY_LAST_SCAN_SUMMARY = "last_scan_summary"
    private const val KEY_LIVE_PUBLIC_URL = "live_public_url"
    private const val KEY_LIVE_BIND_ALL = "live_bind_all"
    private const val KEY_LIVE_READ_ONLY = "live_read_only"
    private const val KEY_LAST_LIVE_CMD_ID = "last_live_cmd_id"

    fun isBridgeEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setBridgeEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    fun getLastScanTimeMs(context: Context): Long =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_SCAN_MS, 0L)

    fun getLastScanSummary(context: Context): String =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_SCAN_SUMMARY, "") ?: ""

    fun saveLastScan(context: Context, timeMs: Long, summary: String) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_SCAN_MS, timeMs)
            .putString(KEY_LAST_SCAN_SUMMARY, summary)
            .apply()
    }

    fun getPublicUrl(context: Context): String =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LIVE_PUBLIC_URL, "") ?: ""

    fun setPublicUrl(context: Context, url: String) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LIVE_PUBLIC_URL, url.trim())
            .apply()
    }

    fun isBindAllInterfaces(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LIVE_BIND_ALL, true)

    fun setBindAllInterfaces(context: Context, bindAll: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LIVE_BIND_ALL, bindAll)
            .apply()
    }

    fun isLiveReadOnly(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LIVE_READ_ONLY, true)

    fun setLiveReadOnly(context: Context, readOnly: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LIVE_READ_ONLY, readOnly)
            .apply()
    }

    fun getLastLiveCmdId(context: Context): String =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_LIVE_CMD_ID, "") ?: ""

    fun setLastLiveCmdId(context: Context, cmdId: String) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_LIVE_CMD_ID, cmdId)
            .apply()
    }
}

/**
 * LunarTerminal の「Terminal（データ受け渡し飛行場）」中核エンジン。
 *
 * Google Drive 配下の構成:
 * - My digital record/terminal/index/     … スマホの軽量ストレージ索引 (storage_index.json / 9MB分割)
 * - My digital record/terminal/inbox/     … Gemini からのリクエスト (cleanup_plan.json / inspect_request.json)
 * - My digital record/terminal/outbox/    … 実行結果・サムネイル・分割ファイル返却先
 */
internal object TerminalBridgeEngine {

    private const val MAX_SCAN_FILES = 80_000
    private const val MAX_LARGEST_FILES = 200
    private const val MAX_TEXT_INSPECT_BYTES = 64 * 1024

    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }

    fun storageRoot(): File = Environment.getExternalStorageDirectory()

    private fun trashRoot(context: Context): File {
        val primary = File(storageRoot(), TerminalBridgePolicy.TRASH_DIR_NAME)
        return if (hasAllFilesAccess()) {
            primary
        } else {
            File(context.applicationContext.getExternalFilesDir(null) ?: context.filesDir, "terminal_trash")
        }
    }

    private fun trashManifestFile(context: Context): File = File(trashRoot(context), "trash_manifest.json")

    suspend fun loadStorageOverview(context: Context): TerminalStorageOverview = withContext(Dispatchers.IO) {
        val root = storageRoot()
        var total = 0L
        var free = 0L
        try {
            val stat = StatFs(root.path)
            total = stat.totalBytes
            free = stat.availableBytes
        } catch (_: Exception) {
        }
        val used = (total - free).coerceAtLeast(0L)

        val app = context.applicationContext
        val internalFiles = dirSizeQuick(app.filesDir)
        val internalCache = dirSizeQuick(app.cacheDir)
        val extFiles = app.getExternalFilesDir(null)?.let { dirSizeQuick(it) } ?: 0L
        val trashItems = listTrashItems(app)
        val trashBytes = trashItems.sumOf { it.sizeBytes }

        TerminalStorageOverview(
            totalBytes = total,
            freeBytes = free,
            usedBytes = used,
            lunarAppFilesBytes = internalFiles,
            lunarAppCacheBytes = internalCache,
            lunarExternalFilesBytes = extFiles,
            trashCount = trashItems.size,
            trashBytes = trashBytes
        )
    }

    private fun dirSizeQuick(dir: File, maxDepth: Int = 8): Long {
        if (!dir.exists() || maxDepth < 0) return 0L
        if (dir.isFile) return dir.length()
        var sum = 0L
        val children = dir.listFiles() ?: return 0L
        for (c in children) {
            sum += if (c.isDirectory) dirSizeQuick(c, maxDepth - 1) else c.length()
        }
        return sum
    }

    internal suspend fun <T> withDriveTerminal(
        context: Context,
        block: suspend (accessToken: String, terminalFolderId: String) -> T
    ): T {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 同期設定が未設定です。設定画面から接続してください。")
        }
        val rootFolderId = DriveRootResolver.getRootFolderId(app)
            ?: throw IOException("My digital record ルートフォルダが未設定です。")
        return DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            val deviceId = DeviceProfileStore.getDeviceId(app)
            val terminalId = DeviceProfileStore.ensureDeviceTerminalFolder(
                accessToken = session.accessToken,
                rootFolderId = rootFolderId,
                deviceId = deviceId
            )
            runCatching {
                DeviceProfileStore.syncRegistryIfNeeded(
                    context = app,
                    accessToken = session.accessToken,
                    rootFolderId = rootFolderId,
                    liveBridgeOnline = TerminalBridgeService.isRunning,
                    screenAgentArmed = LunarScreenAgentService.isArmed,
                    force = false
                )
            }
            block(session.accessToken, terminalId)
        }
    }

    /**
     * スマホの共有ストレージ＋LunarTerminal内部ストレージをスキャンし、
     * 軽量な索引 JSON を My digital record/terminal/index へアップロードする。
     * 8MB 超になった場合は自動的に 9MB 以下に分割送信する。
     */
    suspend fun scanAndUploadIndex(
        context: Context,
        onProgress: (percent: Int, status: String) -> Unit,
        onLog: (String) -> Unit
    ): TerminalScanUploadResult = withContext(Dispatchers.IO) {
        if (!hasAllFilesAccess()) {
            throw IOException("「すべてのファイルへのアクセス」権限が必要です。")
        }

        val root = storageRoot()
        val rootPathPrefix = root.absolutePath.trimEnd(File.separatorChar) + File.separator
        onProgress(5, "ストレージ情報を取得中...")
        val overview = loadStorageOverview(context)

        val folderBytes = HashMap<String, Long>()
        val folderCounts = HashMap<String, Int>()
        val categoryBytes = HashMap<String, Long>()
        val categoryCounts = HashMap<String, Int>()
        val sizeBuckets = HashMap<Long, MutableList<ScannedEntry>>()
        val allEntries = ArrayList<ScannedEntry>(4096)

        var scannedDirs = 0
        var totalBytes = 0L
        var truncated = false

        val stack = ArrayDeque<File>()
        stack.add(root)
        onLog("スキャン開始: ${root.absolutePath}")

        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            scannedDirs++
            val children = dir.listFiles() ?: continue
            for (child in children) {
                val rel = child.absolutePath.removePrefix(rootPathPrefix).replace('\\', '/')
                val lowerRel = rel.lowercase(Locale.US)
                if (lowerRel == "android/data" || lowerRel == "android/obb" ||
                    lowerRel == TerminalBridgePolicy.TRASH_DIR_NAME ||
                    lowerRel.startsWith("android/data/") || lowerRel.startsWith("android/obb/") ||
                    lowerRel.startsWith("${TerminalBridgePolicy.TRASH_DIR_NAME}/")
                ) {
                    continue
                }
                if (child.isDirectory) {
                    stack.add(child)
                } else if (child.isFile) {
                    if (allEntries.size >= MAX_SCAN_FILES) {
                        truncated = true
                        break
                    }
                    val len = child.length().coerceAtLeast(0L)
                    val mtime = child.lastModified()
                    val cat = TerminalBridgePolicy.classifyCategory(child.name)
                    val entry = ScannedEntry(rel, len, mtime, cat)
                    allEntries.add(entry)
                    totalBytes += len

                    categoryBytes[cat] = (categoryBytes[cat] ?: 0L) + len
                    categoryCounts[cat] = (categoryCounts[cat] ?: 0) + 1

                    // 第1階層・第2階層フォルダ別集計
                    val parts = rel.split('/')
                    val topKey = if (parts.size > 1) parts[0] else "(root)"
                    folderBytes[topKey] = (folderBytes[topKey] ?: 0L) + len
                    folderCounts[topKey] = (folderCounts[topKey] ?: 0) + 1
                    if (parts.size > 2) {
                        val subKey = "${parts[0]}/${parts[1]}"
                        folderBytes[subKey] = (folderBytes[subKey] ?: 0L) + len
                        folderCounts[subKey] = (folderCounts[subKey] ?: 0) + 1
                    }

                    if (len >= TerminalBridgePolicy.DUPLICATE_MIN_BYTES) {
                        sizeBuckets.getOrPut(len) { mutableListOf() }.add(entry)
                    }

                    if (allEntries.size % 2000 == 0) {
                        onProgress(35, "スキャン中... (${allEntries.size} 件)")
                    }
                }
            }
            if (truncated) break
        }

        onProgress(55, "重複候補と容量ランキングを集計中...")
        onLog("スキャン完了: ${allEntries.size} ファイル / ${TerminalBridgePolicy.formatBytes(totalBytes)}")

        // 重複候補（同サイズ1MB以上 → 先頭64KB＋末尾64KBの高速ハッシュで判定）
        val dupGroupsJson = JSONArray()
        var dupGroupCount = 0
        val potentialDupes = sizeBuckets.entries
            .filter { it.value.size >= 2 }
            .sortedByDescending { it.key * it.value.size }
            .take(150)

        for ((size, group) in potentialDupes) {
            val byHash = HashMap<String, MutableList<ScannedEntry>>()
            for (item in group) {
                val f = File(root, item.relativePath)
                val sig = fastPartialHash(f) ?: continue
                byHash.getOrPut(sig) { mutableListOf() }.add(item)
            }
            for ((sig, matched) in byHash) {
                if (matched.size >= 2) {
                    dupGroupCount++
                    val pathsArr = JSONArray()
                    matched.sortedBy { it.modifiedMs }.forEach { pathsArr.put(it.relativePath) }
                    dupGroupsJson.put(
                        JSONObject()
                            .put("sizeBytes", size)
                            .put("wastedBytes", size * (matched.size - 1))
                            .put("fastHash", sig)
                            .put("paths", pathsArr)
                    )
                }
            }
        }

        // 大容量ファイル上位200件
        val largestJson = JSONArray()
        allEntries.sortedByDescending { it.sizeBytes }.take(MAX_LARGEST_FILES).forEach { e ->
            largestJson.put(
                JSONObject()
                    .put("path", e.relativePath)
                    .put("sizeBytes", e.sizeBytes)
                    .put("modifiedMs", e.modifiedMs)
                    .put("category", e.category)
            )
        }

        // フォルダ別集計上位120件
        val foldersJson = JSONArray()
        folderBytes.entries.sortedByDescending { it.value }.take(120).forEach { (folder, bytes) ->
            foldersJson.put(
                JSONObject()
                    .put("folder", folder)
                    .put("sizeBytes", bytes)
                    .put("fileCount", folderCounts[folder] ?: 0)
            )
        }

        // カテゴリ集計
        val categoriesJson = JSONObject()
        for ((cat, bytes) in categoryBytes) {
            categoriesJson.put(
                cat,
                JSONObject()
                    .put("sizeBytes", bytes)
                    .put("fileCount", categoryCounts[cat] ?: 0)
            )
        }

        // 全ファイルコンパクト一覧 [path, sizeBytes, modifiedEpochSec]
        val compactFiles = JSONArray()
        for (e in allEntries) {
            compactFiles.put(
                JSONArray()
                    .put(e.relativePath)
                    .put(e.sizeBytes)
                    .put(e.modifiedMs / 1000L)
            )
        }

        val nowMs = System.currentTimeMillis()
        val indexObj = JSONObject()
            .put("schemaVersion", 1)
            .put("generatedAtMs", nowMs)
            .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("truncated", truncated)
            .put("scannedFiles", allEntries.size)
            .put("scannedDirs", scannedDirs)
            .put("totalScannedBytes", totalBytes)
            .put(
                "storageOverview",
                JSONObject()
                    .put("totalBytes", overview.totalBytes)
                    .put("usedBytes", overview.usedBytes)
                    .put("freeBytes", overview.freeBytes)
                    .put("lunarAppFilesBytes", overview.lunarAppFilesBytes)
                    .put("lunarAppCacheBytes", overview.lunarAppCacheBytes)
                    .put("lunarExternalFilesBytes", overview.lunarExternalFilesBytes)
                    .put("trashCount", overview.trashCount)
                    .put("trashBytes", overview.trashBytes)
            )
            .put("categories", categoriesJson)
            .put("topFolders", foldersJson)
            .put("largestFiles", largestJson)
            .put("duplicateCandidates", dupGroupsJson)
            .put("files", compactFiles)

        val payloadBytes = indexObj.toString().toByteArray(Charsets.UTF_8)
        onProgress(70, "Google Drive へ送信中 (${TerminalBridgePolicy.formatBytes(payloadBytes.size.toLong())})...")

        var uploadedParts = 1
        var drivePathLabel = ""
        withDriveTerminal(context) { accessToken, terminalId ->
            val indexFolderId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = terminalId,
                defaultName = "index",
                aliasNames = listOf("index", "Index")
            )
            // 受信・返却フォルダも事前に用意しておく
            GoogleDriveClient.ensureSubfolderDirect(accessToken, terminalId, "inbox", listOf("inbox", "Inbox"))
            GoogleDriveClient.ensureSubfolderDirect(accessToken, terminalId, "outbox", listOf("outbox", "Outbox"))

            if (payloadBytes.size <= TerminalBridgePolicy.MAX_INDEX_SINGLE_BYTES) {
                uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = indexFolderId,
                    fileName = "storage_index.json",
                    mimeType = "application/json",
                    bytes = payloadBytes
                )
                drivePathLabel = "${DeviceProfileStore.getDriveTerminalPathLabel(context)}/index/storage_index.json"
            } else {
                // 8MB 超なら 9MB 未満チャンクに自動分割（9MB 分割思想の融合）
                val chunkSize = 8 * 1024 * 1024
                val partsArr = JSONArray()
                var offset = 0
                var partIndex = 0
                while (offset < payloadBytes.size) {
                    partIndex++
                    val end = minOf(payloadBytes.size, offset + chunkSize)
                    val slice = payloadBytes.copyOfRange(offset, end)
                    val partName = String.format(Locale.US, "storage_index.json.%03d", partIndex)
                    val fid = uploadOrOverwrite(
                        accessToken = accessToken,
                        folderId = indexFolderId,
                        fileName = partName,
                        mimeType = "application/octet-stream",
                        bytes = slice
                    )
                    partsArr.put(
                        JSONObject()
                            .put("index", partIndex)
                            .put("name", partName)
                            .put("size", slice.size)
                            .put("driveFileId", fid)
                    )
                    offset = end
                }
                uploadedParts = partIndex
                val manifest = JSONObject()
                    .put("originalName", "storage_index.json")
                    .put("totalBytes", payloadBytes.size)
                    .put("partsCount", partIndex)
                    .put("parts", partsArr)
                    .put("createdAtMs", nowMs)
                uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = indexFolderId,
                    fileName = "storage_index_manifest.json",
                    mimeType = "application/json",
                    bytes = manifest.toString(2).toByteArray(Charsets.UTF_8)
                )
                drivePathLabel = "${DeviceProfileStore.getDriveTerminalPathLabel(context)}/index/storage_index_manifest.json ($partIndex 分割)"
            }
        }

        val summaryLine = "${allEntries.size}件 / 空き ${TerminalBridgePolicy.formatBytes(overview.freeBytes)}"
        TerminalBridgePrefs.saveLastScan(context, nowMs, summaryLine)
        onProgress(100, "索引の送信が完了しました")
        onLog("送信完了: $drivePathLabel")

        val copyMsg = "LunarTerminal から「$drivePathLabel」にスマホのストレージ索引（${allEntries.size}件・空き ${TerminalBridgePolicy.formatBytes(overview.freeBytes)}・重複候補 ${dupGroupCount}組）を送ったよ！容量圧迫の原因を分析して、削除候補の cleanup_plan.json や確認したいファイルの inspect_request.json を作って！"
        TerminalScanUploadResult(
            scannedFiles = allEntries.size,
            scannedDirs = scannedDirs,
            totalScannedBytes = totalBytes,
            duplicateGroupCount = dupGroupCount,
            uploadedParts = uploadedParts,
            drivePathLabel = drivePathLabel,
            copyMessage = copyMsg
        )
    }

    /**
     * My digital record/terminal/inbox/ を確認し、Gemini が置いた
     * cleanup_plan.json や inspect_request.json を取得する。
     */
    suspend fun checkInboxRequests(context: Context): TerminalInboxStatus = withContext(Dispatchers.IO) {
        withDriveTerminal(context) { accessToken, terminalId ->
            val inboxId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = terminalId,
                defaultName = "inbox",
                aliasNames = listOf("inbox", "Inbox")
            )
            val files = GoogleDriveClient.listFolderFilesDirect(accessToken, inboxId)
            val planId = files["cleanup_plan.json"]
            val inspectId = files["inspect_request.json"]

            val plan = if (!planId.isNullOrBlank()) {
                val text = GoogleDriveClient.downloadFileTextDirect(accessToken, planId)
                TerminalBridgePolicy.parseCleanupPlan(text)
            } else {
                null
            }
            val inspect = if (!inspectId.isNullOrBlank()) {
                val text = GoogleDriveClient.downloadFileTextDirect(accessToken, inspectId)
                TerminalBridgePolicy.parseInspectRequest(text)
            } else {
                null
            }
            TerminalInboxStatus(
                cleanupPlan = plan,
                cleanupPlanFileId = planId,
                inspectRequest = inspect,
                inspectRequestFileId = inspectId
            )
        }
    }

    /**
     * Gemini からの inspect_request.json に応じ、指定ファイルのサムネイル／テキスト抜粋／
     * 大容量 9MB 分割ファイルを My digital record/terminal/outbox/inspect/ へアップロードする。
     */
    suspend fun fulfillInspectRequest(
        context: Context,
        request: TerminalInspectRequest,
        onProgress: (percent: Int, status: String) -> Unit,
        onLog: (String) -> Unit
    ): TerminalInspectFulfillResult = withContext(Dispatchers.IO) {
        if (!hasAllFilesAccess()) {
            throw IOException("「すべてのファイルへのアクセス」権限が必要です。")
        }
        val root = storageRoot()
        var uploaded = 0
        var skipped = 0
        val reportArr = JSONArray()

        withDriveTerminal(context) { accessToken, terminalId ->
            val outboxId = GoogleDriveClient.ensureSubfolderDirect(accessToken, terminalId, "outbox", listOf("outbox"))
            val inspectOutId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken,
                outboxId,
                "inspect_${request.requestId}",
                listOf("inspect_${request.requestId}")
            )

            val total = request.items.size.coerceAtLeast(1)
            request.items.forEachIndexed { idx, item ->
                val pct = ((idx * 90) / total).coerceIn(5, 90)
                onProgress(pct, "確認データを準備中 (${idx + 1}/$total)")
                val file = TerminalBridgePolicy.resolveSafeFile(root, item.relativePath)
                if (file == null || !file.exists() || !file.isFile) {
                    skipped++
                    onLog("スキップ（見つかりません）: ${item.relativePath}")
                    return@forEachIndexed
                }

                val safeName = file.name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                val mode = if (item.mode == "auto") {
                    when {
                        TerminalBridgePolicy.isImageFileName(file.name) -> "thumb"
                        file.length() > TerminalBridgePolicy.MAX_INDEX_SINGLE_BYTES -> "split_upload"
                        else -> "text"
                    }
                } else {
                    item.mode
                }

                when (mode) {
                    "thumb" -> {
                        val jpegBytes = encodeThumbnailJpeg(file, item.maxSide)
                        if (jpegBytes != null) {
                            val outName = "${idx + 1}_${safeName}.thumb.jpg"
                            val fid = uploadOrOverwrite(accessToken, inspectOutId, outName, "image/jpeg", jpegBytes)
                            uploaded++
                            reportArr.put(
                                JSONObject()
                                    .put("path", item.relativePath)
                                    .put("mode", "thumb")
                                    .put("outputName", outName)
                                    .put("driveFileId", fid)
                            )
                            onLog("サムネイル送信: $outName")
                        } else {
                            skipped++
                            onLog("サムネイル作成不可: ${item.relativePath}")
                        }
                    }

                    "split_upload" -> {
                        val chunkBytes = (TerminalBridgePolicy.DEFAULT_CHUNK_MB * 1024 * 1024).toLong()
                        val subId = GoogleDriveClient.ensureSubfolderDirect(
                            accessToken,
                            inspectOutId,
                            "${safeName}_parts",
                            listOf("${safeName}_parts")
                        )
                        val partsArr = JSONArray()
                        val tmp = File(context.cacheDir, "terminal_inspect_${System.currentTimeMillis()}.tmp")
                        val buf = ByteArray(64 * 1024)
                        var partIdx = 0
                        try {
                            FileInputStream(file).use { input ->
                                var eof = false
                                while (!eof) {
                                    var written = 0L
                                    FileOutputStream(tmp).use { out ->
                                        while (written < chunkBytes) {
                                            val n = input.read(buf, 0, minOf(buf.size.toLong(), chunkBytes - written).toInt())
                                            if (n == -1) {
                                                eof = true
                                                break
                                            }
                                            if (n > 0) {
                                                out.write(buf, 0, n)
                                                written += n
                                            }
                                        }
                                    }
                                    if (written <= 0L) break
                                    partIdx++
                                    val pName = String.format(Locale.US, "%s.%03d", safeName, partIdx)
                                    val fid = GoogleDriveClient.uploadFileDirect(
                                        accessToken = accessToken,
                                        folderId = subId,
                                        fileName = pName,
                                        mimeType = "application/octet-stream",
                                        file = tmp
                                    )
                                    partsArr.put(
                                        JSONObject().put("index", partIdx).put("name", pName).put("size", written).put("driveFileId", fid)
                                    )
                                }
                            }
                        } finally {
                            tmp.delete()
                        }
                        val manifest = JSONObject()
                            .put("originalName", file.name)
                            .put("originalPath", item.relativePath)
                            .put("totalBytes", file.length())
                            .put("partsCount", partIdx)
                            .put("parts", partsArr)
                        uploadOrOverwrite(
                            accessToken,
                            subId,
                            "manifest.json",
                            "application/json",
                            manifest.toString(2).toByteArray(Charsets.UTF_8)
                        )
                        uploaded++
                        reportArr.put(
                            JSONObject()
                                .put("path", item.relativePath)
                                .put("mode", "split_upload")
                                .put("partsCount", partIdx)
                        )
                        onLog("9MB分割送信完了: ${file.name} ($partIdx パート)")
                    }

                    else -> {
                        val raw = FileInputStream(file).use { input ->
                            val buf = ByteArray(minOf(file.length(), MAX_TEXT_INSPECT_BYTES.toLong()).toInt())
                            val read = input.read(buf)
                            if (read > 0) buf.copyOf(read) else ByteArray(0)
                        }
                        val outName = "${idx + 1}_${safeName}.txt"
                        val fid = uploadOrOverwrite(accessToken, inspectOutId, outName, "text/plain", raw)
                        uploaded++
                        reportArr.put(
                            JSONObject()
                                .put("path", item.relativePath)
                                .put("mode", "text")
                                .put("outputName", outName)
                                .put("driveFileId", fid)
                        )
                        onLog("テキスト抜粋送信: $outName")
                    }
                }
            }

            val resultObj = JSONObject()
                .put("requestId", request.requestId)
                .put("completedAtMs", System.currentTimeMillis())
                .put("uploadedCount", uploaded)
                .put("skippedCount", skipped)
                .put("items", reportArr)
            uploadOrOverwrite(
                accessToken,
                inspectOutId,
                "inspect_result.json",
                "application/json",
                resultObj.toString(2).toByteArray(Charsets.UTF_8)
            )
        }

        onProgress(100, "確認データの送信完了")
        val copyMsg = "Driveの「${DeviceProfileStore.getDriveTerminalPathLabel(context)}/outbox/inspect_${request.requestId}」に確認用データ（${uploaded}件）を送信したよ！中身を見て判断して！"
        TerminalInspectFulfillResult(uploaded, skipped, copyMsg)
    }

    /**
     * ユーザーが承認したクリーンアップ対象を .lunarterminal-trash へ安全退避する（ソフトデリート）。
     */
    suspend fun applyCleanupPlan(
        context: Context,
        plan: TerminalCleanupPlan,
        selectedItems: List<TerminalCleanupItem>,
        onProgress: (percent: Int, status: String) -> Unit,
        onLog: (String) -> Unit
    ): TerminalCleanupApplyResult = withContext(Dispatchers.IO) {
        if (!hasAllFilesAccess()) {
            throw IOException("「すべてのファイルへのアクセス」権限が必要です。")
        }
        val root = storageRoot()
        val trashDir = trashRoot(context)
        if (!trashDir.exists()) trashDir.mkdirs()

        val manifestItems = listTrashItems(context).toMutableList()
        var moved = 0
        var skipped = 0
        var reclaimed = 0L
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

        val total = selectedItems.size.coerceAtLeast(1)
        selectedItems.forEachIndexed { idx, item ->
            val pct = ((idx * 85) / total).coerceIn(5, 85)
            onProgress(pct, "安全退避中 (${idx + 1}/$total)")
            val src = TerminalBridgePolicy.resolveSafeFile(root, item.relativePath)
            if (src == null || !src.exists() || !src.isFile) {
                skipped++
                onLog("スキップ: ${item.relativePath}")
                return@forEachIndexed
            }
            val size = src.length()
            val id = UUID.randomUUID().toString().take(8)
            val safeName = src.name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val destName = "${stamp}_${id}_${safeName}"
            val dest = File(trashDir, destName)

            val ok = moveFileSafely(src, dest)
            if (ok) {
                moved++
                reclaimed += size
                manifestItems.add(
                    TerminalTrashItem(
                        id = id,
                        originalRelativePath = item.relativePath,
                        trashedFileName = destName,
                        sizeBytes = size,
                        trashedAtMs = System.currentTimeMillis(),
                        reason = item.reason
                    )
                )
                onLog("退避: ${item.relativePath} (${TerminalBridgePolicy.formatBytes(size)})")
            } else {
                skipped++
                onLog("退避失敗: ${item.relativePath}")
            }
        }

        saveTrashManifest(context, manifestItems)

        // Drive の outbox にも結果レポートを記録（失敗してもローカル退避は有効）
        runCatching {
            withDriveTerminal(context) { accessToken, terminalId ->
                val outboxId = GoogleDriveClient.ensureSubfolderDirect(accessToken, terminalId, "outbox", listOf("outbox"))
                val report = JSONObject()
                    .put("planId", plan.planId)
                    .put("appliedAtMs", System.currentTimeMillis())
                    .put("movedCount", moved)
                    .put("skippedCount", skipped)
                    .put("reclaimedBytes", reclaimed)
                uploadOrOverwrite(
                    accessToken,
                    outboxId,
                    "cleanup_result_${plan.planId}.json",
                    "application/json",
                    report.toString(2).toByteArray(Charsets.UTF_8)
                )
            }
        }

        onProgress(100, "安全退避が完了しました")
        TerminalCleanupApplyResult(moved, skipped, reclaimed)
    }

    /**
     * Live Bridge の /trash エンドポイントから呼ばれる単一ファイル安全退避（同期版）。
     * 物理削除は行わず、指定 root 直下の .lunarterminal-trash へ移動してマニフェストへ記録する。
     */
    @Synchronized
    fun trashSingleFileSync(
        context: Context,
        root: File,
        rawRelativePath: String,
        reason: String
    ): Pair<Boolean, String> {
        val safeRel = TerminalBridgePolicy.normalizeRelativePath(rawRelativePath)
            ?: return false to "対象外または不正なパスです"
        val src = TerminalBridgePolicy.resolveSafeFile(root, safeRel)
            ?: return false to "対象外または不正なパスです"
        if (!src.exists() || !src.isFile) {
            return false to "ファイルが見つかりません: $safeRel"
        }
        val trashDir = File(root, TerminalBridgePolicy.TRASH_DIR_NAME)
        if (!trashDir.exists()) trashDir.mkdirs()

        val size = src.length()
        val id = UUID.randomUUID().toString().take(8)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeName = src.name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val destName = "${stamp}_${id}_${safeName}"
        val dest = File(trashDir, destName)

        val ok = moveFileSafely(src, dest)
        if (!ok) {
            return false to "安全退避に失敗しました: $safeRel"
        }

        runCatching {
            val manifestItems = listTrashItems(context).toMutableList()
            manifestItems.add(
                TerminalTrashItem(
                    id = id,
                    originalRelativePath = safeRel,
                    trashedFileName = destName,
                    sizeBytes = size,
                    trashedAtMs = System.currentTimeMillis(),
                    reason = reason.ifBlank { "Live Bridge 経由で安全退避" }
                )
            )
            saveTrashManifest(context, manifestItems)
        }
        return true to "安全退避しました: $safeRel (${TerminalBridgePolicy.formatBytes(size)})"
    }

    fun listTrashItems(context: Context): List<TerminalTrashItem> {
        val manifest = trashManifestFile(context)
        if (!manifest.exists()) return emptyList()
        return try {
            val arr = JSONArray(manifest.readText(Charsets.UTF_8))
            val trashDir = trashRoot(context)
            val list = mutableListOf<TerminalTrashItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val tName = o.optString("trashedFileName", "")
                val f = File(trashDir, tName)
                if (!f.exists()) continue
                list.add(
                    TerminalTrashItem(
                        id = o.optString("id", ""),
                        originalRelativePath = o.optString("originalRelativePath", ""),
                        trashedFileName = tName,
                        sizeBytes = o.optLong("sizeBytes", f.length()),
                        trashedAtMs = o.optLong("trashedAtMs", f.lastModified()),
                        reason = o.optString("reason", "")
                    )
                )
            }
            list.sortedByDescending { it.trashedAtMs }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun restoreTrashItem(context: Context, item: TerminalTrashItem): Boolean = withContext(Dispatchers.IO) {
        val trashDir = trashRoot(context)
        val src = File(trashDir, item.trashedFileName)
        if (!src.exists()) return@withContext false
        val dest = TerminalBridgePolicy.resolveSafeFile(storageRoot(), item.originalRelativePath)
            ?: return@withContext false
        dest.parentFile?.mkdirs()
        val finalDest = if (dest.exists()) {
            File(dest.parentFile, "restored_${System.currentTimeMillis()}_${dest.name}")
        } else {
            dest
        }
        val ok = moveFileSafely(src, finalDest)
        if (ok) {
            val remaining = listTrashItems(context).filterNot { it.id == item.id }
            saveTrashManifest(context, remaining)
        }
        ok
    }

    suspend fun emptyTrash(context: Context): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val items = listTrashItems(context)
        val trashDir = trashRoot(context)
        var deletedCount = 0
        var freedBytes = 0L
        for (item in items) {
            val f = File(trashDir, item.trashedFileName)
            if (f.exists()) {
                val len = f.length()
                if (f.delete()) {
                    deletedCount++
                    freedBytes += len
                }
            }
        }
        saveTrashManifest(context, emptyList())
        deletedCount to freedBytes
    }

    private fun saveTrashManifest(context: Context, items: List<TerminalTrashItem>) {
        val trashDir = trashRoot(context)
        if (!trashDir.exists()) trashDir.mkdirs()
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("originalRelativePath", item.originalRelativePath)
                    .put("trashedFileName", item.trashedFileName)
                    .put("sizeBytes", item.sizeBytes)
                    .put("trashedAtMs", item.trashedAtMs)
                    .put("reason", item.reason)
            )
        }
        trashManifestFile(context).writeText(arr.toString(2), Charsets.UTF_8)
    }

    private fun moveFileSafely(src: File, dest: File): Boolean {
        if (src.renameTo(dest)) return true
        return try {
            src.inputStream().use { input ->
                dest.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (dest.length() == src.length()) {
                src.delete()
                true
            } else {
                dest.delete()
                false
            }
        } catch (_: Exception) {
            dest.delete()
            false
        }
    }

    internal suspend fun uploadOrOverwrite(
        accessToken: String,
        folderId: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray
    ): String {
        val existing = GoogleDriveClient.listFolderFilesDirect(accessToken, folderId)[fileName]
        return if (!existing.isNullOrBlank()) {
            GoogleDriveClient.overwriteFileDirect(accessToken, existing, fileName, mimeType, bytes)
            existing
        } else {
            GoogleDriveClient.uploadFileDirect(accessToken, folderId, fileName, mimeType, bytes)
        }
    }

    private fun fastPartialHash(file: File): String? {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val len = file.length()
            val chunk = 64 * 1024
            FileInputStream(file).use { input ->
                val head = ByteArray(minOf(len, chunk.toLong()).toInt())
                val r1 = input.read(head)
                if (r1 > 0) md.update(head, 0, r1)
                if (len > chunk * 2L) {
                    input.channel.position(len - chunk)
                    val tail = ByteArray(chunk)
                    val r2 = input.read(tail)
                    if (r2 > 0) md.update(tail, 0, r2)
                }
            }
            md.digest().take(8).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            null
        }
    }

    internal fun encodeThumbnailJpeg(file: File, maxSide: Int): ByteArray? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            while ((opts.outWidth / sample) > maxSide * 2 || (opts.outHeight / sample) > maxSide * 2) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
            val scale = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height).toFloat())
            val finalBmp = if (scale < 1f) {
                val w = (bmp.width * scale).toInt().coerceAtLeast(1)
                val h = (bmp.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bmp, w, h, true).also {
                    if (it !== bmp) bmp.recycle()
                }
            } else {
                bmp
            }
            val out = ByteArrayOutputStream()
            finalBmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
            finalBmp.recycle()
            out.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    private data class ScannedEntry(
        val relativePath: String,
        val sizeBytes: Long,
        val modifiedMs: Long,
        val category: String
    )
}
