package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.RectF
import android.net.Uri
import android.os.Looper
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import java.io.FileNotFoundException

object DataManager {
    private const val PREFS_NAME = "wallpaper_prefs"
    private const val KEY_ALL_IMAGES = "all_images"
    private const val KEY_IMAGE_SETS = "image_sets"
    const val KEY_REVISION = "data_revision"

    val allImages = mutableListOf<ImageEntry>()
    val imageSetList = mutableListOf<ImageSet>()

    @Volatile
    private var uriIndex: Map<String, ImageEntry> = emptyMap()

    @Volatile
    private var uriIndexSourceSize: Int = -1

    @Volatile
    var isLoaded = false
        private set

    private val pngEnrichScheduled = AtomicBoolean(false)
    private val fileIoLock = Any()
    private val saveQueued = AtomicBoolean(false)
    private val pendingSaveBackup = AtomicBoolean(false)
    private val saveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DataManager-SaveIO").apply { isDaemon = true }
    }

    @Volatile
    private var isLoading = false

    private var lastImageFingerprints: Map<String, Int> = emptyMap()
    private var lastSetsFingerprint: Int = 0
    private var baselineCaptured = false

    @Synchronized
    fun loadData(context: Context, forceReload: Boolean = false) {
        if (isLoaded && !forceReload) {
            Log.d("DataManager", "loadData: already loaded, skip.")
            return
        }
        if (isLoading) {
            Log.d("DataManager", "loadData: already loading, skip.")
            return
        }
        isLoading = true
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val dataFile = dataFile(context)
            val fileJson = AtomicFiles.readUtf8(dataFile)
                ?.takeIf { it.isNotBlank() }
                ?: readFallbackVisualDataJson(context, dataFile)
            var loadedFromPrefs = false

            val imagesArray: JSONArray?
            val setsArray: JSONArray?
            if (!fileJson.isNullOrBlank()) {
                val root = JSONObject(fileJson)
                imagesArray = root.optJSONArray("all_images")
                setsArray = root.optJSONArray("image_sets")
            } else {
                val imagesJson = prefs.getString(KEY_ALL_IMAGES, null)
                val setsJson = prefs.getString(KEY_IMAGE_SETS, null)
                imagesArray = imagesJson?.let { JSONArray(it) }
                setsArray = setsJson?.let { JSONArray(it) }
                loadedFromPrefs = imagesJson != null || setsJson != null
            }

            val newImages = mutableListOf<ImageEntry>()
            if (imagesArray != null) {
                val array = imagesArray
                val tagPriorityMap = TagManager.categories
                    .flatMap { it.tags }
                    .withIndex()
                    .associate { it.value to it.index }
                val visualDir = PersistentStorageResolver.visualImagesDir(context)
                val visualDirEntries = visualDir.listFiles().orEmpty()
                val visualDirectFiles = HashMap<String, File>(visualDirEntries.size)
                val visualSubDirs = ArrayList<File>()
                for (f in visualDirEntries) {
                    if (f.isDirectory) {
                        visualSubDirs.add(f)
                    } else if (f.isFile) {
                        visualDirectFiles[f.name] = f
                    }
                }
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val rawUri = Uri.parse(obj.getString("uri"))
                    val uri = resolveRelocatedVisualUriFast(rawUri, visualDir, visualDirectFiles, visualSubDirs)
                    val isActive = obj.optBoolean("isActive", true)
                    
                    // クロップ済みURIの読み込み（互換性のために残す）
                    val croppedUriStr = obj.optString("croppedUri", "")
                    val croppedUri = if (croppedUriStr.isNotEmpty()) Uri.parse(croppedUriStr) else null
                    
                    // クロップ範囲の読み込み
                    val cropRect = if (obj.has("crop_left")) {
                        RectF(
                            obj.getDouble("crop_left").toFloat(),
                            obj.getDouble("crop_top").toFloat(),
                            obj.getDouble("crop_right").toFloat(),
                            obj.getDouble("crop_bottom").toFloat()
                        )
                    } else null
                    
                    // 紐付けられたチャットIDの読み込み
                    val linkedChatId = if (obj.has("linkedChatId") && !obj.isNull("linkedChatId")) {
                        obj.optString("linkedChatId", null)
                    } else null
                    
                    // 直接説明文の読み込み
                    val description = if (obj.has("description") && !obj.isNull("description")) {
                        obj.optString("description", null)
                    } else null

                    val tags = mutableSetOf<String>()
                    val tagsArray = obj.optJSONArray("tags") ?: JSONArray()
                    for (j in 0 until tagsArray.length()) {
                        tags.add(tagsArray.getString(j))
                    }

                    val storedCreatedMs = obj.optLong("createdAtMs", 0L)
                    val resolvedCreatedMs = if (storedCreatedMs > 0L) {
                        storedCreatedMs
                    } else {
                        ImageTimestampPolicy.extractTimestampMs(uri.toString()) ?: 0L
                    }
                    val storedUpdatedMs = obj.optLong("updatedAtMs", 0L)

                    val entry = ImageEntry(
                        uri = uri,
                        tags = tags,
                        isActive = isActive,
                        croppedUri = croppedUri,
                        linkedChatId = linkedChatId,
                        cropRect = cropRect,
                        description = description,
                        createdAtMs = resolvedCreatedMs,
                        updatedAtMs = storedUpdatedMs
                    )
                    sortEntryTagsWithMap(entry, tagPriorityMap)
                    newImages.add(entry)
                }
            }

            val newSets = mutableListOf<ImageSet>()
            if (setsArray != null) {
                val array = setsArray
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val name = obj.getString("name")
                    
                    // 過去のバージョンのために自動生成かどうかを推測する
                    val isAutoMigrated = obj.optBoolean("isAutoGenerated", 
                        name.contains(" または ") || name.contains("＋") || name.isEmpty()
                    )
                    
                    val usageStr = obj.optString("usage", "BOTH")
                    val usage = try {
                        ImageSetUsage.valueOf(usageStr)
                    } catch (e: Exception) {
                        ImageSetUsage.BOTH
                    }
                    val sourceKind = WallpaperSourceKind.fromStored(obj.optString("sourceKind", null))
                    
                    val dateFromMs = if (obj.has("dateFromMs") && !obj.isNull("dateFromMs")) {
                        obj.optLong("dateFromMs", 0L).takeIf { it > 0L }
                    } else {
                        null
                    }
                    val dateToMs = if (obj.has("dateToMs") && !obj.isNull("dateToMs")) {
                        obj.optLong("dateToMs", 0L).takeIf { it > 0L }
                    } else {
                        null
                    }

                    val set = ImageSet(
                        name = name,
                        matchMode = MatchMode.valueOf(obj.optString("matchMode", "ANY")),
                        isActive = obj.optBoolean("isActive", true),
                        isAutoGenerated = isAutoMigrated,
                        usage = usage,
                        sourceKind = sourceKind,
                        dateFromMs = dateFromMs,
                        dateToMs = dateToMs
                    )
                    val tagsArray = obj.optJSONArray("targetTags") ?: JSONArray()
                    for (j in 0 until tagsArray.length()) {
                        set.targetTags.add(tagsArray.getString(j))
                    }
                    newSets.add(set)
                }
            }

            val managedDirs = ManagedVisualStorage.managedImageDirs(context)
            val reconciledImages = if (managedDirs.any { it.isDirectory && (it.listFiles()?.isNotEmpty() == true) }) {
                ManagedVisualStorage.reconcileEntries(newImages, managedDirs)
            } else {
                newImages
            }

            allImages.clear()
            allImages.addAll(reconciledImages)
            rebuildUriIndex()
            imageSetList.clear()
            imageSetList.addAll(newSets)
            ChatSessionManager.applyImageLinks(context, allImages)
            captureBaselineLocked()
            isLoaded = true
            Log.i("DataManager", "loadData: successfully loaded ${allImages.size} images and ${imageSetList.size} sets.")

            if (loadedFromPrefs) {
                persistToFile(context)
                prefs.edit()
                    .remove(KEY_ALL_IMAGES)
                    .remove(KEY_IMAGE_SETS)
                    .putLong(KEY_REVISION, System.currentTimeMillis())
                    .apply()
            }
            // PNGチャンクからの未タグ補完は起動ブロックを避けるため裏スレッドで1回だけ実行する
            if (pngEnrichScheduled.compareAndSet(false, true)) {
                val appCtx = context.applicationContext
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    runCatching {
                        val snapshot = synchronized(this@DataManager) { allImages.toList() }
                        val pngEnriched = PngPromptTagExtractor.enrichEmptyEntries(appCtx, snapshot)
                        if (pngEnriched > 0) {
                            synchronized(this@DataManager) {
                                persistToFile(appCtx)
                            }
                            Log.i("DataManager", "loadData(bg): enriched $pngEnriched images from PNG metadata.")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("DataManager", "loadData failed!", e)
        } finally {
            isLoading = false
        }
    }

    /**
     * 強制的にロード済みフラグを立てる（バックアップ復元時などに使用）
     */
    @Synchronized
    fun forceSetLoaded() {
        isLoaded = true
    }

    private fun sortEntryTagsWithMap(entry: ImageEntry, priorityMap: Map<String, Int>) {
        if (entry.tags.size <= 1) return
        val sortedList = entry.tags.toList().sortedBy { priorityMap[it] ?: Int.MAX_VALUE }
        entry.tags.clear()
        entry.tags.addAll(sortedList)
    }

    fun sortEntryTags(context: Context, entry: ImageEntry) {
        val allTagsOrdered = TagManager.categories.flatMap { it.tags }
        val priorityMap = allTagsOrdered.withIndex().associate { it.value to it.index }
        sortEntryTagsWithMap(entry, priorityMap)
    }

    /**
     * UIスレッドを絶対にブロックせずに非同期・合流（デバウンス）してディスクへ保存する。
     * イメージセットの連続切替時でもメインスレッドの I/O 待ち（ANR）を防ぐ。
     */
    fun saveDataAsync(context: Context, createBackup: Boolean = false) {
        if (!isLoaded) {
            Log.e("DataManager", "saveDataAsync BLOCKED: Data has not been fully loaded yet.")
            return
        }
        val app = context.applicationContext
        // リビジョン更新だけは即時に反映して壁紙・UI側の整合性を保つ
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_REVISION, System.currentTimeMillis())
            .apply()
        if (createBackup) {
            pendingSaveBackup.set(true)
        }
        if (saveQueued.compareAndSet(false, true)) {
            saveExecutor.execute {
                try {
                    Thread.sleep(150L)
                } catch (_: InterruptedException) {
                }
                saveQueued.set(false)
                val doBackup = pendingSaveBackup.getAndSet(false)
                saveDataSyncInternal(app, doBackup)
            }
        }
    }

    fun saveData(context: Context, createBackup: Boolean = true): Boolean {
        if (!isLoaded) {
            Log.e("DataManager", "saveData BLOCKED: Data has not been fully loaded yet. Preventing accidental overwrite!")
            return false
        }
        // メインスレッドからの呼び出しは同期ディスクI/OによるANRを防ぐため非同期合流保存へ委譲する
        if (Looper.myLooper() == Looper.getMainLooper()) {
            saveDataAsync(context, createBackup)
            return true
        }
        return saveDataSyncInternal(context.applicationContext, createBackup)
    }

    private fun saveDataSyncInternal(app: Context, createBackup: Boolean): Boolean {
        synchronized(fileIoLock) {
            if (!isLoaded) return false

            if (!BackupManager.validateDataIntegrity(app)) {
                if (allImages.isEmpty()) {
                    Log.e("DataManager", "saveData blocked by BackupManager due to data integrity failure!")
                    BackupManager.restoreLatestAutoBackup(app)
                    return false
                }
                Log.w("DataManager", "integrity warning, but in-memory images exist. Saving user edits.")
            }

            trackDirtyChangesLocked(app)

            try {
                persistToFile(app)
            } catch (e: Exception) {
                Log.e("DataManager", "saveData failed to persist file!", e)
                return false
            }

            val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .remove(KEY_ALL_IMAGES)
                .remove(KEY_IMAGE_SETS)
                .putLong(KEY_REVISION, System.currentTimeMillis())
                .apply()

            if (createBackup) {
                BackupManager.createAutoBackup(app)
            }
            return true
        }
    }

    fun rebuildUriIndex() {
        val snapshot = allImages.toList()
        val map = HashMap<String, ImageEntry>(snapshot.size * 2)
        for (entry in snapshot) {
            map.putIfAbsent(entry.uri.toString(), entry)
        }
        uriIndex = map
        uriIndexSourceSize = snapshot.size
    }

    fun findImageByUri(uriString: String?): ImageEntry? {
        if (uriString.isNullOrBlank()) return null
        if (uriIndexSourceSize == allImages.size) {
            uriIndex[uriString]?.let { if (it.uri.toString() == uriString) return it }
        }
        val found = allImages.find { it.uri.toString() == uriString }
        if (found != null || uriIndexSourceSize != allImages.size) {
            rebuildUriIndex()
        }
        return found
    }

    fun resolveActiveSet(context: Context, forChat: Boolean): ImageSet? {
        if (imageSetList.isEmpty() && allImages.isEmpty()) {
            loadData(context)
        }
        val settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val storedLegacy = settings.getString("active_album_name", null)
        val storedHome = settings.getString("active_album_name_homescreen", null)
        val storedChat = settings.getString("active_album_name_chat", null)
        val resolved = if (forChat) {
            ChatActiveSetPolicy.resolveChatSet(
                sets = imageSetList,
                allImages = allImages,
                storedChatSetName = storedChat,
                storedLegacySetName = storedLegacy,
                storedHomescreenSetName = storedHome
            )
        } else {
            ChatActiveSetPolicy.resolveHomescreenSet(
                sets = imageSetList,
                allImages = allImages,
                storedHomescreenSetName = storedHome,
                storedLegacySetName = storedLegacy
            )
        }
        if (forChat && resolved != null && storedChat.isNullOrBlank() &&
            (resolved.usage == ImageSetUsage.CHAT || resolved.usage == ImageSetUsage.BOTH)
        ) {
            settings.edit().putString("active_album_name_chat", resolved.name).apply()
        }
        return resolved
    }

    fun resolveActiveSetName(context: Context, forChat: Boolean): String? =
        resolveActiveSet(context, forChat)?.name

    fun getActiveWallpaperImage(context: Context, forChat: Boolean): ImageEntry? {
        val settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val set = resolveActiveSet(context, forChat) ?: return null
        val filtered = set.filterImages(allImages).filter { it.isActive }
        if (filtered.isEmpty()) return null
        val savedIndex = settings.getInt("last_index_for_album_${set.name}", settings.getInt("active_image_index", 0))
        val index = savedIndex.coerceIn(0, filtered.lastIndex)
        return filtered[index]
    }

    /**
     * 現在ホーム/チャットの壁紙になっている画像が指定リスト内にあればそのURIを返す。
     * AlbumDetail / ImagePreview / FullScreen の3画面でリストの並び順を一致させるために使う。
     */
    fun currentWallpaperUri(context: Context, list: List<ImageEntry>): String? {
        val home = getActiveWallpaperImage(context, false)?.uri?.toString()
        if (home != null && list.any { it.uri.toString() == home }) return home
        val chat = getActiveWallpaperImage(context, true)?.uri?.toString()
        if (chat != null && list.any { it.uri.toString() == chat }) return chat
        return null
    }

    /**
     * 現在壁紙になっている画像をリストの先頭に移動する。
     * 画像一覧(AlbumDetail)・カルーセル(ImagePreview)・全画面(FullScreen)で
     * 同じ並びにするため、どこでもこの関数でピン留めする。
     */
    fun pinCurrentWallpaperFirst(context: Context, list: MutableList<ImageEntry>) {
        val uri = currentWallpaperUri(context, list) ?: return
        val idx = list.indexOfFirst { it.uri.toString() == uri }
        if (idx > 0) {
            val moved = list.removeAt(idx)
            list.add(0, moved)
        }
    }

    private fun dataFile(context: Context): File {
        return PersistentStorageResolver.visualDataFile(context)
    }

    /** 選択中ストレージに JSON がまだ無い場合、もう一方（本体/SD）の images_and_sets.json からタグ情報を引き継ぐ */
    private fun readFallbackVisualDataJson(context: Context, primaryFile: File): String? {
        val primaryCanon = runCatching { primaryFile.canonicalPath }.getOrDefault(primaryFile.absolutePath)
        val candidates = ArrayList<File>(2)
        candidates.add(File(File(PersistentStorageResolver.internalBaseDir(), "visual"), "images_and_sets.json"))
        PersistentStorageResolver.sdCardBaseDir(context)?.let { sd ->
            candidates.add(File(File(sd, "visual"), "images_and_sets.json"))
        }
        for (cand in candidates) {
            val candCanon = runCatching { cand.canonicalPath }.getOrDefault(cand.absolutePath)
            if (candCanon == primaryCanon || !cand.isFile || cand.length() <= 0L) {
                continue
            }
            val raw = AtomicFiles.readUtf8(cand)
            if (!raw.isNullOrBlank()) {
                return raw
            }
        }
        return null
    }

    /** 再インストールやストレージ切替で file:// パスが変わった場合、現在の共有フォルダから同名画像を再解決する */
    private fun resolveRelocatedVisualUriFast(
        uri: Uri,
        visualDir: File,
        visualDirectFiles: Map<String, File>,
        visualSubDirs: List<File>
    ): Uri {
        if (!uri.scheme.equals("file", ignoreCase = true)) {
            return uri
        }
        val path = uri.path ?: return uri
        val fileName = File(path).name
        // 高速パス: visualDir 直下に同名ファイルがあり、パスも一致していれば stat すら不要
        val directMatch = visualDirectFiles[fileName]
        if (directMatch != null) {
            if (directMatch.absolutePath == path) {
                return uri
            }
            if (File(path).isFile) {
                return uri
            }
            return Uri.fromFile(directMatch)
        }
        if (File(path).isFile) {
            return uri
        }
        val direct = PersistentStorageResolver.resolveExistingFile(path, visualDir)
        if (direct != null) {
            return Uri.fromFile(direct)
        }
        val nested = visualSubDirs.firstOrNull { sub ->
            File(sub, fileName).isFile
        }?.let { File(it, fileName) }
        return if (nested != null) Uri.fromFile(nested) else uri
    }

    private fun persistToFile(context: Context) {
        val tagPriorityMap = runCatching {
            TagManager.categories.toList()
                .flatMap { it.tags.toList() }
                .withIndex()
                .associate { it.value to it.index }
        }.getOrDefault(emptyMap())

        val imagesSnapshot = ArrayList(allImages)
        val setsSnapshot = ArrayList(imageSetList)

        val imagesArray = JSONArray()
        imagesSnapshot.forEach { entry ->
            val obj = JSONObject().apply {
                put("uri", entry.uri.toString())
                put("isActive", entry.isActive)
                
                if (entry.croppedUri != null) {
                    put("croppedUri", entry.croppedUri.toString())
                }
                
                entry.cropRect?.let {
                    put("crop_left", it.left.toDouble())
                    put("crop_top", it.top.toDouble())
                    put("crop_right", it.right.toDouble())
                    put("crop_bottom", it.bottom.toDouble())
                }
                
                // 紐付けられたチャットIDの保存
                if (entry.linkedChatId != null) {
                    put("linkedChatId", entry.linkedChatId)
                }
                
                // 直接説明文の保存
                if (entry.description != null) {
                    put("description", entry.description)
                }
                if (entry.createdAtMs > 0L) {
                    put("createdAtMs", entry.createdAtMs)
                }
                if (entry.updatedAtMs > 0L) {
                    put("updatedAtMs", entry.updatedAtMs)
                }

                val sortedTags = entry.tags.toList().sortedWith(
                    compareBy<String> { tagPriorityMap[it] ?: Int.MAX_VALUE }.thenBy { it }
                )

                val tagsArray = JSONArray()
                sortedTags.forEach { tagsArray.put(it) }
                put("tags", tagsArray)
            }
            imagesArray.put(obj)
        }

        val setsArray = JSONArray()
        setsSnapshot.forEach { set ->
            val obj = JSONObject().apply {
                put("name", set.name)
                put("matchMode", set.matchMode.name)
                put("isActive", set.isActive)
                put("isAutoGenerated", set.isAutoGenerated)
                put("usage", set.usage.name)
                put("sourceKind", set.sourceKind.name)
                set.dateFromMs?.let { put("dateFromMs", it) }
                set.dateToMs?.let { put("dateToMs", it) }
                val targetTagsArray = JSONArray()
                set.targetTags.forEach { targetTagsArray.put(it) }
                put("targetTags", targetTagsArray)
            }
            setsArray.put(obj)
        }

        val root = JSONObject().apply {
            put("all_images", imagesArray)
            put("image_sets", setsArray)
        }
        AtomicFiles.writeUtf8(dataFile(context), root.toString())
    }

    private fun imageFingerprint(entry: ImageEntry): Int {
        var h = entry.tags.toList().sorted().hashCode()
        h = 31 * h + (entry.description?.trim().orEmpty().hashCode())
        h = 31 * h + (entry.linkedChatId.orEmpty().hashCode())
        h = 31 * h + entry.isActive.hashCode()
        h = 31 * h + (entry.cropRect?.let {
            "${(it.left * 1000).toInt()},${(it.top * 1000).toInt()},${(it.right * 1000).toInt()},${(it.bottom * 1000).toInt()}"
        }.orEmpty().hashCode())
        return h
    }

    private fun setsFingerprint(): Int {
        var h = imageSetList.size
        for (set in ArrayList(imageSetList)) {
            h = 31 * h + set.name.hashCode()
            h = 31 * h + set.matchMode.hashCode()
            h = 31 * h + set.isActive.hashCode()
            h = 31 * h + set.usage.hashCode()
            h = 31 * h + set.sourceKind.hashCode()
            h = 31 * h + set.targetTags.toList().sorted().hashCode()
        }
        return h
    }

    private fun captureBaselineLocked() {
        lastImageFingerprints = allImages.associate { it.uri.toString() to imageFingerprint(it) }
        lastSetsFingerprint = setsFingerprint()
        baselineCaptured = true
    }

    /** 保存前後を比較し、変更された画像の更新日時を刻印しつつビジュアル未同期フラグを立てる */
    private fun trackDirtyChangesLocked(context: Context) {
        if (!baselineCaptured || CloudDirtyTracker.isSuppressed(SyncDomain.VISUAL)) {
            captureBaselineLocked()
            return
        }
        val now = System.currentTimeMillis()
        val imagesSnapshot = ArrayList(allImages)
        val currentMap = HashMap<String, Int>(imagesSnapshot.size)
        for (entry in imagesSnapshot) {
            val key = entry.uri.toString()
            val fp = imageFingerprint(entry)
            currentMap[key] = fp
            val prev = lastImageFingerprints[key]
            if (prev == null || prev != fp) {
                entry.updatedAtMs = now
                CloudDirtyTracker.markDirty(context, SyncDomain.VISUAL, "img:$key")
            }
        }
        for (oldKey in lastImageFingerprints.keys) {
            if (oldKey !in currentMap) {
                CloudDirtyTracker.markDirty(context, SyncDomain.VISUAL, "img_del:$oldKey")
            }
        }
        val curSetsFp = setsFingerprint()
        if (curSetsFp != lastSetsFingerprint) {
            CloudDirtyTracker.markDirty(context, SyncDomain.VISUAL, "image_sets")
        }
        lastImageFingerprints = currentMap
        lastSetsFingerprint = curSetsFp
    }

    fun getFilteredImages(setName: String): List<ImageEntry> {
        val set = imageSetList.find { it.name == setName } ?: return emptyList()
        return set.filterImages(allImages)
    }

    /**
     * 画像ファイル本体を削除する。
     *
     * SAF文書URI（生成画像の保存先）・MediaStore・file:// の各形式に応じて
     * 複数の方法で削除を試み、どの方法でも「削除できた」と言われなかった場合でも、
     * 実際にファイルが存在しなくなっていれば削除成功とみなす（冪等）。
     */
    fun deleteImageFile(context: Context, uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: ""
        return try {
            when (scheme) {
                "file" -> deleteLocalFile(uri)
                "content" -> deleteContentUri(context, uri)
                else -> false
            }
        } catch (e: Exception) {
            Log.e("DataManager", "deleteImageFile failed for $uri", e)
            false
        }
    }

    /**
     * 画像エントリの本体ファイルと、紐づくサムネイルファイルをまとめて削除する。
     * 本体を消せたかどうかを戻り値とする（サムネイルは本体の結果に影響させない）。
     */
    fun deleteImageEntryFiles(context: Context, entry: ImageEntry): Boolean {
        val mainDeleted = deleteImageFile(context, entry.uri)
        val thumbUri = entry.thumbnailUri
        if (thumbUri != null &&
            thumbUri.toString() != entry.uri.toString() &&
            !ImageStoragePolicy.isRemote(thumbUri)
        ) {
            try {
                deleteImageFile(context, thumbUri)
            } catch (e: Exception) {
                Log.e("DataManager", "Failed to delete thumbnail: $thumbUri", e)
            }
        }
        return mainDeleted
    }

    /** file:// の実体をFile APIで直接消す。既に無ければ削除済みとして成功扱い。 */
    private fun deleteLocalFile(uri: Uri): Boolean {
        val path = uri.path ?: return false
        val file = File(path)
        if (!file.exists()) return true
        return try {
            file.delete() || !file.exists()
        } catch (e: Exception) {
            Log.e("DataManager", "Failed to delete file directly: $path", e)
            false
        }
    }

    /** content:// を、文書URIならSAF経由、それ以外はContentResolver経由で消す。 */
    private fun deleteContentUri(context: Context, uri: Uri): Boolean {
        val isDocument = try {
            DocumentsContract.isDocumentUri(context, uri)
        } catch (e: Exception) {
            false
        }

        if (isDocument) {
            if (deleteViaDocumentsContract(context, uri)) return true
            if (deleteViaDocumentFile(context, uri)) return true
        } else {
            // MediaStore などの一般プロバイダ
            if (deleteViaContentResolver(context, uri)) return true
            if (deleteViaDocumentsContract(context, uri)) return true
            if (deleteViaDocumentFile(context, uri)) return true
        }

        // すべての方法が失敗と報告しても、実際には消えている場合がある（プロバイダの仕様差）。
        // 存在確認して本当に無ければ削除成功とみなす。
        return !contentUriStillExists(context, uri)
    }

    private fun deleteViaDocumentsContract(context: Context, uri: Uri): Boolean {
        return try {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        } catch (e: Exception) {
            Log.e("DataManager", "deleteDocument failed for $uri: ${e.message}")
            false
        }
    }

    private fun deleteViaDocumentFile(context: Context, uri: Uri): Boolean {
        return try {
            val document = DocumentFile.fromSingleUri(context, uri) ?: return false
            if (!document.exists()) true else document.delete()
        } catch (e: Exception) {
            Log.e("DataManager", "DocumentFile delete failed for $uri: ${e.message}")
            false
        }
    }

    private fun deleteViaContentResolver(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.delete(uri, null, null) > 0
        } catch (e: Exception) {
            Log.e("DataManager", "ContentResolver delete failed for $uri: ${e.message}")
            false
        }
    }

    /** content:// の実体がまだ残っているかどうか。判定不能なら「残っている」扱い。 */
    private fun contentUriStillExists(context: Context, uri: Uri): Boolean {
        return try {
            if (DocumentsContract.isDocumentUri(context, uri)) {
                DocumentFile.fromSingleUri(context, uri)?.exists() ?: true
            } else {
                try {
                    context.contentResolver.openInputStream(uri)?.use { }
                    true
                } catch (e: FileNotFoundException) {
                    false
                } catch (e: Exception) {
                    true
                }
            }
        } catch (e: Exception) {
            true
        }
    }
}
