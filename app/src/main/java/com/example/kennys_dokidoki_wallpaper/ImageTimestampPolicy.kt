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
 *   "GEN_20261020_143012_abc_0001.png" -> "20261020_143012_GEN_abc_0001.png"
 *   "illust.png" (2026-10-20 14:30:12) -> "20261020_143012_illust.png"
 */
object ImageTimestampPolicy {

    private val LEADING_STAMP_REGEX = Regex("""^\d{8}_\d{6}""")
    private val COMPACT_DATETIME_REGEX = Regex("""(?<!\d)(20\d{2})(\d{2})(\d{2})[_-](\d{2})(\d{2})(\d{2})(?!\d)""")
    private val ISO_DATE_REGEX = Regex("""(?<!\d)(20\d{2})-(\d{2})-(\d{2})(?!\d)""")
    private val PREFIX_BEFORE_STAMP_REGEX = Regex("""^(GEN|THUMB|IMG|Screenshot)[_-](20\d{2}\d{2}\d{2}[_-]\d{6}(?:_\d{3})?)[_-](.+)$""", RegexOption.IGNORE_CASE)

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

    fun resolveCreatedAtMs(context: Context, uri: Uri, cachedMs: Long = 0L): Long {
        if (cachedMs > 0L) {
            return cachedMs
        }
        extractTimestampMs(uri.toString())?.let { return it }

        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "file") {
            val file = uri.path?.let(::File)
            val mod = file?.lastModified() ?: 0L
            if (mod > 0L) {
                return mod
            }
        }
        if (scheme == "content") {
            queryMediaStoreTimestamp(context, uri)?.let { return it }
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

    fun ensureTimestampPrefix(fileName: String, createdAtMs: Long): String {
        val trimmed = fileName.trim()
        if (LEADING_STAMP_REGEX.containsMatchIn(trimmed)) {
            return trimmed
        }
        PREFIX_BEFORE_STAMP_REGEX.find(trimmed)?.let { m ->
            val tag = m.groupValues[1].uppercase(Locale.US)
            val stamp = m.groupValues[2].replace('-', '_')
            val rest = m.groupValues[3]
            return "${stamp}_${tag}_$rest"
        }
        return "${formatPrefix(createdAtMs)}_$trimmed"
    }

    private fun queryMediaStoreTimestamp(context: Context, uri: Uri): Long? {
        return runCatching {
            val cols = arrayOf(MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED)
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
                val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                if (modIdx >= 0) {
                    val modSec = cursor.getLong(modIdx)
                    if (modSec > 0L) {
                        return@use modSec * 1000L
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
