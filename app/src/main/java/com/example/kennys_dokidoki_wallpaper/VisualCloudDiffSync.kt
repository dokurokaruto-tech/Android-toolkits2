package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

internal enum class VisualSyncPreset {
    BIDIRECTIONAL,
    PREFER_CLOUD,
    PREFER_DEVICE,
    CLEAR_ALL
}

internal enum class VisualSyncKind {
    METADATA_BUNDLE,
    CLOUD_ONLY_IMAGE,
    PHONE_ONLY_IMAGE,
    PHONE_ONLY_THUMB
}

internal enum class VisualSyncAction {
    DRIVE_TO_PHONE,
    PHONE_TO_DRIVE,
    SKIP
}

internal data class VisualSyncItem(
    val id: String,
    val kind: VisualSyncKind,
    val title: String,
    val subtitle: String,
    val localUri: String? = null,
    val cloudFileName: String? = null,
    val driveFileId: String? = null,
    val thumbnailUrl: String? = null,
    var action: VisualSyncAction
) {
    fun availableActions(): List<VisualSyncAction> = when (kind) {
        VisualSyncKind.METADATA_BUNDLE -> listOf(
            VisualSyncAction.DRIVE_TO_PHONE,
            VisualSyncAction.PHONE_TO_DRIVE,
            VisualSyncAction.SKIP
        )
        VisualSyncKind.CLOUD_ONLY_IMAGE -> listOf(
            VisualSyncAction.DRIVE_TO_PHONE,
            VisualSyncAction.SKIP
        )
        VisualSyncKind.PHONE_ONLY_IMAGE,
        VisualSyncKind.PHONE_ONLY_THUMB -> listOf(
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
    val accessToken: String? = null,
    val errorMessage: String? = null
) {
    val hasAnyDiff: Boolean
        get() = items.isNotEmpty()
}

internal data class VisualSyncExecResult(
    val metadataRestored: Boolean = false,
    val metadataUploaded: Boolean = false,
    val downloadedImages: Int = 0,
    val uploadedImages: Int = 0,
    val uploadedThumbs: Int = 0,
    val failed: Int = 0
)

/**
 * ビジュアル（全画像・タグ・イメージセット・AIキャラチャット記録・サムネイル）と
 * Google Drive (`My digital record/user data`) の差分検査・双方向同期を担うサービス層。
 */
internal object VisualCloudDiffSync {

    private const val DOWNLOAD_PARALLELISM = 4

    fun applyPreset(items: List<VisualSyncItem>, preset: VisualSyncPreset) {
        for (item in items) {
            item.action = when (preset) {
                VisualSyncPreset.CLEAR_ALL -> VisualSyncAction.SKIP
                VisualSyncPreset.PREFER_CLOUD -> when (item.kind) {
                    VisualSyncKind.METADATA_BUNDLE,
                    VisualSyncKind.CLOUD_ONLY_IMAGE -> VisualSyncAction.DRIVE_TO_PHONE
                    VisualSyncKind.PHONE_ONLY_IMAGE,
                    VisualSyncKind.PHONE_ONLY_THUMB -> VisualSyncAction.SKIP
                }
                VisualSyncPreset.PREFER_DEVICE -> when (item.kind) {
                    VisualSyncKind.METADATA_BUNDLE,
                    VisualSyncKind.PHONE_ONLY_IMAGE,
                    VisualSyncKind.PHONE_ONLY_THUMB -> VisualSyncAction.PHONE_TO_DRIVE
                    VisualSyncKind.CLOUD_ONLY_IMAGE -> VisualSyncAction.SKIP
                }
                VisualSyncPreset.BIDIRECTIONAL -> when (item.kind) {
                    VisualSyncKind.CLOUD_ONLY_IMAGE -> VisualSyncAction.DRIVE_TO_PHONE
                    VisualSyncKind.PHONE_ONLY_IMAGE,
                    VisualSyncKind.PHONE_ONLY_THUMB -> VisualSyncAction.PHONE_TO_DRIVE
                    VisualSyncKind.METADATA_BUNDLE -> item.action
                }
            }
        }
    }

    suspend fun scanDiffs(
        context: Context,
        onProgress: (String) -> Unit
    ): VisualDiffScanResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!DataManager.isLoaded) {
            DataManager.loadData(app)
        }
        TagManager.loadTags(app)
        if (PromptCardManager.promptCards.isEmpty()) {
            PromptCardManager.loadCards(app)
        }
        if (PresetManager.presets.isEmpty()) {
            PresetManager.loadPresets(app)
        }

        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            return@withContext emptyResult(
                error = "Drive Sync Settings (GAS) が未設定です。設定ボタンから GAS URL とトークンを登録してください。"
            )
        }

        onProgress("Google Drive に接続中...")
        val directSession = runCatching {
            GoogleDriveClient.requestDirectUploadSession(url, token)
        }.getOrNull()

        onProgress("クラウドのイラスト・チャット・タグ一覧を検査中...")
        val (remoteImagesWithThumbs, remoteThumbs, cloudSnapshotJson) = coroutineScope {
            val imgDef = async(Dispatchers.IO) {
                listCategoryMediaWithThumbs(url, token, directSession, VaultMediaCategory.IMAGES)
            }
            val thumbDef = async(Dispatchers.IO) {
                listCategoryMedia(url, token, directSession, VaultMediaCategory.THUMBNAILS)
            }
            val snapDef = async(Dispatchers.IO) {
                runCatching { GoogleDriveClient.downloadBackupJson(url, token) }.getOrNull()
            }
            Triple(imgDef.await(), thumbDef.await(), snapDef.await())
        }
        val remoteImages = remoteImagesWithThumbs.mapValues { it.value.first }

        val cloudRoot = cloudSnapshotJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        val cloudCounts = parseCloudMetadataCounts(cloudRoot)
        val localChatCount = countLocalChatFiles(app)
        val localTagCount = TagManager.allTags.size
        val localImages = DataManager.allImages.toList()
        val manifestObj = DriveBackupSync.exportManifestJson(app)

        val localCloudNames = HashSet<String>()
        val items = ArrayList<VisualSyncItem>()

        // 1. メタデータ（全画像インデックス・タグ・AIキャラチャット記録・プロンプト・プリセット）の差分判定
        val hasMetadataDiff = cloudRoot != null && (
            cloudCounts.imageCount != localImages.size ||
                cloudCounts.tagCount != localTagCount ||
                cloudCounts.chatCount != localChatCount
            )
        val shouldUploadInitialMeta = cloudRoot == null && (localImages.isNotEmpty() || localTagCount > 0 || localChatCount > 0)
        if (hasMetadataDiff || shouldUploadInitialMeta) {
            val preferCloud = cloudCounts.imageCount > localImages.size ||
                cloudCounts.chatCount > localChatCount ||
                (localImages.isEmpty() && cloudCounts.imageCount > 0)
            val metaSubtitle = "端末: 画像${localImages.size} / タグ${localTagCount} / チャット${localChatCount}  ↔  クラウド: 画像${cloudCounts.imageCount} / タグ${cloudCounts.tagCount} / チャット${cloudCounts.chatCount}"
            items.add(
                VisualSyncItem(
                    id = "meta_bundle",
                    kind = VisualSyncKind.METADATA_BUNDLE,
                    title = "全画像インデックス・タグ・AIキャラチャット記録",
                    subtitle = metaSubtitle,
                    action = if (preferCloud) VisualSyncAction.DRIVE_TO_PHONE else VisualSyncAction.PHONE_TO_DRIVE
                )
            )
        }

        // 2. 端末側イラストのチェック（クラウド同期済み vs 端末のみ）
        var syncedImageCount = 0
        val existingLocalFileNames = HashSet<String>()
        val visualDir = PersistentStorageResolver.visualImagesDir(app)
        visualDir.listFiles()?.forEach { f ->
            if (f.isFile && f.length() > 0L) {
                existingLocalFileNames.add(f.name)
            }
        }

        for (entry in localImages) {
            val uriStr = entry.uri.toString()
            val readable = canOpenUri(app, entry.uri)
            val recObj = manifestObj.optJSONObject(uriStr)
            val mappedCloudName = recObj?.optString("fileName").orEmpty()
            val mappedInRemote = mappedCloudName.isNotBlank() && remoteImages.containsKey(mappedCloudName)
            val displayName = extractDisplayName(app, entry.uri)
            val directMatchName = if (remoteImages.containsKey(displayName)) displayName else ""

            if (mappedInRemote) {
                localCloudNames.add(mappedCloudName)
            }
            if (directMatchName.isNotBlank()) {
                localCloudNames.add(directMatchName)
            }
            existingLocalFileNames.add(displayName)

            if (readable && (mappedInRemote || directMatchName.isNotBlank())) {
                syncedImageCount++
                continue
            }

            if (readable) {
                items.add(
                    VisualSyncItem(
                        id = "phone_img_$uriStr",
                        kind = VisualSyncKind.PHONE_ONLY_IMAGE,
                        title = displayName,
                        subtitle = "端末のみ（未バックアップ）",
                        localUri = uriStr,
                        action = VisualSyncAction.PHONE_TO_DRIVE
                    )
                )
            }
        }

        // 3. クラウドのみイラスト（クラウドの images/media にあり、端末に実体がないもの）
        for ((cloudName, pair) in remoteImagesWithThumbs.entries.sortedBy { it.key }) {
            val (driveId, thumbUrl) = pair
            if (cloudName in localCloudNames || cloudName in existingLocalFileNames) {
                continue
            }
            items.add(
                VisualSyncItem(
                    id = "cloud_img_$driveId",
                    kind = VisualSyncKind.CLOUD_ONLY_IMAGE,
                    title = cloudName,
                    subtitle = "クラウドのみ（端末へダウンロード可能）",
                    cloudFileName = cloudName,
                    driveFileId = driveId,
                    thumbnailUrl = thumbUrl,
                    action = VisualSyncAction.DRIVE_TO_PHONE
                )
            )
        }

        // 4. 未バックアップのサムネイル件数チェック
        val thumbUris = collectLocalThumbUris()
        for (uriStr in thumbUris) {
            val recObj = manifestObj.optJSONObject(uriStr)
            val mappedName = recObj?.optString("fileName").orEmpty()
            val inCloud = mappedName.isNotBlank() && remoteThumbs.containsKey(mappedName)
            if (!inCloud && canOpenUri(app, Uri.parse(uriStr))) {
                val name = extractDisplayName(app, Uri.parse(uriStr))
                items.add(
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

        VisualDiffScanResult(
            items = items,
            localImageCount = localImages.size,
            cloudImageCount = remoteImages.size,
            syncedImageCount = syncedImageCount,
            localTagCount = localTagCount,
            cloudTagCount = cloudCounts.tagCount,
            localChatCount = localChatCount,
            cloudChatCount = cloudCounts.chatCount,
            accessToken = directSession?.accessToken
        )
    }

    suspend fun executePlan(
        context: Context,
        items: List<VisualSyncItem>,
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
        var uploadedImages = 0
        var uploadedThumbs = 0
        var failed = 0

        val restoreMeta = items.any {
            it.kind == VisualSyncKind.METADATA_BUNDLE && it.action == VisualSyncAction.DRIVE_TO_PHONE
        }
        val uploadMeta = items.any {
            it.kind == VisualSyncKind.METADATA_BUNDLE && it.action == VisualSyncAction.PHONE_TO_DRIVE
        }
        val cloudOnlyToDownload = items.filter {
            it.kind == VisualSyncKind.CLOUD_ONLY_IMAGE && it.action == VisualSyncAction.DRIVE_TO_PHONE
        }
        val hasLocalUploads = items.any {
            (it.kind == VisualSyncKind.PHONE_ONLY_IMAGE || it.kind == VisualSyncKind.PHONE_ONLY_THUMB) &&
                it.action == VisualSyncAction.PHONE_TO_DRIVE
        }

        // 1. クラウドからのメタデータ・欠損イラスト復元
        if (restoreMeta) {
            onProgress("クラウドから全画像・タグ・チャット記録を復元中...")
            val report = DriveBackupSync.fullVaultRestore(app, onProgress)
            metadataRestored = report.metadataRestored
            downloadedImages += report.downloadedImages
            failed += report.failedMediaCount
        }

        // 2. クラウドのみイラストの個別ダウンロードと全画像への取り込み
        if (cloudOnlyToDownload.isNotEmpty()) {
            val destDir = PersistentStorageResolver.visualImagesDir(app)
            val semaphore = Semaphore(DOWNLOAD_PARALLELISM)
            val doneCount = AtomicInteger(0)
            val dlSuccess = AtomicInteger(0)
            val dlFail = AtomicInteger(0)
            val newlyAddedFiles = ArrayList<File>()
            val listLock = Any()

            coroutineScope {
                cloudOnlyToDownload.map { item ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val fileName = item.cloudFileName.orEmpty()
                            val fileId = item.driveFileId.orEmpty()
                            val destFile = File(destDir, fileName)
                            val ok = if (destFile.isFile && destFile.length() > 0L) {
                                true
                            } else {
                                runCatching {
                                    val bytes = GoogleDriveClient.downloadVaultMedia(
                                        webAppUrl = url,
                                        token = token,
                                        category = VaultMediaCategory.IMAGES,
                                        fileName = fileName,
                                        fileId = fileId
                                    )
                                    destFile.parentFile?.mkdirs()
                                    destFile.writeBytes(bytes)
                                    true
                                }.getOrDefault(false)
                            }
                            if (ok) {
                                dlSuccess.incrementAndGet()
                                synchronized(listLock) { newlyAddedFiles.add(destFile) }
                            } else {
                                dlFail.incrementAndGet()
                            }
                            val done = doneCount.incrementAndGet()
                            onProgress("クラウド画像をダウンロード中 ($done / ${cloudOnlyToDownload.size})...")
                        }
                    }
                }.awaitAll()
            }

            if (newlyAddedFiles.isNotEmpty()) {
                val existingUris = DataManager.allImages.mapTo(HashSet()) { it.uri.toString() }
                var addedAny = false
                for (file in newlyAddedFiles) {
                    val fileUri = Uri.fromFile(file)
                    if (fileUri.toString() !in existingUris) {
                        DataManager.allImages.add(ImageEntry(uri = fileUri))
                        existingUris.add(fileUri.toString())
                        addedAny = true
                    }
                }
                if (addedAny) {
                    DataManager.saveData(app)
                }
            }
            downloadedImages += dlSuccess.get()
            failed += dlFail.get()
        }

        // 3. 端末からクラウドへのアップロード（未バックアップ画像・サムネ + スナップショット）
        if (hasLocalUploads || uploadMeta) {
            onProgress("端末の画像・タグ・チャット記録をクラウドへ同期中...")
            val report = DriveBackupSync.fullVaultBackupNow(app, onProgress)
            metadataUploaded = true
            uploadedImages += report.uploadedImages
            uploadedThumbs += report.uploadedThumbs
            failed += report.failedMediaCount
        }

        VisualSyncExecResult(
            metadataRestored = metadataRestored,
            metadataUploaded = metadataUploaded,
            downloadedImages = downloadedImages,
            uploadedImages = uploadedImages,
            uploadedThumbs = uploadedThumbs,
            failed = failed
        )
    }

    private data class CloudMetaCounts(
        val imageCount: Int = 0,
        val tagCount: Int = 0,
        val chatCount: Int = 0
    )

    private fun parseCloudMetadataCounts(root: JSONObject?): CloudMetaCounts {
        if (root == null) {
            return CloudMetaCounts()
        }
        val imageCount = root.optJSONObject("data_manager")?.optJSONArray("images")?.length() ?: 0
        val tagCount = root.optJSONObject("tag_manager")?.optJSONArray("tags")?.length() ?: 0
        val chatCount = root.optJSONObject("chat_sessions")?.length() ?: 0
        return CloudMetaCounts(imageCount = imageCount, tagCount = tagCount, chatCount = chatCount)
    }

    private fun countLocalChatFiles(app: Context): Int {
        val dir = File(app.filesDir, "chat_sessions")
        if (!dir.isDirectory) {
            return 0
        }
        return dir.listFiles()?.count { it.isFile && it.name.endsWith(".json") } ?: 0
    }

    private suspend fun listCategoryMediaWithThumbs(
        url: String,
        token: String,
        direct: DriveDirectSession?,
        category: VaultMediaCategory
    ): Map<String, Pair<String, String?>> {
        val folderId = direct?.folderIds?.get(category)
        if (direct != null && !folderId.isNullOrBlank()) {
            val directList = runCatching {
                GoogleDriveClient.listFolderMediaWithThumbsDirect(direct.accessToken, folderId)
            }.getOrNull()
            if (directList != null) {
                return directList
            }
        }
        return runCatching {
            GoogleDriveClient.listVaultMedia(url, token, category).mapValues { it.value to null }
        }.getOrDefault(emptyMap())
    }

    private suspend fun listCategoryMedia(
        url: String,
        token: String,
        direct: DriveDirectSession?,
        category: VaultMediaCategory
    ): Map<String, String> {
        val folderId = direct?.folderIds?.get(category)
        if (direct != null && !folderId.isNullOrBlank()) {
            val directList = runCatching {
                GoogleDriveClient.listFolderFilesDirect(direct.accessToken, folderId)
            }.getOrNull()
            if (directList != null) {
                return directList
            }
        }
        return runCatching {
            GoogleDriveClient.listVaultMedia(url, token, category)
        }.getOrDefault(emptyMap())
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
