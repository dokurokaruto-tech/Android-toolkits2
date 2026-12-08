package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

internal data class TrackTagChange(
    val trackId: String,
    val title: String,
    val oldTags: List<String>,
    val newTags: List<String>,
    val oldFavorite: Boolean,
    val newFavorite: Boolean,
    val oldArtist: String = "",
    val newArtist: String = "",
    val oldAlbum: String = "",
    val newAlbum: String = "",
    val oldLoopEnabled: Boolean = false,
    val newLoopEnabled: Boolean = false,
    val oldLoopStartMs: Long = 0L,
    val newLoopStartMs: Long = 0L,
    val oldLoopEndMs: Long = 0L,
    val newLoopEndMs: Long = 0L,
    val oldLeadingSilenceMs: Long = MusicLeadingSilencePolicy.UNANALYZED_MS,
    val newLeadingSilenceMs: Long = MusicLeadingSilencePolicy.UNANALYZED_MS
) {
    val tagsChanged: Boolean
        get() = oldTags.map { it.trim().lowercase(Locale.ROOT) }.toSet() !=
            newTags.map { it.trim().lowercase(Locale.ROOT) }.toSet()
    val artistChanged: Boolean get() = oldArtist != newArtist
    val albumChanged: Boolean get() = oldAlbum != newAlbum
    val loopChanged: Boolean
        get() = oldLoopEnabled != newLoopEnabled ||
            oldLoopStartMs != newLoopStartMs ||
            oldLoopEndMs != newLoopEndMs
    val leadingSilenceChanged: Boolean get() = oldLeadingSilenceMs != newLeadingSilenceMs
}

internal data class MusicTagSyncDiff(
    val remoteModifiedMs: Long,
    val addedFavoriteLists: List<String>,
    val removedFavoriteLists: List<String>,
    val addedPoolTags: List<String>,
    val removedPoolTags: List<String>,
    val trackTagChanges: List<TrackTagChange>,
    val orderChangedTags: List<String>,
    val remoteFavoriteListTags: List<String>,
    val remoteFavoriteTags: List<String>,
    val remoteTagPool: List<String>,
    val remoteTagTrackOrders: Map<String, List<String>>
) {
    val hasChanges: Boolean
        get() = addedFavoriteLists.isNotEmpty() ||
            removedFavoriteLists.isNotEmpty() ||
            addedPoolTags.isNotEmpty() ||
            removedPoolTags.isNotEmpty() ||
            trackTagChanges.isNotEmpty() ||
            orderChangedTags.isNotEmpty()

    fun buildSummaryText(): String {
        val sb = StringBuilder()
        if (addedFavoriteLists.isNotEmpty()) {
            sb.append("• Favorite List 追加: ")
                .append(addedFavoriteLists.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (removedFavoriteLists.isNotEmpty()) {
            sb.append("• Favorite List 削除: ")
                .append(removedFavoriteLists.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (addedPoolTags.isNotEmpty()) {
            sb.append("• タグ追加: ")
                .append(addedPoolTags.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (removedPoolTags.isNotEmpty()) {
            sb.append("• タグ削除: ")
                .append(removedPoolTags.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (orderChangedTags.isNotEmpty()) {
            sb.append("• 並び順変更: ")
                .append(orderChangedTags.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (trackTagChanges.isNotEmpty()) {
            sb.append("\n• 楽曲メタデータ / タグ変更 (${trackTagChanges.size} 曲):\n")
            val preview = trackTagChanges.take(15)
            for (ch in preview) {
                sb.append("  - ").append(ch.title).append("\n")
                if (ch.artistChanged) {
                    sb.append("    アーティスト: ").append(ch.oldArtist).append(" → ").append(ch.newArtist).append("\n")
                }
                if (ch.albumChanged) {
                    val oldAlb = ch.oldAlbum.ifEmpty { "(空)" }
                    val newAlb = ch.newAlbum.ifEmpty { "(空)" }
                    sb.append("    アルバム: ").append(oldAlb).append(" → ").append(newAlb).append("\n")
                }
                if (ch.tagsChanged) {
                    val oldStr = if (ch.oldTags.isEmpty()) "なし" else ch.oldTags.joinToString(", ") { "#$it" }
                    val newStr = if (ch.newTags.isEmpty()) "なし" else ch.newTags.joinToString(", ") { "#$it" }
                    sb.append("    タグ: ").append(oldStr).append(" → ").append(newStr).append("\n")
                }
                if (ch.oldFavorite != ch.newFavorite) {
                    sb.append(if (ch.newFavorite) "    ★お気に入り追加\n" else "    ★お気に入り解除\n")
                }
                if (ch.loopChanged) {
                    val oldLoop = formatLoopSummary(ch.oldLoopEnabled, ch.oldLoopStartMs, ch.oldLoopEndMs)
                    val newLoop = formatLoopSummary(ch.newLoopEnabled, ch.newLoopStartMs, ch.newLoopEndMs)
                    sb.append("    ループ: ").append(oldLoop).append(" → ").append(newLoop).append("\n")
                }
                if (ch.leadingSilenceChanged) {
                    val oldSkip = formatSilenceSummary(ch.oldLeadingSilenceMs)
                    val newSkip = formatSilenceSummary(ch.newLeadingSilenceMs)
                    sb.append("    冒頭無音スキップ: ").append(oldSkip).append(" → ").append(newSkip).append("\n")
                }
            }
            if (trackTagChanges.size > preview.size) {
                sb.append("  ...ほか ${trackTagChanges.size - preview.size} 曲\n")
            }
        }
        return sb.toString().trim()
    }

    private fun formatLoopSummary(enabled: Boolean, startMs: Long, endMs: Long): String {
        if (!enabled) {
            return "OFF"
        }
        return "${formatLoopMs(startMs)}〜${formatLoopMs(endMs)}"
    }

    private fun formatLoopMs(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val totalSec = safe / 1000L
        val min = totalSec / 60L
        val sec = totalSec % 60L
        val hundredths = (safe % 1000L) / 10L
        return String.format(Locale.US, "%d:%02d.%02d", min, sec, hundredths)
    }

    private fun formatSilenceSummary(ms: Long): String {
        if (ms < 0L) {
            return "未解析"
        }
        return MusicLeadingSilencePolicy.formatSkipSeconds(ms)
    }
}

/**
 * Google Drive 上の user data/music/music_library_latest.json / music_tags_pc.json から
 * タグ・Favorite List・お気に入り・並び順・ループ設定・冒頭無音スキップ時間を差分検出し、
 * ユーザーの Go サイン後に端末ライブラリへ安全に反映するサービス。
 * （localPath / artPath / thumbPath など端末固有パスは一切壊さない）
 */
internal object MusicTagCloudSync {

    private const val PREFS_NAME = "music_tag_cloud_sync_prefs"
    private const val KEY_LAST_APPLIED_PC_MS = "last_applied_pc_tags_ms_v2"
    private const val PC_SYNC_FILE = "music_tags_pc.json"
    private const val KEY_LOOP_ENABLED = "loopEnabled"
    private const val KEY_LOOP_START_MS = "loopStartMs"
    private const val KEY_LOOP_END_MS = "loopEndMs"
    private const val KEY_LEADING_SILENCE_MS = "leadingSilenceMs"

    private data class RemoteTrackTagEntry(
        val id: String,
        val driveFileId: String?,
        val title: String,
        val artist: String,
        val album: String,
        val tags: List<String>,
        val isFavorite: Boolean,
        val loopEnabled: Boolean? = null,
        val loopStartMs: Long? = null,
        val loopEndMs: Long? = null,
        val leadingSilenceMs: Long? = null
    )

    suspend fun fetchTagDiff(context: Context): Pair<MusicTagSyncDiff?, String?> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        MusicLibraryStore.ensureLoaded(app)
        val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (gasUrl.isBlank() || gasToken.isBlank()) {
            return@withContext null to "Drive Sync Settings (GAS) が未設定です。"
        }
        try {
            DriveSessionCache.withValidSession(app, gasUrl, gasToken) { session ->
                val diaryMediaFolderId = session.folderIds[VaultMediaCategory.DIARY]
                    ?: return@withValidSession null to "Drive の user data フォルダを特定できませんでした。"

                // PC (my hub) 専用の同期ファイル music_tags_pc.json を優先して参照する（スマホの自動バックアップで消えない）
                val pcInfo = GoogleDriveClient.findMusicLibraryLatestDirect(
                    session.accessToken,
                    diaryMediaFolderId,
                    fileName = PC_SYNC_FILE
                )
                val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val lastAppliedMs = prefs.getLong(KEY_LAST_APPLIED_PC_MS, 0L)

                val remoteInfo = if (pcInfo != null) {
                    if (pcInfo.modifiedTimeMs > 0L && pcInfo.modifiedTimeMs <= lastAppliedMs) {
                        return@withValidSession null to null
                    }
                    pcInfo
                } else {
                    GoogleDriveClient.findMusicLibraryLatestDirect(
                        session.accessToken,
                        diaryMediaFolderId,
                        fileName = "music_library_latest.json"
                    ) ?: return@withValidSession null to null
                }

                val jsonText = GoogleDriveClient.downloadFileTextDirect(session.accessToken, remoteInfo.fileId)
                val local = MusicLibraryStore.snapshot.value
                val diff = computeDiff(local, jsonText, remoteInfo.modifiedTimeMs)
                diff to null
            }
        } catch (exc: Exception) {
            null to "タグ同期の取得に失敗しました: ${exc.message}"
        }
    }

    suspend fun applyTagDiff(context: Context, diff: MusicTagSyncDiff): Int = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        MusicLibraryStore.ensureLoaded(app)
        val updated = applyDiff(MusicLibraryStore.snapshot.value, diff)
        MusicLibraryStore.applyTagSyncSnapshot(app, updated)
        if (diff.remoteModifiedMs > 0L) {
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_APPLIED_PC_MS, diff.remoteModifiedMs)
                .apply()
        }
        MusicPlayerController.syncLibrary(MusicLibraryStore.snapshot.value.tracks)
        diff.trackTagChanges.size +
            diff.addedFavoriteLists.size +
            diff.removedFavoriteLists.size +
            diff.addedPoolTags.size +
            diff.removedPoolTags.size
    }

    fun computeDiff(
        local: MusicLibrarySnapshot,
        remoteJsonText: String,
        remoteModifiedMs: Long
    ): MusicTagSyncDiff {
        val root = JSONObject(remoteJsonText)
        val remoteFavLists = parseTagList(root.optJSONArray("favoriteListTags"))
        val remoteFavTags = parseTagList(root.optJSONArray("favoriteTags"))
        val remotePool = parseTagList(root.optJSONArray("tagPool"))

        val remoteOrders = LinkedHashMap<String, List<String>>()
        val ordersObj = root.optJSONObject("tagTrackOrders")
        if (ordersObj != null) {
            val keys = ordersObj.keys()
            while (keys.hasNext()) {
                val k = keys.next().trim().lowercase(Locale.ROOT)
                val arr = ordersObj.optJSONArray(k) ?: continue
                val ids = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i).trim()
                    if (id.isNotEmpty()) ids.add(id)
                }
                if (k.isNotEmpty()) {
                    remoteOrders[k] = ids
                }
            }
        }

        val remoteEntries = ArrayList<RemoteTrackTagEntry>()
        val tracksArr = root.optJSONArray("tracks")
        if (tracksArr != null) {
            for (i in 0 until tracksArr.length()) {
                val o = tracksArr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                val fid = o.optString("driveFileId").takeIf { it.isNotEmpty() && it != "null" }
                val title = o.optString("title").trim()
                val artist = o.optString("artist").trim()
                val album = o.optString("album").trim()
                val tags = parseTagList(o.optJSONArray("tags"))
                val isFav = o.optBoolean("isFavorite", false)
                val loopEnabled = optNullableBoolean(o, KEY_LOOP_ENABLED)
                val loopStartMs = optNullableNonNegLong(o, KEY_LOOP_START_MS)
                val loopEndMs = optNullableNonNegLong(o, KEY_LOOP_END_MS)
                val leadingSilenceMs = optNullableLong(o, KEY_LEADING_SILENCE_MS)
                remoteEntries.add(
                    RemoteTrackTagEntry(
                        id = id,
                        driveFileId = fid,
                        title = title,
                        artist = artist,
                        album = album,
                        tags = tags,
                        isFavorite = isFav,
                        loopEnabled = loopEnabled,
                        loopStartMs = loopStartMs,
                        loopEndMs = loopEndMs,
                        leadingSilenceMs = leadingSilenceMs
                    )
                )
            }
        }

        val byDriveId = HashMap<String, RemoteTrackTagEntry>()
        val byId = HashMap<String, RemoteTrackTagEntry>()
        val byTitle = HashMap<String, RemoteTrackTagEntry>()
        for (e in remoteEntries) {
            if (!e.driveFileId.isNullOrBlank()) {
                byDriveId.putIfAbsent(e.driveFileId, e)
            }
            if (e.id.isNotEmpty()) {
                byId.putIfAbsent(e.id, e)
            }
            if (e.title.isNotEmpty()) {
                byTitle.putIfAbsent(e.title.lowercase(Locale.ROOT), e)
            }
        }

        val trackChanges = ArrayList<TrackTagChange>()
        for (t in local.tracks) {
            val matched = (!t.driveFileId.isNullOrBlank()).let { hasFid ->
                if (hasFid) byDriveId[t.driveFileId] else null
            } ?: byId[t.id] ?: byTitle[t.title.trim().lowercase(Locale.ROOT)] ?: continue

            val oldNorm = normalizeTagSet(t.tags)
            val newNorm = normalizeTagSet(matched.tags)
            val nextArtist = if (matched.artist.isNotEmpty()) matched.artist else t.artist
            val nextAlbum = if (matched.album.isNotEmpty()) matched.album else t.album
            val nextLoopEnabled = matched.loopEnabled ?: t.loopEnabled
            val nextLoopStartMs = matched.loopStartMs ?: t.loopStartMs
            val nextLoopEndMs = matched.loopEndMs ?: t.loopEndMs
            val nextLeadingSilenceMs = resolveNextSilenceMs(t.leadingSilenceMs, matched.leadingSilenceMs)

            val loopChanged = nextLoopEnabled != t.loopEnabled ||
                nextLoopStartMs != t.loopStartMs ||
                nextLoopEndMs != t.loopEndMs
            val silenceChanged = nextLeadingSilenceMs != t.leadingSilenceMs

            if (oldNorm != newNorm ||
                t.isFavorite != matched.isFavorite ||
                nextArtist != t.artist ||
                nextAlbum != t.album ||
                loopChanged ||
                silenceChanged
            ) {
                trackChanges.add(
                    TrackTagChange(
                        trackId = t.id,
                        title = t.title,
                        oldTags = t.tags,
                        newTags = matched.tags,
                        oldFavorite = t.isFavorite,
                        newFavorite = matched.isFavorite,
                        oldArtist = t.artist,
                        newArtist = nextArtist,
                        oldAlbum = t.album,
                        newAlbum = nextAlbum,
                        oldLoopEnabled = t.loopEnabled,
                        newLoopEnabled = nextLoopEnabled,
                        oldLoopStartMs = t.loopStartMs,
                        newLoopStartMs = nextLoopStartMs,
                        oldLoopEndMs = t.loopEndMs,
                        newLoopEndMs = nextLoopEndMs,
                        oldLeadingSilenceMs = t.leadingSilenceMs,
                        newLeadingSilenceMs = nextLeadingSilenceMs
                    )
                )
            }
        }

        val localFavLower = local.favoriteListTags.map { it.lowercase(Locale.ROOT) }.toSet()
        val remoteFavLower = remoteFavLists.map { it.lowercase(Locale.ROOT) }.toSet()
        val addedFav = remoteFavLists.filter { it.lowercase(Locale.ROOT) !in localFavLower }
        val removedFav = local.favoriteListTags.filter { it.lowercase(Locale.ROOT) !in remoteFavLower }

        val localPoolLower = local.tagPool.map { it.lowercase(Locale.ROOT) }.toSet()
        val remotePoolLower = remotePool.map { it.lowercase(Locale.ROOT) }.toSet()
        val addedPool = remotePool.filter { it.lowercase(Locale.ROOT) !in localPoolLower }
        val removedPool = local.tagPool.filter { it.lowercase(Locale.ROOT) !in remotePoolLower }

        val orderChanged = ArrayList<String>()
        val allOrderKeys = (local.tagTrackOrders.keys + remoteOrders.keys).distinct()
        for (k in allOrderKeys) {
            if (local.tagTrackOrders[k].orEmpty() != remoteOrders[k].orEmpty()) {
                orderChanged.add(k)
            }
        }

        return MusicTagSyncDiff(
            remoteModifiedMs = remoteModifiedMs,
            addedFavoriteLists = addedFav,
            removedFavoriteLists = removedFav,
            addedPoolTags = addedPool,
            removedPoolTags = removedPool,
            trackTagChanges = trackChanges,
            orderChangedTags = orderChanged,
            remoteFavoriteListTags = remoteFavLists,
            remoteFavoriteTags = remoteFavTags,
            remoteTagPool = remotePool,
            remoteTagTrackOrders = remoteOrders
        )
    }

    fun applyDiff(local: MusicLibrarySnapshot, diff: MusicTagSyncDiff): MusicLibrarySnapshot {
        val changesById = diff.trackTagChanges.associateBy { it.trackId }
        val nextTracks = local.tracks.map { track ->
            val ch = changesById[track.id]
            if (ch != null) {
                track.copy(
                    artist = ch.newArtist,
                    album = ch.newAlbum,
                    tags = ch.newTags,
                    isFavorite = ch.newFavorite,
                    loopEnabled = ch.newLoopEnabled,
                    loopStartMs = ch.newLoopStartMs,
                    loopEndMs = ch.newLoopEndMs,
                    leadingSilenceMs = ch.newLeadingSilenceMs
                )
            } else {
                track
            }
        }
        val mergedPool = (diff.remoteTagPool + diff.remoteFavoriteListTags)
            .distinctBy { it.lowercase(Locale.ROOT) }
        return local.copy(
            tracks = nextTracks,
            favoriteListTags = diff.remoteFavoriteListTags,
            favoriteTags = diff.remoteFavoriteTags.ifEmpty { local.favoriteTags },
            tagPool = mergedPool,
            tagTrackOrders = if (diff.remoteTagTrackOrders.isNotEmpty()) {
                diff.remoteTagTrackOrders
            } else {
                local.tagTrackOrders
            }
        )
    }

    private fun resolveNextSilenceMs(localMs: Long, remoteMs: Long?): Long {
        if (remoteMs == null || remoteMs < 0L) {
            return localMs
        }
        return remoteMs
    }

    private fun optNullableBoolean(obj: JSONObject, key: String): Boolean? {
        if (!obj.has(key) || obj.isNull(key)) {
            return null
        }
        return obj.optBoolean(key)
    }

    private fun optNullableLong(obj: JSONObject, key: String): Long? {
        if (!obj.has(key) || obj.isNull(key)) {
            return null
        }
        val raw = obj.opt(key)
        return when (raw) {
            is Number -> raw.toLong()
            is String -> raw.toLongOrNull()
            else -> null
        }
    }

    private fun optNullableNonNegLong(obj: JSONObject, key: String): Long? {
        val value = optNullableLong(obj, key) ?: return null
        return if (value >= 0L) value else null
    }

    private fun parseTagList(arr: org.json.JSONArray?): List<String> {
        if (arr == null) {
            return emptyList()
        }
        val out = ArrayList<String>(arr.length())
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val clean = arr.optString(i).trim().removePrefix("#").trim()
            if (clean.isNotEmpty() && seen.add(clean.lowercase(Locale.ROOT))) {
                out.add(clean)
            }
        }
        return out
    }

    private fun normalizeTagSet(tags: List<String>): Set<String> =
        tags.map { it.trim().removePrefix("#").trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()
}
