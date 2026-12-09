package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

enum class SilenceUpdateMode {
    AUTO_DETECT,
    USER_EDIT
}

/**
 * 楽曲・プレイリスト・Google Drive フォルダ参照の永続化とインメモリ状態を管理する。
 * `filesDir/music/library.json` と端末側バックアップ `library.backup.json` へ原子的に書き出し、
 * StateFlow で UI へ即時通知する。
 */
object MusicLibraryStore {

    private const val DIR_MUSIC = "music"
    private const val DIR_AUDIO = "audio"
    private const val DIR_ART = "art"
    private const val DIR_ART_THUMB = "music_art_thumb"
    private const val FILE_LIBRARY = "library.json"
    private const val FILE_LIBRARY_BACKUP = "library.backup.json"
    private const val PREFS_DRIVE_SYNC = "music_drive_sync"
    private const val KEY_GAS_URL = "gas_web_app_url"
    private const val KEY_GAS_TOKEN = "gas_secret_token"
    private const val PERSIST_THREAD_NAME = "MusicLibraryPersist"
    private const val PERSIST_DEBOUNCE_MS = 800L

    private val lock = Any()
    private val persistLock = Any()
    private var loaded = false
    private val persistExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, PERSIST_THREAD_NAME).apply { isDaemon = true }
    }
    private val pendingPersist = AtomicReference<Pair<Context, MusicLibrarySnapshot>?>(null)
    private var scheduledPersist: ScheduledFuture<*>? = null
    private val persistWriteCount = AtomicInteger(0)

    private val _snapshot = MutableStateFlow(MusicLibrarySnapshot())
    val snapshot: StateFlow<MusicLibrarySnapshot> = _snapshot.asStateFlow()

    fun ensureLoaded(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (!loaded) {
                loadFromDiskLocked(app)
                loaded = true
            }
        }
        MusicPlayerController.ensureRestored(app, _snapshot.value.tracks)
        MusicLeadingSilenceAnalyzer.scheduleLibraryScan(app, _snapshot.value.tracks)
    }

    /** ストレージ設定変更や権限付与後に、現在の共有フォルダから再読み込みする */
    fun reloadFromStorage(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            // リロード前に未書き出しの遅延保存を破棄し、復元済み library.json の古い値での上書きを防ぐ
            cancelPendingPersist()
            loadFromDiskLocked(app)
            loaded = true
        }
        MusicPlayerController.ensureRestored(app, _snapshot.value.tracks)
        MusicLeadingSilenceAnalyzer.scheduleLibraryScan(app, _snapshot.value.tracks)
    }

    private fun loadFromDiskLocked(app: Context) {
        val raw = AtomicFiles.readUtf8(libraryFile(app))
            ?.takeIf { it.isNotBlank() }
            ?: AtomicFiles.readUtf8(libraryBackupFile(app))?.takeIf { it.isNotBlank() }
        val parsed = if (raw != null) parseSnapshot(raw) else MusicLibrarySnapshot()
        val audioDir = File(musicRoot(app), DIR_AUDIO)
        val artDir = File(musicRoot(app), DIR_ART)
        // 再インストールやストレージ切替で旧パスが無効でも、同名ファイルから自動再解決する
        val validTracks = parsed.tracks.mapNotNull { track ->
            val resolvedAudio = PersistentStorageResolver.resolveExistingFile(track.localPath, audioDir)
                ?: return@mapNotNull null
            val resolvedArt = PersistentStorageResolver.resolveExistingFile(track.artPath, artDir)?.absolutePath
                ?: track.artPath
            if (resolvedAudio.absolutePath != track.localPath || resolvedArt != track.artPath) {
                track.copy(localPath = resolvedAudio.absolutePath, artPath = resolvedArt)
            } else {
                track
            }
        }
        val validIds = validTracks.mapTo(mutableSetOf()) { it.id }
        val cleanPlaylists = parsed.playlists.map { pl ->
            pl.copy(trackIds = pl.trackIds.filter { it in validIds })
        }
        _snapshot.value = parsed.copy(tracks = validTracks, playlists = cleanPlaylists)
    }

    fun audioFileFor(context: Context, trackId: String, extension: String): File {
        val ext = extension.lowercase().ifBlank { "mp3" }
        val dir = File(musicRoot(context.applicationContext), DIR_AUDIO)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, "$trackId.$ext")
    }

    fun artFileFor(context: Context, key: String): File {
        val dir = File(musicRoot(context.applicationContext), DIR_ART)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, "$key.jpg")
    }

    fun thumbFileFor(context: Context, key: String): File {
        val dir = File(context.applicationContext.cacheDir, DIR_ART_THUMB)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, "$key.jpg")
    }

    fun saveDriveSyncConfig(
        context: Context,
        webAppUrl: String,
        token: String,
        persistToExternal: Boolean = true
    ) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_DRIVE_SYNC, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_GAS_URL, webAppUrl.trim())
            .apply()
        SecureSecretStore.writeSecret(app, prefs, KEY_GAS_TOKEN, token.trim())
        DriveSessionCache.invalidate(app)
        if (persistToExternal) {
            PersistentSyncConfigStore.saveCurrentConfig(app)
        }
    }

    internal fun loadDriveSyncConfigRaw(context: Context): Pair<String, String> {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_DRIVE_SYNC, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_GAS_URL, "").orEmpty()
        val token = SecureSecretStore.readSecret(app, prefs, KEY_GAS_TOKEN)
        return url to token
    }

    fun loadDriveSyncConfig(context: Context): Pair<String, String> {
        val app = context.applicationContext
        val current = loadDriveSyncConfigRaw(app)
        if (current.first.isNotBlank() && current.second.isNotBlank()) {
            return current
        }
        if (PersistentSyncConfigStore.restoreIfNeeded(app)) {
            return loadDriveSyncConfigRaw(app)
        }
        return current
    }

    fun findTrackByDriveId(driveFileId: String): MusicTrack? =
        _snapshot.value.tracks.firstOrNull { it.driveFileId == driveFileId && File(it.localPath).isFile }

    fun saveDriveFolder(context: Context, folderId: String, url: String, name: String) {
        update(context) { current ->
            val now = System.currentTimeMillis()
            val updated = DriveFolderSource(
                folderId = folderId,
                url = url.ifBlank { MusicDrivePolicy.folderShareUrl(folderId) },
                name = name.ifBlank { "Google Drive" },
                lastSyncedAtMs = now
            )
            val rest = current.driveFolders.filterNot { it.folderId == folderId }
            current.copy(driveFolders = listOf(updated) + rest)
        }
        PersistentSyncConfigStore.saveCurrentConfig(context)
    }

    /** 統合ルートフォルダから解決した単一の音楽フォルダで既存の登録を置き換える */
    fun replaceDriveFolder(context: Context, folderId: String, url: String, name: String) {
        update(context) { current ->
            val updated = DriveFolderSource(
                folderId = folderId,
                url = url.ifBlank { MusicDrivePolicy.folderShareUrl(folderId) },
                name = name.ifBlank { "LunarTune music data" },
                lastSyncedAtMs = System.currentTimeMillis()
            )
            current.copy(driveFolders = listOf(updated))
        }
    }

    fun removeDriveFolder(context: Context, folderId: String) {
        update(context) { current ->
            current.copy(driveFolders = current.driveFolders.filterNot { it.folderId == folderId })
        }
    }

    fun upsertTrack(context: Context, track: MusicTrack): MusicTrack {
        var saved = track
        var requiresManualSync = true
        update(context) { current ->
            val existing = current.tracks.firstOrNull {
                it.id == track.id || (track.driveFileId != null && it.driveFileId == track.driveFileId)
            }
            val merged = if (existing != null) {
                val mergedTags = if (track.tags.isNotEmpty()) track.tags else existing.tags
                val artPathChanged = track.artPath != existing.artPath
                requiresManualSync = track.localPath != existing.localPath ||
                    artPathChanged ||
                    track.title != existing.title ||
                    (track.artDriveFileId == null && existing.artDriveFileId != null)
                track.copy(
                    id = existing.id,
                    isFavorite = existing.isFavorite,
                    addedAtMs = if (existing.addedAtMs > 0L) existing.addedAtMs else track.addedAtMs,
                    lastPlayedAtMs = existing.lastPlayedAtMs,
                    tags = mergedTags,
                    bgColorArgb = track.bgColorArgb ?: existing.bgColorArgb,
                    loopEnabled = track.loopEnabled || existing.loopEnabled,
                    loopStartMs = if (track.loopEndMs > 0L) track.loopStartMs else existing.loopStartMs,
                    loopEndMs = if (track.loopEndMs > 0L) track.loopEndMs else existing.loopEndMs,
                    leadingSilenceMs = resolveMergedSilenceMs(existing, track),
                    artDriveFileId = if (artPathChanged) track.artDriveFileId else (track.artDriveFileId ?: existing.artDriveFileId),
                    artMd5 = if (artPathChanged) track.artMd5 else (track.artMd5 ?: existing.artMd5)
                )
            } else {
                requiresManualSync = true
                track
            }
            saved = merged
            val rest = current.tracks.filterNot { it.id == merged.id }
            current.copy(tracks = listOf(merged) + rest)
        }
        if (requiresManualSync) {
            CloudDirtyTracker.markDirty(context, SyncDomain.MUSIC, "track:${saved.id}")
        } else {
            CloudDirtyTracker.markAutoBackupDirty(context, "track:${saved.id}")
        }
        return saved
    }

    /** 並列ダウンロード完了分をまとめて1回の原子的書き込みで保存する */
    fun upsertTracksBatch(
        context: Context,
        tracks: List<MusicTrack>,
        triggerAutoBackup: Boolean = true
    ): List<MusicTrack> {
        if (tracks.isEmpty()) {
            return emptyList()
        }
        val savedList = ArrayList<MusicTrack>(tracks.size)
        update(context, triggerAutoBackup = triggerAutoBackup) { current ->
            val byId = current.tracks.associateBy { it.id }.toMutableMap()
            val byDriveId = current.tracks.mapNotNull { t -> t.driveFileId?.let { it to t } }.toMap()
            val added = ArrayList<MusicTrack>(tracks.size)
            for (track in tracks) {
                val existing = byId[track.id] ?: track.driveFileId?.let { byDriveId[it] }
                val merged = if (existing != null) {
                    val mergedTags = if (track.tags.isNotEmpty()) track.tags else existing.tags
                    val artPathChanged = track.artPath != existing.artPath
                    track.copy(
                        id = existing.id,
                        isFavorite = existing.isFavorite,
                        addedAtMs = if (existing.addedAtMs > 0L) existing.addedAtMs else track.addedAtMs,
                        lastPlayedAtMs = existing.lastPlayedAtMs,
                        tags = mergedTags,
                        bgColorArgb = track.bgColorArgb ?: existing.bgColorArgb,
                        loopEnabled = existing.loopEnabled,
                        loopStartMs = existing.loopStartMs,
                        loopEndMs = existing.loopEndMs,
                        leadingSilenceMs = resolveMergedSilenceMs(existing, track),
                        artDriveFileId = if (artPathChanged) track.artDriveFileId else (track.artDriveFileId ?: existing.artDriveFileId),
                        artMd5 = if (artPathChanged) track.artMd5 else (track.artMd5 ?: existing.artMd5)
                    )
                } else {
                    track
                }
                byId.remove(merged.id)
                added.add(merged)
                savedList.add(merged)
            }
            current.copy(tracks = added + byId.values)
        }
        return savedList
    }

    /** Drive ジャケットフォルダとの紐付け（artDriveFileId / artMd5）をまとめて更新する */
    fun updateTrackArtLinks(
        context: Context,
        linksByTrackId: Map<String, Pair<String?, String?>>,
        triggerAutoBackup: Boolean = false
    ) {
        if (linksByTrackId.isEmpty()) {
            return
        }
        update(context, triggerAutoBackup = triggerAutoBackup) { current ->
            var changed = false
            val nextTracks = current.tracks.map { track ->
                val link = linksByTrackId[track.id] ?: return@map track
                val nextId = link.first ?: track.artDriveFileId
                val nextMd5 = link.second ?: track.artMd5
                if (nextId == track.artDriveFileId && nextMd5 == track.artMd5) {
                    track
                } else {
                    changed = true
                    track.copy(artDriveFileId = nextId, artMd5 = nextMd5)
                }
            }
            if (changed) current.copy(tracks = nextTracks) else current
        }
    }

    fun updateTrackLoop(
        context: Context,
        trackId: String,
        enabled: Boolean,
        startMs: Long,
        endMs: Long
    ) {
        val safeStart = startMs.coerceAtLeast(0L)
        val safeEnd = endMs.coerceAtLeast(0L)
        update(context) { current ->
            current.copy(
                tracks = current.tracks.map { track ->
                    if (track.id == trackId) {
                        track.copy(
                            loopEnabled = enabled,
                            loopStartMs = safeStart,
                            loopEndMs = safeEnd
                        )
                    } else {
                        track
                    }
                }
            )
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "loop:$trackId")
    }

    fun leadingSilenceOf(trackId: String): Long {
        val track = _snapshot.value.tracks.firstOrNull { it.id == trackId } ?: return MusicLeadingSilencePolicy.UNANALYZED_MS
        return track.leadingSilenceMs
    }

    /** 先頭無音時間（ms）をローカルライブラリ＆端末バックアップへ永続化する */
    fun updateLeadingSilence(
        context: Context,
        trackId: String,
        leadingSilenceMs: Long,
        mode: SilenceUpdateMode = SilenceUpdateMode.AUTO_DETECT
    ) {
        val safeMs = leadingSilenceMs.coerceAtLeast(0L)
        val current = _snapshot.value.tracks.firstOrNull { it.id == trackId } ?: return
        val changed = current.leadingSilenceMs != safeMs
        if (!changed && mode == SilenceUpdateMode.AUTO_DETECT) {
            return
        }
        val triggerCloudAutoBackup = mode == SilenceUpdateMode.USER_EDIT
        update(context, triggerAutoBackup = triggerCloudAutoBackup) { snap ->
            snap.copy(
                tracks = snap.tracks.map { track ->
                    if (track.id == trackId) {
                        track.copy(leadingSilenceMs = safeMs)
                    } else {
                        track
                    }
                }
            )
        }
        if (mode == SilenceUpdateMode.USER_EDIT) {
            CloudDirtyTracker.markAutoBackupDirty(context, "silence:$trackId")
        }
    }

    /** 最新の音楽ライブラリ JSON を返す（メモリ読込済みなら非同期書込待ちを挟まず即時シリアライズ） */
    fun exportLibraryJsonOrNull(context: Context): String? {
        val app = context.applicationContext
        val live = synchronized(lock) {
            if (loaded) _snapshot.value else null
        }
        if (live != null) {
            return serializeSnapshot(live)
        }
        return AtomicFiles.readUtf8(libraryFile(app))?.takeIf { it.isNotBlank() }
            ?: AtomicFiles.readUtf8(libraryBackupFile(app))?.takeIf { it.isNotBlank() }
    }

    private fun resolveMergedSilenceMs(existing: MusicTrack, incoming: MusicTrack): Long {
        if (incoming.leadingSilenceMs >= 0L) {
            return incoming.leadingSilenceMs
        }
        if (existing.localPath == incoming.localPath) {
            return existing.leadingSilenceMs
        }
        return MusicLeadingSilencePolicy.UNANALYZED_MS
    }

    fun updateTrackDriveId(context: Context, trackId: String, driveFileId: String) {
        update(context) { current ->
            current.copy(
                tracks = current.tracks.map { track ->
                    if (track.id == trackId) track.copy(driveFileId = driveFileId) else track
                }
            )
        }
    }

    fun toggleFavoriteTag(context: Context, tag: String): Boolean {
        val clean = tag.trim().removePrefix("#").trim()
        if (clean.isEmpty()) {
            return false
        }
        var nowFavorite = false
        update(context) { current ->
            val exists = current.favoriteTags.any { it.equals(clean, ignoreCase = true) }
            val nextFavs = if (exists) {
                nowFavorite = false
                current.favoriteTags.filterNot { it.equals(clean, ignoreCase = true) }
            } else {
                nowFavorite = true
                current.favoriteTags + clean
            }
            val nextPool = if (current.tagPool.none { it.equals(clean, ignoreCase = true) }) {
                current.tagPool + clean
            } else {
                current.tagPool
            }
            current.copy(favoriteTags = nextFavs, tagPool = nextPool)
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "tag:${clean.lowercase()}")
        return nowFavorite
    }

    /** Library の「Favorite List」へ登録するタグ一覧を独立して保存する（お気に入り星とは連動しない） */
    fun setFavoriteListTags(context: Context, tags: List<String>) {
        val cleaned = tags.map { it.trim().removePrefix("#").trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        update(context) { current ->
            val nextPool = (current.tagPool + cleaned).distinctBy { it.lowercase() }
            current.copy(favoriteListTags = cleaned, tagPool = nextPool)
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "tags:favorite_list")
    }

    /** Library の「Favorite List」に対してタグを追加・削除する（お気に入り星は変更しない） */
    fun toggleFavoriteListTag(context: Context, tag: String): Boolean {
        val clean = tag.trim().removePrefix("#").trim()
        if (clean.isEmpty()) {
            return false
        }
        var nowInList = false
        update(context) { current ->
            val exists = current.favoriteListTags.any { it.equals(clean, ignoreCase = true) }
            val nextList = if (exists) {
                nowInList = false
                current.favoriteListTags.filterNot { it.equals(clean, ignoreCase = true) }
            } else {
                nowInList = true
                current.favoriteListTags + clean
            }
            val nextPool = if (current.tagPool.none { it.equals(clean, ignoreCase = true) }) {
                current.tagPool + clean
            } else {
                current.tagPool
            }
            current.copy(favoriteListTags = nextList, tagPool = nextPool)
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "tag:${clean.lowercase()}")
        return nowInList
    }

    /** タグ（Favorite List）内の楽曲並び順を永続化する */
    fun setTagTrackOrder(context: Context, tag: String, orderedTrackIds: List<String>) {
        val key = tag.trim().removePrefix("#").trim().lowercase()
        if (key.isEmpty()) {
            return
        }
        update(context) { current ->
            val nextOrders = current.tagTrackOrders.toMutableMap()
            nextOrders[key] = orderedTrackIds.distinct()
            current.copy(tagTrackOrders = nextOrders)
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "tag_order:$key")
    }

    /** タグ（Favorite List）のカスタムジャケットを設定・解除（null）する */
    fun setTagCustomCover(context: Context, tag: String, coverPath: String?) {
        val key = tag.trim().removePrefix("#").trim().lowercase()
        if (key.isEmpty()) {
            return
        }
        update(context) { current ->
            val nextCovers = current.tagCustomCovers.toMutableMap()
            if (coverPath.isNullOrBlank()) {
                nextCovers.remove(key)
            } else {
                nextCovers[key] = coverPath
            }
            current.copy(tagCustomCovers = nextCovers)
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "tag_cover:$key")
    }

    fun setFavoriteTags(context: Context, tags: List<String>) {
        val cleaned = tags.map { it.trim().removePrefix("#").trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        update(context) { current ->
            val nextPool = (current.tagPool + cleaned).distinctBy { it.lowercase() }
            current.copy(favoriteTags = cleaned, tagPool = nextPool)
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "tags:favorites")
    }

    fun addTagToPool(context: Context, tag: String) {
        val clean = tag.trim().removePrefix("#").trim()
        if (clean.isEmpty()) {
            return
        }
        update(context) { current ->
            if (current.tagPool.any { it.equals(clean, ignoreCase = true) }) {
                current
            } else {
                current.copy(tagPool = current.tagPool + clean)
            }
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "tag:${clean.lowercase()}")
    }

    /** 指定タグを付与する楽曲セットを一括更新する（ジャケット複数選択用） */
    fun setTracksForTag(context: Context, tag: String, selectedTrackIds: Set<String>) {
        val clean = tag.trim().removePrefix("#").trim()
        if (clean.isEmpty()) {
            return
        }
        update(context) { current ->
            val nextPool = if (current.tagPool.none { it.equals(clean, ignoreCase = true) }) {
                current.tagPool + clean
            } else {
                current.tagPool
            }
            val updatedTracks = current.tracks.map { track ->
                val shouldHave = track.id in selectedTrackIds
                val hasCustom = track.tags.any { it.equals(clean, ignoreCase = true) }
                when {
                    shouldHave && !hasCustom -> track.copy(tags = track.tags + clean)
                    !shouldHave && hasCustom -> track.copy(
                        tags = track.tags.filterNot { it.equals(clean, ignoreCase = true) }
                    )
                    else -> track
                }
            }
            current.copy(tracks = updatedTracks, tagPool = nextPool)
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "tag:${clean.lowercase()}")
    }

    fun toggleFavorite(context: Context, trackId: String) {
        update(context) { current ->
            current.copy(
                tracks = current.tracks.map { track ->
                    if (track.id == trackId) track.copy(isFavorite = !track.isFavorite) else track
                }
            )
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "fav:$trackId")
    }

    /** 楽曲のユーザー編集タグを更新し、JSON保存および Google Drive 自動同期を予約する */
    fun updateTrackTags(context: Context, trackId: String, customTags: List<String>) {
        val cleaned = LinkedHashMap<String, String>()
        for (raw in customTags) {
            val tag = raw.trim().removePrefix("#").trim()
            if (tag.isNotEmpty()) {
                cleaned.putIfAbsent(tag.lowercase(), tag)
            }
        }
        val finalTags = cleaned.values.toList()
        val existing = _snapshot.value.tracks.firstOrNull { it.id == trackId }
        if (existing != null && existing.tags == finalTags) {
            return
        }
        update(context) { current ->
            current.copy(
                tracks = current.tracks.map { track ->
                    if (track.id == trackId) track.copy(tags = finalTags) else track
                }
            )
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "tags:$trackId")
        MusicPlayerController.syncLibrary(_snapshot.value.tracks)
    }

    /** 楽曲個別の背景色（null ならジャケットから自動抽出）を保存し Drive 自動同期を予約する */
    fun updateTrackBgColor(context: Context, trackId: String, bgColorArgb: Int?) {
        update(context) { current ->
            current.copy(
                tracks = current.tracks.map { track ->
                    if (track.id == trackId) track.copy(bgColorArgb = bgColorArgb) else track
                }
            )
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "bg:$trackId")
        MusicPlayerController.syncLibrary(_snapshot.value.tracks)
    }

    fun markPlayed(context: Context, trackId: String) {
        val now = System.currentTimeMillis()
        update(context, triggerAutoBackup = false) { current ->
            current.copy(
                tracks = current.tracks.map { track ->
                    if (track.id == trackId) track.copy(lastPlayedAtMs = now) else track
                }
            )
        }
    }

    fun deleteTrack(context: Context, trackId: String) {
        val target = _snapshot.value.tracks.firstOrNull { it.id == trackId }
        if (target != null) {
            runCatching { File(target.localPath).delete() }
            MusicFileHashCache.removePath(target.localPath)
            target.artPath?.let { path -> runCatching { File(path).delete() } }
            target.thumbPath?.let { path -> runCatching { File(path).delete() } }
        }
        update(context) { current ->
            current.copy(
                tracks = current.tracks.filterNot { it.id == trackId },
                playlists = current.playlists.map { pl ->
                    pl.copy(trackIds = pl.trackIds.filterNot { it == trackId })
                }
            )
        }
        CloudDirtyTracker.markDirty(context, SyncDomain.MUSIC, "track:$trackId")
    }

    fun createPlaylist(
        context: Context,
        name: String,
        subtitle: String = "",
        driveFolderId: String? = null,
        coverPath: String? = null,
        trackIds: List<String> = emptyList()
    ): MusicPlaylist {
        val created = MusicPlaylist(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifEmpty { "New Playlist" },
            subtitle = subtitle.trim(),
            coverPath = coverPath,
            driveFolderId = driveFolderId,
            trackIds = trackIds.distinct(),
            createdAtMs = System.currentTimeMillis()
        )
        update(context) { current ->
            current.copy(playlists = listOf(created) + current.playlists)
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "playlist:${created.id}")
        return created
    }

    /** Google Drive フォルダに対応するプレイリストを作成または曲を追加して更新する */
    fun upsertDrivePlaylist(
        context: Context,
        folderId: String,
        folderName: String,
        coverPath: String?,
        newTrackIds: List<String>
    ): MusicPlaylist {
        var result: MusicPlaylist? = null
        update(context) { current ->
            val existing = current.playlists.firstOrNull { it.driveFolderId == folderId }
            if (existing != null) {
                val mergedIds = (existing.trackIds + newTrackIds).distinct()
                val updated = existing.copy(
                    name = folderName.ifBlank { existing.name },
                    coverPath = coverPath ?: existing.coverPath,
                    trackIds = mergedIds
                )
                result = updated
                current.copy(
                    playlists = current.playlists.map { if (it.id == updated.id) updated else it }
                )
            } else {
                val created = MusicPlaylist(
                    id = UUID.randomUUID().toString(),
                    name = folderName.ifBlank { "Google Drive" },
                    subtitle = "Google Drive",
                    coverPath = coverPath,
                    driveFolderId = folderId,
                    trackIds = newTrackIds.distinct(),
                    createdAtMs = System.currentTimeMillis()
                )
                result = created
                current.copy(playlists = listOf(created) + current.playlists)
            }
        }
        return result!!
    }

    fun addTracksToPlaylist(context: Context, playlistId: String, trackIds: List<String>) {
        if (trackIds.isEmpty()) {
            return
        }
        update(context) { current ->
            current.copy(
                playlists = current.playlists.map { pl ->
                    if (pl.id == playlistId) {
                        pl.copy(trackIds = (pl.trackIds + trackIds).distinct())
                    } else {
                        pl
                    }
                }
            )
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "playlist:$playlistId")
    }

    fun removeTrackFromPlaylist(context: Context, playlistId: String, trackId: String) {
        update(context) { current ->
            current.copy(
                playlists = current.playlists.map { pl ->
                    if (pl.id == playlistId) {
                        pl.copy(trackIds = pl.trackIds.filterNot { it == trackId })
                    } else {
                        pl
                    }
                }
            )
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "playlist:$playlistId")
    }

    fun renamePlaylist(context: Context, playlistId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) {
            return
        }
        update(context) { current ->
            current.copy(
                playlists = current.playlists.map { pl ->
                    if (pl.id == playlistId) pl.copy(name = trimmed) else pl
                }
            )
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "playlist:$playlistId")
    }

    fun deletePlaylist(context: Context, playlistId: String) {
        update(context) { current ->
            current.copy(playlists = current.playlists.filterNot { it.id == playlistId })
        }
        CloudDirtyTracker.markAutoBackupDirty(context, "playlist:$playlistId")
    }

    /** クラウドのタグ・Favorite List 同期結果を安全に反映する（端末固有のローカルパス等は維持） */
    fun applyTagSyncSnapshot(context: Context, updated: MusicLibrarySnapshot) {
        update(context) { updated }
    }

    private fun update(
        context: Context,
        triggerAutoBackup: Boolean = true,
        transform: (MusicLibrarySnapshot) -> MusicLibrarySnapshot
    ) {
        val app = context.applicationContext
        val next = synchronized(lock) {
            if (!loaded) {
                ensureLoaded(app)
            }
            val updated = transform(_snapshot.value)
            _snapshot.value = updated
            updated
        }
        // Coalesce disk serialization off the caller thread so UI playback never stalls on FUSE I/O.
        enqueuePersist(app, next)
        if (triggerAutoBackup) {
            DriveBackupSync.scheduleAutoBackupIfEnabled(app)
        }
    }

    // 連続更新（無音解析・再生履歴・一括編集）を 800ms デバウンスで 1 回の書込へ合流させる
    private fun enqueuePersist(app: Context, snapshot: MusicLibrarySnapshot) {
        pendingPersist.set(app to snapshot)
        synchronized(persistLock) {
            scheduledPersist?.cancel(false)
            scheduledPersist = persistExecutor.schedule(
                { drainPendingPersist() },
                PERSIST_DEBOUNCE_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    /** 遅延中のディスク保存を即座に確定させる（テスト・明示フラッシュ用） */
    internal fun flushPersistNow() {
        synchronized(persistLock) {
            scheduledPersist?.cancel(false)
            scheduledPersist = null
        }
        runCatching {
            persistExecutor.submit { drainPendingPersist() }.get()
        }
    }

    internal fun persistWriteCountForTest(): Int = persistWriteCount.get()

    private fun cancelPendingPersist() {
        pendingPersist.set(null)
        synchronized(persistLock) {
            scheduledPersist?.cancel(false)
            scheduledPersist = null
        }
    }

    private fun drainPendingPersist() {
        while (true) {
            val item = pendingPersist.getAndSet(null) ?: break
            runCatching {
                val json = serializeSnapshot(item.second)
                AtomicFiles.writeUtf8(libraryFile(item.first), json)
                AtomicFiles.writeUtf8(libraryBackupFile(item.first), json)
                persistWriteCount.incrementAndGet()
            }
        }
    }

    private fun musicRoot(context: Context): File = PersistentStorageResolver.musicDir(context)
    private fun libraryFile(context: Context): File = File(musicRoot(context), FILE_LIBRARY)
    private fun libraryBackupFile(context: Context): File = File(musicRoot(context), FILE_LIBRARY_BACKUP)

    private fun serializeSnapshot(snapshot: MusicLibrarySnapshot): String {
        val root = JSONObject()
        root.put("tracks", JSONArray().apply {
            snapshot.tracks.forEach { t ->
                put(JSONObject().apply {
                    put("id", t.id)
                    put("driveFileId", t.driveFileId ?: JSONObject.NULL)
                    put("title", t.title)
                    put("artist", t.artist)
                    put("album", t.album)
                    put("durationMs", t.durationMs)
                    put("localPath", t.localPath)
                    put("artPath", t.artPath ?: JSONObject.NULL)
                    put("thumbPath", t.thumbPath ?: JSONObject.NULL)
                    put("driveFolderId", t.driveFolderId ?: JSONObject.NULL)
                    put("isFavorite", t.isFavorite)
                    put("addedAtMs", t.addedAtMs)
                    put("lastPlayedAtMs", t.lastPlayedAtMs)
                    put("tags", JSONArray(t.tags))
                    put("bgColorArgb", t.bgColorArgb ?: JSONObject.NULL)
                    put("loopEnabled", t.loopEnabled)
                    put("loopStartMs", t.loopStartMs)
                    put("loopEndMs", t.loopEndMs)
                    put("titleEditedLocally", t.titleEditedLocally)
                    put("leadingSilenceMs", t.leadingSilenceMs)
                    put("artDriveFileId", t.artDriveFileId ?: JSONObject.NULL)
                    put("artMd5", t.artMd5 ?: JSONObject.NULL)
                })
            }
        })
        root.put("playlists", JSONArray().apply {
            snapshot.playlists.forEach { p ->
                put(JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("subtitle", p.subtitle)
                    put("coverPath", p.coverPath ?: JSONObject.NULL)
                    put("driveFolderId", p.driveFolderId ?: JSONObject.NULL)
                    put("trackIds", JSONArray(p.trackIds))
                    put("createdAtMs", p.createdAtMs)
                })
            }
        })
        root.put("driveFolders", JSONArray().apply {
            snapshot.driveFolders.forEach { f ->
                put(JSONObject().apply {
                    put("folderId", f.folderId)
                    put("url", f.url)
                    put("name", f.name)
                    put("lastSyncedAtMs", f.lastSyncedAtMs)
                })
            }
        })
        root.put("favoriteTags", JSONArray(snapshot.favoriteTags))
        root.put("favoriteListTags", JSONArray(snapshot.favoriteListTags))
        root.put("tagPool", JSONArray(snapshot.tagPool))
        root.put("tagTrackOrders", JSONObject().apply {
            snapshot.tagTrackOrders.forEach { (k, ids) ->
                put(k, JSONArray(ids))
            }
        })
        root.put("tagCustomCovers", JSONObject().apply {
            snapshot.tagCustomCovers.forEach { (k, path) ->
                put(k, path)
            }
        })
        return root.toString()
    }

    private fun parseSnapshot(raw: String): MusicLibrarySnapshot {
        return try {
            val root = JSONObject(raw)
            val tracks = mutableListOf<MusicTrack>()
            val tracksArr = root.optJSONArray("tracks")
            if (tracksArr != null) {
                for (i in 0 until tracksArr.length()) {
                    val o = tracksArr.optJSONObject(i) ?: continue
                    val tagsArr = o.optJSONArray("tags")
                    val parsedTags = mutableListOf<String>()
                    if (tagsArr != null) {
                        for (j in 0 until tagsArr.length()) {
                            val tag = tagsArr.optString(j).trim()
                            if (tag.isNotEmpty()) {
                                parsedTags.add(tag)
                            }
                        }
                    }
                    val bgColorObj = o.opt("bgColorArgb")
                    val parsedBgColor = if (bgColorObj is Number) bgColorObj.toInt() else null
                    tracks.add(
                        MusicTrack(
                            id = o.optString("id"),
                            driveFileId = o.optString("driveFileId").takeIf { it.isNotEmpty() && it != "null" },
                            title = o.optString("title"),
                            artist = o.optString("artist"),
                            album = o.optString("album"),
                            durationMs = o.optLong("durationMs", 0L),
                            localPath = o.optString("localPath"),
                            artPath = o.optString("artPath").takeIf { it.isNotEmpty() && it != "null" },
                            thumbPath = o.optString("thumbPath").takeIf { it.isNotEmpty() && it != "null" },
                            driveFolderId = o.optString("driveFolderId").takeIf { it.isNotEmpty() && it != "null" },
                            isFavorite = o.optBoolean("isFavorite", false),
                            addedAtMs = o.optLong("addedAtMs", 0L),
                            lastPlayedAtMs = o.optLong("lastPlayedAtMs", 0L),
                            tags = parsedTags,
                            bgColorArgb = parsedBgColor,
                            loopEnabled = o.optBoolean("loopEnabled", false),
                            loopStartMs = o.optLong("loopStartMs", 0L),
                            loopEndMs = o.optLong("loopEndMs", 0L),
                            titleEditedLocally = o.optBoolean("titleEditedLocally", false),
                            leadingSilenceMs = o.optLong(
                                "leadingSilenceMs",
                                MusicLeadingSilencePolicy.UNANALYZED_MS
                            ),
                            artDriveFileId = o.optString("artDriveFileId").takeIf { it.isNotEmpty() && it != "null" },
                            artMd5 = o.optString("artMd5").takeIf { it.isNotEmpty() && it != "null" }
                        )
                    )
                }
            }

            val playlists = mutableListOf<MusicPlaylist>()
            val playlistsArr = root.optJSONArray("playlists")
            if (playlistsArr != null) {
                for (i in 0 until playlistsArr.length()) {
                    val o = playlistsArr.optJSONObject(i) ?: continue
                    val idsArr = o.optJSONArray("trackIds")
                    val trackIds = mutableListOf<String>()
                    if (idsArr != null) {
                        for (j in 0 until idsArr.length()) {
                            val id = idsArr.optString(j)
                            if (id.isNotEmpty()) {
                                trackIds.add(id)
                            }
                        }
                    }
                    playlists.add(
                        MusicPlaylist(
                            id = o.optString("id"),
                            name = o.optString("name"),
                            subtitle = o.optString("subtitle"),
                            coverPath = o.optString("coverPath").takeIf { it.isNotEmpty() && it != "null" },
                            driveFolderId = o.optString("driveFolderId").takeIf { it.isNotEmpty() && it != "null" },
                            trackIds = trackIds,
                            createdAtMs = o.optLong("createdAtMs", 0L)
                        )
                    )
                }
            }

            val driveFolders = mutableListOf<DriveFolderSource>()
            val foldersArr = root.optJSONArray("driveFolders")
            if (foldersArr != null) {
                for (i in 0 until foldersArr.length()) {
                    val o = foldersArr.optJSONObject(i) ?: continue
                    driveFolders.add(
                        DriveFolderSource(
                            folderId = o.optString("folderId"),
                            url = o.optString("url"),
                            name = o.optString("name"),
                            lastSyncedAtMs = o.optLong("lastSyncedAtMs", 0L)
                        )
                    )
                }
            }

            val favTags = mutableListOf<String>()
            val favArr = root.optJSONArray("favoriteTags")
            if (favArr != null) {
                for (i in 0 until favArr.length()) {
                    val t = favArr.optString(i).trim()
                    if (t.isNotEmpty()) {
                        favTags.add(t)
                    }
                }
            }
            val favListTags = mutableListOf<String>()
            val favListArr = root.optJSONArray("favoriteListTags")
            if (favListArr != null) {
                for (i in 0 until favListArr.length()) {
                    val t = favListArr.optString(i).trim()
                    if (t.isNotEmpty()) {
                        favListTags.add(t)
                    }
                }
            }
            val poolTags = mutableListOf<String>()
            val poolArr = root.optJSONArray("tagPool")
            if (poolArr != null) {
                for (i in 0 until poolArr.length()) {
                    val t = poolArr.optString(i).trim()
                    if (t.isNotEmpty()) {
                        poolTags.add(t)
                    }
                }
            }

            val tagTrackOrders = LinkedHashMap<String, List<String>>()
            val ordersObj = root.optJSONObject("tagTrackOrders")
            if (ordersObj != null) {
                val keys = ordersObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val arr = ordersObj.optJSONArray(key) ?: continue
                    val ids = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val id = arr.optString(i).trim()
                        if (id.isNotEmpty()) {
                            ids.add(id)
                        }
                    }
                    if (ids.isNotEmpty()) {
                        tagTrackOrders[key] = ids
                    }
                }
            }
            val tagCustomCovers = LinkedHashMap<String, String>()
            val coversObj = root.optJSONObject("tagCustomCovers")
            if (coversObj != null) {
                val keys = coversObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val path = coversObj.optString(key).trim()
                    if (path.isNotEmpty()) {
                        tagCustomCovers[key] = path
                    }
                }
            }

            MusicLibrarySnapshot(
                tracks = tracks,
                playlists = playlists,
                driveFolders = driveFolders,
                favoriteTags = favTags,
                favoriteListTags = favListTags,
                tagPool = poolTags,
                tagTrackOrders = tagTrackOrders,
                tagCustomCovers = tagCustomCovers
            )
        } catch (_: Exception) {
            MusicLibrarySnapshot()
        }
    }
}
