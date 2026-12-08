package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal enum class TagSyncAction {
    CLOUD_TO_PHONE,
    PHONE_TO_CLOUD,
    SKIP;

    fun next(): TagSyncAction = when (this) {
        CLOUD_TO_PHONE -> PHONE_TO_CLOUD
        PHONE_TO_CLOUD -> SKIP
        SKIP -> CLOUD_TO_PHONE
    }
}

internal data class TagSyncPlan(
    val action: TagSyncAction = TagSyncAction.CLOUD_TO_PHONE,
    val excludedTrackIds: Set<String> = emptySet(),
    val excludedFavoriteLists: Set<String> = emptySet(),
    val excludedPoolTags: Set<String> = emptySet(),
    val excludedOrderTags: Set<String> = emptySet(),
    val trackSourceOverrides: Map<String, TagSyncAction> = emptyMap()
) {
    fun effectiveTrackAction(trackId: String): TagSyncAction {
        if (trackId in excludedTrackIds) {
            return TagSyncAction.SKIP
        }
        return trackSourceOverrides[trackId] ?: action
    }

    fun totalItemCount(diff: MusicTagSyncDiff): Int =
        diff.addedFavoriteLists.size +
            diff.removedFavoriteLists.size +
            diff.addedPoolTags.size +
            diff.removedPoolTags.size +
            diff.orderChangedTags.size +
            diff.trackTagChanges.size

    fun selectedItemCount(diff: MusicTagSyncDiff): Int {
        var count = 0
        if (action != TagSyncAction.SKIP) {
            count += diff.addedFavoriteLists.count { it !in excludedFavoriteLists }
            count += diff.removedFavoriteLists.count { it !in excludedFavoriteLists }
            count += diff.addedPoolTags.count { it !in excludedPoolTags }
            count += diff.removedPoolTags.count { it !in excludedPoolTags }
            count += diff.orderChangedTags.count { it !in excludedOrderTags }
        }
        count += diff.trackTagChanges.count { effectiveTrackAction(it.trackId) != TagSyncAction.SKIP }
        return count
    }

    fun isExecutable(diff: MusicTagSyncDiff): Boolean = selectedItemCount(diff) > 0

    fun hasPullItems(diff: MusicTagSyncDiff): Boolean {
        val globalPull = action == TagSyncAction.CLOUD_TO_PHONE && (
            diff.addedFavoriteLists.any { it !in excludedFavoriteLists } ||
                diff.removedFavoriteLists.any { it !in excludedFavoriteLists } ||
                diff.addedPoolTags.any { it !in excludedPoolTags } ||
                diff.removedPoolTags.any { it !in excludedPoolTags } ||
                diff.orderChangedTags.any { it !in excludedOrderTags }
            )
        val trackPull = diff.trackTagChanges.any {
            effectiveTrackAction(it.trackId) == TagSyncAction.CLOUD_TO_PHONE
        }
        return globalPull || trackPull
    }

    fun hasPushItems(diff: MusicTagSyncDiff): Boolean {
        val globalPush = action == TagSyncAction.PHONE_TO_CLOUD && (
            diff.addedFavoriteLists.any { it !in excludedFavoriteLists } ||
                diff.removedFavoriteLists.any { it !in excludedFavoriteLists } ||
                diff.addedPoolTags.any { it !in excludedPoolTags } ||
                diff.removedPoolTags.any { it !in excludedPoolTags } ||
                diff.orderChangedTags.any { it !in excludedOrderTags }
            )
        val trackPush = diff.trackTagChanges.any {
            effectiveTrackAction(it.trackId) == TagSyncAction.PHONE_TO_CLOUD
        }
        return globalPush || trackPush
    }
}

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
    val newLeadingSilenceMs: Long = MusicLeadingSilencePolicy.UNANALYZED_MS,
    val remoteRawLeadingSilenceMs: Long? = null,
    val oldArtDriveFileId: String? = null,
    val newArtDriveFileId: String? = null
) {
    val tagsChanged: Boolean
        get() = oldTags.map { it.trim().lowercase(Locale.ROOT) }.toSet() !=
            newTags.map { it.trim().lowercase(Locale.ROOT) }.toSet()
    val artistChanged: Boolean get() = oldArtist != newArtist
    val albumChanged: Boolean get() = oldAlbum != newAlbum
    val loopChanged: Boolean
        get() = MusicTagCloudSync.isLoopDifferent(
            localEnabled = oldLoopEnabled,
            localStartMs = oldLoopStartMs,
            localEndMs = oldLoopEndMs,
            remoteEnabled = newLoopEnabled,
            remoteStartMs = newLoopStartMs,
            remoteEndMs = newLoopEndMs
        )
    val leadingSilenceChanged: Boolean get() = oldLeadingSilenceMs != newLeadingSilenceMs
    val artDriveFileIdChanged: Boolean get() = oldArtDriveFileId != newArtDriveFileId

    /** 端末とクラウドの値を明示した差分行リスト（同一値や OFF↔OFF は絶対に返さない） */
    fun formatDiffLines(): List<String> {
        val lines = ArrayList<String>(7)
        if (artistChanged) {
            val phoneVal = oldArtist.ifEmpty { "(空)" }
            val cloudVal = newArtist.ifEmpty { "(空)" }
            lines.add("アーティスト: 端末 $phoneVal ↔ クラウド $cloudVal")
        }
        if (albumChanged) {
            val phoneVal = oldAlbum.ifEmpty { "(空)" }
            val cloudVal = newAlbum.ifEmpty { "(空)" }
            lines.add("アルバム: 端末 $phoneVal ↔ クラウド $cloudVal")
        }
        if (tagsChanged) {
            val phoneVal = if (oldTags.isEmpty()) "なし" else oldTags.joinToString(", ") { "#$it" }
            val cloudVal = if (newTags.isEmpty()) "なし" else newTags.joinToString(", ") { "#$it" }
            lines.add("タグ: 端末 [$phoneVal] ↔ クラウド [$cloudVal]")
        }
        if (oldFavorite != newFavorite) {
            val phoneVal = if (oldFavorite) "★あり" else "なし"
            val cloudVal = if (newFavorite) "★あり" else "なし"
            lines.add("お気に入り: 端末 $phoneVal ↔ クラウド $cloudVal")
        }
        if (loopChanged) {
            val phoneLoop = formatLoopValue(oldLoopEnabled, oldLoopStartMs, oldLoopEndMs)
            val cloudLoop = formatLoopValue(newLoopEnabled, newLoopStartMs, newLoopEndMs)
            if (phoneLoop != cloudLoop) {
                lines.add("ループ: 端末 $phoneLoop ↔ クラウド $cloudLoop")
            }
        }
        if (leadingSilenceChanged) {
            val phoneSkip = formatSilenceValue(oldLeadingSilenceMs)
            val cloudSkip = formatSilenceValue(remoteRawLeadingSilenceMs ?: newLeadingSilenceMs)
            if (phoneSkip != cloudSkip) {
                lines.add("冒頭無音: 端末 $phoneSkip ↔ クラウド $cloudSkip")
            }
        }
        if (artDriveFileIdChanged) {
            val phoneArt = if (oldArtDriveFileId.isNullOrBlank()) "未紐付け" else "設定済み"
            val cloudArt = if (newArtDriveFileId.isNullOrBlank()) "未紐付け" else "設定済み"
            val detail = if (phoneArt == cloudArt) "別の画像に変更" else "端末 $phoneArt ↔ クラウド $cloudArt"
            lines.add("ジャケット紐付け: $detail")
        }
        return lines
    }

    private fun formatLoopValue(enabled: Boolean, startMs: Long, endMs: Long): String {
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

    private fun formatSilenceValue(ms: Long): String {
        if (ms < 0L) {
            return "なし"
        }
        return MusicLeadingSilencePolicy.formatSkipSeconds(ms)
    }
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
    val remoteTagTrackOrders: Map<String, List<String>>,
    val remoteJsonText: String = "",
    val suggestedAction: TagSyncAction = TagSyncAction.CLOUD_TO_PHONE,
    val localTagTrackOrders: Map<String, List<String>> = emptyMap()
) {
    val hasChanges: Boolean
        get() = addedFavoriteLists.isNotEmpty() ||
            removedFavoriteLists.isNotEmpty() ||
            addedPoolTags.isNotEmpty() ||
            removedPoolTags.isNotEmpty() ||
            trackTagChanges.isNotEmpty() ||
            orderChangedTags.isNotEmpty()

    /** メイン同期画面カード向けの簡潔なサマリー */
    fun buildCompactSummary(plan: TagSyncPlan): String {
        val parts = ArrayList<String>(4)
        val favCount = addedFavoriteLists.size + removedFavoriteLists.size
        if (favCount > 0) {
            val preview = (addedFavoriteLists + removedFavoriteLists).take(3).joinToString(", ") { "#$it" }
            val extra = if (favCount > 3) " ほか${favCount - 3}" else ""
            parts.add("• Favorite List 差分 ($favCount 件): $preview$extra")
        }
        val poolCount = addedPoolTags.size + removedPoolTags.size
        if (poolCount > 0) {
            val preview = (addedPoolTags + removedPoolTags).take(3).joinToString(", ") { "#$it" }
            val extra = if (poolCount > 3) " ほか${poolCount - 3}" else ""
            parts.add("• タグ一覧 差分 ($poolCount 件): $preview$extra")
        }
        if (orderChangedTags.isNotEmpty()) {
            parts.add("• 並び順 差分 (${orderChangedTags.size} 件)")
        }
        if (trackTagChanges.isNotEmpty()) {
            parts.add("• 楽曲メタデータ / タグ 差分 (${trackTagChanges.size} 曲)")
        }
        val total = plan.totalItemCount(this)
        val selected = plan.selectedItemCount(this)
        if (plan.action != TagSyncAction.SKIP && selected < total) {
            parts.add("※ 個別選択中: $selected / $total 件を反映対象")
        }
        if (plan.trackSourceOverrides.isNotEmpty()) {
            parts.add("※ 曲ごとの個別方向指定: ${plan.trackSourceOverrides.size} 曲")
        }
        return parts.joinToString("\n")
    }

    fun buildSummaryText(): String {
        val sb = StringBuilder()
        if (addedFavoriteLists.isNotEmpty()) {
            sb.append("• Favorite List（クラウドのみ）: ")
                .append(addedFavoriteLists.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (removedFavoriteLists.isNotEmpty()) {
            sb.append("• Favorite List（端末のみ）: ")
                .append(removedFavoriteLists.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (addedPoolTags.isNotEmpty()) {
            sb.append("• タグ（クラウドのみ）: ")
                .append(addedPoolTags.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (removedPoolTags.isNotEmpty()) {
            sb.append("• タグ（端末のみ）: ")
                .append(removedPoolTags.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (orderChangedTags.isNotEmpty()) {
            sb.append("• 並び順差分: ")
                .append(orderChangedTags.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (trackTagChanges.isNotEmpty()) {
            sb.append("\n• 楽曲メタデータ / タグ差分 (${trackTagChanges.size} 曲):\n")
            val preview = trackTagChanges.take(15)
            for (ch in preview) {
                sb.append("  - ").append(ch.title).append("\n")
                for (line in ch.formatDiffLines()) {
                    sb.append("    ").append(line).append("\n")
                }
            }
            if (trackTagChanges.size > preview.size) {
                sb.append("  ...ほか ${trackTagChanges.size - preview.size} 曲\n")
            }
        }
        return sb.toString().trim()
    }
}

/**
 * Google Drive 上の user data/music/music_tags_pc.json（未作成時は music_library_latest.json）と
 * 端末ライブラリ間でタグ・Favorite List・お気に入り・並び順・ループ設定・冒頭無音スキップ時間を
 * 双方向に差分検出し、ユーザーの Go サイン後に安全に同期するサービス。
 */
internal object MusicTagCloudSync {

    private const val PREFS_NAME = "music_tag_cloud_sync_prefs"
    private const val KEY_LAST_APPLIED_PC_MS = "last_applied_pc_tags_ms_v2"
    private const val PC_SYNC_FILE = "music_tags_pc.json"
    private const val FALLBACK_LIBRARY_FILE = "music_library_latest.json"
    private const val KEY_PC_UPDATED_AT_MS = "pcUpdatedAtMs"
    private const val KEY_UPDATED_AT_MS = "updatedAtMs"
    private const val KEY_LOOP_ENABLED = "loopEnabled"
    private const val KEY_LOOP_START_MS = "loopStartMs"
    private const val KEY_LOOP_END_MS = "loopEndMs"
    private const val KEY_LEADING_SILENCE_MS = "leadingSilenceMs"
    private const val KEY_ART_DRIVE_FILE_ID = "artDriveFileId"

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
        val leadingSilenceMs: Long? = null,
        val artDriveFileId: String? = null
    )

    fun isLoopDifferent(
        localEnabled: Boolean,
        localStartMs: Long,
        localEndMs: Long,
        remoteEnabled: Boolean,
        remoteStartMs: Long,
        remoteEndMs: Long
    ): Boolean {
        if (!localEnabled && !remoteEnabled) {
            return false
        }
        return localEnabled != remoteEnabled ||
            localStartMs != remoteStartMs ||
            localEndMs != remoteEndMs
    }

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

                val pcInfo = GoogleDriveClient.findMusicLibraryLatestDirect(
                    session.accessToken,
                    diaryMediaFolderId,
                    fileName = PC_SYNC_FILE
                )
                val remoteInfo = pcInfo ?: GoogleDriveClient.findMusicLibraryLatestDirect(
                    session.accessToken,
                    diaryMediaFolderId,
                    fileName = FALLBACK_LIBRARY_FILE
                ) ?: return@withValidSession null to null

                val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val lastAppliedMs = prefs.getLong(KEY_LAST_APPLIED_PC_MS, 0L)
                val cloudUnchangedSinceSync =
                    remoteInfo.modifiedTimeMs > 0L && remoteInfo.modifiedTimeMs <= lastAppliedMs
                val suggested = if (cloudUnchangedSinceSync) {
                    TagSyncAction.PHONE_TO_CLOUD
                } else {
                    TagSyncAction.CLOUD_TO_PHONE
                }

                val jsonText = GoogleDriveClient.downloadFileTextDirect(session.accessToken, remoteInfo.fileId)
                val local = MusicLibraryStore.snapshot.value
                val diff = computeDiff(local, jsonText, remoteInfo.modifiedTimeMs)
                    .copy(suggestedAction = suggested)
                diff to null
            }
        } catch (exc: Exception) {
            null to "タグ同期の取得に失敗しました: ${exc.message}"
        }
    }

    suspend fun applyTagDiff(context: Context, diff: MusicTagSyncDiff): Int =
        executeTagSync(context, diff, TagSyncPlan(action = TagSyncAction.CLOUD_TO_PHONE))

    /** ユーザーが確定した TagSyncPlan に従って双方向（クラウド→端末 / 端末→クラウド / 個別混在）同期を実行する */
    suspend fun executeTagSync(
        context: Context,
        diff: MusicTagSyncDiff,
        plan: TagSyncPlan
    ): Int = withContext(Dispatchers.IO) {
        if (!plan.isExecutable(diff)) {
            return@withContext 0
        }
        val app = context.applicationContext
        MusicLibraryStore.ensureLoaded(app)
        val snapshotBefore = MusicLibraryStore.snapshot.value
        val needPull = plan.hasPullItems(diff)
        val needPush = plan.hasPushItems(diff)
        var latestCloudMs = diff.remoteModifiedMs

        if (needPull) {
            val updated = applyDiff(snapshotBefore, diff, plan)
            MusicLibraryStore.applyTagSyncSnapshot(app, updated)
            MusicPlayerController.syncLibrary(MusicLibraryStore.snapshot.value.tracks)
        }

        if (needPush) {
            val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
            if (gasUrl.isBlank() || gasToken.isBlank()) {
                throw IllegalStateException("Drive Sync Settings (GAS) が未設定です。")
            }
            val nowMs = System.currentTimeMillis()
            val pushJson = buildPushJson(snapshotBefore, diff, plan, nowMs)
            DriveSessionCache.withValidSession(app, gasUrl, gasToken) { session ->
                val diaryMediaFolderId = session.folderIds[VaultMediaCategory.DIARY]
                    ?: throw IllegalStateException("Drive の user data フォルダを特定できませんでした。")
                val uploaded = GoogleDriveClient.upsertMusicUserDataJsonDirect(
                    accessToken = session.accessToken,
                    diaryMediaFolderId = diaryMediaFolderId,
                    fileName = PC_SYNC_FILE,
                    jsonText = pushJson
                ) ?: throw IllegalStateException("music_tags_pc.json のアップロードに失敗しました。")
                latestCloudMs = maxOf(latestCloudMs, uploaded.modifiedTimeMs, nowMs)
            }
        }

        if (latestCloudMs > 0L) {
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_APPLIED_PC_MS, latestCloudMs)
                .apply()
        }
        plan.selectedItemCount(diff)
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
                val rawKey = keys.next()
                val k = rawKey.trim().lowercase(Locale.ROOT)
                val arr = ordersObj.optJSONArray(rawKey) ?: continue
                val ids = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i).trim()
                    if (id.isNotEmpty()) {
                        ids.add(id)
                    }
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
                val artDriveFileId = optNullableString(o, KEY_ART_DRIVE_FILE_ID)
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
                        leadingSilenceMs = leadingSilenceMs,
                        artDriveFileId = artDriveFileId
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
            // 古い JSON に artDriveFileId キーが無い場合は null 扱いとし、端末側の既存紐付けを消さない
            val nextArtDriveFileId = matched.artDriveFileId ?: t.artDriveFileId

            val loopChanged = isLoopDifferent(
                localEnabled = t.loopEnabled,
                localStartMs = t.loopStartMs,
                localEndMs = t.loopEndMs,
                remoteEnabled = nextLoopEnabled,
                remoteStartMs = nextLoopStartMs,
                remoteEndMs = nextLoopEndMs
            )
            val silenceChanged = nextLeadingSilenceMs != t.leadingSilenceMs
            val artLinkChanged = nextArtDriveFileId != t.artDriveFileId

            if (oldNorm != newNorm ||
                t.isFavorite != matched.isFavorite ||
                nextArtist != t.artist ||
                nextAlbum != t.album ||
                loopChanged ||
                silenceChanged ||
                artLinkChanged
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
                        newLeadingSilenceMs = nextLeadingSilenceMs,
                        remoteRawLeadingSilenceMs = matched.leadingSilenceMs,
                        oldArtDriveFileId = t.artDriveFileId,
                        newArtDriveFileId = nextArtDriveFileId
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
            remoteTagTrackOrders = remoteOrders,
            remoteJsonText = remoteJsonText,
            localTagTrackOrders = local.tagTrackOrders
        )
    }

    fun applyDiff(
        local: MusicLibrarySnapshot,
        diff: MusicTagSyncDiff,
        plan: TagSyncPlan = TagSyncPlan(action = TagSyncAction.CLOUD_TO_PHONE)
    ): MusicLibrarySnapshot {
        val changesById = diff.trackTagChanges.associateBy { it.trackId }
        val nextTracks = local.tracks.map { track ->
            val ch = changesById[track.id]
            if (ch != null && plan.effectiveTrackAction(track.id) == TagSyncAction.CLOUD_TO_PHONE) {
                val artLinkUpdated = ch.artDriveFileIdChanged
                track.copy(
                    artist = ch.newArtist,
                    album = ch.newAlbum,
                    tags = ch.newTags,
                    isFavorite = ch.newFavorite,
                    loopEnabled = ch.newLoopEnabled,
                    loopStartMs = ch.newLoopStartMs,
                    loopEndMs = ch.newLoopEndMs,
                    leadingSilenceMs = ch.newLeadingSilenceMs,
                    artDriveFileId = ch.newArtDriveFileId,
                    artMd5 = if (artLinkUpdated) null else track.artMd5
                )
            } else {
                track
            }
        }

        val applyGlobalPull = plan.action == TagSyncAction.CLOUD_TO_PHONE
        val nextFavLists = if (applyGlobalPull) {
            mergeTagLists(
                targetOrder = diff.remoteFavoriteListTags,
                sourceFallback = local.favoriteListTags,
                toAdd = diff.addedFavoriteLists.filter { it !in plan.excludedFavoriteLists },
                toRemove = diff.removedFavoriteLists.filter { it !in plan.excludedFavoriteLists }
            )
        } else {
            local.favoriteListTags
        }

        val nextPoolBase = if (applyGlobalPull) {
            mergeTagLists(
                targetOrder = diff.remoteTagPool,
                sourceFallback = local.tagPool,
                toAdd = diff.addedPoolTags.filter { it !in plan.excludedPoolTags },
                toRemove = diff.removedPoolTags.filter { it !in plan.excludedPoolTags }
            )
        } else {
            local.tagPool
        }
        val mergedPool = (nextPoolBase + nextFavLists)
            .distinctBy { it.lowercase(Locale.ROOT) }

        val nextOrders = LinkedHashMap<String, List<String>>(local.tagTrackOrders)
        if (applyGlobalPull) {
            for (k in diff.orderChangedTags) {
                if (k in plan.excludedOrderTags) {
                    continue
                }
                val remoteList = diff.remoteTagTrackOrders[k]
                if (remoteList != null) {
                    nextOrders[k] = remoteList
                } else {
                    nextOrders.remove(k)
                }
            }
        }

        val nextFavTags = if (applyGlobalPull && diff.remoteFavoriteTags.isNotEmpty()) {
            diff.remoteFavoriteTags
        } else {
            local.favoriteTags
        }

        return local.copy(
            tracks = nextTracks,
            favoriteListTags = nextFavLists,
            favoriteTags = nextFavTags,
            tagPool = mergedPool,
            tagTrackOrders = nextOrders
        )
    }

    /**
     * 端末側の変更をクラウド用 JSON（music_tags_pc.json）へ反映した文字列を組み立てる。
     * リモート専用の曲・未定義フィールドは保持し、除外された曲や項目はクラウド側の値を温存する。
     */
    fun buildPushJson(
        local: MusicLibrarySnapshot,
        diff: MusicTagSyncDiff,
        plan: TagSyncPlan = TagSyncPlan(action = TagSyncAction.PHONE_TO_CLOUD),
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val root = runCatching {
            if (diff.remoteJsonText.isNotBlank()) JSONObject(diff.remoteJsonText) else JSONObject()
        }.getOrElse { JSONObject() }

        root.put(KEY_PC_UPDATED_AT_MS, nowMs)
        root.put(KEY_UPDATED_AT_MS, nowMs)

        val applyGlobalPush = plan.action == TagSyncAction.PHONE_TO_CLOUD
        val nextFavLists = if (applyGlobalPush) {
            mergeTagLists(
                targetOrder = local.favoriteListTags,
                sourceFallback = diff.remoteFavoriteListTags,
                toAdd = diff.removedFavoriteLists.filter { it !in plan.excludedFavoriteLists },
                toRemove = diff.addedFavoriteLists.filter { it !in plan.excludedFavoriteLists }
            )
        } else {
            diff.remoteFavoriteListTags
        }

        val nextPoolBase = if (applyGlobalPush) {
            mergeTagLists(
                targetOrder = local.tagPool,
                sourceFallback = diff.remoteTagPool,
                toAdd = diff.removedPoolTags.filter { it !in plan.excludedPoolTags },
                toRemove = diff.addedPoolTags.filter { it !in plan.excludedPoolTags }
            )
        } else {
            diff.remoteTagPool
        }
        val mergedPool = (nextPoolBase + nextFavLists).distinctBy { it.lowercase(Locale.ROOT) }

        root.put("favoriteListTags", toJsonArray(nextFavLists))
        root.put("tagPool", toJsonArray(mergedPool))
        if (applyGlobalPush) {
            root.put("favoriteTags", toJsonArray(local.favoriteTags))
        }

        val nextOrders = LinkedHashMap<String, List<String>>(diff.remoteTagTrackOrders)
        if (applyGlobalPush) {
            for (k in diff.orderChangedTags) {
                if (k in plan.excludedOrderTags) {
                    continue
                }
                val localList = local.tagTrackOrders[k]
                if (localList != null) {
                    nextOrders[k] = localList
                } else {
                    nextOrders.remove(k)
                }
            }
        }
        val ordersObj = JSONObject()
        for ((k, ids) in nextOrders) {
            ordersObj.put(k, toJsonArray(ids))
        }
        root.put("tagTrackOrders", ordersObj)

        val remoteTracks = ArrayList<JSONObject>()
        val existingArr = root.optJSONArray("tracks")
        if (existingArr != null) {
            for (i in 0 until existingArr.length()) {
                val obj = existingArr.optJSONObject(i) ?: continue
                remoteTracks.add(JSONObject(obj.toString()))
            }
        }
        val byDriveId = HashMap<String, JSONObject>()
        val byId = HashMap<String, JSONObject>()
        val byTitle = HashMap<String, JSONObject>()
        for (obj in remoteTracks) {
            val fid = obj.optString("driveFileId").takeIf { it.isNotEmpty() && it != "null" }
            val id = obj.optString("id").trim()
            val title = obj.optString("title").trim()
            if (!fid.isNullOrBlank()) {
                byDriveId.putIfAbsent(fid, obj)
            }
            if (id.isNotEmpty()) {
                byId.putIfAbsent(id, obj)
            }
            if (title.isNotEmpty()) {
                byTitle.putIfAbsent(title.lowercase(Locale.ROOT), obj)
            }
        }

        val changedIds = diff.trackTagChanges.map { it.trackId }.toSet()
        for (track in local.tracks) {
            val matched = (!track.driveFileId.isNullOrBlank()).let { hasFid ->
                if (hasFid) byDriveId[track.driveFileId] else null
            } ?: byId[track.id] ?: byTitle[track.title.trim().lowercase(Locale.ROOT)]

            val effAction = plan.effectiveTrackAction(track.id)
            val shouldWrite = when {
                track.id in changedIds -> effAction == TagSyncAction.PHONE_TO_CLOUD
                matched == null -> applyGlobalPush
                else -> false
            }
            if (!shouldWrite) {
                continue
            }

            val target = matched ?: JSONObject().also { remoteTracks.add(it) }
            target.put("id", track.id)
            if (!track.driveFileId.isNullOrBlank()) {
                target.put("driveFileId", track.driveFileId)
            }
            target.put("title", track.title)
            target.put("artist", track.artist)
            target.put("album", track.album)
            target.put("tags", toJsonArray(track.tags))
            target.put("isFavorite", track.isFavorite)
            target.put(KEY_LOOP_ENABLED, track.loopEnabled)
            target.put(KEY_LOOP_START_MS, track.loopStartMs)
            target.put(KEY_LOOP_END_MS, track.loopEndMs)
            if (track.leadingSilenceMs >= 0L) {
                target.put(KEY_LEADING_SILENCE_MS, track.leadingSilenceMs)
            }
            if (!track.artDriveFileId.isNullOrBlank()) {
                target.put(KEY_ART_DRIVE_FILE_ID, track.artDriveFileId)
            }
        }

        val outTracks = JSONArray()
        for (obj in remoteTracks) {
            outTracks.put(obj)
        }
        root.put("tracks", outTracks)
        return root.toString(2)
    }

    private fun mergeTagLists(
        targetOrder: List<String>,
        sourceFallback: List<String>,
        toAdd: List<String>,
        toRemove: List<String>
    ): List<String> {
        val removeLower = toRemove.map { it.lowercase(Locale.ROOT) }.toSet()
        val addLower = toAdd.map { it.lowercase(Locale.ROOT) }.toSet()
        val kept = LinkedHashMap<String, String>()
        for (tag in sourceFallback) {
            val key = tag.lowercase(Locale.ROOT)
            if (key !in removeLower) {
                kept.putIfAbsent(key, tag)
            }
        }
        for (tag in toAdd) {
            val key = tag.lowercase(Locale.ROOT)
            if (key in addLower) {
                kept.putIfAbsent(key, tag)
            }
        }
        val ordered = ArrayList<String>(kept.size)
        val emitted = HashSet<String>(kept.size)
        for (tag in targetOrder) {
            val key = tag.lowercase(Locale.ROOT)
            val resolved = kept[key]
            if (resolved != null && emitted.add(key)) {
                ordered.add(resolved)
            }
        }
        for ((key, value) in kept) {
            if (emitted.add(key)) {
                ordered.add(value)
            }
        }
        return ordered
    }

    private fun toJsonArray(values: List<String>): JSONArray {
        val arr = JSONArray()
        for (v in values) {
            arr.put(v)
        }
        return arr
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

    private fun optNullableString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) {
            return null
        }
        return obj.optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }
    }

    private fun parseTagList(arr: JSONArray?): List<String> {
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
