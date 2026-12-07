package com.example.kennys_dokidoki_wallpaper

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ImageRelinkReport(
    val totalChecked: Int,
    val alreadyValid: Int,
    val relinked: Int,
    val croppedCleared: Int,
    val stillBroken: Int,
    val relinkedCardThumbs: Int,
    val relinkedPresetThumbs: Int,
    val scannedFiles: Int,
    val rescuedTags: Int
)

data class FolderImportReport(
    val scannedFiles: Int,
    val addedCount: Int,
    val relinkedCount: Int,
    val skippedDuplicateCount: Int,
    val rescuedTags: Int
)

data class TimestampRenameReport(
    val totalChecked: Int,
    val renamedFiles: Int,
    val alreadyPrefixed: Int,
    val timestampsIndexed: Int,
    val skippedNoTimestamp: Int,
    val skippedProtected: Int,
    val needsWritePermissionUris: List<Uri> = emptyList()
)

/**
 * 再インストール等で権限切れ・参照切れになった画像・プロンプトカード・プリセットのサムネイル再紐づけ、
 * および親フォルダ指定によるサブフォルダ包括一括取り込みを担うサービス層。
 */
internal object ImageRelinkManager {

    private val MEDIA_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif", "mp4", "webm", "mkv", "mov"
    )
    private val INVALID_STEM_CHARS = Regex("""[\s\\/:*?"<>|._\-]+""")

    private class IndexedFile(
        val uri: Uri,
        val relPathLower: String,
        val nameLower: String,
        val stemKey: String
    )

    suspend fun relinkFromTree(context: Context, treeUri: Uri): ImageRelinkReport = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: return@withContext emptyReport()
        val indexed = mutableListOf<IndexedFile>()
        collectDocuments(root, "", indexed)
        applyRelink(context, indexed)
    }

    suspend fun relinkFromMediaStore(context: Context): ImageRelinkReport = withContext(Dispatchers.IO) {
        val indexed = mutableListOf<IndexedFile>()
        queryMediaCollection(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, indexed)
        queryMediaCollection(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, indexed)
        applyRelink(context, indexed)
    }

    /**
     * 指定した親フォルダ配下の全サブフォルダ（日付別フォルダ等）を再帰スキャンし、
     * 未登録の画像をすべて一括取り込みする。既存エントリの参照切れがあれば同時に修復する。
     */
    suspend fun importFolderRecursive(context: Context, treeUri: Uri): FolderImportReport = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: return@withContext FolderImportReport(0, 0, 0, 0, 0)
        val indexed = mutableListOf<IndexedFile>()
        collectDocuments(root, "", indexed)

        val existingUriSet = DataManager.allImages.mapTo(HashSet()) { it.uri.toString() }
        val existingByName = HashMap<String, MutableList<ImageEntry>>()
        for (entry in DataManager.allImages) {
            val (_, name) = extractPathHints(entry.uri)
            if (name.isNotEmpty()) {
                existingByName.getOrPut(name) { mutableListOf() }.add(entry)
            }
        }

        var addedCount = 0
        var relinkedCount = 0
        var skippedDuplicateCount = 0
        val touchedEntries = mutableListOf<ImageEntry>()

        for (item in indexed) {
            val uriStr = item.uri.toString()
            if (uriStr in existingUriSet) {
                skippedDuplicateCount++
                continue
            }

            val sameNameEntries = existingByName[item.nameLower]
            if (!sameNameEntries.isNullOrEmpty()) {
                val broken = sameNameEntries.firstOrNull { !canOpenUri(context, it.uri) }
                if (broken != null) {
                    broken.uri = item.uri
                    existingUriSet.add(uriStr)
                    touchedEntries.add(broken)
                    relinkedCount++
                } else {
                    skippedDuplicateCount++
                }
                continue
            }

            val managedUri = ManagedVisualStorage.copyIntoManagedDir(context, item.uri)
                ?: continue
            val managedStr = managedUri.toString()
            if (managedStr in existingUriSet) {
                skippedDuplicateCount++
                continue
            }
            val newEntry = ImageEntry(uri = managedUri)
            DataManager.allImages.add(0, newEntry)
            existingUriSet.add(managedStr)
            existingByName.getOrPut(item.nameLower) { mutableListOf() }.add(newEntry)
            touchedEntries.add(newEntry)
            addedCount++
        }

        if (touchedEntries.isNotEmpty()) {
            runCatching { PcTagRestoreManager.enrichImportedEntries(context, touchedEntries) }
        }

        if (addedCount > 0 || relinkedCount > 0) {
            DataManager.saveData(context, createBackup = true)
        }
        val rescuedTags = TagManager.resurrectHiddenTags(context)

        FolderImportReport(
            scannedFiles = indexed.size,
            addedCount = addedCount,
            relinkedCount = relinkedCount,
            skippedDuplicateCount = skippedDuplicateCount,
            rescuedTags = rescuedTags
        )
    }

    /**
     * スマホ内の登録済み画像について、名前（MediaStore DISPLAY_NAME 含む）または画像データ自体に
     * 作成日時があるファイルのみ「YYYYMMDD_HHmmss...」形式へ統一する。
     * 作成時期が不明なファイルはすべてスキップする。
     */
    suspend fun renameDeviceImagesByTimestamp(context: Context): TimestampRenameReport = withContext(Dispatchers.IO) {
        val entries = DataManager.allImages.toList()
        var renamed = 0
        var alreadyPrefixed = 0
        var timestampsIndexed = 0
        var skippedNoTimestamp = 0
        var skippedProtected = 0
        var modified = false
        val needsWritePermission = mutableListOf<Uri>()

        for (entry in entries) {
            val reliableMs = ImageTimestampPolicy.findReliableCreatedAtMs(context, entry.uri, entry.createdAtMs)
            if (reliableMs == null) {
                skippedNoTimestamp++
                continue
            }
            if (entry.createdAtMs <= 0L) {
                entry.createdAtMs = reliableMs
                timestampsIndexed++
                modified = true
            }

            val scheme = entry.uri.scheme?.lowercase().orEmpty()
            if (scheme == "http" || scheme == "https") {
                skippedProtected++
                continue
            }

            if (scheme == "file") {
                val path = entry.uri.path ?: continue
                val file = java.io.File(path)
                if (!file.isFile) {
                    skippedProtected++
                    continue
                }
                val newName = ImageTimestampPolicy.toCleanTimestampName(file.name, reliableMs)
                if (newName == null) {
                    skippedNoTimestamp++
                    continue
                }
                if (newName == file.name) {
                    alreadyPrefixed++
                    continue
                }
                val dst = java.io.File(file.parentFile, newName)
                if (!dst.exists() && file.renameTo(dst)) {
                    entry.uri = Uri.fromFile(dst)
                    renamed++
                    modified = true
                } else {
                    skippedProtected++
                }
                continue
            }

            if (scheme == "content") {
                val isMediaStore = entry.uri.authority == MediaStore.AUTHORITY
                val curName = ImageTimestampPolicy.queryDisplayName(context, entry.uri).orEmpty().trim()
                if (curName.isEmpty()) {
                    skippedProtected++
                    continue
                }
                val newName = ImageTimestampPolicy.toCleanTimestampName(curName, reliableMs)
                if (newName == null) {
                    skippedNoTimestamp++
                    continue
                }
                if (newName == curName) {
                    alreadyPrefixed++
                    continue
                }

                if (isMediaStore) {
                    try {
                        val values = android.content.ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
                        }
                        val updated = context.contentResolver.update(entry.uri, values, null, null)
                        if (updated > 0) {
                            renamed++
                            modified = true
                        } else {
                            skippedProtected++
                        }
                    } catch (_: SecurityException) {
                        needsWritePermission.add(entry.uri)
                    } catch (_: Exception) {
                        skippedProtected++
                    }
                    continue
                }

                val doc = runCatching { DocumentFile.fromSingleUri(context, entry.uri) }.getOrNull()
                if (doc == null) {
                    skippedProtected++
                    continue
                }
                val ok = runCatching { doc.renameTo(newName) }.getOrDefault(false)
                if (ok) {
                    entry.uri = doc.uri
                    renamed++
                    modified = true
                } else {
                    skippedProtected++
                }
            }
        }

        if (modified) {
            DataManager.saveData(context, createBackup = true)
        }
        TimestampRenameReport(
            totalChecked = entries.size,
            renamedFiles = renamed,
            alreadyPrefixed = alreadyPrefixed,
            timestampsIndexed = timestampsIndexed,
            skippedNoTimestamp = skippedNoTimestamp,
            skippedProtected = skippedProtected,
            needsWritePermissionUris = needsWritePermission
        )
    }

    private fun queryMediaCollection(
        context: Context,
        collectionUri: Uri,
        out: MutableList<IndexedFile>
    ) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        runCatching {
            context.contentResolver.query(
                collectionUri,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val relCol = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol).orEmpty().trim()
                    if (name.isEmpty()) {
                        continue
                    }
                    val relDir = if (relCol >= 0) cursor.getString(relCol).orEmpty().trim() else ""
                    val relPath = normalizeRelPath(if (relDir.isNotEmpty()) "$relDir/$name" else name)
                    val uri = ContentUris.withAppendedId(collectionUri, id)
                    out.add(IndexedFile(uri, relPath, name.lowercase(), normalizeStem(name)))
                }
            }
        }
    }

    private fun collectDocuments(dir: DocumentFile, prefix: String, out: MutableList<IndexedFile>) {
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        for (child in children) {
            val name = child.name.orEmpty().trim()
            if (name.isEmpty()) {
                continue
            }
            val rel = if (prefix.isEmpty()) name else "$prefix/$name"
            if (child.isDirectory) {
                collectDocuments(child, rel, out)
                continue
            }
            if (!isSupportedMediaName(name)) {
                continue
            }
            out.add(IndexedFile(child.uri, normalizeRelPath(rel), name.lowercase(), normalizeStem(name)))
        }
    }

    private fun applyRelink(context: Context, indexed: List<IndexedFile>): ImageRelinkReport {
        val byRelPath = HashMap<String, IndexedFile>(indexed.size)
        val byName = HashMap<String, MutableList<IndexedFile>>(indexed.size)
        val byStem = HashMap<String, MutableList<IndexedFile>>(indexed.size)
        for (item in indexed) {
            byRelPath.putIfAbsent(item.relPathLower, item)
            byName.getOrPut(item.nameLower) { mutableListOf() }.add(item)
            if (item.stemKey.isNotEmpty()) {
                byStem.getOrPut(item.stemKey) { mutableListOf() }.add(item)
            }
        }

        var alreadyValid = 0
        var relinked = 0
        var croppedCleared = 0
        var stillBroken = 0
        var imagesModified = false

        val snapshot = DataManager.allImages.toList()
        for (entry in snapshot) {
            val existingCropped = entry.croppedUri
            if (existingCropped != null && !canOpenUri(context, existingCropped)) {
                entry.croppedUri = null
                croppedCleared++
                imagesModified = true
            }

            if (canOpenUri(context, entry.uri)) {
                alreadyValid++
                continue
            }

            val resolved = resolveBrokenUri(context, entry.uri, byRelPath, byName)
            if (resolved != null) {
                entry.uri = resolved
                relinked++
                imagesModified = true
            } else {
                stillBroken++
            }
        }

        val relinkedCards = relinkPromptCardThumbs(context, byRelPath, byName, byStem)
        val relinkedPresets = relinkPresetThumbs(context, byRelPath, byName, byStem)

        if (imagesModified) {
            DataManager.saveData(context, createBackup = true)
        }
        val rescuedTags = TagManager.resurrectHiddenTags(context)

        return ImageRelinkReport(
            totalChecked = snapshot.size,
            alreadyValid = alreadyValid,
            relinked = relinked,
            croppedCleared = croppedCleared,
            stillBroken = stillBroken,
            relinkedCardThumbs = relinkedCards,
            relinkedPresetThumbs = relinkedPresets,
            scannedFiles = indexed.size,
            rescuedTags = rescuedTags
        )
    }

    private fun relinkPromptCardThumbs(
        context: Context,
        byRelPath: Map<String, IndexedFile>,
        byName: Map<String, List<IndexedFile>>,
        byStem: Map<String, List<IndexedFile>>
    ): Int {
        if (PromptCardManager.promptCards.isEmpty()) {
            PromptCardManager.loadCards(context)
        }
        var count = 0
        for (card in PromptCardManager.promptCards) {
            val current = card.thumbnailUri
            if (current != null && canOpenUri(context, current)) {
                continue
            }
            val matched = (current?.let { resolveBrokenUri(context, it, byRelPath, byName) })
                ?: findThumbByLabelOrId(card.id, card.label, byStem)
            if (matched != null) {
                card.thumbnailUri = matched
                count++
            }
        }
        if (count > 0) {
            PromptCardManager.saveCards(context)
        }
        return count
    }

    private fun relinkPresetThumbs(
        context: Context,
        byRelPath: Map<String, IndexedFile>,
        byName: Map<String, List<IndexedFile>>,
        byStem: Map<String, List<IndexedFile>>
    ): Int {
        if (PresetManager.presets.isEmpty()) {
            PresetManager.loadPresets(context)
        }
        var count = 0
        for (preset in PresetManager.presets) {
            val current = preset.thumbnailUri
            if (current != null && canOpenUri(context, current)) {
                continue
            }
            val matched = (current?.let { resolveBrokenUri(context, it, byRelPath, byName) })
                ?: findThumbByLabelOrId(preset.id, preset.name, byStem)
            if (matched != null) {
                preset.thumbnailUri = matched
                count++
            }
        }
        if (count > 0) {
            PresetManager.savePresets(context)
        }
        return count
    }

    private fun resolveBrokenUri(
        context: Context,
        brokenUri: Uri,
        byRelPath: Map<String, IndexedFile>,
        byName: Map<String, List<IndexedFile>>
    ): Uri? {
        val (hintRel, hintName) = extractPathHints(brokenUri)
        findBestMatch(hintRel, hintName, byRelPath, byName)?.let { return it.uri }
        return resolveMediaStoreIdUri(context, brokenUri)
    }

    private fun findThumbByLabelOrId(
        id: String,
        label: String,
        byStem: Map<String, List<IndexedFile>>
    ): Uri? {
        val idKey = normalizeStem(id)
        if (idKey.length >= 4) {
            byStem[idKey]?.firstOrNull()?.let { return it.uri }
        }
        val labelKey = normalizeStem(label)
        if (labelKey.length >= 2) {
            val exact = byStem[labelKey]
            if (exact != null && exact.size == 1) {
                return exact[0].uri
            }
        }
        return null
    }

    private fun findBestMatch(
        hintRel: String,
        hintName: String,
        byRelPath: Map<String, IndexedFile>,
        byName: Map<String, List<IndexedFile>>
    ): IndexedFile? {
        if (hintRel.isNotEmpty()) {
            byRelPath[hintRel]?.let { return it }
        }
        if (hintName.isEmpty()) {
            return null
        }
        val candidates = byName[hintName] ?: return null
        if (candidates.size == 1) {
            return candidates[0]
        }
        if (hintRel.isNotEmpty()) {
            val suffixMatch = candidates.firstOrNull {
                it.relPathLower.endsWith(hintRel) || hintRel.endsWith(it.relPathLower)
            }
            if (suffixMatch != null) {
                return suffixMatch
            }
        }
        return candidates.firstOrNull()
    }

    private fun extractPathHints(uri: Uri): Pair<String, String> {
        val decoded = Uri.decode(uri.toString())
        val afterColon = decoded.substringAfterLast(':', "")
        val candidatePath = when {
            afterColon.isNotEmpty() && !afterColon.startsWith("//") -> afterColon
            !uri.path.isNullOrBlank() -> Uri.decode(uri.path)
            else -> ""
        }
        val normalized = normalizeRelPath(candidatePath)
        val fileName = normalized.substringAfterLast('/', normalized)
        val validName = if (fileName.contains('.')) fileName else ""
        return normalized to validName
    }

    private fun resolveMediaStoreIdUri(context: Context, uri: Uri): Uri? {
        val decoded = Uri.decode(uri.toString())
        val idMatch = Regex("""(?:msf|image):(\d+)$""").find(decoded)
            ?: Regex("""/images/media/(\d+)$""").find(decoded)
            ?: return null
        val id = idMatch.groupValues[1].toLongOrNull() ?: return null
        val candidate = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
        return if (canOpenUri(context, candidate)) candidate else null
    }

    private fun canOpenUri(context: Context, uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "http" || scheme == "https") {
            return true
        }
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { true } ?: false
        }.getOrDefault(false)
    }

    private fun normalizeRelPath(raw: String): String {
        return raw.replace('\\', '/')
            .trim()
            .trimStart('/')
            .replace(Regex("/+"), "/")
            .lowercase()
    }

    private fun normalizeStem(fileNameOrLabel: String): String {
        val base = fileNameOrLabel.substringBeforeLast('.')
        return INVALID_STEM_CHARS.replace(base.trim().lowercase(), "")
    }

    private fun isSupportedMediaName(name: String): Boolean {
        val ext = MusicDrivePolicy.extensionOf(name)
        return ext in MEDIA_EXTENSIONS
    }

    private fun emptyReport(): ImageRelinkReport = ImageRelinkReport(
        totalChecked = DataManager.allImages.size,
        alreadyValid = 0,
        relinked = 0,
        croppedCleared = 0,
        stillBroken = DataManager.allImages.size,
        relinkedCardThumbs = 0,
        relinkedPresetThumbs = 0,
        scannedFiles = 0,
        rescuedTags = 0
    )
}
