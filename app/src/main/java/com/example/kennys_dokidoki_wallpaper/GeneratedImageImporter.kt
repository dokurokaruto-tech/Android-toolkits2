package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Downloads an agent-hosted image before registering it in the local wallpaper library. */
object GeneratedImageImporter {
    suspend fun download(context: Context, remoteUri: Uri, date: String): Uri? = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val rootUri = prefs.getString("gen_save_folder_uri", null)?.let(Uri::parse)
        val root = rootUri?.let { DocumentFile.fromTreeUri(context, it)?.takeIf { doc -> doc.exists() && doc.isDirectory } }
        val safeDate = date.takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) } ?: "downloaded"
        val rawName = remoteUri.lastPathSegment?.substringAfterLast('/')
            ?.takeIf { it.matches(Regex("[A-Za-z0-9._-]+")) }
            ?: "${ImageTimestampPolicy.formatPrefix(System.currentTimeMillis())}_GEN.png"
        val createdMs = ImageTimestampPolicy.extractTimestampMs(rawName)
            ?: ImageTimestampPolicy.extractTimestampMs(safeDate)
            ?: System.currentTimeMillis()
        val originalName = ImageTimestampPolicy.ensureTimestampPrefix(rawName, createdMs)

        // 手動 SAF フォルダが未設定なら、アプリ共通の Storage Location (MyDigitalRecord/visual/images) へ保存する
        if (root == null) {
            return@withContext saveToPersistentVisualDir(remoteUri, context, safeDate, originalName, rawName)
        }

        val dateFolder = root.findFile(safeDate)?.takeIf { it.isDirectory } ?: root.createDirectory(safeDate)
            ?: return@withContext null

        // Re-importing the same PC image reuses the device file rather than creating "(1)" copies.
        dateFolder.findFile(originalName)?.takeIf { it.isFile }?.let { return@withContext it.uri }
        if (rawName != originalName) {
            dateFolder.findFile(rawName)?.takeIf { it.isFile }?.let { return@withContext it.uri }
        }
        val extension = originalName.substringAfterLast('.', "png").lowercase()
        val mime = when (extension) {
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            else -> "image/png"
        }
        val file = dateFolder.createFile(mime, originalName) ?: return@withContext null
        try {
            val cached = OriginalImageMemoryCache.getFile(remoteUri)
            val output = context.contentResolver.openOutputStream(file.uri)
                ?: throw IOException("device save folder is not writable")
            output.use { destination -> cached.inputStream().use { source -> source.copyTo(destination) } }
            file.uri
        } catch (_: Exception) {
            file.delete()
            null
        }
    }

    private suspend fun saveToPersistentVisualDir(
        remoteUri: Uri,
        context: Context,
        safeDate: String,
        originalName: String,
        rawName: String
    ): Uri? {
        val dateDir = File(PersistentStorageResolver.visualImagesDir(context), safeDate).apply { mkdirs() }
        val existing = File(dateDir, originalName)
        if (existing.isFile && existing.length() > 0L) {
            return Uri.fromFile(existing)
        }
        if (rawName != originalName) {
            val legacy = File(dateDir, rawName)
            if (legacy.isFile && legacy.length() > 0L) {
                return Uri.fromFile(legacy)
            }
        }
        return runCatching {
            val cached = OriginalImageMemoryCache.getFile(remoteUri)
            cached.copyTo(existing, overwrite = true)
            Uri.fromFile(existing)
        }.getOrNull()
    }
}
