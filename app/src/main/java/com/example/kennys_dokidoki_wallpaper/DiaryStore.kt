package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.Calendar
import java.util.Locale
import java.util.UUID

/**
 * 日記の保管庫。1日1ファイルの JSON と、貼り付けた画像の実体を持つ。
 *
 *   files/diary/2026-09-30.json
 *   files/diary/images/<uuid>.img
 */
object DiaryStore {

    private const val DIR_NAME = "diary"
    private const val IMAGES_DIR_NAME = "images"
    private const val FILE_SUFFIX = ".json"
    private const val IMAGE_SUFFIX = ".img"
    private const val META_PREFS = "diary_sync_meta_prefs"
    private const val KEY_LOCAL_MODIFIED_MS = "local_diary_modified_ms"
    private val DATE_KEY_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")

    /** 「2026-09-30」形式。ファイル名にも一覧の並びにもそのまま使える */
    fun dateKey(year: Int, month: Int, day: Int): String =
        String.format(Locale.US, "%04d-%02d-%02d", year, month, day)

    fun todayKey(): String {
        val now = Calendar.getInstance()
        return dateKey(now.get(Calendar.YEAR), now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH))
    }

    /** 「2026年9月30日」形式。画面の見出し用 */
    fun displayDate(dateKey: String): String {
        val parts = dateKey.split("-")
        if (parts.size != 3) {
            return dateKey
        }
        val year = parts[0].toIntOrNull() ?: return dateKey
        val month = parts[1].toIntOrNull() ?: return dateKey
        val day = parts[2].toIntOrNull() ?: return dateKey
        return "${year}年${month}月${day}日"
    }

    fun load(context: Context, dateKey: String): DiaryEntry =
        DiaryJson.decode(dateKey, AtomicFiles.readUtf8(entryFile(context, dateKey)))

    fun save(context: Context, entry: DiaryEntry) {
        val file = entryFile(context, entry.date)
        recordLocalModified(context, System.currentTimeMillis())
        if (entry.isEmpty()) {
            file.delete()
            DriveBackupSync.scheduleRealtimeSync(context)
            return
        }
        AtomicFiles.writeUtf8(file, DiaryJson.encode(entry))
        DriveBackupSync.scheduleRealtimeSync(context)
    }

    fun hasEntry(context: Context, dateKey: String): Boolean = entryFile(context, dateKey).isFile

    /** 記録のある日付。新しい順 */
    fun savedDates(context: Context): List<String> =
        dir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(FILE_SUFFIX) }
            ?.map { it.name.removeSuffix(FILE_SUFFIX) }
            ?.sortedDescending()
            .orEmpty()

    /** 選んだ画像をアプリ内へ複製する。元の画像が消えても日記は崩れない */
    fun importImage(context: Context, source: InputStream): String? {
        val fileName = UUID.randomUUID().toString() + IMAGE_SUFFIX
        val target = File(imagesDir(context), fileName)
        return try {
            target.parentFile?.mkdirs()
            target.outputStream().use { output -> source.copyTo(output) }
            recordLocalModified(context, System.currentTimeMillis())
            DriveBackupSync.scheduleRealtimeSync(context)
            fileName
        } catch (_: Exception) {
            target.delete()
            null
        }
    }

    fun imageFile(context: Context, fileName: String): File = File(imagesDir(context), fileName)

    /** バックアップが使う生データ。中身の解釈はせず、ファイルとして出し入れする */
    fun readRaw(context: Context, dateKey: String): String? =
        AtomicFiles.readUtf8(entryFile(context, dateKey))

    fun writeRaw(context: Context, dateKey: String, json: String) {
        AtomicFiles.writeUtf8(entryFile(context, dateKey), json)
    }

    fun entryModifiedMs(context: Context, dateKey: String): Long =
        entryFile(context, dateKey).let { if (it.isFile) it.lastModified() else 0L }

    /** 端末内の日記データ全体の最新更新時刻(ms)を返す */
    fun lastModifiedMs(context: Context): Long {
        val prefs = context.applicationContext.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
        val recorded = prefs.getLong(KEY_LOCAL_MODIFIED_MS, 0L)
        val fileMax = dir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(FILE_SUFFIX) }
            ?.maxOfOrNull { it.lastModified() }
            ?: 0L
        return maxOf(recorded, fileMax)
    }

    /** 差分比較用の正規化済みJSON文字列（日付昇順）を返す */
    fun exportCanonicalMapJson(context: Context): String {
        val sorted = savedDates(context).sorted()
        val root = org.json.JSONObject()
        for (date in sorted) {
            val raw = readRaw(context, date)
            if (!raw.isNullOrBlank()) {
                root.put(date, raw)
            }
        }
        return root.toString()
    }

    /**
     * Google Drive 上の diary_latest.json で端末の日記を最新化する。
     * リアルタイム再アップロードは発火せず、更新時刻を remoteModifiedMs に揃える。
     */
    fun replaceAllFromDriveJson(context: Context, jsonText: String, remoteModifiedMs: Long): Int {
        val root = org.json.JSONObject(jsonText)
        val parsed = LinkedHashMap<String, String>()
        root.keys().forEach { dateKey ->
            if (!DATE_KEY_REGEX.matches(dateKey)) {
                return@forEach
            }
            val value = root.opt(dateKey)
            val rawEntry = when (value) {
                is String -> value.trim()
                is org.json.JSONObject -> value.toString()
                else -> ""
            }
            if (rawEntry.isNotEmpty()) {
                parsed[dateKey] = rawEntry
            }
        }
        if (parsed.isEmpty()) {
            return 0
        }

        val existingDates = savedDates(context).toSet()
        for (oldDate in existingDates) {
            if (!parsed.containsKey(oldDate)) {
                entryFile(context, oldDate).delete()
            }
        }
        for ((dateKey, raw) in parsed) {
            val file = entryFile(context, dateKey)
            AtomicFiles.writeUtf8(file, raw)
            if (remoteModifiedMs > 0L) {
                file.setLastModified(remoteModifiedMs)
            }
        }
        recordLocalModified(context, remoteModifiedMs.coerceAtLeast(1L))
        return parsed.size
    }

    private fun recordLocalModified(context: Context, timestampMs: Long) {
        context.applicationContext
            .getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LOCAL_MODIFIED_MS, timestampMs)
            .apply()
    }

    fun hasImage(context: Context, fileName: String): Boolean = imageFile(context, fileName).isFile

    /** 日付と本文の文字数。カレンダーの緑の濃さに使う */
    fun textLengths(context: Context): Map<String, Int> =
        savedDates(context).associateWith { load(context, it).text.length }

    /** どの日記からも参照されなくなった画像を片付ける */
    fun purgeUnusedImages(context: Context) {
        val used = savedDates(context)
            .flatMap { load(context, it).photos }
            .map { it.fileName }
            .toSet()
        imagesDir(context).listFiles()?.forEach { file ->
            if (file.name !in used) {
                file.delete()
            }
        }
    }

    private fun dir(context: Context): File = File(context.filesDir, DIR_NAME)

    private fun imagesDir(context: Context): File = File(dir(context), IMAGES_DIR_NAME)

    private fun entryFile(context: Context, dateKey: String): File =
        File(dir(context), dateKey + FILE_SUFFIX)
}
