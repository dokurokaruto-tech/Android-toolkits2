package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 画像の作成日時推定・作成日時先頭ファイル名の正規化を担う共通ポリシー。
 *
 * 例:
 *   "ff69edba0707db20_20260216-081731-task--7.png" -> "20260216_081731-task--7.png"
 *   "GEN_20261020_143012_abc_0001.png"             -> "20261020_143012_GEN_abc_0001.png"
 *   "1776439661581-uuid.png"                       -> "20260417_230741_uuid.png"
 *   名前にもデータにも作成日時がないファイル       -> null (スキップ)
 */
object ImageTimestampPolicy {

    private val WRAPPER_TS_HASH_REGEX = Regex("""^(?:20\d{6}_\d{6}_)?[0-9a-f]{16}_(.+)$""", RegexOption.IGNORE_CASE)
    private val LEADING_STAMP_REGEX = Regex("""^(20\d{2})(\d{2})(\d{2})[_-](\d{2})(\d{2})(\d{2})(.*)$""")
    private val COMPACT_DATETIME_REGEX = Regex("""(?<!\d)(20\d{2})(\d{2})(\d{2})[_-](\d{2})(\d{2})(\d{2})(?!\d)""")
    private val ISO_DATE_REGEX = Regex("""(?<!\d)(20\d{2})-(\d{2})-(\d{2})(?!\d)""")
    private val PREFIX_BEFORE_STAMP_REGEX = Regex(
        """^(GEN|THUMB|IMG|Screenshot)[_-](20\d{6})[_-](\d{6}(?:_\d{3})?)[_-](.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val EPOCH_MS_REGEX = Regex("""^(1[5-9]\d{11})(?:[_-](.+))?$""")

    fun extractTimestampMs(uriOrName: String): Long? {
        val decoded = Uri.decode(uriOrName)
        COMPACT_DATETIME_REGEX.find(decoded)?.let { m ->
            return buildEpochMs(
                year = m.groupValues[1].toInt(),
                month = m.groupValues[2].toInt(),
                day = m.groupValues[3].toInt(),
                hour = m.groupValues[4].toInt(),
                minute = m.groupValues[5].toInt(),
                second = m.groupValues[6].toInt()
            )
        }
        val base = decoded.substringAfterLast('/').substringAfterLast(':').substringBeforeLast('.')
        EPOCH_MS_REGEX.find(base)?.let { m ->
            return m.groupValues[1].toLongOrNull()
        }
        ISO_DATE_REGEX.find(decoded)?.let { m ->
            return buildEpochMs(
                year = m.groupValues[1].toInt(),
                month = m.groupValues[2].toInt(),
                day = m.groupValues[3].toInt(),
                hour = 12,
                minute = 0,
                second = 0
            )
        }
        return null
    }

    fun queryDisplayName(context: Context, uri: Uri): String? {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "file") {
            return uri.path?.let(::File)?.name
        }
        if (scheme != "content") {
            return null
        }
        return runCatching {
            val cols = arrayOf(android.provider.OpenableColumns.DISPLAY_NAME)
            context.contentResolver.query(uri, cols, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) {
                    return@use null
                }
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx)?.trim()?.takeIf(String::isNotEmpty) else null
            }
        }.getOrNull() ?: runCatching { DocumentFile.fromSingleUri(context, uri)?.name }.getOrNull()
    }

    /**
     * ファイル名（MediaStore DISPLAY_NAME 含む）または撮影日時 (DATE_TAKEN) から
     * 信頼できる作成日時のみを取得する。作成日時が存在しない場合は null を返す。
     */
    fun findReliableCreatedAtMs(context: Context, uri: Uri, cachedMs: Long = 0L): Long? {
        if (cachedMs > 0L) {
            return cachedMs
        }
        extractTimestampMs(uri.toString())?.let { return it }

        val displayName = queryDisplayName(context, uri)
        if (!displayName.isNullOrBlank()) {
            extractTimestampMs(displayName)?.let { return it }
        }

        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "content") {
            queryMediaStoreDateTaken(context, uri)?.let { return it }
        }
        return null
    }

    fun resolveCreatedAtMs(context: Context, uri: Uri, cachedMs: Long = 0L): Long {
        findReliableCreatedAtMs(context, uri, cachedMs)?.let { return it }
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "file") {
            val mod = uri.path?.let(::File)?.lastModified() ?: 0L
            if (mod > 0L) {
                return mod
            }
        }
        if (scheme == "content") {
            val docMod = runCatching { DocumentFile.fromSingleUri(context, uri)?.lastModified() ?: 0L }.getOrDefault(0L)
            if (docMod > 0L) {
                return docMod
            }
        }
        return System.currentTimeMillis()
    }

    fun formatPrefix(epochMs: Long): String {
        val safe = if (epochMs > 0L) epochMs else System.currentTimeMillis()
        return SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(safe))
    }

    fun formatDisplayDate(epochMs: Long): String =
        SimpleDateFormat("yyyy/MM/dd", Locale.getDefault()).format(Date(epochMs))

    fun startOfDayMs(year: Int, monthZeroBased: Int, day: Int): Long {
        val cal = Calendar.getInstance()
        cal.set(year, monthZeroBased, day, 0, 0, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    fun endOfDayMs(year: Int, monthZeroBased: Int, day: Int): Long {
        val cal = Calendar.getInstance()
        cal.set(year, monthZeroBased, day, 23, 59, 59)
        cal.set(Calendar.MILLISECOND, 999)
        return cal.timeInMillis
    }

    /**
     * 日付ダブりや先頭16桁ハッシュを除去し、作成日時先頭のクリーンなファイル名を返す。
     * 作成日時が名前にも [reliableCreatedAtMs] にもない場合は null を返す（スキップ対象）。
     */
    fun toCleanTimestampName(fileName: String, reliableCreatedAtMs: Long?): String? {
        var core = fileName.trim()
        WRAPPER_TS_HASH_REGEX.matchEntire(core)?.let { core = it.groupValues[1] }

        // 1. 先頭が YYYYMMDD[-_]HHmmss の形式なら区切りを '_' に統一するだけ（二重付与しない）
        LEADING_STAMP_REGEX.matchEntire(core)?.let { m ->
            val ymd = "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}"
            val hms = "${m.groupValues[4]}${m.groupValues[5]}${m.groupValues[6]}"
            val rest = m.groupValues[7]
            return "${ymd}_${hms}$rest"
        }

        // 2. GEN_YYYYMMDD_HHmmss_... 等は日時を先頭へ移動
        PREFIX_BEFORE_STAMP_REGEX.matchEntire(core)?.let { m ->
            val tag = m.groupValues[1].uppercase(Locale.US)
            val ymd = m.groupValues[2]
            val hms = m.groupValues[3]
            val rest = m.groupValues[4]
            return "${ymd}_${hms}_${tag}_$rest"
        }

        // 3. 13桁エポックミリ秒で始まるファイル名
        val dot = core.lastIndexOf('.')
        val stem = if (dot > 0) core.substring(0, dot) else core
        val ext = if (dot > 0) core.substring(dot) else ""
        EPOCH_MS_REGEX.matchEntire(stem)?.let { m ->
            val ms = m.groupValues[1].toLongOrNull()
            if (ms != null) {
                val rest = m.groupValues[2]
                val prefix = formatPrefix(ms)
                return if (rest.isNotEmpty()) "${prefix}_$rest$ext" else "$prefix$ext"
            }
        }

        // 4. ファイル名に日時がなければ、信頼できる作成日時がある場合のみ先頭に付与
        if (reliableCreatedAtMs != null && reliableCreatedAtMs > 0L) {
            return "${formatPrefix(reliableCreatedAtMs)}_$core"
        }
        return null
    }

    fun ensureTimestampPrefix(fileName: String, createdAtMs: Long): String =
        toCleanTimestampName(fileName, createdAtMs) ?: "${formatPrefix(createdAtMs)}_${fileName.trim()}"

    private fun queryMediaStoreDateTaken(context: Context, uri: Uri): Long? {
        return runCatching {
            val cols = arrayOf(MediaStore.MediaColumns.DATE_TAKEN)
            context.contentResolver.query(uri, cols, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) {
                    return@use null
                }
                val takenIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
                if (takenIdx >= 0) {
                    val taken = cursor.getLong(takenIdx)
                    if (taken > 0L) {
                        return@use taken
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun buildEpochMs(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int
    ): Long? {
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
            return null
        }
        val cal = Calendar.getInstance()
        cal.set(year, month - 1, day, hour, minute, second)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }
}
