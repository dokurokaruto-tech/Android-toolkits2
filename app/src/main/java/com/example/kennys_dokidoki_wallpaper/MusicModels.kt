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
    val lastPlayedAtMs: Long = 0L
)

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
    val driveFolders: List<DriveFolderSource> = emptyList()
) {
    fun favoriteTracks(): List<MusicTrack> = tracks.filter { it.isFavorite }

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
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF
)
