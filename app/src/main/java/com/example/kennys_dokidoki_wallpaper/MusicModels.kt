package com.example.kennys_dokidoki_wallpaper

/**
 * ミュージック機能のドメインモデル定義。
 *
 *   Google Drive フォルダ (DriveFolderSource)
 *     └── リモート項目 (DriveRemoteEntry: AUDIO / FOLDER / IMAGE)
 *           └── DL済み楽曲 (MusicTrack) ──▶ プレイリスト (MusicPlaylist)
 */
enum class DriveEntryKind {
    AUDIO,
    FOLDER,
    IMAGE,
    OTHER
}

enum class RepeatMode {
    OFF,
    ALL,
    ONE
}

enum class PlaybackMode {
    REPEAT_ALL,
    REPEAT_ONE,
    SHUFFLE
}

data class DriveRemoteEntry(
    val id: String,
    val name: String,
    val kind: DriveEntryKind
)

data class DriveFolderListing(
    val folderId: String,
    val folderName: String,
    val entries: List<DriveRemoteEntry>
) {
    fun audioEntries(): List<DriveRemoteEntry> = entries.filter { it.kind == DriveEntryKind.AUDIO }
    fun folderEntries(): List<DriveRemoteEntry> = entries.filter { it.kind == DriveEntryKind.FOLDER }
    fun coverEntry(): DriveRemoteEntry? {
        val images = entries.filter { it.kind == DriveEntryKind.IMAGE }
        return images.firstOrNull { entry ->
            val lower = entry.name.lowercase()
            lower.startsWith("cover.") || lower.startsWith("folder.") || lower.startsWith("album.")
        } ?: images.firstOrNull()
    }
}

data class DriveFolderSource(
    val folderId: String,
    val url: String,
    val name: String,
    val lastSyncedAtMs: Long
)

data class MusicTrack(
    val id: String,
    val driveFileId: String?,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val localPath: String,
    val artPath: String?,
    val thumbPath: String? = null,
    val driveFolderId: String?,
    val isFavorite: Boolean = false,
    val addedAtMs: Long = 0L,
    val lastPlayedAtMs: Long = 0L,
    val tags: List<String> = emptyList(),
    val bgColorArgb: Int? = null,
    val loopEnabled: Boolean = false,
    val loopStartMs: Long = 0L,
    val loopEndMs: Long = 0L,
    val titleEditedLocally: Boolean = false,
    val isEphemeralStream: Boolean = false,
    val leadingSilenceMs: Long = MusicLeadingSilencePolicy.UNANALYZED_MS,
    val artDriveFileId: String? = null,
    val artMd5: String? = null
) {
    fun hasValidCustomLoop(): Boolean =
        loopEnabled && loopStartMs >= 0L && loopEndMs > loopStartMs + 200L
    /** 歌手名・アルバム名から自動付与される音楽タグ（曲名と同一のものは除外） */
    fun autoTags(): List<String> {
        val result = ArrayList<String>(2)
        val cleanArtist = artist.trim()
        if (isMeaningfulMetaTag(cleanArtist) && !matchesTrackTitle(cleanArtist)) {
            result.add(cleanArtist)
        }
        val cleanAlbum = album.trim()
        if (isMeaningfulMetaTag(cleanAlbum) &&
            !matchesTrackTitle(cleanAlbum) &&
            result.none { it.equals(cleanAlbum, ignoreCase = true) }
        ) {
            result.add(cleanAlbum)
        }
        return result
    }

    /** 自動タグ（歌手・アルバム）＋ユーザー編集タグの重複なし一覧（曲名そのものは除外） */
    fun effectiveTags(): List<String> {
        val merged = LinkedHashMap<String, String>()
        for (t in tags) {
            val clean = t.trim()
            if (clean.isNotEmpty() && !matchesTrackTitle(clean)) {
                merged.putIfAbsent(clean.lowercase(), clean)
            }
        }
        for (t in autoTags()) {
            merged.putIfAbsent(t.lowercase(), t)
        }
        return merged.values.toList()
    }

    fun hasTag(tag: String): Boolean {
        val target = tag.trim()
        if (target.isEmpty()) {
            return false
        }
        return effectiveTags().any { it.equals(target, ignoreCase = true) }
    }

    private fun matchesTrackTitle(value: String): Boolean {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) {
            return false
        }
        return value.trim().equals(cleanTitle, ignoreCase = true)
    }

    private fun isMeaningfulMetaTag(value: String): Boolean {
        if (value.isBlank()) {
            return false
        }
        val lower = value.lowercase()
        return lower != "unknown" &&
            lower != "unknown artist" &&
            lower != "unknown album" &&
            lower != "不明"
    }
}

data class MusicPlaylist(
    val id: String,
    val name: String,
    val subtitle: String,
    val coverPath: String?,
    val driveFolderId: String?,
    val trackIds: List<String>,
    val createdAtMs: Long
)

data class MusicLibrarySnapshot(
    val tracks: List<MusicTrack> = emptyList(),
    val playlists: List<MusicPlaylist> = emptyList(),
    val driveFolders: List<DriveFolderSource> = emptyList(),
    val favoriteTags: List<String> = emptyList(),
    val favoriteListTags: List<String> = emptyList(),
    val tagPool: List<String> = emptyList(),
    val tagTrackOrders: Map<String, List<String>> = emptyMap(),
    val tagCustomCovers: Map<String, String> = emptyMap()
) {
    fun favoriteTracks(): List<MusicTrack> = tracks.filter { it.isFavorite }

    fun tracksWithTag(tag: String): List<MusicTrack> {
        val matched = tracks.filter { it.hasTag(tag) }
        val savedOrder = tagTrackOrders[tag.trim().lowercase()] ?: return matched
        if (savedOrder.isEmpty()) {
            return matched
        }
        val orderMap = HashMap<String, Int>(savedOrder.size)
        savedOrder.forEachIndexed { idx, id -> orderMap.putIfAbsent(id, idx) }
        return matched.sortedBy { orderMap[it.id] ?: Int.MAX_VALUE }
    }

    fun isFavoriteTag(tag: String): Boolean {
        val clean = tag.trim()
        if (clean.isEmpty()) {
            return false
        }
        return favoriteTags.any { it.equals(clean, ignoreCase = true) }
    }

    fun isInFavoriteList(tag: String): Boolean {
        val clean = tag.trim()
        if (clean.isEmpty()) {
            return false
        }
        return favoriteListTags.any { it.equals(clean, ignoreCase = true) }
    }

    fun customCoverPathForTag(tag: String): String? {
        val path = tagCustomCovers[tag.trim().lowercase()] ?: return null
        return if (path.isNotBlank() && java.io.File(path).isFile) path else null
    }

    fun coverPathForTag(tag: String): String? {
        customCoverPathForTag(tag)?.let { return it }
        val matched = tracksWithTag(tag)
        return matched.firstOrNull { !it.artPath.isNullOrBlank() }?.artPath
            ?: matched.firstOrNull { !it.thumbPath.isNullOrBlank() }?.thumbPath
    }

    fun allCustomTags(): List<String> {
        val set = LinkedHashMap<String, String>()
        for (tag in favoriteTags) {
            val clean = tag.trim()
            if (clean.isNotEmpty()) {
                set.putIfAbsent(clean.lowercase(), clean)
            }
        }
        for (tag in tagPool) {
            val clean = tag.trim()
            if (clean.isNotEmpty()) {
                set.putIfAbsent(clean.lowercase(), clean)
            }
        }
        for (track in tracks) {
            for (tag in track.tags) {
                val clean = tag.trim()
                if (clean.isNotEmpty()) {
                    set.putIfAbsent(clean.lowercase(), clean)
                }
            }
        }
        return set.values.sortedWith(
            compareByDescending<String> { isFavoriteTag(it) }
                .thenBy { it.lowercase() }
        )
    }

    /** 全タグプール（お気に入りタグ最優先 → 曲数降順 → 名前順）を返す */
    fun allTagsWithCount(): List<Pair<String, Int>> {
        val favOrder = HashMap<String, Int>()
        favoriteTags.forEachIndexed { idx, tag ->
            val clean = tag.trim()
            if (clean.isNotEmpty()) {
                favOrder.putIfAbsent(clean.lowercase(), idx)
            }
        }
        val displayNames = LinkedHashMap<String, String>()
        val counts = HashMap<String, Int>()

        for (tag in favoriteTags) {
            val clean = tag.trim()
            if (clean.isNotEmpty()) {
                val key = clean.lowercase()
                displayNames.putIfAbsent(key, clean)
                counts.putIfAbsent(key, 0)
            }
        }
        for (tag in tagPool) {
            val clean = tag.trim()
            if (clean.isNotEmpty()) {
                val key = clean.lowercase()
                displayNames.putIfAbsent(key, clean)
                counts.putIfAbsent(key, 0)
            }
        }
        for (track in tracks) {
            for (tag in track.effectiveTags()) {
                val key = tag.lowercase()
                displayNames.putIfAbsent(key, tag)
                counts[key] = (counts[key] ?: 0) + 1
            }
        }
        return counts.entries
            .sortedWith(
                compareBy<Map.Entry<String, Int>> { favOrder[it.key] ?: Int.MAX_VALUE }
                    .thenByDescending { it.value }
                    .thenBy { it.key }
            )
            .map { (key, count) -> (displayNames[key] ?: key) to count }
    }

    fun tracksForPlaylist(playlist: MusicPlaylist): List<MusicTrack> {
        val byId = tracks.associateBy { it.id }
        return playlist.trackIds.mapNotNull { byId[it] }
    }

    fun coverPathForPlaylist(playlist: MusicPlaylist): String? {
        if (!playlist.coverPath.isNullOrBlank()) {
            return playlist.coverPath
        }
        return tracksForPlaylist(playlist).firstOrNull { !it.artPath.isNullOrBlank() }?.artPath
    }
}

data class MusicPlaybackState(
    val currentTrack: MusicTrack? = null,
    val queue: List<MusicTrack> = emptyList(),
    val queueIndex: Int = -1,
    val queueLabel: String = "Local Songs",
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackMode: PlaybackMode = PlaybackMode.REPEAT_ALL,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.ALL
)
