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

    /** 指定 URI が現在の管理フォルダ (`MyDigitalRecord/visual/images`) 内の実ファイルか判定する */
    fun isManagedUri(context: Context, uri: Uri): Boolean {
        if (!uri.scheme.equals("file", ignoreCase = true)) {
            return false
        }
        val rawPath = uri.path ?: return false
        val file = File(rawPath)
        if (!file.isFile || file.length() <= 0L) {
            return false
        }
        val managedDir = PersistentStorageResolver.visualImagesDir(context)
        val fileCanon = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val dirCanon = runCatching { managedDir.canonicalPath }.getOrDefault(managedDir.absolutePath)
        return fileCanon == dirCanon || fileCanon.startsWith(dirCanon + File.separator)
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
