package com.example.kennys_dokidoki_wallpaper

import java.io.File
import java.io.FileOutputStream

/**
 * SharedPreferences の巨大XML書き込みに頼らず、アプリ専用ファイルへ原子的に保存するためのヘルパー。
 */
object AtomicFiles {
    private const val TMP_SUFFIX = ".tmp"

    fun writeUtf8(file: File, content: String) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }

        // Write UTF-8 bytes in one call to avoid small-chunk FUSE syscall stalls on Android.
        val bytes = content.toByteArray(Charsets.UTF_8)
        val tmp = File(parent, "${file.name}.${System.nanoTime()}$TMP_SUFFIX")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
        }

        // Prefer atomic rename-over-target; only delete first as fallback on filesystems that reject overwrite.
        if (tmp.renameTo(file)) {
            return
        }
        if (file.exists()) {
            file.delete()
        }
        if (tmp.renameTo(file)) {
            return
        }
        FileOutputStream(file).use { out ->
            out.write(bytes)
        }
        tmp.delete()
    }

    fun readUtf8(file: File): String? {
        if (!file.exists() || !file.isFile) return null
        return try {
            file.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}
