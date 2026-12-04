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
    val scannedFiles: Int,
    val rescuedTags: Int
)

/**
 * 再インストール等で権限切れ・参照切れになった ImageEntry.uri を、
 * SAF 選択フォルダや MediaStore 内の実ファイルとファイル名・相対パスで照合して再紐づけする。
 */
internal object ImageRelinkManager {

    private val MEDIA_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif", "mp4", "webm", "mkv", "mov"
    )

    private class IndexedFile(
        val uri: Uri,
        val relPathLower: String,
        val nameLower: String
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
                    out.add(IndexedFile(uri, relPath, name.lowercase()))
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
            out.add(IndexedFile(child.uri, normalizeRelPath(rel), name.lowercase()))
        }
    }

    private fun applyRelink(context: Context, indexed: List<IndexedFile>): ImageRelinkReport {
        val byRelPath = HashMap<String, IndexedFile>(indexed.size)
        val byName = HashMap<String, MutableList<IndexedFile>>(indexed.size)
        for (item in indexed) {
            byRelPath.putIfAbsent(item.relPathLower, item)
            byName.getOrPut(item.nameLower) { mutableListOf() }.add(item)
        }

        var alreadyValid = 0
        var relinked = 0
        var croppedCleared = 0
        var stillBroken = 0
        var modified = false

        val snapshot = DataManager.allImages.toList()
        for (entry in snapshot) {
            val existingCropped = entry.croppedUri
            if (existingCropped != null && !canOpenUri(context, existingCropped)) {
                entry.croppedUri = null
                croppedCleared++
                modified = true
            }

            if (canOpenUri(context, entry.uri)) {
                alreadyValid++
                continue
            }

            val (hintRel, hintName) = extractPathHints(entry.uri)
            val matched = findBestMatch(hintRel, hintName, byRelPath, byName)
            if (matched != null) {
                entry.uri = matched.uri
                relinked++
                modified = true
                continue
            }

            // msf:12345 / image:12345 形式の SAF URI は MediaStore の同一 ID で開ける場合がある。
            val mediaFallback = resolveMediaStoreIdUri(context, entry.uri)
            if (mediaFallback != null) {
                entry.uri = mediaFallback
                relinked++
                modified = true
            } else {
                stillBroken++
            }
        }

        if (modified) {
            DataManager.saveData(context, createBackup = true)
        }
        val rescuedTags = TagManager.resurrectHiddenTags(context)

        return ImageRelinkReport(
            totalChecked = snapshot.size,
            alreadyValid = alreadyValid,
            relinked = relinked,
            croppedCleared = croppedCleared,
            stillBroken = stillBroken,
            scannedFiles = indexed.size,
            rescuedTags = rescuedTags
        )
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

    // SAF / file:// / content:// URI から元の相対パスとファイル名を取り出す。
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
        scannedFiles = 0,
        rescuedTags = 0
    )
}
