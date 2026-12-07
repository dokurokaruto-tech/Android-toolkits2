package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * アプリが扱う全画像を専用管理フォルダ (`MyDigitalRecord/visual/images`) 内へ
 * 一元管理するためのストレージ層。
 * 外部パス（Download 等）の参照だけを残すのではなく、取り込み時に管理フォルダへ複製し、
 * クラウド同期・端末移行・アンインストール耐性を保証する。
 */
internal object ManagedVisualStorage {

    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val DIR_VISUAL = "visual"
    private const val DIR_IMAGES = "images"
    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")

    /**
     * 本体ストレージおよび SD カード内の管理画像フォルダ (`MyDigitalRecord/visual/images`) を
     * 現在の優先保存先を先頭にしてすべて返す。
     */
    fun managedImageDirs(context: Context): List<File> {
        val app = context.applicationContext
        val primary = PersistentStorageResolver.visualImagesDir(app)
        val result = ArrayList<File>(2)
        val seen = HashSet<String>(2)
        fun addUnique(dir: File?) {
            if (dir == null) {
                return
            }
            val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            if (seen.add(canon)) {
                result.add(dir)
            }
        }
        addUnique(primary)
        val internal = File(File(PersistentStorageResolver.internalBaseDir(), DIR_VISUAL), DIR_IMAGES)
        addUnique(internal)
        val sdBase = PersistentStorageResolver.sdCardBaseDir(app)
        if (sdBase != null) {
            addUnique(File(File(sdBase, DIR_VISUAL), DIR_IMAGES))
        }
        return result
    }

    /** 指定 URI が本体または SD の管理フォルダ (`MyDigitalRecord/visual/images`) 内の実ファイルか判定する */
    fun isManagedUri(context: Context, uri: Uri): Boolean {
        if (!uri.scheme.equals("file", ignoreCase = true)) {
            return false
        }
        val rawPath = uri.path ?: return false
        val file = File(rawPath)
        if (!file.isFile || file.length() <= 0L) {
            return false
        }
        val fileCanon = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        for (dir in managedImageDirs(context)) {
            val dirCanon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            if (fileCanon == dirCanon || fileCanon.startsWith(dirCanon + File.separator)) {
                return true
            }
        }
        return false
    }

    /**
     * 管理フォルダ（本体・SD）内の実画像ファイルを走査し、既存のタグ・説明・AIチャット紐付けを
     * 引き継ぎながら全画像リストを再構築する。管理フォルダ外の孤立エントリは除外する。
     */
    fun reconcileEntries(
        existing: List<ImageEntry>,
        dirs: List<File>
    ): List<ImageEntry> {
        val byUri = HashMap<String, ImageEntry>(existing.size)
        val byName = HashMap<String, ImageEntry>(existing.size)
        val byCanon = HashMap<String, ImageEntry>(existing.size)
        for (entry in existing) {
            byUri[entry.uri.toString()] = entry
            val name = extractFileName(entry.uri)
            if (name.isNotEmpty()) {
                byName.putIfAbsent(name.lowercase(), entry)
                VisualCloudDiffSync.canonicalImageMatchKey(name)?.let { key ->
                    byCanon.putIfAbsent(key, entry)
                }
            }
        }

        val result = ArrayList<ImageEntry>()
        val seenNames = HashSet<String>()
        val seenCanonKeys = HashSet<String>()

        for (dir in dirs) {
            if (!dir.isDirectory) {
                continue
            }
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (!file.isFile || file.length() <= 0L || file.name.startsWith(".")) {
                    continue
                }
                val ext = file.extension.lowercase()
                if (ext !in IMAGE_EXTENSIONS) {
                    continue
                }
                val nameLower = file.name.lowercase()
                val canonKey = VisualCloudDiffSync.canonicalImageMatchKey(file.name)
                if (nameLower in seenNames || (canonKey != null && canonKey in seenCanonKeys)) {
                    continue
                }
                seenNames.add(nameLower)
                if (canonKey != null) {
                    seenCanonKeys.add(canonKey)
                }

                val fileUri = Uri.fromFile(file)
                val matched = byUri[fileUri.toString()]
                    ?: byName[nameLower]
                    ?: canonKey?.let { byCanon[it] }
                if (matched != null) {
                    matched.uri = fileUri
                    if (matched.createdAtMs <= 0L) {
                        matched.createdAtMs = ImageTimestampPolicy.extractTimestampMs(file.name)
                            ?: file.lastModified()
                    }
                    result.add(matched)
                } else {
                    val createdMs = ImageTimestampPolicy.extractTimestampMs(file.name)
                        ?: file.lastModified()
                    result.add(ImageEntry(uri = fileUri, createdAtMs = createdMs))
                }
            }
        }
        result.sortByDescending { it.createdAtMs }
        return result
    }

    private fun extractFileName(uri: Uri): String {
        val decoded = Uri.decode(uri.toString()).replace('\\', '/')
        return decoded.substringAfterLast('/').substringAfterLast(':')
    }

    /**
     * 任意の外部 URI（content:// や Download 配下の file://）を管理フォルダ
     * (`MyDigitalRecord/visual/images`) へ原子的コピーし、管理済み file:// URI を返す。
     * すでに管理フォルダ内にある場合はそのまま返す。
     */
    fun copyIntoManagedDir(
        context: Context,
        sourceUri: Uri,
        preferredName: String? = null
    ): Uri? {
        val app = context.applicationContext
        if (isManagedUri(app, sourceUri)) {
            return sourceUri
        }
        val destDir = PersistentStorageResolver.visualImagesDir(app).apply { mkdirs() }
        val fileName = resolveTargetFileName(app, sourceUri, preferredName)
        val destFile = File(destDir, fileName)
        if (destFile.isFile && destFile.length() > 0L) {
            return Uri.fromFile(destFile)
        }
        val tmpFile = File(destDir, ".$fileName.tmp")
        val copied = runCatching {
            val input = openInputStream(app, sourceUri) ?: return@runCatching false
            input.use { src ->
                FileOutputStream(tmpFile).use { out ->
                    val buf = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = src.read(buf)
                        if (read <= 0) {
                            break
                        }
                        out.write(buf, 0, read)
                    }
                    out.flush()
                }
            }
            if (!tmpFile.isFile || tmpFile.length() <= 0L) {
                tmpFile.delete()
                return@runCatching false
            }
            if (destFile.exists()) {
                destFile.delete()
            }
            tmpFile.renameTo(destFile)
        }.getOrDefault(false)

        if (!copied) {
            runCatching { tmpFile.delete() }
            return null
        }
        return Uri.fromFile(destFile)
    }

    private fun openInputStream(app: Context, uri: Uri) =
        if (uri.scheme.equals("file", ignoreCase = true)) {
            uri.path?.let { File(it) }?.takeIf { it.isFile }?.let { FileInputStream(it) }
        } else {
            app.contentResolver.openInputStream(uri)
        }

    private fun resolveTargetFileName(
        app: Context,
        uri: Uri,
        preferredName: String?
    ): String {
        val raw = preferredName?.takeIf { it.isNotBlank() }
            ?: ImageTimestampPolicy.queryDisplayName(app, uri)?.takeIf { it.isNotBlank() }
            ?: Uri.decode(uri.toString()).replace('\\', '/')
                .substringAfterLast('/').substringAfterLast(':')
        val sanitized = raw
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .trim()
        if (sanitized.isNotEmpty() && sanitized.contains('.')) {
            return sanitized
        }
        val ext = guessExtension(app, uri)
        val base = sanitized.ifEmpty { "IMG_${System.currentTimeMillis()}" }
        return "$base.$ext"
    }

    private fun guessExtension(app: Context, uri: Uri): String {
        val mime = runCatching { app.contentResolver.getType(uri) }.getOrNull().orEmpty().lowercase()
        return when {
            mime.contains("png") -> "png"
            mime.contains("webp") -> "webp"
            else -> "jpg"
        }
    }
}
