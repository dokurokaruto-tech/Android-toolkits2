package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.RectF
import android.net.Uri
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal enum class VisualSyncPreset {
    BIDIRECTIONAL,
    PREFER_CLOUD,
    PREFER_DEVICE,
    MIRROR_DEVICE,
    CLEAR_ALL
}

internal enum class VisualSyncKind {
    TAGS_PROMPTS,
    CHAT_SESSIONS,
    METADATA_BUNDLE,
    MODIFIED_IMAGE,
    CLOUD_ONLY_IMAGE,
    PHONE_ONLY_IMAGE,
    PHONE_ONLY_THUMB,
    CLOUD_ONLY_THREEJS,
    PHONE_ONLY_THREEJS
}

internal enum class VisualSyncAction {
    MERGE,
    DRIVE_TO_PHONE,
    PHONE_TO_DRIVE,
    TRASH_DRIVE,
    SKIP
}

internal data class CloudImageMeta(
    val uri: String,
    val fileName: String,
    val tags: Set<String>,
    val description: String?,
    val linkedChatId: String?,
    val isActive: Boolean,
    val cropRect: RectF?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val imageMd5: String? = null,
    val metaHash: String? = null
)

internal data class CloudImageIndex(
    val byMd5: Map<String, CloudImageMeta> = emptyMap(),
    val byExactName: Map<String, CloudImageMeta> = emptyMap(),
    val byCleanName: Map<String, CloudImageMeta> = emptyMap(),
    val byCanonicalKey: Map<String, CloudImageMeta> = emptyMap(),
    val byBaseName: Map<String, CloudImageMeta> = emptyMap()
)

internal data class ImageMetaDiff(
    val summary: String,
    val defaultAction: VisualSyncAction,
    val changeReasons: List<String> = emptyList()
)

internal data class VisualSyncItem(
    val id: String,
    val kind: VisualSyncKind,
    val title: String,
    var subtitle: String,
    val localUri: String? = null,
    val cloudFileName: String? = null,
    val driveFileId: String? = null,
    val thumbnailUrl: String? = null,
    val cloudMeta: CloudImageMeta? = null,
    var changeReasons: List<String> = emptyList(),
    val localUpdatedAtMs: Long = 0L,
    val cloudUpdatedAtMs: Long = 0L,
    val imageMd5: String? = null,
    val localMetaHash: String? = null,
    val cloudMetaHash: String? = null,
    var editedTags: Set<String>? = null,
    var action: VisualSyncAction,
    val defaultAction: VisualSyncAction = action
) {
    fun availableActions(): List<VisualSyncAction> = when (kind) {
        VisualSyncKind.TAGS_PROMPTS,
        VisualSyncKind.CHAT_SESSIONS -> listOf(
            VisualSyncAction.MERGE,
            VisualSyncAction.DRIVE_TO_PHONE,
            VisualSyncAction.PHONE_TO_DRIVE,
            VisualSyncAction.SKIP
        )
        VisualSyncKind.METADATA_BUNDLE,
        VisualSyncKind.MODIFIED_IMAGE -> listOf(
            VisualSyncAction.DRIVE_TO_PHONE,
            VisualSyncAction.PHONE_TO_DRIVE,
            VisualSyncAction.SKIP
        )
        VisualSyncKind.CLOUD_ONLY_IMAGE,
        VisualSyncKind.CLOUD_ONLY_THREEJS -> listOf(
            VisualSyncAction.DRIVE_TO_PHONE,
            VisualSyncAction.TRASH_DRIVE,
            VisualSyncAction.SKIP
        )
        VisualSyncKind.PHONE_ONLY_IMAGE,
        VisualSyncKind.PHONE_ONLY_THUMB,
        VisualSyncKind.PHONE_ONLY_THREEJS -> listOf(
            VisualSyncAction.PHONE_TO_DRIVE,
            VisualSyncAction.SKIP
        )
    }

    fun cycleAction() {
        val opts = availableActions()
        val idx = opts.indexOf(action)
        action = opts[(idx + 1) % opts.size]
    }
}

internal data class VisualDiffScanResult(
    val items: List<VisualSyncItem>,
    val localImageCount: Int,
    val cloudImageCount: Int,
    val syncedImageCount: Int,
    val localTagCount: Int,
    val cloudTagCount: Int,
    val localChatCount: Int,
    val cloudChatCount: Int,
    val localThreeJsCount: Int = 0,
    val cloudThreeJsCount: Int = 0,
    val accessToken: String? = null,
    val errorMessage: String? = null,
    val isPartial: Boolean = false,
    val scanProgressText: String? = null
) {
    val hasAnyDiff: Boolean
        get() = items.isNotEmpty()
}

internal data class VisualSyncExecResult(
    val metadataRestored: Boolean = false,
    val metadataUploaded: Boolean = false,
    val downloadedImages: Int = 0,
    val updatedImages: Int = 0,
    val uploadedImages: Int = 0,
    val uploadedThumbs: Int = 0,
    val downloadedThreeJs: Int = 0,
    val uploadedThreeJs: Int = 0,
    val trashedCloud: Int = 0,
    val failed: Int = 0
)

/**
 * ビジュアル（全画像・タグ・イメージセット・AIキャラチャット記録・サムネイル）と
 * Google Drive (`My digital record/user data`) の差分検査・双方向同期を担うサービス層。
 */
internal object VisualCloudDiffSync {

    private const val DOWNLOAD_PARALLELISM = 6
    private const val UPLOAD_PARALLELISM = 4
    private const val MAX_DIRECT_UPLOAD_BYTES = 25 * 1024 * 1024
    private const val INCREMENTAL_IMAGE_COMMIT = 10
    private val TIMESTAMP_REGEX = Regex("""(20\d{2})[-_年]?(\d{1,2})[-_月]?(\d{1,2})[-_日\sT]*(\d{2})[-_:]?(\d{2})[-_:]?(\d{2})""")
    private val TRAILING_NUM_REGEX = Regex("""(?:task--|_|-)?(\d{1,4})$""")
    private val VAULT_HASH_PREFIX_REGEX = Regex("""^[0-9a-fA-F]{16}_(.+)$""")
    private val LEADING_TS_PREFIX_REGEX = Regex("""^20\d{6}_\d{6}_(.+)$""")

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionLock = Any()
    private var activeSyncJob: Job? = null
    private val pendingQueue = ArrayDeque<List<VisualSyncItem>>()
    private val queuedKeySet = LinkedHashSet<String>()
    @Volatile
    private var currentActiveItems: List<VisualSyncItem> = emptyList()
    private const val SNAPSHOT_CACHE_PREFS = "visual_cloud_scan_cache"
    private const val KEY_SNAP_MD5 = "snap_md5"
    private const val KEY_SNAP_MOD_MS = "snap_mod_ms"
    private const val KEY_SNAP_FILE_ID = "snap_file_id"
    private const val SNAPSHOT_CACHE_FILE_NAME = "visual_cloud_snapshot_cache.json"
    private const val IMAGES_INDEX_CACHE_FILE_NAME = "visual_cloud_images_index_cache_v2.json"
    private const val FILE_HASH_CACHE_FILE_NAME = "visual_file_hash_cache_v1.json"
    private const val VISUAL_META_FILE_NAME = "visual_meta_latest.json"
    private const val VISUAL_META_CACHE_FILE_NAME = "visual_meta_cache.json"
    private const val KEY_VMETA_MD5 = "vmeta_md5"
    private const val KEY_VMETA_MOD_MS = "vmeta_mod_ms"
    private const val KEY_VMETA_FILE_ID = "vmeta_file_id"
    private const val KEY_META_BASE_SNAP_TS = "meta_base_snap_ts"
    private const val KEY_META_BASE_PROMPT_HASH = "meta_base_prompt_hash"
    private const val KEY_META_BASE_TAG_HASH = "meta_base_tag_hash"
    private const val KEY_META_BASE_IMAGE_COUNT = "meta_base_image_count"
    private const val KEY_META_BASE_CHAT_COUNT = "meta_base_chat_count"
    private const val KEY_META_BASE_SYNCED_AT_MS = "meta_base_synced_at_ms"
    private const val TAGS_LATEST_FILE_NAME = "tags_latest.json"
    private const val TAGS_CACHE_FILE_NAME = "visual_cloud_tags_cache.json"
    private const val KEY_TAGS_FOLDER_ID = "tags_folder_id"
    private const val KEY_TAGS_FILE_ID = "tags_file_id"
    private const val KEY_TAGS_MD5 = "tags_md5"
    private const val KEY_TAGS_MOD_MS = "tags_mod_ms"
    private const val TIMING_LOG_FILE_NAME = "visual_sync_timing_log.txt"

    @Volatile
    private var lastScanTimingReport: String = ""
    @Volatile
    private var lastExecTimingReport: String = ""
    @Volatile
    private var lastExecShortSummary: String = ""

    private data class TimingEntry(
        val task: String,
        val startOffsetMs: Long,
        val durationMs: Long,
        val detail: String = ""
    )

    private class SyncTimingProfiler(private val title: String) {
        private val originMs = SystemClock.elapsedRealtime()
        private val wallClock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        private val entries = java.util.Collections.synchronizedList(ArrayList<TimingEntry>())

        fun now(): Long = SystemClock.elapsedRealtime()

        fun record(task: String, startedAtMs: Long, detail: String = "") {
            val end = SystemClock.elapsedRealtime()
            val dur = (end - startedAtMs).coerceAtLeast(0L)
            val off = (startedAtMs - originMs).coerceAtLeast(0L)
            entries.add(TimingEntry(task = task, startOffsetMs = off, durationMs = dur, detail = detail))
        }

        fun totalMs(): Long = (SystemClock.elapsedRealtime() - originMs).coerceAtLeast(0L)

        fun buildReport(): String {
            val total = totalMs()
            val snap = synchronized(entries) { entries.toList() }.sortedBy { it.startOffsetMs }
            val sb = StringBuilder()
            sb.append("=== ").append(title).append(" (").append(wallClock).append(") ===\n")
            sb.append(String.format(Locale.US, "合計所要時間: %.2fs (%d ms)\n", total / 1000.0, total))
            sb.append("--- 実行タイムライン（開始オフセット順） ---\n")
            for (e in snap) {
                val det = if (e.detail.isNotBlank()) " [${e.detail}]" else ""
                sb.append(
                    String.format(
                        Locale.US,
                        "[+%5.2fs] %s : %.2fs (%d ms)%s\n",
                        e.startOffsetMs / 1000.0,
                        e.task,
                        e.durationMs / 1000.0,
                        e.durationMs,
                        det
                    )
                )
            }
            val slowest = snap.sortedByDescending { it.durationMs }.take(5)
            if (slowest.isNotEmpty()) {
                sb.append("--- 時間がかかった処理 TOP5 ---\n")
                slowest.forEachIndexed { idx, e ->
                    val det = if (e.detail.isNotBlank()) " (${e.detail})" else ""
                    sb.append(
                        String.format(
                            Locale.US,
                            "%d. %s : %.2fs (%d ms)%s\n",
                            idx + 1,
                            e.task,
                            e.durationMs / 1000.0,
                            e.durationMs,
                            det
                        )
                    )
                }
            }
            return sb.toString().trimEnd()
        }

        fun buildShortSummary(): String {
            val total = totalMs()
            val top = synchronized(entries) { entries.toList() }
                .sortedByDescending { it.durationMs }
                .take(3)
            val lines = ArrayList<String>(4)
            lines.add(String.format(Locale.US, "合計: %.2f秒", total / 1000.0))
            for (e in top) {
                lines.add(String.format(Locale.US, "・%s: %.2f秒", e.task, e.durationMs / 1000.0))
            }
            return lines.joinToString("\n")
        }
    }

    private fun persistTimingLog(app: Context) {
        val combined = buildCombinedTimingLog()
        if (combined.isBlank()) return
        runCatching {
            syncCacheFile(app, TIMING_LOG_FILE_NAME).writeText(combined, Charsets.UTF_8)
        }
    }

    private fun buildCombinedTimingLog(): String {
        val parts = ArrayList<String>(2)
        if (lastScanTimingReport.isNotBlank()) parts.add(lastScanTimingReport)
        if (lastExecTimingReport.isNotBlank()) parts.add(lastExecTimingReport)
        return parts.joinToString("\n\n")
    }

    fun getLatestTimingLog(context: Context): String {
        val inMem = buildCombinedTimingLog()
        if (inMem.isNotBlank()) return inMem
        val f = syncCacheFile(context.applicationContext, TIMING_LOG_FILE_NAME)
        if (f.isFile && f.length() > 0L) {
            return runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
        }
        return "まだ計測ログがありません。スキャンまたは同期を実行してください。"
    }

    fun getLatestExecShortSummary(): String = lastExecShortSummary
    private const val STREAM_INITIAL_SINGLE_LIMIT = 15
    private const val STREAM_IMAGE_EMIT_BATCH = 4

    private data class FileHashCacheEntry(
        val size: Long,
        val lastModified: Long,
        val md5: String
    )

    private val fileHashCache = ConcurrentHashMap<String, FileHashCacheEntry>()
    private val fileHashCacheLoaded = AtomicBoolean(false)
    private val fileHashCacheDirty = AtomicBoolean(false)

    private data class ParsedVisualMetaCache(
        val cacheKey: String,
        val items: List<CloudImageMeta>
    )

    @Volatile
    private var parsedVisualMetaCache: ParsedVisualMetaCache? = null

    private data class ParsedSnapshotCache(
        val cacheKey: String,
        val root: JSONObject,
        val counts: CloudMetaCounts,
        val imageIndex: CloudImageIndex
    )

    private val _sessionState = MutableStateFlow(SyncProgressSnapshot())
    val sessionState: StateFlow<SyncProgressSnapshot> = _sessionState.asStateFlow()

    @Volatile
    private var parsedSnapshotCache: ParsedSnapshotCache? = null

    private data class ParsedTagsCache(
        val cacheKey: String,
        val tagObj: JSONObject,
        val tagCount: Int,
        val tagSetHash: String,
        val promptFingerprint: TagPromptFingerprint,
        val modifiedTimeMs: Long,
        val fileId: String
    )

    @Volatile
    private var parsedTagsCache: ParsedTagsCache? = null
    @Volatile
    private var lastCompletedScan: VisualDiffScanResult? = null
    @Volatile
    private var lastCompletedScanMs: Long = 0L

    fun peekLastScanResult(maxAgeMs: Long = 10 * 60 * 1000L): VisualDiffScanResult? {
        val snap = lastCompletedScan ?: return null
        if (System.currentTimeMillis() - lastCompletedScanMs > maxAgeMs) {
            return null
        }
        return snap
    }

    fun invalidateScanCache() {
        lastCompletedScan = null
        lastCompletedScanMs = 0L
    }

    /** 同期画面のプレビュー用に、現在このアイテムに適用されているタグ一覧を返す */
    fun getCurrentTagsForItem(context: Context, item: VisualSyncItem): Set<String> {
        item.editedTags?.let { return it }
        if (!item.localUri.isNullOrBlank()) {
            val app = context.applicationContext
            if (!DataManager.isLoaded) {
                DataManager.loadData(app)
            }
            DataManager.findImageByUri(item.localUri)?.let { entry ->
                return entry.tags.map { it.trim() }.filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
            }
        }
        return item.cloudMeta?.tags
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toCollection(LinkedHashSet())
            ?: emptySet()
    }

    /** 同期画面の全画面プレビューからタグを編集した内容をアイテム（およびローカル画像）へ即座に反映する */
    fun applyInlineTagEdit(context: Context, item: VisualSyncItem, rawTags: Collection<String>) {
        val app = context.applicationContext
        val cleaned = rawTags.map { it.trim() }.filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
        item.editedTags = cleaned
        if (cleaned.isNotEmpty()) {
            ensureTagsRegistered(app, cleaned)
        }
        if (!item.localUri.isNullOrBlank()) {
            if (!DataManager.isLoaded) {
                DataManager.loadData(app)
            }
            DataManager.findImageByUri(item.localUri)?.let { target ->
                target.tags.clear()
                target.tags.addAll(cleaned)
                target.updatedAtMs = System.currentTimeMillis()
                DataManager.saveData(app, createBackup = false)
            }
        }
        val preview = cleaned.take(6).joinToString(", ")
        val more = if (cleaned.size > 6) " ほか${cleaned.size - 6}件" else ""
        when (item.kind) {
            VisualSyncKind.CLOUD_ONLY_IMAGE -> {
                item.subtitle = if (cleaned.isNotEmpty()) {
                    "クラウドのみ · タグ${cleaned.size}件（編集済み）"
                } else {
                    "クラウドのみ · タグなし（編集済み）"
                }
                item.changeReasons = if (cleaned.isNotEmpty()) {
                    listOf("同期時に付与するタグ (${cleaned.size}件): $preview$more")
                } else {
                    listOf("タグなしで端末へ取得（編集済み）")
                }
            }
            VisualSyncKind.PHONE_ONLY_IMAGE -> {
                item.subtitle = if (cleaned.isNotEmpty()) {
                    "端末のみ · タグ${cleaned.size}件（編集済み）"
                } else {
                    "端末のみ（未バックアップ）"
                }
                item.changeReasons = if (cleaned.isNotEmpty()) {
                    listOf("同期時に送信するタグ (${cleaned.size}件): $preview$more")
                } else {
                    emptyList()
                }
            }
            VisualSyncKind.MODIFIED_IMAGE -> {
                item.subtitle = "タグ編集済み (${cleaned.size}件) · 同期時に反映"
                val baseReasons = item.changeReasons.filterNot { it.startsWith("編集済みタグ") }
                item.changeReasons = listOf(
                    if (cleaned.isNotEmpty()) "編集済みタグ (${cleaned.size}件): $preview$more" else "編集済みタグ: なし"
                ) + baseReasons
            }
            else -> Unit
        }
    }

    fun isSyncRunning(): Boolean = _sessionState.value.running

    fun activeSessionItems(): List<VisualSyncItem> = currentActiveItems

    fun queuedKeys(): Set<String> = synchronized(sessionLock) { HashSet(queuedKeySet) }

    fun consumeCompletedSummary(): String? {
        val summary = _sessionState.value.completedSummary ?: return null
        _sessionState.value = _sessionState.value.copy(completedSummary = null)
        return summary
    }

    /**
     * バックグラウンドビジュアル同期を開始、または実行中のセッションへ追加キュー投入する。
     * 実行中でも新しいアイテムを途切れずに続けて処理できる。
     */
    fun startBackgroundSync(
        context: Context,
        items: List<VisualSyncItem>
    ): Boolean {
        val app = context.applicationContext
        val toAdd = items
            .filter { it.action != VisualSyncAction.SKIP }
            .map { it.copy() }
        if (toAdd.isEmpty()) {
            return false
        }
        synchronized(sessionLock) {
            val fresh = toAdd.filter { it.id !in queuedKeySet }
            if (fresh.isEmpty()) {
                return false
            }
            fresh.forEach { queuedKeySet.add(it.id) }
            currentActiveItems = currentActiveItems + fresh
            if (_sessionState.value.running) {
                pendingQueue.addLast(fresh)
                return true
            }
            pendingQueue.clear()
            pendingQueue.addLast(fresh)
            _sessionState.value = SyncProgressSnapshot(
                running = true,
                phaseTitle = "ビジュアル同期を準備中..."
            )
            activeSyncJob = backgroundScope.launch {
                val tracker = SyncTransferTracker { snap ->
                    _sessionState.value = snap
                }
                var totalDown = 0
                var totalUpdated = 0
                var totalUp = 0
                var totalDownThreeJs = 0
                var totalUpThreeJs = 0
                var totalTrashed = 0
                var totalFail = 0
                var anyMetaRestored = false
                var anyMetaUploaded = false
                try {
                    while (true) {
                        val batch = synchronized(sessionLock) {
                            if (pendingQueue.isEmpty()) null else pendingQueue.removeFirst()
                        } ?: break
                        val res = executePlan(app, batch, tracker) { msg ->
                            tracker.updateDetail(msg)
                        }
                        totalDown += res.downloadedImages
                        totalUpdated += res.updatedImages
                        totalUp += res.uploadedImages
                        totalDownThreeJs += res.downloadedThreeJs
                        totalUpThreeJs += res.uploadedThreeJs
                        totalTrashed += res.trashedCloud
                        totalFail += res.failed
                        anyMetaRestored = anyMetaRestored || res.metadataRestored
                        anyMetaUploaded = anyMetaUploaded || res.metadataUploaded
                    }
                    invalidateScanCache()
                    if (totalFail == 0) {
                        CloudDirtyTracker.clearAll(app, SyncDomain.VISUAL)
                    }
                    val summary = buildString {
                        append("同期完了: 取得 ${totalDown}枚 / 保存 ${totalUp}枚")
                        if (totalDownThreeJs > 0) {
                            append(" / 3D取得 ${totalDownThreeJs}件")
                        }
                        if (totalUpThreeJs > 0) {
                            append(" / 3D保存 ${totalUpThreeJs}件")
                        }
                        if (totalUpdated > 0) {
                            append(" / メタ反映 ${totalUpdated}件")
                        }
                        if (totalTrashed > 0) {
                            append(" / クラウド削除 ${totalTrashed}件")
                        }
                        if (anyMetaRestored) {
                            append(" / メタデータ復元")
                        }
                        if (anyMetaUploaded) {
                            append(" / メタデータ保存")
                        }
                        if (totalFail > 0) {
                            append(" (失敗 ${totalFail}件)")
                        }
                    }
                    val finalSnap = tracker.currentSnapshot()
                    synchronized(sessionLock) {
                        queuedKeySet.clear()
                        currentActiveItems = emptyList()
                    }
                    _sessionState.value = finalSnap.copy(
                        running = false,
                        completedSummary = summary
                    )
                } catch (e: Exception) {
                    val finalSnap = tracker.currentSnapshot()
                    synchronized(sessionLock) {
                        queuedKeySet.clear()
                        currentActiveItems = emptyList()
                        pendingQueue.clear()
                    }
                    _sessionState.value = finalSnap.copy(
                        running = false,
                        completedSummary = "同期エラー: ${e.message ?: "不明なエラー"}"
                    )
                }
            }
            return true
        }
    }

    /** 作成日時と末尾連番からファイル名表記ゆれ（ハイフン/アンダースコア・GEN位置違い等）を吸収した照合キーを生成する */
    internal fun canonicalImageMatchKey(fileName: String): String? {
        val base = fileName.substringBeforeLast('.').trim()
        val m = TIMESTAMP_REGEX.find(base) ?: return null
        val ts = "${m.groupValues[1]}${m.groupValues[2].padStart(2, '0')}${m.groupValues[3].padStart(2, '0')}_" +
            "${m.groupValues[4]}${m.groupValues[5]}${m.groupValues[6]}"
        val tail = TRAILING_NUM_REGEX.find(base)?.groupValues?.getOrNull(1)?.trimStart('0').orEmpty()
        return if (tail.isNotEmpty()) "$ts|$tail" else ts
    }

    /**
     * 先頭の `YYYYMMDD_HHMMSS_` および 16桁ハッシュ接頭辞を剥がした固有ベースファイル名を返す。
     * `image.png` のような汎用的で短い名前は誤結合を防ぐため null を返す。
     */
    internal fun baseOriginalFileName(fileName: String): String? {
        var cur = fileName.trim().substringAfterLast('/').substringAfterLast('\\')
        if (cur.isEmpty()) return null
        var changed = true
        var guard = 0
        while (changed && guard < 4) {
            changed = false
            guard++
            LEADING_TS_PREFIX_REGEX.matchEntire(cur)?.groupValues?.getOrNull(1)?.let { next ->
                if (next.isNotBlank()) {
                    cur = next
                    changed = true
                }
            }
            VAULT_HASH_PREFIX_REGEX.matchEntire(cur)?.groupValues?.getOrNull(1)?.let { next ->
                if (next.isNotBlank()) {
                    cur = next
                    changed = true
                }
            }
        }
        val stem = cur.substringBeforeLast('.').trim()
        // 8文字未満や数字だけの汎用名（例: image.png, 001.jpg）は誤一致防止のため除外
        if (stem.length < 8 || stem.all { it.isDigit() || it == '_' || it == '-' }) {
            return null
        }
        return cur.lowercase()
    }

    private fun isRicherCloudMeta(candidate: CloudImageMeta, existing: CloudImageMeta?): Boolean {
        if (existing == null) return true
        if (candidate.tags.size != existing.tags.size) {
            return candidate.tags.size > existing.tags.size
        }
        val candDesc = candidate.description.orEmpty().length
        val existDesc = existing.description.orEmpty().length
        if (candDesc != existDesc) {
            return candDesc > existDesc
        }
        return candidate.updatedAtMs > existing.updatedAtMs
    }

    /** クラウドスナップショット内の全画像メタデータをファイル名・正規化キーで高速検索できる索引を構築する */
    internal fun buildCloudImageIndex(cloudRoot: JSONObject?): CloudImageIndex {
        if (cloudRoot == null) {
            return CloudImageIndex()
        }
        val snapshotTs = cloudRoot.optLong("timestamp", 0L)
        val manifest = cloudRoot.optJSONObject("media_vault_manifest")
        val dataObj = cloudRoot.optJSONObject("data_manager") ?: return CloudImageIndex()
        val imagesArr = dataObj.optJSONArray("all_images") ?: dataObj.optJSONArray("images") ?: return CloudImageIndex()

        val byExact = HashMap<String, CloudImageMeta>(imagesArr.length())
        val byClean = HashMap<String, CloudImageMeta>(imagesArr.length())
        val byCanonical = HashMap<String, CloudImageMeta>(imagesArr.length())
        val byBase = HashMap<String, CloudImageMeta>(imagesArr.length())

        for (i in 0 until imagesArr.length()) {
            val obj = imagesArr.optJSONObject(i) ?: continue
            val uriStr = obj.optString("uri", "")
            if (uriStr.isBlank()) {
                continue
            }
            val manifestName = manifest?.optJSONObject(uriStr)?.optString("fileName").orEmpty()
            val tailName = Uri.decode(uriStr).replace('\\', '/')
                .substringAfterLast('/').substringAfterLast(':')
            val fileName = manifestName.ifBlank { tailName }
            if (fileName.isBlank()) {
                continue
            }

            val tags = LinkedHashSet<String>()
            val tagsArr = obj.optJSONArray("tags")
            if (tagsArr != null) {
                for (j in 0 until tagsArr.length()) {
                    val t = tagsArr.optString(j, "").trim()
                    if (t.isNotEmpty()) {
                        tags.add(t)
                    }
                }
            }
            val cropRect = if (obj.has("crop_left")) {
                RectF(
                    obj.optDouble("crop_left", 0.0).toFloat(),
                    obj.optDouble("crop_top", 0.0).toFloat(),
                    obj.optDouble("crop_right", 1.0).toFloat(),
                    obj.optDouble("crop_bottom", 1.0).toFloat()
                )
            } else {
                null
            }
            val description = if (obj.has("description") && !obj.isNull("description")) {
                obj.optString("description", null)
            } else {
                null
            }
            val linkedChatId = if (obj.has("linkedChatId") && !obj.isNull("linkedChatId")) {
                obj.optString("linkedChatId", null)
            } else {
                null
            }
            val createdAtMs = obj.optLong("createdAtMs", 0L)
            val updatedAtMs = obj.optLong("updatedAtMs", 0L).takeIf { it > 0L } ?: snapshotTs

            val meta = CloudImageMeta(
                uri = uriStr,
                fileName = fileName,
                tags = tags,
                description = description,
                linkedChatId = linkedChatId,
                isActive = obj.optBoolean("isActive", true),
                cropRect = cropRect,
                createdAtMs = createdAtMs,
                updatedAtMs = updatedAtMs
            )
            byExact[fileName] = meta
            if (tailName.isNotBlank()) {
                byExact.putIfAbsent(tailName, meta)
            }
            val clean = ImageTimestampPolicy.toCleanTimestampName(
                fileName,
                ImageTimestampPolicy.extractTimestampMs(fileName)
            ).orEmpty()
            if (clean.isNotBlank()) {
                byClean.putIfAbsent(clean, meta)
            }
            canonicalImageMatchKey(fileName)?.let { key ->
                if (isRicherCloudMeta(meta, byCanonical[key])) {
                    byCanonical[key] = meta
                }
            }
            baseOriginalFileName(fileName)?.let { base ->
                if (isRicherCloudMeta(meta, byBase[base])) {
                    byBase[base] = meta
                }
            }
        }
        return CloudImageIndex(emptyMap(), byExact, byClean, byCanonical, byBase)
    }

    /** 2つ目のハッシュ（メタデータ正規化SHA-256先頭16桁）を決定的に算出する */
    internal fun computeMetaHash(
        tags: Collection<String>,
        description: String?,
        linkedChatId: String?,
        isActive: Boolean,
        @Suppress("UNUSED_PARAMETER") cropRect: RectF? = null
    ): String {
        val normTags = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted().joinToString("")
        val normDesc = description.orEmpty().trim()
        val normChat = linkedChatId.orEmpty().trim()
        // 壁紙クロップは端末別（devices/<deviceId>/wallpaper_crops.json）で分離管理するため共通メタハッシュから除外
        val payload = "$normTags$normDesc$normChat$isActive"
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            sb.append(String.format("%02x", digest[i]))
        }
        return sb.toString()
    }

    internal fun computeMetaHash(entry: ImageEntry): String = computeMetaHash(
        tags = entry.tags,
        description = entry.description,
        linkedChatId = entry.linkedChatId,
        isActive = entry.isActive,
        cropRect = entry.cropRect
    )

    internal fun computeMetaHash(meta: CloudImageMeta): String {
        return computeMetaHash(
            tags = meta.tags,
            description = meta.description,
            linkedChatId = meta.linkedChatId,
            isActive = meta.isActive
        )
    }

    internal fun mergeCloudImageIndex(
        base: CloudImageIndex,
        visualMetaList: List<CloudImageMeta>
    ): CloudImageIndex {
        if (visualMetaList.isEmpty()) {
            return base
        }
        val byMd5 = HashMap(base.byMd5)
        val byExact = HashMap(base.byExactName)
        val byClean = HashMap(base.byCleanName)
        val byCanonical = HashMap(base.byCanonicalKey)
        val byBase = HashMap(base.byBaseName)

        for (meta in visualMetaList) {
            val md5 = meta.imageMd5?.trim()?.lowercase()?.ifBlank { null }
            if (md5 != null) {
                if (isRicherCloudMeta(meta, byMd5[md5])) {
                    byMd5[md5] = meta
                }
            }
            val fileName = meta.fileName
            if (fileName.isNotBlank()) {
                if (isRicherCloudMeta(meta, byExact[fileName])) {
                    byExact[fileName] = meta
                }
                val clean = ImageTimestampPolicy.toCleanTimestampName(
                    fileName,
                    ImageTimestampPolicy.extractTimestampMs(fileName)
                ).orEmpty()
                if (clean.isNotBlank() && isRicherCloudMeta(meta, byClean[clean])) {
                    byClean[clean] = meta
                }
                val canonical = canonicalImageMatchKey(fileName)
                if (canonical != null && isRicherCloudMeta(meta, byCanonical[canonical])) {
                    byCanonical[canonical] = meta
                }
                val baseName = baseOriginalFileName(fileName)
                if (baseName != null && isRicherCloudMeta(meta, byBase[baseName])) {
                    byBase[baseName] = meta
                }
            }
        }
        return CloudImageIndex(
            byMd5 = byMd5,
            byExactName = byExact,
            byCleanName = byClean,
            byCanonicalKey = byCanonical,
            byBaseName = byBase
        )
    }

    internal fun findCloudMeta(
        index: CloudImageIndex,
        fileName: String,
        imageMd5: String? = null
    ): CloudImageMeta? {
        val normMd5 = imageMd5?.trim()?.lowercase()?.ifBlank { null }
        if (normMd5 != null) {
            index.byMd5[normMd5]?.let { return it }
        }
        if (fileName.isBlank()) {
            return null
        }
        lookupMetaDirect(index, fileName)?.let { return it }
        val stripped = VAULT_HASH_PREFIX_REGEX.matchEntire(fileName)?.groupValues?.getOrNull(1)
        if (!stripped.isNullOrBlank()) {
            lookupMetaDirect(index, stripped)?.let { return it }
        }
        return null
    }

    private fun lookupMetaDirect(index: CloudImageIndex, candidate: String): CloudImageMeta? {
        index.byExactName[candidate]?.let { return it }
        val clean = ImageTimestampPolicy.toCleanTimestampName(
            candidate,
            ImageTimestampPolicy.extractTimestampMs(candidate)
        ).orEmpty()
        if (clean.isNotBlank()) {
            index.byCleanName[clean]?.let { return it }
        }
        val canonical = canonicalImageMatchKey(candidate)
        if (canonical != null) {
            index.byCanonicalKey[canonical]?.let { return it }
        }
        val base = baseOriginalFileName(candidate)
        if (base != null) {
            index.byBaseName[base]?.let { return it }
        }
        return null
    }

    /** クラウドから取得した画像ファイルに、Drive 側のタグ・説明・AIチャット紐付けを復元した ImageEntry を生成する */
    internal fun buildRestoredImageEntry(uri: Uri, cloudMeta: CloudImageMeta?): ImageEntry {
        val fallbackCreated = ImageTimestampPolicy.extractTimestampMs(uri.toString()) ?: 0L
        if (cloudMeta == null) {
            return ImageEntry(uri = uri, createdAtMs = fallbackCreated)
        }
        return ImageEntry(
            uri = uri,
            tags = cloudMeta.tags.toMutableSet(),
            isActive = cloudMeta.isActive,
            linkedChatId = cloudMeta.linkedChatId,
            cropRect = cloudMeta.cropRect?.let { RectF(it) },
            description = cloudMeta.description,
            createdAtMs = if (cloudMeta.createdAtMs > 0L) cloudMeta.createdAtMs else fallbackCreated,
            updatedAtMs = cloudMeta.updatedAtMs
        )
    }

    /** 端末とクラウドの画像メタデータ差分を2つ目のハッシュ(metaHash)で高速検出し、最新更新日時をもとに既定の同期方向を決定する */
    internal fun computeImageMetaDiff(
        local: ImageEntry,
        cloud: CloudImageMeta,
        matchedByMd5: Boolean = false
    ): ImageMetaDiff? {
        val localHash = computeMetaHash(local)
        val cloudHash = computeMetaHash(cloud)
        if (localHash == cloudHash) {
            return null
        }
        val localTags = local.tags.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val cloudTags = cloud.tags.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val tagsDiffer = localTags != cloudTags
        val descDiffer = local.description.orEmpty().trim() != cloud.description.orEmpty().trim()
        val chatDiffer = local.linkedChatId.orEmpty() != cloud.linkedChatId.orEmpty()
        val activeDiffer = local.isActive != cloud.isActive

        if (!tagsDiffer && !descDiffer && !chatDiffer && !activeDiffer) {
            return null
        }

        val defaultAction = resolveMetaDirection(
            localUpdatedMs = local.updatedAtMs,
            cloudUpdatedMs = cloud.updatedAtMs,
            localTagCount = localTags.size,
            cloudTagCount = cloudTags.size
        )
        val reasons = ArrayList<String>(6)
        if (matchedByMd5) {
            reasons.add("画像ハッシュ完全一致 · メタデータに差分あり")
        }
        if (tagsDiffer) {
            val onlyCloud = (cloudTags - localTags).take(4)
            val onlyLocal = (localTags - cloudTags).take(4)
            val deltaParts = ArrayList<String>(2)
            if (onlyCloud.isNotEmpty()) {
                deltaParts.add("クラウド側 +${onlyCloud.joinToString(", ")}")
            }
            if (onlyLocal.isNotEmpty()) {
                deltaParts.add("端末側 +${onlyLocal.joinToString(", ")}")
            }
            val detail = if (deltaParts.isNotEmpty()) "（${deltaParts.joinToString(" / ")}）" else ""
            reasons.add("タグ差分: 端末 ${localTags.size}件 ↔ クラウド ${cloudTags.size}件$detail")
        }
        if (descDiffer) {
            reasons.add("説明文が異なります（端末 ${local.description.orEmpty().length}文字 ↔ クラウド ${cloud.description.orEmpty().length}文字）")
        }
        if (chatDiffer) {
            reasons.add("AIキャラチャット紐付けが異なります")
        }
        if (activeDiffer) {
            reasons.add("表示設定（有効/無効）が異なります")
        }
        val newerHint = if (defaultAction == VisualSyncAction.DRIVE_TO_PHONE) {
            "クラウドが新しい"
        } else {
            "端末が新しい"
        }
        val timeLine = buildTimestampComparison(local.updatedAtMs, cloud.updatedAtMs, newerHint)
        reasons.add(timeLine)

        val shortSummary = if (tagsDiffer) {
            "タグ(端末${localTags.size}↔クラウド${cloudTags.size}) · $newerHint"
        } else {
            "メタデータ変更 · $newerHint"
        }
        return ImageMetaDiff(
            summary = shortSummary,
            defaultAction = defaultAction,
            changeReasons = reasons
        )
    }

    private fun buildTimestampComparison(localMs: Long, cloudMs: Long, newerHint: String): String {
        val fmt = java.text.SimpleDateFormat("MM/dd HH:mm", java.util.Locale.getDefault())
        val localStr = if (localMs > 0L) fmt.format(java.util.Date(localMs)) else "未記録"
        val cloudStr = if (cloudMs > 0L) fmt.format(java.util.Date(cloudMs)) else "未記録"
        return "更新日時: $newerHint（端末 $localStr / クラウド $cloudStr）"
    }

    private fun resolveMetaDirection(
        localUpdatedMs: Long,
        cloudUpdatedMs: Long,
        localTagCount: Int,
        cloudTagCount: Int
    ): VisualSyncAction {
        if (localUpdatedMs > 0L && cloudUpdatedMs > 0L && localUpdatedMs != cloudUpdatedMs) {
            return if (localUpdatedMs > cloudUpdatedMs) {
                VisualSyncAction.PHONE_TO_DRIVE
            } else {
                VisualSyncAction.DRIVE_TO_PHONE
            }
        }
        if (localUpdatedMs > 0L && cloudUpdatedMs == 0L) {
            return VisualSyncAction.PHONE_TO_DRIVE
        }
        if (cloudUpdatedMs > 0L && localUpdatedMs == 0L) {
            return VisualSyncAction.DRIVE_TO_PHONE
        }
        if (localTagCount == 0 && cloudTagCount > 0) {
            return VisualSyncAction.DRIVE_TO_PHONE
        }
        return VisualSyncAction.PHONE_TO_DRIVE
    }

    private fun cropRectEquals(a: RectF?, b: RectF?): Boolean {
        if (a == null && b == null) {
            return true
        }
        if (a == null || b == null) {
            return false
        }
        val eps = 0.001f
        return kotlin.math.abs(a.left - b.left) < eps &&
            kotlin.math.abs(a.top - b.top) < eps &&
            kotlin.math.abs(a.right - b.right) < eps &&
            kotlin.math.abs(a.bottom - b.bottom) < eps
    }

    fun applyPreset(items: List<VisualSyncItem>, preset: VisualSyncPreset) {
        for (item in items) {
            item.action = when (preset) {
                VisualSyncPreset.CLEAR_ALL -> VisualSyncAction.SKIP
                VisualSyncPreset.PREFER_CLOUD -> when (item.kind) {
                    VisualSyncKind.TAGS_PROMPTS,
                    VisualSyncKind.CHAT_SESSIONS,
                    VisualSyncKind.METADATA_BUNDLE,
                    VisualSyncKind.MODIFIED_IMAGE,
                    VisualSyncKind.CLOUD_ONLY_IMAGE,
                    VisualSyncKind.CLOUD_ONLY_THREEJS -> VisualSyncAction.DRIVE_TO_PHONE
                    VisualSyncKind.PHONE_ONLY_IMAGE,
                    VisualSyncKind.PHONE_ONLY_THUMB,
                    VisualSyncKind.PHONE_ONLY_THREEJS -> VisualSyncAction.SKIP
                }
                VisualSyncPreset.PREFER_DEVICE -> when (item.kind) {
                    VisualSyncKind.TAGS_PROMPTS,
                    VisualSyncKind.CHAT_SESSIONS,
                    VisualSyncKind.METADATA_BUNDLE,
                    VisualSyncKind.MODIFIED_IMAGE,
                    VisualSyncKind.PHONE_ONLY_IMAGE,
                    VisualSyncKind.PHONE_ONLY_THUMB,
                    VisualSyncKind.PHONE_ONLY_THREEJS -> VisualSyncAction.PHONE_TO_DRIVE
                    VisualSyncKind.CLOUD_ONLY_IMAGE,
                    VisualSyncKind.CLOUD_ONLY_THREEJS -> VisualSyncAction.SKIP
                }
                VisualSyncPreset.MIRROR_DEVICE -> when (item.kind) {
                    VisualSyncKind.TAGS_PROMPTS,
                    VisualSyncKind.CHAT_SESSIONS,
                    VisualSyncKind.METADATA_BUNDLE,
                    VisualSyncKind.MODIFIED_IMAGE,
                    VisualSyncKind.PHONE_ONLY_IMAGE,
                    VisualSyncKind.PHONE_ONLY_THUMB,
                    VisualSyncKind.PHONE_ONLY_THREEJS -> VisualSyncAction.PHONE_TO_DRIVE
                    VisualSyncKind.CLOUD_ONLY_IMAGE,
                    VisualSyncKind.CLOUD_ONLY_THREEJS -> VisualSyncAction.TRASH_DRIVE
                }
                VisualSyncPreset.BIDIRECTIONAL -> when (item.kind) {
                    VisualSyncKind.CLOUD_ONLY_IMAGE,
                    VisualSyncKind.CLOUD_ONLY_THREEJS -> VisualSyncAction.DRIVE_TO_PHONE
                    VisualSyncKind.PHONE_ONLY_IMAGE,
                    VisualSyncKind.PHONE_ONLY_THUMB,
                    VisualSyncKind.PHONE_ONLY_THREEJS -> VisualSyncAction.PHONE_TO_DRIVE
                    VisualSyncKind.TAGS_PROMPTS,
                    VisualSyncKind.CHAT_SESSIONS,
                    VisualSyncKind.MODIFIED_IMAGE,
                    VisualSyncKind.METADATA_BUNDLE -> item.defaultAction
                }
            }
        }
    }

    suspend fun scanDiffs(
        context: Context,
        onPartialResult: ((VisualDiffScanResult) -> Unit)? = null,
        forceFullRefresh: Boolean = false,
        onProgress: (String) -> Unit
    ): VisualDiffScanResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!DataManager.isLoaded) {
            DataManager.loadData(app)
        }
        val profiler = SyncTimingProfiler("SCAN 計測ログ")
        val tInitLoad = profiler.now()
        TagManager.loadTags(app)
        if (PromptCardManager.promptCards.isEmpty()) {
            PromptCardManager.loadCards(app)
        }
        if (PresetManager.presets.isEmpty()) {
            PresetManager.loadPresets(app)
        }
        profiler.record("起動: Tag/Prompt/Preset読込", tInitLoad)

        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            return@withContext emptyResult(
                error = "Drive Sync Settings (GAS) が未設定です。設定ボタンから GAS URL とトークンを登録してください。"
            )
        }

        if (DriveSessionCache.peekValid(app, url, token) == null) {
            onProgress("Google Drive に接続中...")
        } else {
            onProgress("タグ・メタデータ・3D作品・イラストを並列検査中...")
        }

        // 起動準備を並列化: Drive 認証・フォルダ解決（通信）とローカル索引・指紋構築（端末内処理）を同時実行
        var threeJsWorksFolderId: String? = null
        var snapshotsFolderId: String? = null
        var userDataFolderId: String? = null
        var directSession: DriveDirectSession? = null
        var localChatCount = 0
        var localTagCount = 0
        var localImages: List<ImageEntry> = emptyList()
        var manifestObj = JSONObject()
        var thumbUris: List<String> = emptyList()
        var localThreeJsIds: Set<String> = emptySet()
        var localPromptFp = TagPromptFingerprint()
        var localTagHash = ""
        val managedFileNames = HashSet<String>()
        val managedCanonicalKeys = HashSet<String>()
        val managedBaseNames = HashSet<String>()
        var managedDirPrefixes: List<String> = emptyList()

        val localThreeJsWorks = coroutineScope {
            val sessionDef = async(Dispatchers.IO) {
                val tSess = profiler.now()
                val rawSession = runCatching {
                    DriveSessionCache.acquire(app, url, token)
                }.getOrNull() ?: return@async null
                val configuredRoot = DriveRootResolver.getRootFolder(app)
                if (configuredRoot != null) {
                    var activeSession = rawSession
                    val layout = try {
                        DriveRootResolver.resolveLayoutCached(
                            app,
                            activeSession.accessToken,
                            configuredRoot.first,
                            configuredRoot.second
                        )
                    } catch (exc: IOException) {
                        if (!DriveSessionCachePolicy.isAuthError(exc.message)) {
                            throw exc
                        }
                        DriveSessionCache.invalidate(app)
                        activeSession = DriveSessionCache.acquire(app, url, token, SessionFetchMode.FORCE_REFRESH)
                        DriveRootResolver.resolveLayoutCached(
                            app,
                            activeSession.accessToken,
                            configuredRoot.first,
                            configuredRoot.second
                        )
                    }
                    snapshotsFolderId = layout.snapshotsFolderId
                    userDataFolderId = layout.userDataFolderId
                    threeJsWorksFolderId = layout.threeJsWorksFolderId ?: runCatching {
                        DriveRootResolver.resolveOrEnsureThreeJsWorksFolderId(
                            app,
                            activeSession.accessToken,
                            configuredRoot.first
                        )
                    }.getOrNull()
                    val mergedFolders = LinkedHashMap(activeSession.folderIds)
                    layout.imagesMediaFolderId?.let { mergedFolders[VaultMediaCategory.IMAGES] = it }
                    layout.thumbsMediaFolderId?.let { mergedFolders[VaultMediaCategory.THUMBNAILS] = it }
                    layout.diaryMediaFolderId?.let { mergedFolders[VaultMediaCategory.DIARY] = it }
                    activeSession.copy(folderIds = mergedFolders)
                } else {
                    rawSession
                }.also {
                    profiler.record("起動並列: Drive認証＋フォルダ解決", tSess, if (it != null) "direct=OK" else "direct=NULL")
                }
            }
            val localPrepDef = async(Dispatchers.IO) {
                val tLocal = profiler.now()
                localChatCount = countLocalChatFiles(app)
                localTagCount = TagManager.allTags.size
                localPromptFp = computeLocalPromptFingerprint()
                localTagHash = computeLocalTagSetHash()
                localImages = DataManager.allImages.toList()
                manifestObj = DriveBackupSync.exportManifestJson(app)
                thumbUris = collectLocalThumbUris()
                val works = ThreeJsWorkStore.loadWorks(app).filter {
                    ThreeJsWorkStore.workFileForSync(app, it.id) != null
                }
                localThreeJsIds = works.map { it.id }.toHashSet()
                val dirs = ManagedVisualStorage.managedImageDirs(app)
                managedDirPrefixes = buildManagedDirPrefixesFromDirs(dirs)
                for (visualDir in dirs) {
                    visualDir.listFiles()?.forEach { f ->
                        if (f.isFile && f.length() > 0L) {
                            managedFileNames.add(f.name)
                            canonicalImageMatchKey(f.name)?.let(managedCanonicalKeys::add)
                            baseOriginalFileName(f.name)?.let(managedBaseNames::add)
                        }
                    }
                }
                profiler.record("起動並列: ローカル索引・指紋・走査", tLocal, "画像${localImages.size}/タグ${localTagCount}/3D${works.size}")
                works
            }
            directSession = sessionDef.await()
            localPrepDef.await()
        }

        onProgress("タグ・メタデータ・3D作品・イラストを並列検査中...")

        // 段階的（ストリーミング）差分通知用のスレッドセーフなスロット
        val emitLock = Any()
        var tagsItems: List<VisualSyncItem> = emptyList()
        var chatItems: List<VisualSyncItem> = emptyList()
        var metaItems: List<VisualSyncItem> = emptyList()
        var imageItems: List<VisualSyncItem> = emptyList()
        var thumbItems: List<VisualSyncItem> = emptyList()
        var threeJsItems: List<VisualSyncItem> = emptyList()
        var cloudImageCount = 0
        var syncedImageCount = 0
        var cloudTagCount = 0
        var cloudChatCount = 0
        var cloudThreeJsCount = 0
        val pendingStages = LinkedHashSet<String>().apply {
            add("タグ・指示書")
            add("チャット履歴")
            add("メタデータ")
            add("3D作品")
            add("イラスト")
            add("サムネイル")
        }

        fun buildSnapshotLocked(isPartial: Boolean): VisualDiffScanResult {
            val merged = ArrayList<VisualSyncItem>(
                tagsItems.size + chatItems.size + metaItems.size + imageItems.size + thumbItems.size + threeJsItems.size
            )
            merged.addAll(tagsItems)
            merged.addAll(chatItems)
            merged.addAll(metaItems)
            merged.addAll(imageItems)
            merged.addAll(thumbItems)
            merged.addAll(threeJsItems)
            val progressMsg = if (isPartial && pendingStages.isNotEmpty()) {
                "${pendingStages.joinToString("・")}を確認中..."
            } else {
                null
            }
            return VisualDiffScanResult(
                items = merged,
                localImageCount = localImages.size,
                cloudImageCount = cloudImageCount,
                syncedImageCount = syncedImageCount,
                localTagCount = localTagCount,
                cloudTagCount = cloudTagCount,
                localChatCount = localChatCount,
                cloudChatCount = cloudChatCount,
                localThreeJsCount = localThreeJsWorks.size,
                cloudThreeJsCount = cloudThreeJsCount,
                accessToken = directSession?.accessToken,
                isPartial = isPartial,
                scanProgressText = progressMsg
            )
        }

        fun emitPartialUpdate() {
            val callback = onPartialResult ?: return
            val partial = synchronized(emitLock) { buildSnapshotLocked(isPartial = true) }
            partial.scanProgressText?.let { onProgress(it) }
            callback(partial)
        }

        // 案C: ローカルの未送信候補（manifest未登録の管理画像）をネットワーク待ち0秒で先行表示
        if (manifestObj.length() > 0) {
            val tInstant = profiler.now()
            val instantUnuploaded = ArrayList<VisualSyncItem>()
            for (entry in localImages) {
                val uriStr = entry.uri.toString()
                if (!isManagedUriFast(entry.uri, managedDirPrefixes)) continue
                if (manifestObj.optJSONObject(uriStr) != null) continue
                val displayName = extractDisplayNameFast(app, entry.uri, isManaged = true)
                instantUnuploaded.add(
                    VisualSyncItem(
                        id = "phone_img_$uriStr",
                        kind = VisualSyncKind.PHONE_ONLY_IMAGE,
                        title = displayName,
                        subtitle = "端末のみ（未バックアップ・即時送信可能）",
                        localUri = uriStr,
                        action = VisualSyncAction.PHONE_TO_DRIVE
                    )
                )
            }
            if (instantUnuploaded.isNotEmpty()) {
                synchronized(emitLock) {
                    imageItems = instantUnuploaded
                }
                emitPartialUpdate()
            }
            profiler.record("起動: 未送信候補の先行抽出", tInstant, "${instantUnuploaded.size}件")
        }

        coroutineScope {
            // 1. スナップショット ＋ 分離軽量メタデータ(visual_meta_latest.json)を並列ロード
            val visualMetaDef = async(Dispatchers.IO) {
                val tVm = profiler.now()
                withTimeoutOrNull(25_000L) {
                    runCatching {
                        loadCloudVisualMetaFast(
                            app = app,
                            url = url,
                            token = token,
                            directSession = directSession,
                            snapshotsFolderId = snapshotsFolderId,
                            userDataFolderId = userDataFolderId
                        )
                    }.getOrNull()
                }.also {
                    profiler.record("並列: visual_meta_latest.json取得", tVm, if (it != null) "${it.size}件" else "null")
                }
            }
            // 0. 独立ドメイン1: タグ定義・キャラ指示書 (tags/tags_latest.json)
            val tagsDef = async(Dispatchers.IO) {
                val tTags = profiler.now()
                val tagsParsed = withTimeoutOrNull(15_000L) {
                    runCatching {
                        loadCloudTagsFast(
                            app = app,
                            url = url,
                            token = token,
                            directSession = directSession,
                            userDataFolderId = userDataFolderId
                        )
                    }.getOrNull()
                }
                val detectedTags = ArrayList<VisualSyncItem>(1)
                if (tagsParsed != null) {
                    val fastPromptsDiffer = localPromptFp.overallHash != tagsParsed.promptFingerprint.overallHash
                    val fastTagsDiffer = tagsParsed.tagCount != localTagCount ||
                        (tagsParsed.tagSetHash.isNotEmpty() && tagsParsed.tagSetHash != localTagHash)
                    if (fastPromptsDiffer || fastTagsDiffer) {
                        val fastCounts = CloudMetaCounts(
                            imageCount = localImages.size,
                            tagCount = tagsParsed.tagCount,
                            tagSetHash = tagsParsed.tagSetHash,
                            chatCount = localChatCount,
                            promptFingerprint = tagsParsed.promptFingerprint,
                            snapshotTimestampMs = tagsParsed.modifiedTimeMs
                        )
                        val baseRec = resolveMetadataRecommendation(
                            app = app,
                            counts = fastCounts,
                            localImageCount = localImages.size,
                            localChatCount = localChatCount,
                            localPromptHash = localPromptFp.overallHash,
                            localTagHash = localTagHash
                        )
                        val changedTags = if (fastPromptsDiffer) {
                            (localPromptFp.perTagHashes.keys + tagsParsed.promptFingerprint.perTagHashes.keys)
                                .sorted()
                                .filter { tag -> localPromptFp.perTagHashes[tag] != tagsParsed.promptFingerprint.perTagHashes[tag] }
                        } else {
                            emptyList()
                        }
                        var hasLocalOnlyVariant = false
                        var hasCloudOnlyVariant = false
                        for (tag in changedTags) {
                            val lv = localPromptFp.perTagVariantNames[tag].orEmpty()
                            val cv = tagsParsed.promptFingerprint.perTagVariantNames[tag].orEmpty()
                            if ((lv - cv).isNotEmpty()) hasLocalOnlyVariant = true
                            if ((cv - lv).isNotEmpty()) hasCloudOnlyVariant = true
                        }
                        val (recAction, recReason) = when {
                            (hasLocalOnlyVariant && hasCloudOnlyVariant) || baseRec.first == VisualSyncAction.SKIP ->
                                VisualSyncAction.MERGE to "推奨: 両方を統合（端末・クラウド双方のタグ・指示書を非破壊で統合）"
                            hasCloudOnlyVariant && !hasLocalOnlyVariant ->
                                VisualSyncAction.MERGE to "推奨: 両方を統合（クラウド側の新規指示書を安全に取り込み）"
                            hasLocalOnlyVariant && !hasCloudOnlyVariant ->
                                VisualSyncAction.MERGE to "推奨: 両方を統合（端末側の新規指示書を安全に反映）"
                            else -> baseRec
                        }
                        val tagSubtitle = "端末: タグ${localTagCount} / 指示書${localPromptFp.totalVariantCount}  ↔  クラウド: タグ${tagsParsed.tagCount} / 指示書${tagsParsed.promptFingerprint.totalVariantCount}"
                        val tagReasons = ArrayList<String>(4).apply {
                            add("タグ定義: 端末 ${localTagCount}件 ↔ クラウド ${tagsParsed.tagCount}件")
                            if (fastPromptsDiffer) {
                                val detail = formatPromptDiffDetail(changedTags, localPromptFp, tagsParsed.promptFingerprint)
                                add("キャラ指示書・プロンプト差分: 端末 ${localPromptFp.totalVariantCount}件 ↔ クラウド ${tagsParsed.promptFingerprint.totalVariantCount}件$detail")
                            } else {
                                add("キャラ指示書・プロンプト: 一致 (${localPromptFp.totalVariantCount}件)")
                            }
                            add(recReason)
                        }
                        detectedTags.add(
                            VisualSyncItem(
                                id = "tags_prompts",
                                kind = VisualSyncKind.TAGS_PROMPTS,
                                title = "タグ定義・キャラ指示書",
                                subtitle = tagSubtitle,
                                changeReasons = tagReasons,
                                action = recAction,
                                defaultAction = recAction
                            )
                        )
                    }
                    synchronized(emitLock) {
                        tagsItems = detectedTags
                        cloudTagCount = tagsParsed.tagCount
                        pendingStages.remove("タグ・指示書")
                    }
                    emitPartialUpdate()
                } else {
                    if (localTagCount > 0 || localPromptFp.totalVariantCount > 0) {
                        detectedTags.add(
                            VisualSyncItem(
                                id = "tags_prompts",
                                kind = VisualSyncKind.TAGS_PROMPTS,
                                title = "タグ定義・キャラ指示書",
                                subtitle = "端末: タグ${localTagCount} / 指示書${localPromptFp.totalVariantCount}  ↔  クラウド: 未作成",
                                changeReasons = listOf("推奨: この端末を反映（クラウドにタグ・指示書の初期バックアップを作成）"),
                                action = VisualSyncAction.PHONE_TO_DRIVE,
                                defaultAction = VisualSyncAction.PHONE_TO_DRIVE
                            )
                        )
                    }
                    synchronized(emitLock) {
                        tagsItems = detectedTags
                        pendingStages.remove("タグ・指示書")
                    }
                    emitPartialUpdate()
                }
                profiler.record("並列: tags_latest.json取得・比較", tTags, if (tagsParsed != null) "タグ${tagsParsed.tagCount}" else "null")
                tagsParsed
            }

            // 0.5. 独立ドメイン2: AIキャラチャット履歴 (chat/chat_sessions_latest.json リアルタイム正本)
            val chatDef = async(Dispatchers.IO) {
                val tChat = profiler.now()
                val localChatIds = runCatching { ChatRealtimeCloudSync.listLocalChatSessionIds(app) }.getOrDefault(emptySet())
                val remoteSummary = withTimeoutOrNull(15_000L) {
                    runCatching { ChatRealtimeCloudSync.fetchRemoteChatSessionsSummary(app) }.getOrNull()
                }
                val detectedChat = ArrayList<VisualSyncItem>(1)
                if (remoteSummary != null) {
                    val onlyLocal = localChatIds - remoteSummary.sessionIds
                    val onlyCloud = remoteSummary.sessionIds - localChatIds
                    if (onlyLocal.isNotEmpty() || onlyCloud.isNotEmpty()) {
                        val (recAction, recReason) = when {
                            onlyLocal.isNotEmpty() && onlyCloud.isNotEmpty() ->
                                VisualSyncAction.MERGE to "推奨: 両方を統合（端末のみ ${onlyLocal.size}件 ＋ クラウドのみ ${onlyCloud.size}件 を非破壊で統合）"
                            onlyLocal.isNotEmpty() ->
                                VisualSyncAction.MERGE to "推奨: 両方を統合（端末の新規チャット ${onlyLocal.size}件 をクラウドへ安全に追加）"
                            else ->
                                VisualSyncAction.MERGE to "推奨: 両方を統合（クラウドの新規チャット ${onlyCloud.size}件 を端末へ安全に追加）"
                        }
                        val chatSubtitle = "端末: チャット${localChatIds.size}件  ↔  クラウド: チャット${remoteSummary.sessionCount}件"
                        val chatReasons = ArrayList<String>(4).apply {
                            add("AIチャット履歴 (リアルタイム同期正本): 端末 ${localChatIds.size}件 ↔ クラウド ${remoteSummary.sessionCount}件")
                            if (onlyLocal.isNotEmpty()) add("端末のみに存在: ${onlyLocal.size}件")
                            if (onlyCloud.isNotEmpty()) add("クラウドのみに存在: ${onlyCloud.size}件")
                            add(recReason)
                        }
                        detectedChat.add(
                            VisualSyncItem(
                                id = "chat_sessions",
                                kind = VisualSyncKind.CHAT_SESSIONS,
                                title = "AIキャラチャット履歴",
                                subtitle = chatSubtitle,
                                changeReasons = chatReasons,
                                action = recAction,
                                defaultAction = recAction
                            )
                        )
                    }
                    synchronized(emitLock) {
                        chatItems = detectedChat
                        if (localChatIds.isNotEmpty()) localChatCount = localChatIds.size
                        cloudChatCount = remoteSummary.sessionCount
                        pendingStages.remove("チャット履歴")
                    }
                    emitPartialUpdate()
                } else {
                    if (localChatIds.isNotEmpty()) {
                        detectedChat.add(
                            VisualSyncItem(
                                id = "chat_sessions",
                                kind = VisualSyncKind.CHAT_SESSIONS,
                                title = "AIキャラチャット履歴",
                                subtitle = "端末: チャット${localChatIds.size}件  ↔  クラウド: 未作成",
                                changeReasons = listOf("推奨: この端末を反映（クラウドにチャット履歴の初期バックアップを作成）"),
                                action = VisualSyncAction.PHONE_TO_DRIVE,
                                defaultAction = VisualSyncAction.PHONE_TO_DRIVE
                            )
                        )
                    }
                    synchronized(emitLock) {
                        chatItems = detectedChat
                        if (localChatIds.isNotEmpty()) localChatCount = localChatIds.size
                        pendingStages.remove("チャット履歴")
                    }
                    emitPartialUpdate()
                }
                profiler.record("並列: chat_sessions_latest.json取得・比較", tChat, if (remoteSummary != null) "チャット${remoteSummary.sessionCount}" else "null")
                remoteSummary
            }

            // 1. 独立ドメイン3: 画像インデックス・イメージセット (user_data_latest.json / visual_meta_latest.json)
            val snapDef = async(Dispatchers.IO) {
                val tSnap = profiler.now()
                val parsed = withTimeoutOrNull(35_000L) {
                    runCatching {
                        loadCloudSnapshotFast(
                            app = app,
                            url = url,
                            token = token,
                            directSession = directSession,
                            snapshotsFolderId = snapshotsFolderId,
                            userDataFolderId = userDataFolderId
                        )
                    }.getOrNull()
                }
                val tagsParsed = runCatching { tagsDef.await() }.getOrNull()
                val chatSummary = runCatching { chatDef.await() }.getOrNull()
                val cloudRoot = parsed?.root
                val counts = parsed?.counts ?: CloudMetaCounts()
                val hasCloudSnap = cloudRoot != null
                val imageIndexDiffers = hasCloudSnap && counts.imageCount != localImages.size
                val shouldUploadInitialMeta = !hasCloudSnap && localImages.isNotEmpty()
                val localMetaItems = ArrayList<VisualSyncItem>(1)
                if (hasCloudSnap && !imageIndexDiffers && tagsItems.isEmpty() && chatItems.isEmpty()) {
                    recordMetaBaseline(
                        app = app,
                        snapshotTsMs = counts.snapshotTimestampMs,
                        promptHash = localPromptFp.overallHash,
                        tagSetHash = localTagHash,
                        imageCount = localImages.size,
                        chatCount = localChatCount
                    )
                }
                if (imageIndexDiffers || shouldUploadInitialMeta) {
                    val rec = if (shouldUploadInitialMeta) {
                        VisualSyncAction.PHONE_TO_DRIVE to "推奨: この端末を反映（クラウドに画像インデックスの初期バックアップを作成）"
                    } else if (localImages.size > counts.imageCount) {
                        VisualSyncAction.PHONE_TO_DRIVE to "推奨: この端末を反映（端末側の画像インデックス件数が多い）"
                    } else {
                        VisualSyncAction.DRIVE_TO_PHONE to "推奨: クラウドを反映（クラウド側の画像インデックス件数が多い）"
                    }
                    val metaSubtitle = "端末: 画像${localImages.size}件  ↔  クラウド: 画像${counts.imageCount}件"
                    val metaReasons = listOf(
                        "画像インデックス・イメージセット: 端末 ${localImages.size}件 ↔ クラウド ${counts.imageCount}件",
                        rec.second
                    )
                    localMetaItems.add(
                        VisualSyncItem(
                            id = "meta_bundle",
                            kind = VisualSyncKind.METADATA_BUNDLE,
                            title = "画像インデックス・イメージセット",
                            subtitle = metaSubtitle,
                            changeReasons = metaReasons,
                            action = rec.first,
                            defaultAction = rec.first
                        )
                    )
                }
                synchronized(emitLock) {
                    metaItems = localMetaItems
                    if (tagsParsed == null) cloudTagCount = counts.tagCount
                    if (chatSummary == null) cloudChatCount = counts.chatCount
                    pendingStages.remove("メタデータ")
                }
                emitPartialUpdate()
                profiler.record("並列: user_data_latest.json取得・比較", tSnap, if (parsed != null) "画像${counts.imageCount}" else "null")
                parsed
            }

            // 2. Three.js 作品（軽量なのですぐ完了し先行表示される）
            val threeJsDef = async(Dispatchers.IO) {
                val t3js = profiler.now()
                val remoteThreeJsFiles = withTimeoutOrNull(25_000L) {
                    runCatching {
                        listThreeJsWorksFiles(app, url, token, directSession, threeJsWorksFolderId)
                    }.getOrNull()
                }.orEmpty()
                val remoteThreeJsById = LinkedHashMap<String, Pair<String, String>>()
                for ((cloudName, driveId) in remoteThreeJsFiles.entries.sortedBy { it.key }) {
                    val workId = ThreeJsWorkStore.workIdFromSyncFileName(cloudName)
                    if (workId.isNotEmpty()) {
                        remoteThreeJsById.putIfAbsent(workId, cloudName to driveId)
                    }
                }
                val detected = ArrayList<VisualSyncItem>()
                for (work in localThreeJsWorks) {
                    if (work.id !in remoteThreeJsById) {
                        val fileName = ThreeJsWorkStore.syncFileName(work.id)
                        detected.add(
                            VisualSyncItem(
                                id = "phone_3js_${work.id}",
                                kind = VisualSyncKind.PHONE_ONLY_THREEJS,
                                title = "${work.title} ($fileName)",
                                subtitle = "Three.js作品 · 端末のみ（ThreeJsWorksへ保存）",
                                localUri = work.id,
                                cloudFileName = fileName,
                                localUpdatedAtMs = work.updatedAtMs,
                                action = VisualSyncAction.PHONE_TO_DRIVE
                            )
                        )
                    }
                }
                for ((workId, pair) in remoteThreeJsById) {
                    if (workId !in localThreeJsIds) {
                        val (cloudName, driveId) = pair
                        detected.add(
                            VisualSyncItem(
                                id = "cloud_3js_$driveId",
                                kind = VisualSyncKind.CLOUD_ONLY_THREEJS,
                                title = cloudName,
                                subtitle = "Three.js作品 · クラウドのみ（ThreeJsWorksから取得）",
                                cloudFileName = cloudName,
                                driveFileId = driveId,
                                action = VisualSyncAction.DRIVE_TO_PHONE
                            )
                        )
                    }
                }
                synchronized(emitLock) {
                    threeJsItems = detected
                    cloudThreeJsCount = remoteThreeJsById.size
                    pendingStages.remove("3D作品")
                }
                emitPartialUpdate()
                profiler.record("並列: Three.js作品一覧・比較", t3js, "クラウド${remoteThreeJsFiles.size}件")
            }

            // 3. クラウドサムネイル一覧
            val thumbDef = async(Dispatchers.IO) {
                val tThumb = profiler.now()
                val remoteThumbs = withTimeoutOrNull(25_000L) {
                    runCatching {
                        listCategoryMedia(app, url, token, directSession, VaultMediaCategory.THUMBNAILS)
                    }.getOrNull()
                }.orEmpty()
                val detectedThumbs = ArrayList<VisualSyncItem>()
                for (uriStr in thumbUris) {
                    val recObj = manifestObj.optJSONObject(uriStr)
                    val mappedName = recObj?.optString("fileName").orEmpty()
                    val inCloud = mappedName.isNotBlank() && remoteThumbs.containsKey(mappedName)
                    if (!inCloud) {
                        val parsedUri = Uri.parse(uriStr)
                        if (canOpenUriFast(app, parsedUri)) {
                            val name = extractDisplayNameFast(app, parsedUri, isManaged = parsedUri.scheme.equals("file", ignoreCase = true))
                            detectedThumbs.add(
                                VisualSyncItem(
                                    id = "phone_thumb_$uriStr",
                                    kind = VisualSyncKind.PHONE_ONLY_THUMB,
                                    title = name,
                                    subtitle = "サムネイル・端末のみ（未バックアップ）",
                                    localUri = uriStr,
                                    action = VisualSyncAction.PHONE_TO_DRIVE
                                )
                            )
                        }
                    }
                }
                synchronized(emitLock) {
                    thumbItems = detectedThumbs
                    pendingStages.remove("サムネイル")
                }
                emitPartialUpdate()
                profiler.record("並列: サムネイル一覧・差分計算", tThumb, "クラウド${remoteThumbs.size}件")
            }

            // 4. クラウド画像一覧 ＋ 2ハッシュ完全整合（並列ハッシュ ＋ Drive増分先読み ＋ メタ単一正本化）
            val imgDef = async(Dispatchers.IO) {
                val tImgAll = profiler.now()
                ensureFileHashCacheLoaded(app)

                // Drive増分一覧（Changes API）をローカル準備と完全並列で先読み開始
                val imagesFolderId = directSession?.folderIds?.get(VaultMediaCategory.IMAGES)
                val remoteIncDef = if (!forceFullRefresh && directSession != null && !imagesFolderId.isNullOrBlank()) {
                    async(Dispatchers.IO) {
                        val tInc = profiler.now()
                        withTimeoutOrNull(20_000L) {
                            runCatching {
                                loadRemoteImagesIncremental(
                                    app = app,
                                    url = url,
                                    token = token,
                                    directSession = directSession,
                                    folderId = imagesFolderId
                                )
                            }.getOrNull()
                        }.also {
                            profiler.record("並列: Drive画像増分一覧(Changes)", tInc, if (it != null) "${it.size}件" else "null")
                        }
                    }
                } else {
                    null
                }

                // 管理フォルダ内の全ファイルMD5セットを構築（キャッシュ未登録分のみ4並列で高速計算）
                val tMd5 = profiler.now()
                val managedMd5Set = HashSet<String>()
                val managedMd5ByPath = HashMap<String, String>()
                val managedFilesList = ArrayList<File>()
                for (visualDir in ManagedVisualStorage.managedImageDirs(app)) {
                    visualDir.listFiles()?.forEach { f ->
                        if (f.isFile && f.length() > 0L) {
                            managedFilesList.add(f)
                        }
                    }
                }
                val uncachedFiles = ArrayList<File>()
                for (f in managedFilesList) {
                    val cached = fileHashCache[f.absolutePath]
                    if (cached != null && cached.size == f.length() && cached.lastModified == f.lastModified()) {
                        managedMd5Set.add(cached.md5)
                        managedMd5ByPath[f.absolutePath] = cached.md5
                    } else {
                        uncachedFiles.add(f)
                    }
                }
                if (uncachedFiles.isNotEmpty()) {
                    val hashSem = Semaphore(4)
                    val doneHash = AtomicInteger(0)
                    val totalUncached = uncachedFiles.size
                    val md5Results = coroutineScope {
                        uncachedFiles.map { f ->
                            async(Dispatchers.IO) {
                                hashSem.withPermit {
                                    val md5 = getOrComputeFileMd5(f)
                                    val done = doneHash.incrementAndGet()
                                    if (done % 25 == 0 || done == totalUncached) {
                                        onProgress("新規画像のハッシュを計算中 ($done / $totalUncached 枚)...")
                                    }
                                    f.absolutePath to md5
                                }
                            }
                        }.awaitAll()
                    }
                    for ((path, md5) in md5Results) {
                        if (!md5.isNullOrBlank()) {
                            managedMd5Set.add(md5)
                            managedMd5ByPath[path] = md5
                        }
                    }
                }
                profiler.record("並列: ローカルMD5テーブル構築", tMd5, "全${managedFilesList.size}件/新規計算${uncachedFiles.size}件")

                // ローカル管理画像の2ハッシュ照合テーブルを準備
                data class PreparedLocalImg(
                    val entry: ImageEntry,
                    val uriStr: String,
                    val isManaged: Boolean,
                    val mappedCloudName: String,
                    val displayName: String,
                    val cleanTsName: String,
                    val canonicalKey: String?,
                    val imageMd5: String?,
                    val metaHash: String
                )
                val preparedLocals = ArrayList<PreparedLocalImg>(localImages.size)
                val localByMd5 = HashMap<String, PreparedLocalImg>(localImages.size)
                val localListByMd5 = HashMap<String, MutableList<PreparedLocalImg>>(localImages.size)
                val localByMapped = HashMap<String, PreparedLocalImg>()
                val localByDisplay = HashMap<String, PreparedLocalImg>()
                val localByClean = HashMap<String, PreparedLocalImg>()
                val localByCanonical = HashMap<String, PreparedLocalImg>()
                val localByBase = HashMap<String, PreparedLocalImg>()

                for (entry in localImages) {
                    val uriStr = entry.uri.toString()
                    val isManaged = isManagedUriFast(entry.uri, managedDirPrefixes)
                    val recObj = manifestObj.optJSONObject(uriStr)
                    val mappedCloudName = recObj?.optString("fileName").orEmpty()
                    val displayName = extractDisplayNameFast(app, entry.uri, isManaged)
                    val cleanTsName = ImageTimestampPolicy.toCleanTimestampName(
                        displayName,
                        ImageTimestampPolicy.extractTimestampMs(displayName)
                    ).orEmpty()
                    val canonicalKey = canonicalImageMatchKey(displayName)
                    val imageMd5 = if (isManaged) {
                        val directPath = entry.uri.path
                        (if (!directPath.isNullOrBlank()) managedMd5ByPath[directPath] ?: fileHashCache[directPath]?.md5 else null)
                            ?: resolveLocalFile(app, entry.uri)?.let { getOrComputeFileMd5(it) }
                    } else {
                        null
                    }
                    if (!imageMd5.isNullOrBlank()) {
                        managedMd5Set.add(imageMd5)
                    }
                    val metaHash = computeMetaHash(entry)
                    val prep = PreparedLocalImg(
                        entry = entry,
                        uriStr = uriStr,
                        isManaged = isManaged,
                        mappedCloudName = mappedCloudName,
                        displayName = displayName,
                        cleanTsName = cleanTsName,
                        canonicalKey = canonicalKey,
                        imageMd5 = imageMd5,
                        metaHash = metaHash
                    )
                    preparedLocals.add(prep)
                    if (isManaged) {
                        if (!imageMd5.isNullOrBlank()) {
                            localListByMd5.getOrPut(imageMd5) { ArrayList(2) }.add(prep)
                            val existingMd5 = localByMd5[imageMd5]
                            if (existingMd5 == null || entry.tags.size > existingMd5.entry.tags.size || entry.updatedAtMs > existingMd5.entry.updatedAtMs) {
                                localByMd5[imageMd5] = prep
                            }
                        }
                        if (mappedCloudName.isNotBlank()) localByMapped.putIfAbsent(mappedCloudName, prep)
                        if (displayName.isNotBlank()) localByDisplay.putIfAbsent(displayName, prep)
                        if (cleanTsName.isNotBlank()) localByClean.putIfAbsent(cleanTsName, prep)
                        if (canonicalKey != null) localByCanonical.putIfAbsent(canonicalKey, prep)
                        val baseName = baseOriginalFileName(displayName)
                        if (baseName != null) {
                            val existing = localByBase[baseName]
                            if (existing == null || entry.tags.size > existing.entry.tags.size || entry.updatedAtMs > existing.entry.updatedAtMs) {
                                localByBase[baseName] = prep
                            }
                        }
                    }
                }
                flushFileHashCache(app)

                // 分離軽量メタデータ (visual_meta_latest.json) が取得できていれば 2MB の user_data_latest.json を待たずに即照合へ進む
                val visualMetaList = visualMetaDef.await().orEmpty()
                val baseIndex = if (visualMetaList.isEmpty()) {
                    snapDef.await()?.imageIndex ?: CloudImageIndex()
                } else {
                    CloudImageIndex()
                }
                val cloudImageIndex = mergeCloudImageIndex(baseIndex, visualMetaList)

                val detectedImages = ArrayList<VisualSyncItem>()
                val emittedIds = HashSet<String>()
                val matchedLocalUris = HashSet<String>()
                val remoteEntries = LinkedHashMap<String, GoogleDriveClient.DriveRemoteFileEntry>()
                val remoteMd5Set = HashSet<String>()
                val remoteNameSet = HashSet<String>()
                val remoteByMd5 = HashMap<String, GoogleDriveClient.DriveRemoteFileEntry>()
                val remoteByName = HashMap<String, GoogleDriveClient.DriveRemoteFileEntry>()
                val matchedManifestBackfill = JSONObject()
                var syncedCnt = 0
                var lastEmittedCount = 0

                fun emitImageBatch(force: Boolean = false, progressOverride: String? = null) {
                    val threshold = if (detectedImages.size <= STREAM_INITIAL_SINGLE_LIMIT) 1 else STREAM_IMAGE_EMIT_BATCH
                    if (!force && detectedImages.size - lastEmittedCount < threshold) {
                        return
                    }
                    lastEmittedCount = detectedImages.size
                    val copy = ArrayList(detectedImages)
                    synchronized(emitLock) {
                        imageItems = copy
                        cloudImageCount = remoteEntries.size
                        syncedImageCount = syncedCnt
                    }
                    if (!progressOverride.isNullOrBlank()) {
                        onProgress(progressOverride)
                    }
                    emitPartialUpdate()
                }

                suspend fun processRemoteEntries(entries: List<GoogleDriveClient.DriveRemoteFileEntry>) {
                    var processedInChunk = 0
                    for (remote in entries) {
                        val cloudName = remote.name
                        val driveId = remote.id
                        val remoteMd5 = remote.md5Checksum?.trim()?.lowercase()?.ifBlank { null }
                        remoteEntries[driveId] = remote
                        if (remoteMd5 != null) {
                            remoteMd5Set.add(remoteMd5)
                            remoteByMd5.putIfAbsent(remoteMd5, remote)
                        }
                        if (cloudName.isNotBlank()) {
                            remoteNameSet.add(cloudName)
                            remoteByName.putIfAbsent(cloudName, remote)
                        }

                        val cloudKey = canonicalImageMatchKey(cloudName)
                        val cleanCloud = ImageTimestampPolicy.toCleanTimestampName(
                            cloudName,
                            ImageTimestampPolicy.extractTimestampMs(cloudName)
                        ).orEmpty()
                        val cloudBase = baseOriginalFileName(cloudName)

                        // 同一MD5の重複画像が端末に複数ある場合でも2枚目を取り残さないよう、
                        // 未照合の完全ファイル名一致・未照合の同一MD5候補を優先して突き合わせる
                        val md5Candidates = remoteMd5?.let { localListByMd5[it] }.orEmpty()
                        val exactUnmatched = localByMapped[cloudName]?.takeIf { it.uriStr !in matchedLocalUris }
                            ?: localByDisplay[cloudName]?.takeIf { it.uriStr !in matchedLocalUris }
                        val md5Matched = md5Candidates.firstOrNull { it.displayName == cloudName && it.uriStr !in matchedLocalUris }
                            ?: md5Candidates.firstOrNull { it.uriStr !in matchedLocalUris }
                            ?: remoteMd5?.let { localByMd5[it] }
                        val matchedLocal = exactUnmatched
                            ?: md5Matched
                            ?: localByMapped[cloudName]
                            ?: localByDisplay[cloudName]
                            ?: (if (cleanCloud.isNotBlank()) localByClean[cleanCloud] else null)
                            ?: (if (cloudKey != null) localByCanonical[cloudKey] else null)
                            ?: (if (cloudBase != null) localByBase[cloudBase] else null)

                        if (matchedLocal != null) {
                            if (matchedLocalUris.add(matchedLocal.uriStr)) {
                                syncedCnt++
                                if (!manifestObj.has(matchedLocal.uriStr) && cloudName.isNotBlank() && driveId.isNotBlank()) {
                                    matchedManifestBackfill.put(
                                        matchedLocal.uriStr,
                                        JSONObject().apply {
                                            put("category", VaultMediaCategory.IMAGES.wireName)
                                            put("fileName", cloudName)
                                            put("fileId", driveId)
                                        }
                                    )
                                }
                                val m1 = findCloudMeta(cloudImageIndex, cloudName, remoteMd5)
                                val m2 = findCloudMeta(cloudImageIndex, matchedLocal.displayName, matchedLocal.imageMd5)
                                val cloudMeta = when {
                                    m1 == null -> m2
                                    m2 == null -> m1
                                    isRicherCloudMeta(m2, m1) -> m2
                                    else -> m1
                                }
                                if (cloudMeta != null) {
                                    // ハッシュ2（metaHash）による完全整合チェック
                                    val cloudMetaHash = computeMetaHash(cloudMeta)
                                    if (matchedLocal.metaHash != cloudMetaHash) {
                                        val metaDiff = computeImageMetaDiff(
                                            local = matchedLocal.entry,
                                            cloud = cloudMeta,
                                            matchedByMd5 = md5Matched != null
                                        )
                                        if (metaDiff != null) {
                                            val itemId = "mod_img_${matchedLocal.uriStr}"
                                            if (emittedIds.add(itemId)) {
                                                detectedImages.add(
                                                    VisualSyncItem(
                                                        id = itemId,
                                                        kind = VisualSyncKind.MODIFIED_IMAGE,
                                                        title = matchedLocal.displayName,
                                                        subtitle = metaDiff.summary,
                                                        localUri = matchedLocal.uriStr,
                                                        cloudFileName = cloudName,
                                                        driveFileId = driveId,
                                                        cloudMeta = cloudMeta,
                                                        changeReasons = metaDiff.changeReasons,
                                                        localUpdatedAtMs = matchedLocal.entry.updatedAtMs,
                                                        cloudUpdatedAtMs = cloudMeta.updatedAtMs,
                                                        imageMd5 = remoteMd5 ?: matchedLocal.imageMd5,
                                                        localMetaHash = matchedLocal.metaHash,
                                                        cloudMetaHash = cloudMetaHash,
                                                        action = metaDiff.defaultAction,
                                                        defaultAction = metaDiff.defaultAction
                                                    )
                                                )
                                                emitImageBatch()
                                            }
                                        }
                                    }
                                }
                            }
                            processedInChunk++
                            if (processedInChunk % 50 == 0) yield()
                            continue
                        }

                        // 管理フォルダ内にバイト完全一致するファイルが存在する場合は重複としてスキップ
                        if ((remoteMd5 != null && remoteMd5 in managedMd5Set) ||
                            cloudName in managedFileNames ||
                            (cloudKey != null && cloudKey in managedCanonicalKeys) ||
                            (cloudBase != null && cloudBase in managedBaseNames)
                        ) {
                            processedInChunk++
                            if (processedInChunk % 50 == 0) yield()
                            continue
                        }

                        val itemId = "cloud_img_$driveId"
                        if (emittedIds.add(itemId)) {
                            val cloudMeta = findCloudMeta(cloudImageIndex, cloudName, remoteMd5)
                            val cloudSub = if (cloudMeta != null && cloudMeta.tags.isNotEmpty()) {
                                "クラウドのみ · タグ${cloudMeta.tags.size}件"
                            } else {
                                "クラウドのみ · タグ未登録"
                            }
                            val cloudReasons = if (cloudMeta != null && cloudMeta.tags.isNotEmpty()) {
                                val preview = cloudMeta.tags.take(6).joinToString(", ")
                                val more = if (cloudMeta.tags.size > 6) " ほか${cloudMeta.tags.size - 6}件" else ""
                                listOf("復元されるタグ (${cloudMeta.tags.size}件): $preview$more")
                            } else {
                                listOf("クラウドの JSON にタグ未登録（画像本体のみ取得）")
                            }
                            detectedImages.add(
                                VisualSyncItem(
                                    id = itemId,
                                    kind = VisualSyncKind.CLOUD_ONLY_IMAGE,
                                    title = cloudName,
                                    subtitle = cloudSub,
                                    cloudFileName = cloudName,
                                    driveFileId = driveId,
                                    thumbnailUrl = null,
                                    cloudMeta = cloudMeta,
                                    changeReasons = cloudReasons,
                                    cloudUpdatedAtMs = cloudMeta?.updatedAtMs ?: 0L,
                                    imageMd5 = remoteMd5,
                                    cloudMetaHash = cloudMeta?.let { computeMetaHash(it) },
                                    action = VisualSyncAction.DRIVE_TO_PHONE
                                )
                            )
                            emitImageBatch()
                        }
                        processedInChunk++
                        if (processedInChunk % 50 == 0) yield()
                    }
                }

                // 1) 先読み済みの Changes API 増分キャッシュ v2 (MD5付き) を反映（2回目以降は1リクエストで完了）
                var usedIncremental = false
                if (remoteIncDef != null) {
                    onProgress("Google Drive の画像変更差分を確認中...")
                    val incrementalEntries = remoteIncDef.await()
                    if (incrementalEntries != null) {
                        usedIncremental = true
                        processRemoteEntries(incrementalEntries)
                        emitImageBatch(force = true)
                    }
                }

                // 2) 初回またはキャッシュ無効時: MD5付きの軽量ページングで1ページ届くたびに順次表示
                if (!usedIncremental) {
                    var activeToken = directSession?.accessToken
                    var startTokenBeforeFullScan: String? = null
                    if (!activeToken.isNullOrBlank() && !imagesFolderId.isNullOrBlank()) {
                        startTokenBeforeFullScan = runCatching {
                            GoogleDriveClient.getChangesStartPageTokenDirect(activeToken)
                        }.getOrNull()
                        val pagedOk = try {
                            GoogleDriveClient.listFolderFileEntriesPagedDirect(
                                accessToken = activeToken,
                                folderId = imagesFolderId,
                                firstPageSize = 50,
                                nextPageSize = 250
                            ) { pageList, _ ->
                                processRemoteEntries(pageList)
                                emitImageBatch(
                                    force = true,
                                    progressOverride = "2ハッシュ照合中（${remoteEntries.size}枚確認済み）..."
                                )
                            }
                            true
                        } catch (exc: IOException) {
                            if (DriveSessionCachePolicy.isAuthError(exc.message)) {
                                DriveSessionCache.invalidate(app)
                                val refreshed = runCatching {
                                    DriveSessionCache.acquire(app, url, token, SessionFetchMode.FORCE_REFRESH)
                                }.getOrNull()
                                if (refreshed != null) {
                                    activeToken = refreshed.accessToken
                                    startTokenBeforeFullScan = runCatching {
                                        GoogleDriveClient.getChangesStartPageTokenDirect(refreshed.accessToken)
                                    }.getOrNull()
                                    runCatching {
                                        GoogleDriveClient.listFolderFileEntriesPagedDirect(
                                            accessToken = refreshed.accessToken,
                                            folderId = imagesFolderId,
                                            firstPageSize = 50,
                                            nextPageSize = 250
                                        ) { pageList, _ ->
                                            processRemoteEntries(pageList)
                                            emitImageBatch(
                                                force = true,
                                                progressOverride = "2ハッシュ照合中（${remoteEntries.size}枚確認済み）..."
                                            )
                                        }
                                        true
                                    }.getOrDefault(false)
                                } else {
                                    false
                                }
                            } else {
                                false
                            }
                        } catch (_: Exception) {
                            false
                        }

                        if (pagedOk && !startTokenBeforeFullScan.isNullOrBlank()) {
                            saveRemoteImagesIndexCache(
                                app = app,
                                folderId = imagesFolderId,
                                startPageToken = startTokenBeforeFullScan!!,
                                entries = remoteEntries.values.toList()
                            )
                        }
                        if (!pagedOk) {
                            val fallbackMap = runCatching {
                                GoogleDriveClient.listVaultMedia(url, token, VaultMediaCategory.IMAGES)
                            }.getOrDefault(emptyMap())
                            processRemoteEntries(
                                fallbackMap.entries.map { (name, id) ->
                                    GoogleDriveClient.DriveRemoteFileEntry(id = id, name = name)
                                }
                            )
                        }
                    } else {
                        val fallbackMap = runCatching {
                            GoogleDriveClient.listVaultMedia(url, token, VaultMediaCategory.IMAGES)
                        }.getOrDefault(emptyMap())
                        processRemoteEntries(
                            fallbackMap.entries.map { (name, id) ->
                                GoogleDriveClient.DriveRemoteFileEntry(id = id, name = name)
                            }
                        )
                    }
                }

                // 3) 端末のみイラスト（管理フォルダにあり、クラウドのどのページにも見つからなかったもの）
                for (prep in preparedLocals) {
                    if (!prep.isManaged || prep.uriStr in matchedLocalUris) {
                        continue
                    }
                    val alreadyBackedUpInCloud =
                        (!prep.imageMd5.isNullOrBlank() && prep.imageMd5 in remoteMd5Set) ||
                            (prep.displayName.isNotBlank() && prep.displayName in remoteNameSet) ||
                            (prep.mappedCloudName.isNotBlank() && prep.mappedCloudName in remoteNameSet)
                    if (alreadyBackedUpInCloud) {
                        if (matchedLocalUris.add(prep.uriStr)) {
                            syncedCnt++
                            if (!manifestObj.has(prep.uriStr)) {
                                val matchedRemote = prep.imageMd5?.let { remoteByMd5[it] }
                                    ?: remoteByName[prep.displayName]
                                    ?: remoteByName[prep.mappedCloudName]
                                if (matchedRemote != null && matchedRemote.name.isNotBlank() && matchedRemote.id.isNotBlank()) {
                                    matchedManifestBackfill.put(
                                        prep.uriStr,
                                        JSONObject().apply {
                                            put("category", VaultMediaCategory.IMAGES.wireName)
                                            put("fileName", matchedRemote.name)
                                            put("fileId", matchedRemote.id)
                                        }
                                    )
                                }
                            }
                        }
                        continue
                    }
                    val itemId = "phone_img_${prep.uriStr}"
                    if (emittedIds.add(itemId)) {
                        detectedImages.add(
                            VisualSyncItem(
                                id = itemId,
                                kind = VisualSyncKind.PHONE_ONLY_IMAGE,
                                title = prep.displayName,
                                subtitle = "端末のみ（未バックアップ）",
                                localUri = prep.uriStr,
                                imageMd5 = prep.imageMd5,
                                localMetaHash = prep.metaHash,
                                action = VisualSyncAction.PHONE_TO_DRIVE
                            )
                        )
                        emitImageBatch()
                    }
                }

                if (matchedManifestBackfill.length() > 0) {
                    runCatching { DriveBackupSync.importManifestJson(app, matchedManifestBackfill) }
                }

                synchronized(emitLock) {
                    imageItems = detectedImages
                    cloudImageCount = remoteEntries.size
                    syncedImageCount = syncedCnt
                    pendingStages.remove("イラスト")
                }
                emitPartialUpdate()
                profiler.record("並列: 画像2ハッシュ照合全体", tImgAll, "クラウド${remoteEntries.size}件/新規MD5=${uncachedFiles.size}件/差分${detectedImages.size}件")
            }

            awaitAll(visualMetaDef, tagsDef, chatDef, snapDef, threeJsDef, thumbDef, imgDef)
        }

        val finalResult = synchronized(emitLock) { buildSnapshotLocked(isPartial = false) }
        lastCompletedScan = finalResult
        lastCompletedScanMs = System.currentTimeMillis()
        lastScanTimingReport = profiler.buildReport()
        persistTimingLog(app)
        finalResult
    }

    suspend fun executePlan(
        context: Context,
        items: List<VisualSyncItem>,
        tracker: SyncTransferTracker? = null,
        onProgress: (String) -> Unit
    ): VisualSyncExecResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            return@withContext VisualSyncExecResult(failed = 1)
        }

        var metadataRestored = false
        var metadataUploaded = false
        var downloadedImages = 0
        var updatedImages = 0
        var uploadedImages = 0
        var uploadedThumbs = 0
        var downloadedThreeJs = 0
        var uploadedThreeJs = 0
        var failed = 0

        val tagsItem = items.firstOrNull {
            it.kind == VisualSyncKind.TAGS_PROMPTS && it.action != VisualSyncAction.SKIP
        }
        val chatItem = items.firstOrNull {
            it.kind == VisualSyncKind.CHAT_SESSIONS && it.action != VisualSyncAction.SKIP
        }
        val restoreMeta = items.any {
            it.kind == VisualSyncKind.METADATA_BUNDLE && it.action == VisualSyncAction.DRIVE_TO_PHONE
        }
        val uploadMeta = items.any {
            it.kind == VisualSyncKind.METADATA_BUNDLE && it.action == VisualSyncAction.PHONE_TO_DRIVE
        }
        val modifiedToPhone = items.filter {
            it.kind == VisualSyncKind.MODIFIED_IMAGE && it.action == VisualSyncAction.DRIVE_TO_PHONE
        }
        val modifiedToDrive = items.filter {
            it.kind == VisualSyncKind.MODIFIED_IMAGE && it.action == VisualSyncAction.PHONE_TO_DRIVE
        }
        val cloudOnlyToDownload = items.filter {
            it.kind == VisualSyncKind.CLOUD_ONLY_IMAGE && it.action == VisualSyncAction.DRIVE_TO_PHONE
        }
        val phoneOnlyImagesToUpload = items.filter {
            it.kind == VisualSyncKind.PHONE_ONLY_IMAGE && it.action == VisualSyncAction.PHONE_TO_DRIVE
        }
        val phoneOnlyThumbsToUpload = items.filter {
            it.kind == VisualSyncKind.PHONE_ONLY_THUMB && it.action == VisualSyncAction.PHONE_TO_DRIVE
        }
        val localMediaToUpload = phoneOnlyImagesToUpload + phoneOnlyThumbsToUpload
        val cloudThreeJsToDownload = items.filter {
            it.kind == VisualSyncKind.CLOUD_ONLY_THREEJS && it.action == VisualSyncAction.DRIVE_TO_PHONE
        }
        val phoneThreeJsToUpload = items.filter {
            it.kind == VisualSyncKind.PHONE_ONLY_THREEJS && it.action == VisualSyncAction.PHONE_TO_DRIVE
        }

        val execProfiler = SyncTimingProfiler("SYNC 実行計測ログ (${items.size}件)")

        // 0a. タグ定義・キャラ指示書の個別同期 (MERGE / DRIVE_TO_PHONE / PHONE_TO_DRIVE)
        if (tagsItem != null) {
            val tTagsExec = execProfiler.now()
            val label = when (tagsItem.action) {
                VisualSyncAction.MERGE -> "タグ・指示書を両方統合中"
                VisualSyncAction.DRIVE_TO_PHONE -> "タグ・指示書をクラウドから復元中"
                else -> "タグ・指示書をクラウドへ保存中"
            }
            tracker?.startPhase(label, 1)
            tracker?.taskStarted("タグ・指示書同期", tagsItem.id)
            onProgress("$label...")
            val ok = runCatching {
                when (tagsItem.action) {
                    VisualSyncAction.MERGE -> ChatRealtimeCloudSync.pushTagsToCloud(app, mergeFirst = true)
                    VisualSyncAction.DRIVE_TO_PHONE -> ChatRealtimeCloudSync.pullTagsFromCloud(app, merge = false)
                    VisualSyncAction.PHONE_TO_DRIVE -> ChatRealtimeCloudSync.pushTagsToCloud(app, mergeFirst = false)
                    else -> false
                }
            }.getOrDefault(false)
            if (ok) {
                parsedTagsCache = null
                if (tagsItem.action == VisualSyncAction.DRIVE_TO_PHONE || tagsItem.action == VisualSyncAction.MERGE) {
                    metadataRestored = true
                }
                if (tagsItem.action == VisualSyncAction.PHONE_TO_DRIVE || tagsItem.action == VisualSyncAction.MERGE) {
                    metadataUploaded = true
                }
                recordMetaBaseline(
                    app = app,
                    snapshotTsMs = System.currentTimeMillis(),
                    promptHash = computeLocalPromptFingerprint().overallHash,
                    tagSetHash = computeLocalTagSetHash(),
                    imageCount = DataManager.allImages.size,
                    chatCount = countLocalChatFiles(app)
                )
            } else {
                failed++
            }
            tracker?.taskFinished("タグ・指示書同期", tagsItem.id, success = ok)
            execProfiler.record("同期0a: タグ・指示書(${tagsItem.action})", tTagsExec, "ok=$ok")
        }

        // 0b. AIキャラチャット履歴の個別同期 (MERGE / DRIVE_TO_PHONE / PHONE_TO_DRIVE)
        if (chatItem != null) {
            val tChatExec = execProfiler.now()
            val label = when (chatItem.action) {
                VisualSyncAction.MERGE -> "チャット履歴を両方統合中"
                VisualSyncAction.DRIVE_TO_PHONE -> "チャット履歴をクラウドから復元中"
                else -> "チャット履歴をクラウドへ保存中"
            }
            tracker?.startPhase(label, 1)
            tracker?.taskStarted("チャット履歴同期", chatItem.id)
            onProgress("$label...")
            val ok = runCatching {
                when (chatItem.action) {
                    VisualSyncAction.MERGE -> ChatRealtimeCloudSync.pushChatSessionsToCloud(app, mergeFirst = true)
                    VisualSyncAction.DRIVE_TO_PHONE -> ChatRealtimeCloudSync.pullChatSessionsFromCloud(app, merge = false)
                    VisualSyncAction.PHONE_TO_DRIVE -> ChatRealtimeCloudSync.pushChatSessionsToCloud(app, mergeFirst = false)
                    else -> false
                }
            }.getOrDefault(false)
            if (ok) {
                if (chatItem.action == VisualSyncAction.DRIVE_TO_PHONE || chatItem.action == VisualSyncAction.MERGE) {
                    metadataRestored = true
                }
                if (chatItem.action == VisualSyncAction.PHONE_TO_DRIVE || chatItem.action == VisualSyncAction.MERGE) {
                    metadataUploaded = true
                }
            } else {
                failed++
            }
            tracker?.taskFinished("チャット履歴同期", chatItem.id, success = ok)
            execProfiler.record("同期0b: チャット履歴(${chatItem.action})", tChatExec, "ok=$ok")
        }

        // 1. クラウドからのメタデータ・欠損イラスト復元
        val metaItem = items.firstOrNull {
            it.kind == VisualSyncKind.METADATA_BUNDLE && it.action == VisualSyncAction.DRIVE_TO_PHONE
        }
        if (restoreMeta) {
            val tPhase1 = execProfiler.now()
            tracker?.startPhase("タグ・指示書・メタデータを復元中", 1)
            tracker?.taskStarted("メタデータ復元", metaItem?.id)
            onProgress("クラウドからタグ・指示書・メタデータを高速復元中...")
            val ok = runCatching {
                restoreMetadataBundleFast(app, url, token) { msg ->
                    tracker?.updateDetail(msg)
                    onProgress(msg)
                }
            }.getOrDefault(false)
            metadataRestored = ok
            if (!ok) {
                failed++
            }
            tracker?.taskFinished("メタデータ復元", metaItem?.id, success = ok)
            execProfiler.record("同期1: メタデータ復元", tPhase1, "ok=$ok")
        }

        // 1.5. 個別画像のメタデータ差分をクラウド→端末へ上書き反映
        if (modifiedToPhone.isNotEmpty()) {
            tracker?.startPhase("画像のタグ・メタデータを端末へ反映中", modifiedToPhone.size)
            val addedTags = LinkedHashSet<String>()
            var changedAny = false
            CloudDirtyTracker.runSuppressed(SyncDomain.VISUAL) {
                for (item in modifiedToPhone) {
                    val meta = item.cloudMeta
                    val target = DataManager.findImageByUri(item.localUri)
                    tracker?.taskStarted("↓ ${item.title.take(32)}", item.id)
                    if (meta != null && target != null) {
                        val effectiveTags = item.editedTags ?: meta.tags
                        target.tags.clear()
                        target.tags.addAll(effectiveTags)
                        target.description = meta.description
                        target.linkedChatId = meta.linkedChatId
                        target.isActive = meta.isActive
                        // 壁紙クロップは端末別に分離管理するため、共通メタ反映ではこの端末のクロップを上書きしない
                        if (target.cropRect == null && meta.cropRect != null) {
                            target.cropRect = RectF(meta.cropRect)
                        }
                        if (meta.createdAtMs > 0L && target.createdAtMs == 0L) {
                            target.createdAtMs = meta.createdAtMs
                        }
                        target.updatedAtMs = meta.updatedAtMs
                        addedTags.addAll(effectiveTags)
                        updatedImages++
                        changedAny = true
                        tracker?.taskFinished("↓ ${item.title.take(32)}", item.id, success = true)
                    } else {
                        failed++
                        tracker?.taskFinished("↓ ${item.title.take(32)}", item.id, success = false)
                    }
                }
                if (addedTags.isNotEmpty()) {
                    ensureTagsRegistered(app, addedTags)
                }
                if (changedAny) {
                    DataManager.saveData(app, createBackup = false)
                }
            }
        }

        // 2. クラウドのみイラストの 6並列ダイレクトダウンロードとタグ付き増分取り込み
        if (cloudOnlyToDownload.isNotEmpty()) {
            val accessToken = runCatching {
                DriveSessionCache.acquire(app, url, token).accessToken
            }.getOrNull()
            val destDir = PersistentStorageResolver.visualImagesDir(app)
            val semaphore = Semaphore(DOWNLOAD_PARALLELISM)
            val doneCount = AtomicInteger(0)
            val dlSuccess = AtomicInteger(0)
            val dlFail = AtomicInteger(0)
            class DownloadedImageRecord(
                val file: File,
                val cloudMeta: CloudImageMeta?,
                val cloudFileName: String,
                val driveFileId: String
            )
            val pendingFiles = ArrayList<DownloadedImageRecord>(INCREMENTAL_IMAGE_COMMIT)
            val listLock = Any()

            fun flushDownloadedImages() {
                val batch: List<DownloadedImageRecord>
                synchronized(listLock) {
                    if (pendingFiles.isEmpty()) {
                        return
                    }
                    batch = ArrayList(pendingFiles)
                    pendingFiles.clear()
                }
                val downloadedManifestBatch = JSONObject()
                CloudDirtyTracker.runSuppressed(SyncDomain.VISUAL) {
                    if (PromptCardManager.promptCards.isEmpty()) {
                        PromptCardManager.loadCards(app)
                    }
                    val existingByUri = DataManager.allImages.associateBy { it.uri.toString() }.toMutableMap()
                    val existingByName = HashMap<String, ImageEntry>(DataManager.allImages.size)
                    val existingByKey = HashMap<String, ImageEntry>(DataManager.allImages.size)
                    for (e in DataManager.allImages) {
                        val name = extractDisplayName(app, e.uri)
                        existingByName.putIfAbsent(name.lowercase(), e)
                        canonicalImageMatchKey(name)?.let { existingByKey.putIfAbsent(it, e) }
                    }
                    val restoredTags = LinkedHashSet<String>()
                    var changedAny = false
                    for (rec in batch) {
                        val file = rec.file
                        val cloudMeta = rec.cloudMeta
                        val fileUri = Uri.fromFile(file)
                        val key = fileUri.toString()
                        val canonKey = canonicalImageMatchKey(file.name)
                        val existing = existingByUri[key]
                            ?: existingByName[file.name.lowercase()]
                            ?: canonKey?.let { existingByKey[it] }
                        val targetEntry: ImageEntry
                        if (existing == null) {
                            targetEntry = buildRestoredImageEntry(fileUri, cloudMeta)
                            DataManager.allImages.add(targetEntry)
                            existingByUri[key] = targetEntry
                            restoredTags.addAll(targetEntry.tags)
                            changedAny = true
                        } else {
                            targetEntry = existing
                            // 外部パス（Download等）を指していた既存エントリがあれば管理フォルダへ差し替え、タグも統合する
                            if (existing.uri.toString() != key) {
                                existing.uri = fileUri
                                existingByUri[key] = existing
                                changedAny = true
                            }
                            if (cloudMeta != null) {
                                if (existing.tags.isEmpty() && cloudMeta.tags.isNotEmpty()) {
                                    existing.tags.addAll(cloudMeta.tags)
                                    restoredTags.addAll(cloudMeta.tags)
                                    changedAny = true
                                }
                                if (existing.description.isNullOrBlank() && !cloudMeta.description.isNullOrBlank()) {
                                    existing.description = cloudMeta.description
                                    changedAny = true
                                }
                                if (existing.linkedChatId.isNullOrBlank() && !cloudMeta.linkedChatId.isNullOrBlank()) {
                                    existing.linkedChatId = cloudMeta.linkedChatId
                                    changedAny = true
                                }
                                existing.updatedAtMs = maxOf(existing.updatedAtMs, cloudMeta.updatedAtMs)
                            }
                        }
                        // JSON 側にタグ未登録の画像でも PNG 埋め込みプロンプトから PromptCard 経由でタグを自動復元
                        if (targetEntry.tags.isEmpty()) {
                            val pngTags = PngPromptTagExtractor.extractTagsFromFile(file, PromptCardManager.promptCards)
                            if (pngTags.isNotEmpty()) {
                                targetEntry.tags.addAll(pngTags)
                                restoredTags.addAll(pngTags)
                                changedAny = true
                            }
                        }
                        if (rec.cloudFileName.isNotBlank() && rec.driveFileId.isNotBlank()) {
                            downloadedManifestBatch.put(
                                targetEntry.uri.toString(),
                                JSONObject().apply {
                                    put("category", VaultMediaCategory.IMAGES.wireName)
                                    put("fileName", rec.cloudFileName)
                                    put("fileId", rec.driveFileId)
                                }
                            )
                        }
                    }
                    if (restoredTags.isNotEmpty()) {
                        ensureTagsRegistered(app, restoredTags)
                    }
                    if (changedAny) {
                        DataManager.saveData(app, createBackup = false)
                    }
                }
                if (downloadedManifestBatch.length() > 0) {
                    runCatching { DriveBackupSync.importManifestJson(app, downloadedManifestBatch) }
                }
            }

            tracker?.startPhase("クラウド画像を6並列ダウンロード中", cloudOnlyToDownload.size)
            try {
                coroutineScope {
                    cloudOnlyToDownload.map { item ->
                        async(Dispatchers.IO) {
                            semaphore.withPermit {
                                val fileName = item.cloudFileName.orEmpty()
                                val fileId = item.driveFileId.orEmpty()
                                val taskLabel = "↓ ${fileName.take(32)}"
                                tracker?.taskStarted(taskLabel, item.id)
                                val destFile = File(destDir, fileName)
                                var received = 0L
                                val ok = if (destFile.isFile && destFile.length() > 0L) {
                                    true
                                } else {
                                    downloadImageFast(
                                        accessToken = accessToken,
                                        gasUrl = url,
                                        gasToken = token,
                                        fileName = fileName,
                                        fileId = fileId,
                                        destFile = destFile,
                                        onBytesRead = { delta ->
                                            tracker?.recordBytes(delta)
                                            received += delta
                                            val approxPct = ((received / (256L * 1024L)) * 20L).toInt().coerceIn(15, 92)
                                            tracker?.updateItemProgress(item.id, approxPct)
                                        }
                                    )
                                }
                                if (ok) {
                                    dlSuccess.incrementAndGet()
                                    val effectiveCloudMeta = item.editedTags?.let { edited ->
                                        val nowMs = System.currentTimeMillis()
                                        item.cloudMeta?.copy(
                                            tags = edited,
                                            updatedAtMs = nowMs,
                                            metaHash = null
                                        ) ?: CloudImageMeta(
                                            uri = "",
                                            fileName = fileName,
                                            tags = edited,
                                            description = null,
                                            linkedChatId = null,
                                            isActive = true,
                                            cropRect = null,
                                            createdAtMs = ImageTimestampPolicy.extractTimestampMs(fileName) ?: nowMs,
                                            updatedAtMs = nowMs,
                                            imageMd5 = item.imageMd5
                                        )
                                    } ?: item.cloudMeta
                                    val shouldFlush = synchronized(listLock) {
                                        pendingFiles.add(
                                            DownloadedImageRecord(
                                                file = destFile,
                                                cloudMeta = effectiveCloudMeta,
                                                cloudFileName = fileName,
                                                driveFileId = fileId
                                            )
                                        )
                                        pendingFiles.size >= INCREMENTAL_IMAGE_COMMIT
                                    }
                                    if (shouldFlush) {
                                        flushDownloadedImages()
                                    }
                                } else {
                                    dlFail.incrementAndGet()
                                }
                                tracker?.taskFinished(taskLabel, item.id, success = ok)
                                val done = doneCount.incrementAndGet()
                                onProgress("クラウド画像をダウンロード中 ($done / ${cloudOnlyToDownload.size})...")
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                withContext(NonCancellable) {
                    flushDownloadedImages()
                }
            }
            downloadedImages += dlSuccess.get()
            failed += dlFail.get()
        }

        // 3a. 選択された未バックアップ画像・サムネイルのみを並列ダイレクトアップロード（user_data_latest.json は上書きしない）
        if (localMediaToUpload.isNotEmpty()) {
            tracker?.startPhase("未アップロード画像・サムネをクラウドへ送信中", localMediaToUpload.size)
            val semaphore = Semaphore(UPLOAD_PARALLELISM)
            val doneCount = AtomicInteger(0)
            val upImgSuccess = AtomicInteger(0)
            val upThumbSuccess = AtomicInteger(0)
            val upFail = AtomicInteger(0)
            val manifestBatch = JSONObject()
            val manifestBatchLock = Any()

            coroutineScope {
                localMediaToUpload.map { item ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val isThumb = item.kind == VisualSyncKind.PHONE_ONLY_THUMB
                            val category = if (isThumb) VaultMediaCategory.THUMBNAILS else VaultMediaCategory.IMAGES
                            val taskLabel = "↑ ${item.title.take(32)}"
                            tracker?.taskStarted(taskLabel, item.id)
                            tracker?.updateItemProgress(item.id, 5)

                            val uriStr = item.localUri.orEmpty()
                            var ok = false
                            if (uriStr.isNotBlank()) {
                                val parsedUri = Uri.parse(uriStr)
                                val bytes = readLocalUriBytes(app, parsedUri)
                                if (bytes != null && bytes.isNotEmpty() && bytes.size <= MAX_DIRECT_UPLOAD_BYTES) {
                                    val origName = ImageTimestampPolicy.queryDisplayName(app, parsedUri)
                                        ?.replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
                                        ?.takeLast(96)
                                        ?.ifBlank { null }
                                        ?: item.title.replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
                                            .takeLast(96)
                                            .ifBlank { "media_${System.currentTimeMillis()}.bin" }
                                    val reliableMs = ImageTimestampPolicy.findReliableCreatedAtMs(app, parsedUri)
                                    val cloudName = ImageTimestampPolicy.toCleanTimestampName(origName, reliableMs) ?: origName
                                    val mime = guessUploadMime(origName)
                                    val totalBytes = bytes.size.toLong()
                                    var sent = 0L

                                    val driveId = runCatching {
                                        uploadMediaFast(
                                            app = app,
                                            gasUrl = url,
                                            gasToken = token,
                                            category = category,
                                            cloudName = cloudName,
                                            mime = mime,
                                            bytes = bytes,
                                            onBytesWritten = { delta ->
                                                tracker?.recordBytes(delta)
                                                sent += delta
                                                val pct = if (totalBytes > 0L) {
                                                    ((sent * 88L) / totalBytes).toInt().coerceIn(8, 96)
                                                } else {
                                                    50
                                                }
                                                tracker?.updateItemProgress(item.id, pct)
                                            }
                                        )
                                    }.getOrNull()

                                    if (!driveId.isNullOrBlank()) {
                                        synchronized(manifestBatchLock) {
                                            manifestBatch.put(
                                                uriStr,
                                                JSONObject().apply {
                                                    put("category", category.wireName)
                                                    put("fileName", cloudName)
                                                    put("fileId", driveId)
                                                }
                                            )
                                        }
                                        ok = true
                                    }
                                }
                            }

                            if (ok) {
                                if (isThumb) {
                                    upThumbSuccess.incrementAndGet()
                                } else {
                                    upImgSuccess.incrementAndGet()
                                }
                                tracker?.updateItemProgress(item.id, 100)
                            } else {
                                upFail.incrementAndGet()
                            }
                            tracker?.taskFinished(taskLabel, item.id, success = ok)
                            val done = doneCount.incrementAndGet()
                            onProgress("未アップロード画像・サムネを送信中 ($done / ${localMediaToUpload.size})...")
                        }
                    }
                }.awaitAll()
            }

            if (manifestBatch.length() > 0) {
                runCatching { DriveBackupSync.importManifestJson(app, manifestBatch) }
            }
            uploadedImages += upImgSuccess.get()
            uploadedThumbs += upThumbSuccess.get()
            failed += upFail.get()
        }

        // 3b. 個別画像のタグ・メタデータ更新（visual_meta_latest.json のみ更新し、user_data_latest.json は上書きしない）
        if (modifiedToDrive.isNotEmpty()) {
            tracker?.startPhase("画像のタグ・メタデータをクラウドへ反映中", modifiedToDrive.size)
            for (item in modifiedToDrive) {
                val taskLabel = "↑ ${item.title.take(32)}"
                tracker?.taskStarted(taskLabel, item.id)
                updatedImages++
                tracker?.taskFinished(taskLabel, item.id, success = true)
            }
        }

        // 3c. タグ・プロンプト・チャット記録の並列ダイレクト保存（user_data_latest.json ＋ tags_latest.json を Drive API v3 で同時上書き）
        if (uploadMeta) {
            val uploadMetaItem = items.firstOrNull {
                it.kind == VisualSyncKind.METADATA_BUNDLE && it.action == VisualSyncAction.PHONE_TO_DRIVE
            }
            tracker?.startPhase("タグ・プロンプト・チャット記録をクラウドへ高速保存中", 1)
            tracker?.taskStarted("メタデータ保存", uploadMetaItem?.id)
            onProgress("タグ・指示書・メタデータを Drive API で並列保存中...")
            val tMetaUp = execProfiler.now()
            val directOk = runCatching {
                uploadMetadataBundleDirectParallel(app, url, token)
            }.getOrDefault(false)
            val ok = if (directOk) {
                execProfiler.record("同期3c: メタデータ並列直接UL(user_data+tags)", tMetaUp, "direct=OK")
                true
            } else {
                val tFallback = execProfiler.now()
                val fbOk = runCatching {
                    DriveBackupSync.backupNow(app)
                    true
                }.getOrDefault(false)
                execProfiler.record("同期3c: GASフォールバック保存", tFallback, "ok=$fbOk")
                if (fbOk) {
                    runCatching { uploadTagsLatestDirect(app, url, token) }
                }
                fbOk
            }
            if (ok) {
                metadataUploaded = true
                parsedSnapshotCache = null
                parsedTagsCache = null
                recordMetaBaseline(
                    app = app,
                    snapshotTsMs = System.currentTimeMillis(),
                    promptHash = computeLocalPromptFingerprint().overallHash,
                    tagSetHash = computeLocalTagSetHash(),
                    imageCount = DataManager.allImages.size,
                    chatCount = countLocalChatFiles(app)
                )
            } else {
                failed++
            }
            tracker?.taskFinished("メタデータ保存", uploadMetaItem?.id, success = ok)
        }

        // 4. Three.js 作品（クラウド → 端末）の取得
        if (cloudThreeJsToDownload.isNotEmpty()) {
            tracker?.startPhase("Three.js作品をクラウドから取得中", cloudThreeJsToDownload.size)
            var activeToken = runCatching {
                DriveSessionCache.acquire(app, url, token).accessToken
            }.getOrNull()
            for ((idx, item) in cloudThreeJsToDownload.withIndex()) {
                val fileName = item.cloudFileName.orEmpty()
                val fileId = item.driveFileId.orEmpty()
                val taskLabel = "↓ ${fileName.take(32)}"
                tracker?.taskStarted(taskLabel, item.id)
                onProgress("Three.js作品を取得中 (${idx + 1} / ${cloudThreeJsToDownload.size})...")
                var ok = false
                if (!activeToken.isNullOrBlank() && fileId.isNotBlank()) {
                    val rawJson = try {
                        GoogleDriveClient.downloadFileTextDirect(activeToken, fileId)
                    } catch (exc: IOException) {
                        if (DriveSessionCachePolicy.isAuthError(exc.message)) {
                            DriveSessionCache.invalidate(app)
                            activeToken = runCatching {
                                DriveSessionCache.acquire(app, url, token, SessionFetchMode.FORCE_REFRESH).accessToken
                            }.getOrNull()
                            if (!activeToken.isNullOrBlank()) {
                                runCatching { GoogleDriveClient.downloadFileTextDirect(activeToken, fileId) }.getOrNull()
                            } else {
                                null
                            }
                        } else {
                            null
                        }
                    } catch (_: Exception) {
                        null
                    }
                    if (!rawJson.isNullOrBlank()) {
                        val workId = ThreeJsWorkStore.workIdFromSyncFileName(fileName)
                        ok = ThreeJsWorkStore.upsertCloudWork(
                            context = app,
                            workId = workId,
                            rawJson = rawJson
                        ).isSuccess
                    }
                }
                if (ok) {
                    downloadedThreeJs++
                } else {
                    failed++
                }
                tracker?.taskFinished(taskLabel, item.id, success = ok)
            }
        }

        // 5. Three.js 作品（端末 → My digital record/ThreeJsWorks）のアップロード
        if (phoneThreeJsToUpload.isNotEmpty()) {
            tracker?.startPhase("Three.js作品をThreeJsWorksへ保存中", phoneThreeJsToUpload.size)
            var activeToken = runCatching {
                DriveSessionCache.acquire(app, url, token).accessToken
            }.getOrNull()
            val configuredRoot = DriveRootResolver.getRootFolder(app)
            val targetFolderId = if (!activeToken.isNullOrBlank() && configuredRoot != null) {
                runCatching {
                    DriveRootResolver.resolveOrEnsureThreeJsWorksFolderId(app, activeToken, configuredRoot.first)
                }.getOrNull()
            } else {
                null
            }
            val existingRemote = if (!activeToken.isNullOrBlank() && !targetFolderId.isNullOrBlank()) {
                runCatching {
                    GoogleDriveClient.listFolderFilesDirect(activeToken, targetFolderId)
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
            for ((idx, item) in phoneThreeJsToUpload.withIndex()) {
                val workId = item.localUri.orEmpty()
                val fileName = item.cloudFileName.orEmpty().ifBlank { ThreeJsWorkStore.syncFileName(workId) }
                val taskLabel = "↑ ${fileName.take(32)}"
                tracker?.taskStarted(taskLabel, item.id)
                onProgress("Three.js作品を保存中 (${idx + 1} / ${phoneThreeJsToUpload.size})...")
                val localFile = ThreeJsWorkStore.workFileForSync(app, workId)
                val ok = if (localFile != null && !activeToken.isNullOrBlank() && !targetFolderId.isNullOrBlank()) {
                    val existingId = existingRemote[fileName]
                    runCatching {
                        if (!existingId.isNullOrBlank()) {
                            GoogleDriveClient.overwriteFileDirect(
                                accessToken = activeToken,
                                fileId = existingId,
                                fileName = fileName,
                                mimeType = "application/json",
                                file = localFile,
                                onBytesWritten = { delta -> tracker?.recordBytes(delta) }
                            )
                        } else {
                            GoogleDriveClient.uploadFileDirect(
                                accessToken = activeToken,
                                folderId = targetFolderId,
                                fileName = fileName,
                                mimeType = "application/json",
                                file = localFile,
                                onBytesWritten = { delta -> tracker?.recordBytes(delta) }
                            )
                        }
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
                if (ok) {
                    uploadedThreeJs++
                } else {
                    failed++
                }
                tracker?.taskFinished(taskLabel, item.id, success = ok)
            }
        }

        // 6. クラウド側ファイルの削除（Google Drive のゴミ箱へ移動）
        val cloudToTrash = items.filter {
            it.action == VisualSyncAction.TRASH_DRIVE && !it.driveFileId.isNullOrBlank()
        }
        var trashedCloud = 0
        if (cloudToTrash.isNotEmpty()) {
            tracker?.startPhase("クラウドの不要ファイルを削除中", cloudToTrash.size)
            var activeToken = runCatching {
                DriveSessionCache.acquire(app, url, token).accessToken
            }.getOrNull()
            for ((idx, item) in cloudToTrash.withIndex()) {
                val fileId = item.driveFileId.orEmpty()
                val label = "× ${item.title.take(32)}"
                tracker?.taskStarted(label, item.id)
                onProgress("クラウドから削除中 (${idx + 1} / ${cloudToTrash.size})...")
                var ok = false
                if (!activeToken.isNullOrBlank() && fileId.isNotBlank()) {
                    ok = try {
                        GoogleDriveClient.trashFileDirect(activeToken, fileId)
                        true
                    } catch (exc: IOException) {
                        if (DriveSessionCachePolicy.isAuthError(exc.message)) {
                            DriveSessionCache.invalidate(app)
                            activeToken = runCatching {
                                DriveSessionCache.acquire(app, url, token, SessionFetchMode.FORCE_REFRESH).accessToken
                            }.getOrNull()
                            if (!activeToken.isNullOrBlank()) {
                                runCatching {
                                    GoogleDriveClient.trashFileDirect(activeToken, fileId)
                                    true
                                }.getOrDefault(false)
                            } else {
                                false
                            }
                        } else {
                            false
                        }
                    } catch (_: Exception) {
                        false
                    }
                }
                if (ok) {
                    trashedCloud++
                } else {
                    failed++
                }
                tracker?.taskFinished(label, item.id, success = ok)
            }
        }

        // 7. 分離軽量メタデータ (visual_meta_latest.json) を2ハッシュ付きで最新化（画像系に変更があった場合のみ実行）
        if (downloadedImages > 0 || updatedImages > 0 || uploadedImages > 0 || trashedCloud > 0) {
            val tVmetaUp = execProfiler.now()
            val vmetaOk = runCatching {
                tracker?.updateDetail("2ハッシュメタデータ (visual_meta_latest.json) を更新中...")
                onProgress("2ハッシュメタデータ (visual_meta_latest.json) を更新中...")
                uploadVisualMetaJsonDirect(app, url, token)
                true
            }.getOrDefault(false)
            execProfiler.record("同期7: visual_meta_latest.json再生成＆UL", tVmetaUp, "ok=$vmetaOk")
        }

        lastExecTimingReport = execProfiler.buildReport()
        lastExecShortSummary = execProfiler.buildShortSummary()
        persistTimingLog(app)

        VisualSyncExecResult(
            metadataRestored = metadataRestored,
            metadataUploaded = metadataUploaded,
            downloadedImages = downloadedImages,
            updatedImages = updatedImages,
            uploadedImages = uploadedImages,
            uploadedThumbs = uploadedThumbs,
            downloadedThreeJs = downloadedThreeJs,
            uploadedThreeJs = uploadedThreeJs,
            trashedCloud = trashedCloud,
            failed = failed
        )
    }

    /** Drive API v3 直接ダウンロードを優先し、失敗時のみ GAS へフォールバックする */
    private suspend fun downloadImageFast(
        accessToken: String?,
        gasUrl: String,
        gasToken: String,
        fileName: String,
        fileId: String,
        destFile: File,
        onBytesRead: (Long) -> Unit
    ): Boolean {
        if (!accessToken.isNullOrBlank() && fileId.isNotBlank()) {
            val directOk = runCatching {
                GoogleDriveClient.downloadFileDirect(accessToken, fileId, destFile, onBytesRead = onBytesRead)
                destFile.isFile && destFile.length() > 0L
            }.getOrDefault(false)
            if (directOk) {
                return true
            }
        }
        return runCatching {
            val bytes = GoogleDriveClient.downloadVaultMedia(
                webAppUrl = gasUrl,
                token = gasToken,
                category = VaultMediaCategory.IMAGES,
                fileName = fileName,
                fileId = fileId
            )
            destFile.parentFile?.mkdirs()
            destFile.writeBytes(bytes)
            onBytesRead(bytes.size.toLong())
            true
        }.getOrDefault(false)
    }

    /**
     * メタデータ（タグ・キャラ指示書・チャット等）を全画像実体スキャンなしで高速復元する。
     * 1) スキャン時に保存済みのスナップショットキャッシュを再利用（再DLなし）
     * 2) 画像数・チャット数が一致しタグ/指示書のみ差分がある場合は TagManager のみ直接反映（約0.1秒）
     * 3) それ以外は BackupManager.importBackup のみ実行し、1,125枚の欠損実体チェックをスキップ
     */
    private suspend fun restoreMetadataBundleFast(
        app: Context,
        gasUrl: String,
        gasToken: String,
        onDetail: (String) -> Unit
    ): Boolean {
        onDetail("最新メタデータを読み込み中...")
        val prefs = app.getSharedPreferences(SNAPSHOT_CACHE_PREFS, Context.MODE_PRIVATE)
        val tagsCacheFile = syncCacheFile(app, TAGS_CACHE_FILE_NAME)
        val tagsModMs = prefs.getLong(KEY_TAGS_MOD_MS, 0L)
        val cachedTagsObj = if (tagsCacheFile.isFile && tagsCacheFile.length() > 0L) {
            runCatching { JSONObject(tagsCacheFile.readText(Charsets.UTF_8)) }.getOrNull()
        } else {
            null
        }

        val cachedFile = syncCacheFile(app, SNAPSHOT_CACHE_FILE_NAME)
        val cachedSnapText = if (cachedFile.isFile && cachedFile.length() > 0L) {
            runCatching { cachedFile.readText(Charsets.UTF_8) }.getOrNull()
        } else {
            null
        }?.takeIf { it.isNotBlank() }

        // 最速レーン（tags_latest.json）から即同期された場合など、2MBスナップショット未取得でもタグ・指示書だけ即座に反映
        if (cachedSnapText == null && cachedTagsObj != null) {
            onDetail("軽量タグJSONから超高速反映中...")
            applyTagManagerJsonFast(app, cachedTagsObj)
            recordMetaBaseline(
                app = app,
                snapshotTsMs = tagsModMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                promptHash = computeLocalPromptFingerprint().overallHash,
                tagSetHash = computeLocalTagSetHash(),
                imageCount = DataManager.allImages.size,
                chatCount = countLocalChatFiles(app)
            )
            return true
        }

        val rawJson = cachedSnapText ?: run {
            onDetail("Google Drive から最新メタデータを取得中...")
            GoogleDriveClient.downloadBackupJson(gasUrl, gasToken)
        }
        if (rawJson.isBlank()) {
            return false
        }

        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return false
        val cloudCounts = parseCloudMetadataCounts(root)
        val localImgCount = DataManager.allImages.size
        val localChatCount = countLocalChatFiles(app)
        val snapTagObj = root.optJSONObject("tag_manager")
        val useNewerTagsObj = cachedTagsObj != null && tagsModMs > cloudCounts.snapshotTimestampMs + 5_000L
        val effectiveTagObj = if (useNewerTagsObj) cachedTagsObj else snapTagObj

        val isTagPromptOnlyDiff = effectiveTagObj != null &&
            (cloudCounts.imageCount == 0 || cloudCounts.imageCount == localImgCount) &&
            cloudCounts.chatCount == localChatCount

        if (isTagPromptOnlyDiff) {
            onDetail("タグ・キャラ指示書のみ超高速反映中...")
            applyTagManagerJsonFast(app, effectiveTagObj!!)
            recordMetaBaseline(
                app = app,
                snapshotTsMs = maxOf(cloudCounts.snapshotTimestampMs, if (useNewerTagsObj) tagsModMs else 0L),
                promptHash = computeLocalPromptFingerprint().overallHash,
                tagSetHash = computeLocalTagSetHash(),
                imageCount = DataManager.allImages.size,
                chatCount = countLocalChatFiles(app)
            )
            return true
        }

        onDetail("全メタデータ（タグ・チャット・設定）を反映中...")
        // 共通スナップショット復元前にこの端末の既存クロップ座標を退避（他端末のクロップで上書きされないようにする）
        val localCropsBeforeImport = HashMap<String, RectF>()
        for (entry in DataManager.allImages.toList()) {
            val c = entry.cropRect ?: continue
            val key = DeviceProfileStore.canonicalCropKey(entry.uri)
            if (key.isNotBlank()) {
                localCropsBeforeImport[key] = RectF(c)
            }
        }
        val ok = BackupManager.importBackup(app, ByteArrayInputStream(rawJson.toByteArray(Charsets.UTF_8)))
        if (!ok) {
            return false
        }
        TagManager.loadTags(app, forceReload = true)
        DataManager.loadData(app, forceReload = true)
        // 1) この端末専用の Drive フォルダ（devices/<deviceId>/wallpaper_crops.json）があれば優先適用
        val deviceRestoredCount = runCatching {
            val direct = DriveSessionCache.acquire(app, gasUrl, gasToken)
            val rootId = DriveRootResolver.getRootFolderId(app)
            if (!rootId.isNullOrBlank()) {
                DeviceProfileStore.restoreWallpaperCropsDirect(
                    context = app,
                    accessToken = direct.accessToken,
                    rootFolderId = rootId,
                    overwriteExisting = true
                )
            } else {
                0
            }
        }.getOrDefault(0)
        // 2) Drive にまだ端末専用クロップが無い場合は復元前のローカルクロップを保護して維持
        if (deviceRestoredCount == 0 && localCropsBeforeImport.isNotEmpty()) {
            var preserved = 0
            for (entry in DataManager.allImages) {
                val key = DeviceProfileStore.canonicalCropKey(entry.uri)
                val saved = localCropsBeforeImport[key] ?: continue
                entry.cropRect = RectF(saved)
                preserved++
            }
            if (preserved > 0) {
                DataManager.saveData(app, createBackup = false)
            }
        }
        PromptCardManager.loadCards(app)
        PresetManager.loadPresets(app)
        BackupManager.initializeLastKnownCounts(app)
        recordMetaBaseline(
            app = app,
            snapshotTsMs = cloudCounts.snapshotTimestampMs,
            promptHash = computeLocalPromptFingerprint().overallHash,
            tagSetHash = computeLocalTagSetHash(),
            imageCount = DataManager.allImages.size,
            chatCount = countLocalChatFiles(app)
        )
        return true
    }

    private fun applyTagManagerJsonFast(app: Context, tagObj: JSONObject) {
        TagManager.loadTags(app)
        val catsArr = tagObj.optJSONArray("categories")
        if (catsArr != null) {
            val newCats = ArrayList<TagCategory>(catsArr.length())
            for (i in 0 until catsArr.length()) {
                val cObj = catsArr.optJSONObject(i) ?: continue
                val name = cObj.optString("name", "").trim()
                if (name.isEmpty()) continue
                val tagsArr = cObj.optJSONArray("tags")
                val tagList = mutableListOf<String>()
                if (tagsArr != null) {
                    for (j in 0 until tagsArr.length()) {
                        val t = tagsArr.optString(j, "").trim()
                        if (t.isNotEmpty() && t !in tagList) {
                            tagList.add(t)
                        }
                    }
                }
                val cat = TagCategory(name, tagList)
                val parentName = cObj.optString("parentCategoryName", "").trim()
                if (parentName.isNotEmpty()) {
                    cat.parentCategoryName = parentName
                }
                newCats.add(cat)
            }
            if (newCats.isNotEmpty()) {
                TagManager.categories.clear()
                TagManager.categories.addAll(newCats)
            }
        }

        val promptsObj = tagObj.optJSONObject("prompts")
        if (promptsObj != null) {
            TagManager.tagPromptVariants.clear()
            val keys = promptsObj.keys()
            while (keys.hasNext()) {
                val tag = keys.next()
                val rawVal = promptsObj.opt(tag) ?: continue
                val list = mutableListOf<TagPromptVariant>()
                when (rawVal) {
                    is JSONArray -> {
                        for (i in 0 until rawVal.length()) {
                            val vObj = rawVal.optJSONObject(i) ?: continue
                            val vName = vObj.optString("name", "").trim().ifEmpty { "オリジナル" }
                            val vText = vObj.optString("text", "")
                            list.add(TagPromptVariant(vName, vText))
                        }
                    }
                    is String -> {
                        list.add(TagPromptVariant("オリジナル", rawVal))
                    }
                }
                if (list.isNotEmpty()) {
                    TagManager.tagPromptVariants[tag] = list
                }
            }
        }

        val remoteIdsObj = tagObj.optJSONObject("remote_ids")
        if (remoteIdsObj != null) {
            TagManager.tagRemoteCardIds.clear()
            val keys = remoteIdsObj.keys()
            while (keys.hasNext()) {
                val tag = keys.next()
                val rid = remoteIdsObj.optString(tag, "").trim()
                if (rid.isNotEmpty()) {
                    TagManager.tagRemoteCardIds[tag] = rid
                }
            }
        }

        val impliedObj = tagObj.optJSONObject("implied_tags")
        if (impliedObj != null) {
            TagManager.impliedTagsMap.clear()
            val keys = impliedObj.keys()
            while (keys.hasNext()) {
                val tag = keys.next()
                val arr = impliedObj.optJSONArray(tag) ?: continue
                val set = LinkedHashSet<String>()
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i, "").trim()
                    if (t.isNotEmpty()) set.add(t)
                }
                if (set.isNotEmpty()) {
                    TagManager.impliedTagsMap[tag] = set
                }
            }
        }

        TagManager.saveTags(app, recordLocalEdit = false)
    }

    /** Drive API v3 直接アップロードを優先し、失敗時のみ GAS へフォールバックする */
    private suspend fun uploadMediaFast(
        app: Context,
        gasUrl: String,
        gasToken: String,
        category: VaultMediaCategory,
        cloudName: String,
        mime: String,
        bytes: ByteArray,
        onBytesWritten: (Long) -> Unit
    ): String {
        val direct = runCatching { DriveSessionCache.acquire(app, gasUrl, gasToken) }.getOrNull()
        val folderId = direct?.folderIds?.get(category)
        if (direct != null && !folderId.isNullOrBlank()) {
            try {
                return GoogleDriveClient.uploadFileDirect(
                    accessToken = direct.accessToken,
                    folderId = folderId,
                    fileName = cloudName,
                    mimeType = mime,
                    bytes = bytes,
                    onBytesWritten = onBytesWritten
                )
            } catch (e: Exception) {
                if (DriveSessionCachePolicy.isAuthError(e.message)) {
                    DriveSessionCache.invalidate(app)
                    val refreshed = runCatching {
                        DriveSessionCache.acquire(app, gasUrl, gasToken, SessionFetchMode.FORCE_REFRESH)
                    }.getOrNull()
                    val refreshedFolder = refreshed?.folderIds?.get(category)
                    if (refreshed != null && !refreshedFolder.isNullOrBlank()) {
                        return GoogleDriveClient.uploadFileDirect(
                            accessToken = refreshed.accessToken,
                            folderId = refreshedFolder,
                            fileName = cloudName,
                            mimeType = mime,
                            bytes = bytes,
                            onBytesWritten = onBytesWritten
                        )
                    }
                }
            }
        }
        val driveId = GoogleDriveClient.uploadVaultMedia(gasUrl, gasToken, category, cloudName, mime, bytes)
        onBytesWritten(bytes.size.toLong())
        return driveId
    }

    private fun readLocalUriBytes(app: Context, uri: Uri): ByteArray? = runCatching {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val p = uri.path
            if (!p.isNullOrBlank()) {
                val f = File(p)
                if (f.isFile) return@runCatching f.readBytes()
            }
        }
        app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    }.getOrNull()

    private fun guessUploadMime(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "heic", "heif" -> "image/heic"
        else -> "application/octet-stream"
    }

    private data class TagPromptFingerprint(
        val totalVariantCount: Int = 0,
        val perTagHashes: Map<String, String> = emptyMap(),
        val perTagVariantNames: Map<String, Set<String>> = emptyMap(),
        val overallHash: String = ""
    )

    private data class CloudMetaCounts(
        val imageCount: Int = 0,
        val tagCount: Int = 0,
        val tagSetHash: String = "",
        val chatCount: Int = 0,
        val promptFingerprint: TagPromptFingerprint = TagPromptFingerprint(),
        val snapshotTimestampMs: Long = 0L
    )

    /** クラウドから復元されたタグが TagManager に未登録なら「その他」カテゴリへ補完する */
    private fun ensureTagsRegistered(app: Context, tags: Set<String>) {
        if (tags.isEmpty()) {
            return
        }
        TagManager.loadTags(app)
        val existing = TagManager.allTags.toHashSet()
        val missing = tags.filter { it.isNotBlank() && it !in existing }
        if (missing.isEmpty()) {
            return
        }
        val otherCat = TagManager.categories.firstOrNull { it.name == "その他" }
            ?: TagManager.categories.firstOrNull()
            ?: TagCategory("その他").also { TagManager.categories.add(it) }
        for (tag in missing) {
            if (tag !in otherCat.tags) {
                otherCat.tags.add(tag)
            }
        }
        TagManager.saveTags(app)
    }

    private fun parseCloudMetadataCounts(root: JSONObject?): CloudMetaCounts {
        if (root == null) {
            return CloudMetaCounts()
        }
        val dataObj = root.optJSONObject("data_manager")
        val imageCount = (dataObj?.optJSONArray("all_images") ?: dataObj?.optJSONArray("images"))?.length() ?: 0
        val tagObj = root.optJSONObject("tag_manager")
        val cloudTagSet = extractCloudTagSet(tagObj)
        val tagCount = cloudTagSet.size
        val tagSetHash = hashSortedStrings(cloudTagSet)
        val chatCount = root.optJSONObject("chat_sessions")?.length() ?: 0
        val promptFp = computeCloudPromptFingerprint(tagObj)
        val ts = root.optLong("timestamp", 0L)
        return CloudMetaCounts(
            imageCount = imageCount,
            tagCount = tagCount,
            tagSetHash = tagSetHash,
            chatCount = chatCount,
            promptFingerprint = promptFp,
            snapshotTimestampMs = ts
        )
    }

    private fun computeLocalPromptFingerprint(): TagPromptFingerprint {
        val rawMap = LinkedHashMap<String, List<Pair<String, String>>>()
        synchronized(TagManager) {
            for ((rawTag, variants) in TagManager.tagPromptVariants) {
                val tag = rawTag.trim()
                if (tag.isEmpty()) continue
                val list = variants.map { v ->
                    val name = v.name.trim().ifEmpty { "オリジナル" }
                    val text = v.text.replace("\r\n", "\n").trim()
                    name to text
                }
                if (list.isNotEmpty()) {
                    rawMap[tag] = list
                }
            }
        }
        return buildPromptFingerprint(rawMap)
    }

    private fun computeCloudPromptFingerprint(tagObj: JSONObject?): TagPromptFingerprint {
        val promptsObj = tagObj?.optJSONObject("prompts") ?: return buildPromptFingerprint(emptyMap())
        val rawMap = LinkedHashMap<String, List<Pair<String, String>>>()
        val keys = promptsObj.keys()
        while (keys.hasNext()) {
            val rawTag = keys.next()
            val tag = rawTag.trim()
            if (tag.isEmpty()) continue
            val value = promptsObj.opt(rawTag)
            val list = ArrayList<Pair<String, String>>()
            when (value) {
                is JSONArray -> {
                    for (i in 0 until value.length()) {
                        val obj = value.optJSONObject(i) ?: continue
                        val name = obj.optString("name", "").trim().ifEmpty { "オリジナル" }
                        val text = obj.optString("text", "").replace("\r\n", "\n").trim()
                        list.add(name to text)
                    }
                }
                is String -> {
                    list.add("オリジナル" to value.replace("\r\n", "\n").trim())
                }
            }
            if (list.isNotEmpty()) {
                rawMap[tag] = list
            }
        }
        return buildPromptFingerprint(rawMap)
    }

    private fun buildPromptFingerprint(rawMap: Map<String, List<Pair<String, String>>>): TagPromptFingerprint {
        var totalCount = 0
        val perTagHashes = LinkedHashMap<String, String>()
        val perTagVariantNames = LinkedHashMap<String, Set<String>>()
        val md = MessageDigest.getInstance("SHA-256")
        for (tag in rawMap.keys.sorted()) {
            val sortedVariants = rawMap[tag].orEmpty().sortedWith(compareBy<Pair<String, String>>({ it.first }, { it.second }))
            totalCount += sortedVariants.size
            perTagVariantNames[tag] = sortedVariants.mapTo(LinkedHashSet()) { it.first }
            val payload = sortedVariants.joinToString("\u001E") { "${it.first}\u001F${it.second}" }
            md.reset()
            val digest = md.digest(payload.toByteArray(Charsets.UTF_8))
            perTagHashes[tag] = digest.take(8).joinToString("") { "%02x".format(it) }
        }
        val overallPayload = perTagHashes.entries.joinToString("\n") { "${it.key}=${it.value}" }
        md.reset()
        val overallDigest = md.digest(overallPayload.toByteArray(Charsets.UTF_8))
        val overallHash = overallDigest.take(8).joinToString("") { "%02x".format(it) }
        return TagPromptFingerprint(
            totalVariantCount = totalCount,
            perTagHashes = perTagHashes,
            perTagVariantNames = perTagVariantNames,
            overallHash = overallHash
        )
    }

    private fun extractCloudTagSet(tagObj: JSONObject?): Set<String> {
        if (tagObj == null) {
            return emptySet()
        }
        val distinct = LinkedHashSet<String>()
        val cats = tagObj.optJSONArray("categories")
        if (cats != null) {
            for (i in 0 until cats.length()) {
                val arr = cats.optJSONObject(i)?.optJSONArray("tags") ?: continue
                for (j in 0 until arr.length()) {
                    val t = arr.optString(j, "").trim()
                    if (t.isNotEmpty()) {
                        distinct.add(t)
                    }
                }
            }
            return distinct
        }
        val flat = tagObj.optJSONArray("tags")
        if (flat != null) {
            for (i in 0 until flat.length()) {
                val t = flat.optString(i, "").trim()
                if (t.isNotEmpty()) {
                    distinct.add(t)
                }
            }
        }
        return distinct
    }

    private fun computeLocalTagSetHash(): String {
        val localTags = synchronized(TagManager) {
            TagManager.allTags.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }
        return hashSortedStrings(localTags)
    }

    private fun hashSortedStrings(items: Collection<String>): String {
        val md = MessageDigest.getInstance("SHA-256")
        val payload = items.sorted().joinToString("\n")
        val digest = md.digest(payload.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun recordMetaBaseline(
        app: Context,
        snapshotTsMs: Long,
        promptHash: String,
        tagSetHash: String,
        imageCount: Int,
        chatCount: Int
    ) {
        val prefs = app.getSharedPreferences(SNAPSHOT_CACHE_PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putLong(KEY_META_BASE_SNAP_TS, snapshotTsMs)
            .putString(KEY_META_BASE_PROMPT_HASH, promptHash)
            .putString(KEY_META_BASE_TAG_HASH, tagSetHash)
            .putInt(KEY_META_BASE_IMAGE_COUNT, imageCount)
            .putInt(KEY_META_BASE_CHAT_COUNT, chatCount)
            .putLong(KEY_META_BASE_SYNCED_AT_MS, System.currentTimeMillis())
            .apply()
    }

    /**
     * 案A（前回同期ベースラインとの3点比較）を主軸に、ベースライン未記録時のみ案B（更新時刻比較）へフォールバックする。
     * 件数の大小に依存しないため、端末側で古い指示書を削除したケースを正しく「端末を採用」と判定できる。
     */
    private fun resolveMetadataRecommendation(
        app: Context,
        counts: CloudMetaCounts,
        localImageCount: Int,
        localChatCount: Int,
        localPromptHash: String,
        localTagHash: String
    ): Pair<VisualSyncAction, String> {
        val prefs = app.getSharedPreferences(SNAPSHOT_CACHE_PREFS, Context.MODE_PRIVATE)
        val basePromptHash = prefs.getString(KEY_META_BASE_PROMPT_HASH, "").orEmpty()
        val baseTagHash = prefs.getString(KEY_META_BASE_TAG_HASH, "").orEmpty()
        val baseSnapTs = prefs.getLong(KEY_META_BASE_SNAP_TS, 0L)
        val baseImgCount = prefs.getInt(KEY_META_BASE_IMAGE_COUNT, -1)
        val baseChatCount = prefs.getInt(KEY_META_BASE_CHAT_COUNT, -1)
        val baseSyncedAt = prefs.getLong(KEY_META_BASE_SYNCED_AT_MS, 0L)

        val hasBaseline = basePromptHash.isNotBlank() && baseTagHash.isNotBlank() && baseImgCount >= 0 && baseChatCount >= 0
        if (hasBaseline) {
            val cloudChanged = counts.promptFingerprint.overallHash != basePromptHash ||
                (counts.tagSetHash.isNotEmpty() && counts.tagSetHash != baseTagHash) ||
                counts.imageCount != baseImgCount ||
                counts.chatCount != baseChatCount ||
                (baseSnapTs > 0L && counts.snapshotTimestampMs > baseSnapTs)
            val localChanged = localPromptHash != basePromptHash ||
                localTagHash != baseTagHash ||
                localImageCount != baseImgCount ||
                localChatCount != baseChatCount

            if (localChanged && !cloudChanged) {
                return VisualSyncAction.PHONE_TO_DRIVE to "推奨: この端末を反映（前回同期後に端末側のみ変更・削除あり）"
            }
            if (cloudChanged && !localChanged) {
                return VisualSyncAction.DRIVE_TO_PHONE to "推奨: クラウドを反映（前回同期後にクラウド側のみ更新あり）"
            }
            if (localChanged && cloudChanged) {
                return VisualSyncAction.SKIP to "⚠ 両方で変更あり（手動で「端末を採用」か「クラウドを採用」を選択してください）"
            }
        }

        // 案Bフォールバック（ベースライン未記録の初回スキャン時）
        val lastSyncedAt = maxOf(DriveBackupSync.lastSyncedAtMs(app), baseSyncedAt)
        val localEditedAt = TagManager.lastLocalEditedAtMs(app)
        if (localImageCount == 0 && counts.imageCount > 0) {
            return VisualSyncAction.DRIVE_TO_PHONE to "推奨: クラウドを反映（端末にデータなし）"
        }
        if (lastSyncedAt > 0L && counts.snapshotTimestampMs > 0L && counts.snapshotTimestampMs <= lastSyncedAt) {
            return VisualSyncAction.PHONE_TO_DRIVE to "推奨: この端末を反映（クラウドは前回同期時点のまま・端末側に変更あり）"
        }
        if (localEditedAt > 0L && counts.snapshotTimestampMs > 0L) {
            return if (localEditedAt >= counts.snapshotTimestampMs) {
                VisualSyncAction.PHONE_TO_DRIVE to "推奨: この端末を反映（端末の編集日時がクラウドより新しい）"
            } else {
                VisualSyncAction.DRIVE_TO_PHONE to "推奨: クラウドを反映（クラウドの更新日時が端末より新しい）"
            }
        }
        return if (counts.snapshotTimestampMs > lastSyncedAt) {
            VisualSyncAction.DRIVE_TO_PHONE to "推奨: クラウドを反映（クラウド側に新しい更新あり）"
        } else {
            VisualSyncAction.PHONE_TO_DRIVE to "推奨: この端末を反映（端末側が最新）"
        }
    }

    /** 案C: 変更されたタグごとに増減したバリエーション名を簡潔に可視化する */
    private fun formatPromptDiffDetail(
        changedTags: List<String>,
        localFp: TagPromptFingerprint,
        cloudFp: TagPromptFingerprint
    ): String {
        if (changedTags.isEmpty()) return ""
        val parts = changedTags.take(3).map { tag ->
            val localNames = localFp.perTagVariantNames[tag].orEmpty()
            val cloudNames = cloudFp.perTagVariantNames[tag].orEmpty()
            val onlyLocal = localNames - cloudNames
            val onlyCloud = cloudNames - localNames
            val note = when {
                onlyCloud.isNotEmpty() && onlyLocal.isEmpty() ->
                    "クラウドのみ「${onlyCloud.take(2).joinToString("・")}」"
                onlyLocal.isNotEmpty() && onlyCloud.isEmpty() ->
                    "端末のみ「${onlyLocal.take(2).joinToString("・")}」"
                onlyLocal.isNotEmpty() && onlyCloud.isNotEmpty() ->
                    "端末+${onlyLocal.size}/クラウド+${onlyCloud.size}"
                else -> "内容変更"
            }
            "$tag: $note"
        }
        val extra = if (changedTags.size > 3) " ほか${changedTags.size - 3}件" else ""
        return " (${parts.joinToString(" / ")}$extra)"
    }

    private fun countLocalChatFiles(app: Context): Int {
        val dir = File(app.filesDir, "chat_sessions")
        if (!dir.isDirectory) {
            return 0
        }
        return dir.listFiles()?.count { it.isFile && it.name.endsWith(".json") } ?: 0
    }

    private suspend fun listCategoryMediaWithThumbs(
        app: Context,
        url: String,
        token: String,
        direct: DriveDirectSession?,
        category: VaultMediaCategory
    ): Map<String, Pair<String, String?>> {
        val folderId = direct?.folderIds?.get(category)
        if (direct != null && !folderId.isNullOrBlank()) {
            val directList = try {
                GoogleDriveClient.listFolderMediaWithThumbsDirect(direct.accessToken, folderId)
            } catch (exc: IOException) {
                if (DriveSessionCachePolicy.isAuthError(exc.message)) {
                    DriveSessionCache.invalidate(app)
                    runCatching {
                        val refreshed = DriveSessionCache.acquire(app, url, token, SessionFetchMode.FORCE_REFRESH)
                        GoogleDriveClient.listFolderMediaWithThumbsDirect(refreshed.accessToken, folderId)
                    }.getOrNull()
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
            if (directList != null) {
                return directList
            }
        }
        return runCatching {
            GoogleDriveClient.listVaultMedia(url, token, category).mapValues { it.value to null }
        }.getOrDefault(emptyMap())
    }

    private suspend fun listCategoryMedia(
        app: Context,
        url: String,
        token: String,
        direct: DriveDirectSession?,
        category: VaultMediaCategory
    ): Map<String, String> {
        val folderId = direct?.folderIds?.get(category)
        if (direct != null && !folderId.isNullOrBlank()) {
            val directList = try {
                GoogleDriveClient.listFolderFilesDirect(direct.accessToken, folderId)
            } catch (exc: IOException) {
                if (DriveSessionCachePolicy.isAuthError(exc.message)) {
                    DriveSessionCache.invalidate(app)
                    runCatching {
                        val refreshed = DriveSessionCache.acquire(app, url, token, SessionFetchMode.FORCE_REFRESH)
                        GoogleDriveClient.listFolderFilesDirect(refreshed.accessToken, folderId)
                    }.getOrNull()
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
            if (directList != null) {
                return directList
            }
        }
        return runCatching {
            GoogleDriveClient.listVaultMedia(url, token, category)
        }.getOrDefault(emptyMap())
    }

    private suspend fun listThreeJsWorksFiles(
        app: Context,
        url: String,
        token: String,
        direct: DriveDirectSession?,
        folderId: String?
    ): Map<String, String> {
        if (direct == null || folderId.isNullOrBlank()) {
            return emptyMap()
        }
        val rawFiles = try {
            GoogleDriveClient.listFolderFilesDirect(direct.accessToken, folderId)
        } catch (exc: IOException) {
            if (DriveSessionCachePolicy.isAuthError(exc.message)) {
                DriveSessionCache.invalidate(app)
                runCatching {
                    val refreshed = DriveSessionCache.acquire(app, url, token, SessionFetchMode.FORCE_REFRESH)
                    GoogleDriveClient.listFolderFilesDirect(refreshed.accessToken, folderId)
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
        } catch (_: Exception) {
            emptyMap()
        }
        return rawFiles.filterKeys { name ->
            val low = name.trim().lowercase()
            low.endsWith(".json") && low != "manifest.json"
        }
    }

    private fun collectLocalThumbUris(): List<String> {
        val set = LinkedHashSet<String>()
        PromptCardManager.promptCards.forEach { card ->
            card.thumbnailUri?.toString()?.takeIf { it.isNotBlank() }?.let(set::add)
        }
        PresetManager.presets.forEach { preset ->
            preset.thumbnailUri?.toString()?.takeIf { it.isNotBlank() }?.let(set::add)
        }
        return set.toList()
    }

    /**
     * `user_data_latest.json` を Google Drive API v3 から直接取得し、md5Checksum / modifiedTime を使って
     * 変更がない場合は 2.5MB の再ダウンロードおよび再パースを丸ごとスキップする。
     */
    /**
     * 最速レーン: 軽量な tags/tags_latest.json (約135KB) を Drive API v3 ＋ md5キャッシュで直接取得する。
     */
    private suspend fun loadCloudTagsFast(
        app: Context,
        url: String,
        token: String,
        directSession: DriveDirectSession?,
        userDataFolderId: String?
    ): ParsedTagsCache? {
        if (directSession == null || userDataFolderId.isNullOrBlank()) {
            return null
        }
        val prefs = app.getSharedPreferences(SNAPSHOT_CACHE_PREFS, Context.MODE_PRIVATE)
        var activeToken = directSession.accessToken
        var tagsFolderId = prefs.getString(KEY_TAGS_FOLDER_ID, null)?.takeIf { it.isNotBlank() }

        if (tagsFolderId == null) {
            val subfolders = try {
                GoogleDriveClient.listSubfoldersDirect(activeToken, userDataFolderId)
            } catch (exc: IOException) {
                if (DriveSessionCachePolicy.isAuthError(exc.message)) {
                    DriveSessionCache.invalidate(app)
                    val refreshed = runCatching {
                        DriveSessionCache.acquire(app, url, token, SessionFetchMode.FORCE_REFRESH)
                    }.getOrNull()
                    if (refreshed != null) {
                        activeToken = refreshed.accessToken
                        runCatching { GoogleDriveClient.listSubfoldersDirect(activeToken, userDataFolderId) }.getOrNull()
                    } else null
                } else null
            } catch (_: Exception) {
                null
            } ?: return null
            tagsFolderId = subfolders.firstOrNull { it.second.equals("tags", ignoreCase = true) }?.first
            if (tagsFolderId != null) {
                prefs.edit().putString(KEY_TAGS_FOLDER_ID, tagsFolderId).apply()
            }
        }
        val resolvedTagsFolderId = tagsFolderId ?: return null

        val metas = try {
            GoogleDriveClient.listFolderFileMetaDirect(activeToken, resolvedTagsFolderId)
        } catch (exc: IOException) {
            if (DriveSessionCachePolicy.isAuthError(exc.message)) {
                DriveSessionCache.invalidate(app)
                val refreshed = runCatching {
                    DriveSessionCache.acquire(app, url, token, SessionFetchMode.FORCE_REFRESH)
                }.getOrNull()
                if (refreshed != null) {
                    activeToken = refreshed.accessToken
                    runCatching { GoogleDriveClient.listFolderFileMetaDirect(activeToken, resolvedTagsFolderId) }.getOrNull()
                } else null
            } else {
                // キャッシュしていたフォルダIDが無効になっていた場合はクリア
                prefs.edit().remove(KEY_TAGS_FOLDER_ID).apply()
                null
            }
        } catch (_: Exception) {
            null
        } ?: return null

        val targetMeta = metas
            .filter { it.name.equals(TAGS_LATEST_FILE_NAME, ignoreCase = true) }
            .maxByOrNull { it.modifiedTimeMs }
            ?: return null

        val cacheKey = "${targetMeta.id}|${targetMeta.md5Checksum}|${targetMeta.modifiedTimeMs}"
        parsedTagsCache?.takeIf { it.cacheKey == cacheKey }?.let { return it }

        val cacheFile = syncCacheFile(app, TAGS_CACHE_FILE_NAME)
        val diskMatches = cacheFile.isFile && cacheFile.length() > 0L &&
            prefs.getString(KEY_TAGS_FILE_ID, "") == targetMeta.id &&
            (
                (targetMeta.md5Checksum.isNotBlank() && prefs.getString(KEY_TAGS_MD5, "") == targetMeta.md5Checksum) ||
                    (targetMeta.modifiedTimeMs > 0L && prefs.getLong(KEY_TAGS_MOD_MS, -1L) == targetMeta.modifiedTimeMs)
                )

        val rawText = if (diskMatches) {
            runCatching { cacheFile.readText(Charsets.UTF_8) }.getOrNull()
        } else {
            null
        } ?: runCatching {
            GoogleDriveClient.downloadFileTextDirect(activeToken, targetMeta.id).also { downloaded ->
                if (downloaded.isNotBlank()) {
                    runCatching {
                        cacheFile.writeText(downloaded, Charsets.UTF_8)
                        prefs.edit()
                            .putString(KEY_TAGS_FILE_ID, targetMeta.id)
                            .putString(KEY_TAGS_MD5, targetMeta.md5Checksum)
                            .putLong(KEY_TAGS_MOD_MS, targetMeta.modifiedTimeMs)
                            .apply()
                    }
                }
            }
        }.getOrNull()

        val tagObj = rawText?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        val cloudTagSet = extractCloudTagSet(tagObj)
        val parsed = ParsedTagsCache(
            cacheKey = cacheKey,
            tagObj = tagObj,
            tagCount = cloudTagSet.size,
            tagSetHash = hashSortedStrings(cloudTagSet),
            promptFingerprint = computeCloudPromptFingerprint(tagObj),
            modifiedTimeMs = maxOf(targetMeta.modifiedTimeMs, tagObj.optLong("timestamp", 0L)),
            fileId = targetMeta.id
        )
        parsedTagsCache = parsed
        return parsed
    }

    /**
     * user_data_latest.json と tags_latest.json を Drive API v3 で並列に直接上書き保存する（GAS 経由の約22秒を約2〜3秒へ短縮）。
     */
    private suspend fun uploadMetadataBundleDirectParallel(
        app: Context,
        gasUrl: String,
        gasToken: String
    ): Boolean {
        val direct = runCatching { DriveSessionCache.acquire(app, gasUrl, gasToken) }.getOrNull() ?: return false
        val configuredRoot = DriveRootResolver.getRootFolder(app) ?: return false
        val layout = runCatching {
            DriveRootResolver.resolveLayoutCached(app, direct.accessToken, configuredRoot.first, configuredRoot.second)
        }.getOrNull() ?: return false
        val snapFolderId = layout.snapshotsFolderId?.takeIf { it.isNotBlank() }
            ?: layout.userDataFolderId?.takeIf { it.isNotBlank() }
            ?: return false
        val userDataFolderId = layout.userDataFolderId?.takeIf { it.isNotBlank() }

        // 1. user_data_latest.json と tags_latest.json の JSON 本体をメモリ上で生成
        val out = ByteArrayOutputStream()
        if (!BackupManager.exportBackup(app, out)) {
            return false
        }
        val snapJsonText = out.toString(Charsets.UTF_8.name())
        if (snapJsonText.isBlank()) {
            return false
        }
        val snapBytes = snapJsonText.toByteArray(Charsets.UTF_8)
        val nowMs = System.currentTimeMillis()
        val prefs = app.getSharedPreferences(SNAPSHOT_CACHE_PREFS, Context.MODE_PRIVATE)

        return coroutineScope {
            val snapUpDef = async(Dispatchers.IO) {
                var activeToken = direct.accessToken
                val existingSnapId = prefs.getString(KEY_SNAP_FILE_ID, null)?.takeIf { it.isNotBlank() }
                    ?: runCatching {
                        GoogleDriveClient.listFolderFileMetaDirect(activeToken, snapFolderId)
                            .filter { it.name.equals("user_data_latest.json", ignoreCase = true) }
                            .maxByOrNull { it.modifiedTimeMs }?.id
                    }.getOrNull()

                val savedId = if (!existingSnapId.isNullOrBlank()) {
                    try {
                        GoogleDriveClient.overwriteFileDirect(
                            accessToken = activeToken,
                            fileId = existingSnapId,
                            fileName = "user_data_latest.json",
                            mimeType = "application/json",
                            bytes = snapBytes
                        )
                        existingSnapId
                    } catch (exc: IOException) {
                        if (DriveSessionCachePolicy.isAuthError(exc.message)) {
                            DriveSessionCache.invalidate(app)
                            val refreshed = DriveSessionCache.acquire(app, gasUrl, gasToken, SessionFetchMode.FORCE_REFRESH)
                            activeToken = refreshed.accessToken
                            GoogleDriveClient.overwriteFileDirect(
                                accessToken = activeToken,
                                fileId = existingSnapId,
                                fileName = "user_data_latest.json",
                                mimeType = "application/json",
                                bytes = snapBytes
                            )
                            existingSnapId
                        } else {
                            throw exc
                        }
                    }
                } else {
                    GoogleDriveClient.uploadFileDirect(
                        accessToken = activeToken,
                        folderId = snapFolderId,
                        fileName = "user_data_latest.json",
                        mimeType = "application/json",
                        bytes = snapBytes
                    )
                }
                runCatching {
                    syncCacheFile(app, SNAPSHOT_CACHE_FILE_NAME).writeText(snapJsonText, Charsets.UTF_8)
                    prefs.edit()
                        .putString(KEY_SNAP_FILE_ID, savedId)
                        .putString(KEY_SNAP_MD5, "")
                        .putLong(KEY_SNAP_MOD_MS, nowMs)
                        .apply()
                }
                true
            }

            val tagsUpDef = async(Dispatchers.IO) {
                if (!userDataFolderId.isNullOrBlank()) {
                    runCatching { uploadTagsLatestDirect(app, gasUrl, gasToken) }
                }
                true
            }

            val cropsUpDef = async(Dispatchers.IO) {
                runCatching {
                    DeviceProfileStore.uploadWallpaperCropsDirect(
                        context = app,
                        accessToken = direct.accessToken,
                        rootFolderId = configuredRoot.first
                    )
                }
                true
            }

            val snapOk = runCatching { snapUpDef.await() }.getOrDefault(false)
            runCatching { tagsUpDef.await() }
            runCatching { cropsUpDef.await() }
            snapOk
        }
    }

    /** 整合性担保: メタデータ保存時に tags/tags_latest.json も同時に最新化する */
    private suspend fun uploadTagsLatestDirect(
        app: Context,
        gasUrl: String,
        gasToken: String
    ) {
        val direct = runCatching { DriveSessionCache.acquire(app, gasUrl, gasToken) }.getOrNull() ?: return
        val configuredRoot = DriveRootResolver.getRootFolder(app) ?: return
        val layout = runCatching {
            DriveRootResolver.resolveLayoutCached(app, direct.accessToken, configuredRoot.first, configuredRoot.second)
        }.getOrNull() ?: return
        val userDataFolderId = layout.userDataFolderId?.takeIf { it.isNotBlank() } ?: return

        val prefs = app.getSharedPreferences(SNAPSHOT_CACHE_PREFS, Context.MODE_PRIVATE)
        val tagsFolderId = prefs.getString(KEY_TAGS_FOLDER_ID, null)?.takeIf { it.isNotBlank() }
            ?: runCatching {
                GoogleDriveClient.listSubfoldersDirect(direct.accessToken, userDataFolderId)
                    .firstOrNull { it.second.equals("tags", ignoreCase = true) }?.first
            }.getOrNull()?.also {
                prefs.edit().putString(KEY_TAGS_FOLDER_ID, it).apply()
            } ?: return

        val payloadObj = JSONObject().apply {
            val catsArr = JSONArray()
            synchronized(TagManager) {
                for (cat in TagManager.categories) {
                    catsArr.put(
                        JSONObject().apply {
                            put("name", cat.name)
                            put("tags", JSONArray(cat.tags))
                            if (!cat.parentCategoryName.isNullOrBlank()) {
                                put("parentCategoryName", cat.parentCategoryName)
                            }
                        }
                    )
                }
                put("categories", catsArr)

                val promptsObj = JSONObject()
                for ((tag, variants) in TagManager.tagPromptVariants) {
                    val vArr = JSONArray()
                    for (v in variants) {
                        vArr.put(
                            JSONObject().apply {
                                put("name", v.name)
                                put("text", v.text)
                            }
                        )
                    }
                    promptsObj.put(tag, vArr)
                }
                put("prompts", promptsObj)

                val remoteObj = JSONObject()
                for ((tag, rid) in TagManager.tagRemoteCardIds) {
                    remoteObj.put(tag, rid)
                }
                put("remote_ids", remoteObj)

                val impliedObj = JSONObject()
                for ((tag, set) in TagManager.impliedTagsMap) {
                    impliedObj.put(tag, JSONArray(set.toList()))
                }
                put("implied_tags", impliedObj)
            }
            put("timestamp", System.currentTimeMillis())
        }
        val payloadText = payloadObj.toString()
        val payloadBytes = payloadText.toByteArray(Charsets.UTF_8)

        val existingFileId = prefs.getString(KEY_TAGS_FILE_ID, null)?.takeIf { it.isNotBlank() }
            ?: runCatching {
                GoogleDriveClient.listFolderFileMetaDirect(direct.accessToken, tagsFolderId)
                    .filter { it.name.equals(TAGS_LATEST_FILE_NAME, ignoreCase = true) }
                    .maxByOrNull { it.modifiedTimeMs }?.id
            }.getOrNull()

        if (!existingFileId.isNullOrBlank()) {
            GoogleDriveClient.overwriteFileDirect(
                accessToken = direct.accessToken,
                fileId = existingFileId,
                fileName = TAGS_LATEST_FILE_NAME,
                mimeType = "application/json",
                bytes = payloadBytes
            )
            runCatching {
                syncCacheFile(app, TAGS_CACHE_FILE_NAME).writeText(payloadText, Charsets.UTF_8)
                prefs.edit()
                    .putString(KEY_TAGS_FILE_ID, existingFileId)
                    .putString(KEY_TAGS_MD5, "")
                    .putLong(KEY_TAGS_MOD_MS, System.currentTimeMillis())
                    .apply()
            }
        } else {
            val newId = GoogleDriveClient.uploadFileDirect(
                accessToken = direct.accessToken,
                folderId = tagsFolderId,
                fileName = TAGS_LATEST_FILE_NAME,
                mimeType = "application/json",
                bytes = payloadBytes
            )
            runCatching {
                syncCacheFile(app, TAGS_CACHE_FILE_NAME).writeText(payloadText, Charsets.UTF_8)
                prefs.edit()
                    .putString(KEY_TAGS_FILE_ID, newId)
                    .putString(KEY_TAGS_MD5, "")
                    .putLong(KEY_TAGS_MOD_MS, System.currentTimeMillis())
                    .apply()
            }
        }
    }

    private suspend fun loadCloudSnapshotFast(
        app: Context,
        url: String,
        token: String,
        directSession: DriveDirectSession?,
        snapshotsFolderId: String?,
        userDataFolderId: String?
    ): ParsedSnapshotCache? {
        val candidateFolders = listOfNotNull(
            snapshotsFolderId?.takeIf { it.isNotBlank() },
            userDataFolderId?.takeIf { it.isNotBlank() }
        ).distinct()

        if (directSession != null && candidateFolders.isNotEmpty()) {
            var activeToken = directSession.accessToken
            for (folderId in candidateFolders) {
                val metas = try {
                    GoogleDriveClient.listFolderFileMetaDirect(activeToken, folderId)
                } catch (exc: IOException) {
                    if (DriveSessionCachePolicy.isAuthError(exc.message)) {
                        DriveSessionCache.invalidate(app)
                        val refreshed = runCatching {
                            DriveSessionCache.acquire(app, url, token, SessionFetchMode.FORCE_REFRESH)
                        }.getOrNull()
                        if (refreshed != null) {
                            activeToken = refreshed.accessToken
                            runCatching {
                                GoogleDriveClient.listFolderFileMetaDirect(activeToken, folderId)
                            }.getOrNull()
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                } catch (_: Exception) {
                    null
                } ?: continue

                val targetMeta = metas
                    .filter { it.name.equals("user_data_latest.json", ignoreCase = true) }
                    .maxByOrNull { it.modifiedTimeMs }
                    ?: continue

                val cacheKey = "${targetMeta.id}|${targetMeta.md5Checksum}|${targetMeta.modifiedTimeMs}"
                parsedSnapshotCache?.takeIf { it.cacheKey == cacheKey }?.let { return it }

                val prefs = app.getSharedPreferences(SNAPSHOT_CACHE_PREFS, Context.MODE_PRIVATE)
                val cacheFile = syncCacheFile(app, SNAPSHOT_CACHE_FILE_NAME)
                val diskMatches = cacheFile.isFile && cacheFile.length() > 0L &&
                    prefs.getString(KEY_SNAP_FILE_ID, "") == targetMeta.id &&
                    (
                        (targetMeta.md5Checksum.isNotBlank() && prefs.getString(KEY_SNAP_MD5, "") == targetMeta.md5Checksum) ||
                            (targetMeta.modifiedTimeMs > 0L && prefs.getLong(KEY_SNAP_MOD_MS, -1L) == targetMeta.modifiedTimeMs)
                        )

                val rawText = if (diskMatches) {
                    runCatching { cacheFile.readText(Charsets.UTF_8) }.getOrNull()
                } else {
                    null
                } ?: runCatching {
                    GoogleDriveClient.downloadFileTextDirect(activeToken, targetMeta.id).also { downloaded ->
                        if (downloaded.isNotBlank()) {
                            runCatching {
                                cacheFile.writeText(downloaded, Charsets.UTF_8)
                                prefs.edit()
                                    .putString(KEY_SNAP_FILE_ID, targetMeta.id)
                                    .putString(KEY_SNAP_MD5, targetMeta.md5Checksum)
                                    .putLong(KEY_SNAP_MOD_MS, targetMeta.modifiedTimeMs)
                                    .apply()
                            }
                        }
                    }
                }.getOrNull()

                val root = rawText?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (root != null) {
                    val parsed = ParsedSnapshotCache(
                        cacheKey = cacheKey,
                        root = root,
                        counts = parseCloudMetadataCounts(root),
                        imageIndex = buildCloudImageIndex(root)
                    )
                    parsedSnapshotCache = parsed
                    return parsed
                }
            }
        }

        // フォールバック: Drive API 直接経路が使えない環境では従来の GAS 経由にフォールバック
        val fallbackJson = runCatching { GoogleDriveClient.downloadBackupJson(url, token) }.getOrNull()
            ?: return null
        val root = runCatching { JSONObject(fallbackJson) }.getOrNull() ?: return null
        return ParsedSnapshotCache(
            cacheKey = "gas|${fallbackJson.length}|${root.optLong("timestamp", 0L)}",
            root = root,
            counts = parseCloudMetadataCounts(root),
            imageIndex = buildCloudImageIndex(root)
        )
    }

    /**
     * 分離軽量メタデータ (visual_meta_latest.json) を Drive API v3 ＋ md5Checksum キャッシュで高速取得する。
     * まだ存在しない場合は null を返し、従来の user_data_latest.json へシームレスにフォールバックする。
     */
    private suspend fun loadCloudVisualMetaFast(
        app: Context,
        url: String,
        token: String,
        directSession: DriveDirectSession?,
        snapshotsFolderId: String?,
        userDataFolderId: String?
    ): List<CloudImageMeta>? {
        val candidateFolders = listOfNotNull(
            snapshotsFolderId?.takeIf { it.isNotBlank() },
            userDataFolderId?.takeIf { it.isNotBlank() }
        ).distinct()
        if (directSession == null || candidateFolders.isEmpty()) {
            return null
        }
        var activeToken = directSession.accessToken
        for (folderId in candidateFolders) {
            val metas = try {
                GoogleDriveClient.listFolderFileMetaDirect(activeToken, folderId)
            } catch (exc: IOException) {
                if (DriveSessionCachePolicy.isAuthError(exc.message)) {
                    DriveSessionCache.invalidate(app)
                    val refreshed = runCatching {
                        DriveSessionCache.acquire(app, url, token, SessionFetchMode.FORCE_REFRESH)
                    }.getOrNull()
                    if (refreshed != null) {
                        activeToken = refreshed.accessToken
                        runCatching {
                            GoogleDriveClient.listFolderFileMetaDirect(activeToken, folderId)
                        }.getOrNull()
                    } else {
                        null
                    }
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            } ?: continue

            val targetMeta = metas
                .filter { it.name.equals(VISUAL_META_FILE_NAME, ignoreCase = true) }
                .maxByOrNull { it.modifiedTimeMs }
                ?: continue

            val cacheKey = "${targetMeta.id}|${targetMeta.md5Checksum}|${targetMeta.modifiedTimeMs}"
            parsedVisualMetaCache?.takeIf { it.cacheKey == cacheKey }?.let { return it.items }

            val prefs = app.getSharedPreferences(SNAPSHOT_CACHE_PREFS, Context.MODE_PRIVATE)
            val cacheFile = syncCacheFile(app, VISUAL_META_CACHE_FILE_NAME)
            val diskMatches = cacheFile.isFile && cacheFile.length() > 0L &&
                prefs.getString(KEY_VMETA_FILE_ID, "") == targetMeta.id &&
                (
                    (targetMeta.md5Checksum.isNotBlank() && prefs.getString(KEY_VMETA_MD5, "") == targetMeta.md5Checksum) ||
                        (targetMeta.modifiedTimeMs > 0L && prefs.getLong(KEY_VMETA_MOD_MS, -1L) == targetMeta.modifiedTimeMs)
                    )

            val rawText = if (diskMatches) {
                runCatching { cacheFile.readText(Charsets.UTF_8) }.getOrNull()
            } else {
                null
            } ?: runCatching {
                GoogleDriveClient.downloadFileTextDirect(activeToken, targetMeta.id).also { downloaded ->
                    if (downloaded.isNotBlank()) {
                        runCatching {
                            cacheFile.writeText(downloaded, Charsets.UTF_8)
                            prefs.edit()
                                .putString(KEY_VMETA_FILE_ID, targetMeta.id)
                                .putString(KEY_VMETA_MD5, targetMeta.md5Checksum)
                                .putLong(KEY_VMETA_MOD_MS, targetMeta.modifiedTimeMs)
                                .apply()
                        }
                    }
                }
            }.getOrNull()

            val root = rawText?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
            val parsedList = parseVisualMetaJson(root)
            parsedVisualMetaCache = ParsedVisualMetaCache(cacheKey = cacheKey, items = parsedList)
            return parsedList
        }
        return null
    }

    private fun parseVisualMetaJson(root: JSONObject): List<CloudImageMeta> {
        val arr = root.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<CloudImageMeta>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val imageMd5 = obj.optString("imageMd5", "").trim().lowercase().ifBlank { null }
            val metaHash = obj.optString("metaHash", "").trim().lowercase().ifBlank { null }
            val fileName = obj.optString("fileName", "").trim()
            if (imageMd5 == null && fileName.isBlank()) continue
            val tags = LinkedHashSet<String>()
            val tagsArr = obj.optJSONArray("tags")
            if (tagsArr != null) {
                for (j in 0 until tagsArr.length()) {
                    val t = tagsArr.optString(j, "").trim()
                    if (t.isNotEmpty()) tags.add(t)
                }
            }
            val cropArr = obj.optJSONArray("crop")
            val cropRect = if (cropArr != null && cropArr.length() == 4) {
                RectF(
                    cropArr.optDouble(0, 0.0).toFloat(),
                    cropArr.optDouble(1, 0.0).toFloat(),
                    cropArr.optDouble(2, 1.0).toFloat(),
                    cropArr.optDouble(3, 1.0).toFloat()
                )
            } else {
                null
            }
            val desc = obj.optString("description", "").ifBlank { null }
            val chatId = obj.optString("linkedChatId", "").ifBlank { null }
            out.add(
                CloudImageMeta(
                    uri = obj.optString("uri", ""),
                    fileName = fileName,
                    tags = tags,
                    description = desc,
                    linkedChatId = chatId,
                    isActive = obj.optBoolean("isActive", true),
                    cropRect = cropRect,
                    createdAtMs = obj.optLong("createdAtMs", 0L),
                    updatedAtMs = obj.optLong("updatedAtMs", 0L),
                    imageMd5 = imageMd5,
                    metaHash = metaHash
                )
            )
        }
        return out
    }

    /** ローカルの最新全画像メタデータに imageMd5 ＋ metaHash を付与し、visual_meta_latest.json としてDriveへ直接保存する */
    private suspend fun uploadVisualMetaJsonDirect(
        app: Context,
        url: String,
        token: String
    ) {
        val rawSession = runCatching { DriveSessionCache.acquire(app, url, token) }.getOrNull() ?: return
        val configuredRoot = DriveRootResolver.getRootFolder(app) ?: return
        val layout = runCatching {
            DriveRootResolver.resolveLayoutCached(
                app,
                rawSession.accessToken,
                configuredRoot.first,
                configuredRoot.second
            )
        }.getOrNull() ?: return
        val targetFolderId = layout.snapshotsFolderId?.takeIf { it.isNotBlank() }
            ?: layout.userDataFolderId?.takeIf { it.isNotBlank() }
            ?: return

        ensureFileHashCacheLoaded(app)
        val manifestObj = DriveBackupSync.exportManifestJson(app)
        val localImages = DataManager.allImages.toList()
        val managedDirPrefixes = buildManagedDirPrefixesFromDirs(ManagedVisualStorage.managedImageDirs(app))
        val itemsArr = JSONArray()
        for (entry in localImages) {
            val isManaged = isManagedUriFast(entry.uri, managedDirPrefixes)
            val md5 = if (isManaged) {
                val directPath = entry.uri.path
                (if (!directPath.isNullOrBlank()) fileHashCache[directPath]?.md5 else null)
                    ?: resolveLocalFile(app, entry.uri)?.let { getOrComputeFileMd5(it) }
            } else {
                null
            }
            val fileName = extractDisplayNameFast(app, entry.uri, isManaged)
            if (md5.isNullOrBlank() && fileName.isBlank()) continue
            val driveId = manifestObj.optJSONObject(entry.uri.toString())?.optString("fileId").orEmpty()
            val obj = JSONObject().apply {
                if (!md5.isNullOrBlank()) put("imageMd5", md5)
                if (driveId.isNotBlank()) put("driveFileId", driveId)
                put("metaHash", computeMetaHash(entry))
                put("fileName", fileName)
                put("uri", entry.uri.toString())
                put("tags", JSONArray(entry.tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()))
                if (!entry.description.isNullOrBlank()) put("description", entry.description)
                if (!entry.linkedChatId.isNullOrBlank()) put("linkedChatId", entry.linkedChatId)
                put("isActive", entry.isActive)
                entry.cropRect?.let { c ->
                    put("crop", JSONArray().apply {
                        put(c.left.toDouble())
                        put(c.top.toDouble())
                        put(c.right.toDouble())
                        put(c.bottom.toDouble())
                    })
                }
                if (entry.createdAtMs > 0L) put("createdAtMs", entry.createdAtMs)
                if (entry.updatedAtMs > 0L) put("updatedAtMs", entry.updatedAtMs)
            }
            itemsArr.put(obj)
        }
        flushFileHashCache(app)

        val payload = JSONObject().apply {
            put("version", 1)
            put("updatedAtMs", System.currentTimeMillis())
            put("count", itemsArr.length())
            put("items", itemsArr)
        }.toString()
        val bytes = payload.toByteArray(Charsets.UTF_8)

        val existing = runCatching {
            GoogleDriveClient.listFolderFileMetaDirect(rawSession.accessToken, targetFolderId)
                .filter { it.name.equals(VISUAL_META_FILE_NAME, ignoreCase = true) }
                .maxByOrNull { it.modifiedTimeMs }
        }.getOrNull()

        if (existing != null) {
            GoogleDriveClient.overwriteFileDirect(
                accessToken = rawSession.accessToken,
                fileId = existing.id,
                fileName = VISUAL_META_FILE_NAME,
                mimeType = "application/json",
                bytes = bytes
            )
        } else {
            GoogleDriveClient.uploadFileDirect(
                accessToken = rawSession.accessToken,
                folderId = targetFolderId,
                fileName = VISUAL_META_FILE_NAME,
                mimeType = "application/json",
                bytes = bytes
            )
        }
        parsedVisualMetaCache = null
    }

    /** ローカル画像ファイルの永続 MD5 キャッシュを読み込む（サイズ・更新日時一致時は0msで再利用） */
    /** OSに消されにくい filesDir/visual_sync_cache 配下へ永続キャッシュを保持（旧 cacheDir からの自動移行付き） */
    private fun syncCacheFile(app: Context, fileName: String): File {
        val dir = File(app.filesDir, "visual_sync_cache")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val target = File(dir, fileName)
        if (!target.isFile) {
            val legacy = File(app.cacheDir, fileName)
            if (legacy.isFile && legacy.length() > 0L) {
                runCatching {
                    legacy.copyTo(target, overwrite = true)
                    legacy.delete()
                }
            }
        }
        return target
    }

    private fun ensureFileHashCacheLoaded(app: Context) {
        if (!fileHashCacheLoaded.compareAndSet(false, true)) {
            return
        }
        runCatching {
            val file = syncCacheFile(app, FILE_HASH_CACHE_FILE_NAME)
            if (!file.isFile || file.length() == 0L) return@runCatching
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val keys = root.keys()
            while (keys.hasNext()) {
                val path = keys.next()
                val obj = root.optJSONObject(path) ?: continue
                val size = obj.optLong("s", -1L)
                val mod = obj.optLong("m", -1L)
                val md5 = obj.optString("h", "").trim().lowercase()
                if (size >= 0L && mod >= 0L && md5.length == 32) {
                    fileHashCache[path] = FileHashCacheEntry(size, mod, md5)
                }
            }
        }
    }

    private fun getOrComputeFileMd5(file: File): String? {
        if (!file.isFile) return null
        val size = file.length()
        if (size <= 0L) return null
        val mod = file.lastModified()
        val key = file.absolutePath
        val cached = fileHashCache[key]
        if (cached != null && cached.size == size && cached.lastModified == mod) {
            return cached.md5
        }
        val md5 = runCatching {
            val md = MessageDigest.getInstance("MD5")
            val buf = ByteArray(64 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            val digest = md.digest()
            val sb = StringBuilder(32)
            for (b in digest) {
                sb.append(String.format("%02x", b))
            }
            sb.toString()
        }.getOrNull() ?: return null
        fileHashCache[key] = FileHashCacheEntry(size, mod, md5)
        fileHashCacheDirty.set(true)
        return md5
    }

    private fun flushFileHashCache(app: Context) {
        if (!fileHashCacheDirty.compareAndSet(true, false)) {
            return
        }
        runCatching {
            val root = JSONObject()
            for ((path, entry) in fileHashCache) {
                root.put(path, JSONObject().apply {
                    put("s", entry.size)
                    put("m", entry.lastModified)
                    put("h", entry.md5)
                })
            }
            syncCacheFile(app, FILE_HASH_CACHE_FILE_NAME).writeText(root.toString(), Charsets.UTF_8)
        }
    }

    /** 管理フォルダ一覧から前方一致用プレフィックスを1回だけ生成（ループ内I/Oをゼロ化） */
    private fun buildManagedDirPrefixesFromDirs(dirs: List<File>): List<String> {
        val out = LinkedHashSet<String>()
        for (dir in dirs) {
            val abs = dir.absolutePath.trimEnd('/') + "/"
            out.add(abs)
            runCatching { dir.canonicalPath.trimEnd('/') + "/" }.getOrNull()?.let(out::add)
        }
        return out.toList()
    }

    /** ストレージI/Oなしで管理フォルダ配下の file:// URI かを高速判定する */
    private fun isManagedUriFast(uri: Uri, managedDirPrefixes: List<String>): Boolean {
        if (!uri.scheme.equals("file", ignoreCase = true)) {
            return false
        }
        val path = uri.path ?: return false
        return managedDirPrefixes.any { prefix -> path.startsWith(prefix) }
    }

    private fun resolveLocalFile(app: Context, uri: Uri): File? {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val p = uri.path
            if (!p.isNullOrBlank()) {
                val f = File(p)
                if (f.isFile) return f
            }
        }
        val name = uri.lastPathSegment?.substringAfterLast('/')?.trim().orEmpty()
        if (name.isNotBlank()) {
            for (dir in ManagedVisualStorage.managedImageDirs(app)) {
                val candidate = File(dir, name)
                if (candidate.isFile) return candidate
            }
        }
        return null
    }

    /**
     * ローカルに保存したクラウド画像一覧 (v2: MD5・サイズ付き) と Drive Changes API の startPageToken を使って、
     * 前回スキャン以降に変更されたファイルだけを増分反映する。
     */
    private suspend fun loadRemoteImagesIncremental(
        app: Context,
        url: String,
        token: String,
        directSession: DriveDirectSession,
        folderId: String
    ): List<GoogleDriveClient.DriveRemoteFileEntry>? {
        val cacheFile = syncCacheFile(app, IMAGES_INDEX_CACHE_FILE_NAME)
        if (!cacheFile.isFile || cacheFile.length() == 0L) {
            return null
        }
        val root = runCatching { JSONObject(cacheFile.readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        if (root.optString("folderId") != folderId || root.optInt("version", 0) < 2) {
            return null
        }
        val savedToken = root.optString("startPageToken", "").trim()
        val filesArr = root.optJSONArray("files") ?: return null
        if (savedToken.isBlank()) {
            return null
        }

        val byId = LinkedHashMap<String, GoogleDriveClient.DriveRemoteFileEntry>(filesArr.length())
        for (i in 0 until filesArr.length()) {
            val obj = filesArr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            val name = obj.optString("name", "").trim()
            if (id.isNotBlank() && name.isNotBlank()) {
                val md5 = obj.optString("md5", "").trim().lowercase().ifBlank { null }
                val size = if (obj.has("size")) obj.optLong("size", -1L).takeIf { it >= 0L } else null
                byId[id] = GoogleDriveClient.DriveRemoteFileEntry(
                    id = id,
                    name = name,
                    md5Checksum = md5,
                    sizeBytes = size
                )
            }
        }

        val batch = try {
            GoogleDriveClient.listDriveChangesDirect(directSession.accessToken, savedToken)
        } catch (exc: IOException) {
            if (DriveSessionCachePolicy.isAuthError(exc.message)) {
                DriveSessionCache.invalidate(app)
                val refreshed = runCatching {
                    DriveSessionCache.acquire(app, url, token, SessionFetchMode.FORCE_REFRESH)
                }.getOrNull() ?: return null
                runCatching {
                    GoogleDriveClient.listDriveChangesDirect(refreshed.accessToken, savedToken)
                }.getOrNull() ?: return null
            } else {
                return null
            }
        } catch (_: Exception) {
            return null
        }

        for (ch in batch.changes) {
            byId.remove(ch.fileId)
            if (!ch.removed && !ch.trashed && folderId in ch.parents && ch.name.isNotBlank()) {
                byId[ch.fileId] = GoogleDriveClient.DriveRemoteFileEntry(
                    id = ch.fileId,
                    name = ch.name,
                    md5Checksum = ch.md5Checksum,
                    sizeBytes = ch.sizeBytes
                )
            }
        }

        val resultList = byId.values.toList()
        if (batch.newStartPageToken.isNotBlank() && (batch.changes.isNotEmpty() || batch.newStartPageToken != savedToken)) {
            saveRemoteImagesIndexCache(app, folderId, batch.newStartPageToken, resultList)
        }
        return resultList
    }

    private fun saveRemoteImagesIndexCache(
        app: Context,
        folderId: String,
        startPageToken: String,
        entries: List<GoogleDriveClient.DriveRemoteFileEntry>
    ) {
        runCatching {
            val filesArr = JSONArray()
            for (e in entries) {
                filesArr.put(JSONObject().apply {
                    put("id", e.id)
                    put("name", e.name)
                    if (!e.md5Checksum.isNullOrBlank()) put("md5", e.md5Checksum)
                    if (e.sizeBytes != null) put("size", e.sizeBytes)
                })
            }
            val root = JSONObject().apply {
                put("version", 2)
                put("folderId", folderId)
                put("startPageToken", startPageToken)
                put("savedAtMs", System.currentTimeMillis())
                put("files", filesArr)
            }
            syncCacheFile(app, IMAGES_INDEX_CACHE_FILE_NAME).writeText(root.toString(), Charsets.UTF_8)
        }
    }

    private fun canOpenUriFast(app: Context, uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "file") {
            val path = uri.path ?: return false
            val f = File(path)
            return f.isFile && f.length() > 0L
        }
        return canOpenUri(app, uri)
    }

    private fun extractDisplayNameFast(app: Context, uri: Uri, isManaged: Boolean): String {
        if (isManaged || uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path
            if (!path.isNullOrBlank()) {
                val tail = path.substringAfterLast('/')
                if (tail.isNotBlank()) {
                    return tail
                }
            }
            val seg = uri.lastPathSegment
            if (!seg.isNullOrBlank()) {
                return seg.substringAfterLast('/').substringAfterLast(':')
            }
        }
        return extractDisplayName(app, uri)
    }

    private fun canOpenUri(app: Context, uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "http" || scheme == "https") {
            return true
        }
        return runCatching {
            app.contentResolver.openInputStream(uri)?.use { true } ?: false
        }.getOrDefault(false)
    }

    private fun extractDisplayName(app: Context, uri: Uri): String {
        val queried = ImageTimestampPolicy.queryDisplayName(app, uri)
        if (!queried.isNullOrBlank()) {
            return queried
        }
        val decoded = Uri.decode(uri.toString()).replace('\\', '/')
        return decoded.substringAfterLast('/').substringAfterLast(':').ifBlank { "image" }
    }

    private fun emptyResult(error: String): VisualDiffScanResult = VisualDiffScanResult(
        items = emptyList(),
        localImageCount = 0,
        cloudImageCount = 0,
        syncedImageCount = 0,
        localTagCount = 0,
        cloudTagCount = 0,
        localChatCount = 0,
        cloudChatCount = 0,
        errorMessage = error
    )
}
