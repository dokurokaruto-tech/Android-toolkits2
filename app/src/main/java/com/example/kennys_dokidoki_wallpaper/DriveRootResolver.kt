package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class DriveRootLayout(
    val rootFolderId: String,
    val rootFolderName: String,
    val musicFolderId: String? = null,
    val musicFolderName: String? = null,
    val userDataFolderId: String? = null,
    val snapshotsFolderId: String? = null,
    val imagesMediaFolderId: String? = null,
    val thumbsMediaFolderId: String? = null,
    val diaryMediaFolderId: String? = null,
    val musicMetaFolderId: String? = null
)

/**
 * Google Drive のルートフォルダ（例: My digital record）を 1 箇所だけ選択すれば、
 * 配下の音楽 (`LunarTune music data`)・イラスト (`user data/images/media`)・
 * サムネイル (`user data/thumbnails/media`)・設定/スナップショット (`user data/snapshots`) を
 * すべて包括的に解決するリゾルバ。
 */
internal object DriveRootResolver {

    private const val PREFS_NAME = "persistent_storage_prefs"
    private const val KEY_ROOT_ID = "drive_root_folder_id"
    private const val KEY_ROOT_NAME = "drive_root_folder_name"
    private const val KEY_MUSIC_ID = "drive_resolved_music_id"
    private const val KEY_IMAGES_ID = "drive_resolved_images_media_id"
    private const val KEY_THUMBS_ID = "drive_resolved_thumbs_media_id"
    private const val KEY_SNAPSHOTS_ID = "drive_resolved_snapshots_id"

    private const val DIR_MUSIC_EXACT = "lunartune music data"
    private const val DIR_USER_DATA_EXACT = "user data"
    private const val DIR_IMAGES = "images"
    private const val DIR_THUMBS = "thumbnails"
    private const val DIR_SNAPSHOTS = "snapshots"
    private const val DIR_DIARY = "diary"
    private const val DIR_MUSIC_META = "music"
    private const val DIR_MEDIA = "media"

    fun getRootFolder(context: Context): Pair<String, String>? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val id = prefs.getString(KEY_ROOT_ID, "").orEmpty().trim()
        if (id.isEmpty()) {
            return null
        }
        val name = prefs.getString(KEY_ROOT_NAME, "").orEmpty().trim().ifEmpty { "My digital record" }
        return id to name
    }

    fun getRootFolderId(context: Context): String? = getRootFolder(context)?.first

    fun getCachedImagesMediaFolderId(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_IMAGES_ID, null)?.takeIf { it.isNotBlank() }

    fun getCachedThumbsMediaFolderId(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_THUMBS_ID, null)?.takeIf { it.isNotBlank() }

    fun saveRootFolder(
        context: Context,
        rootFolderId: String,
        rootFolderName: String,
        persistToExternal: Boolean = true
    ) {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_ROOT_ID, rootFolderId.trim())
            .putString(KEY_ROOT_NAME, rootFolderName.trim().ifEmpty { "My digital record" })
            .apply()
        if (persistToExternal) {
            PersistentSyncConfigStore.saveCurrentConfig(app)
        }
    }

    fun saveResolvedLayout(context: Context, layout: DriveRootLayout) {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_ROOT_ID, layout.rootFolderId)
            .putString(KEY_ROOT_NAME, layout.rootFolderName)
            .putString(KEY_MUSIC_ID, layout.musicFolderId.orEmpty())
            .putString(KEY_IMAGES_ID, layout.imagesMediaFolderId.orEmpty())
            .putString(KEY_THUMBS_ID, layout.thumbsMediaFolderId.orEmpty())
            .putString(KEY_SNAPSHOTS_ID, layout.snapshotsFolderId.orEmpty())
            .apply()
        val resolvedMusicId = layout.musicFolderId
        if (!resolvedMusicId.isNullOrBlank()) {
            MusicLibraryStore.replaceDriveFolder(
                context = app,
                folderId = resolvedMusicId,
                url = MusicDrivePolicy.folderShareUrl(resolvedMusicId),
                name = layout.musicFolderName.orEmpty().ifBlank { "LunarTune music data" }
            )
        }
        PersistentSyncConfigStore.saveCurrentConfig(app)
    }

    internal fun matchMusicSubfolder(subfolders: List<Pair<String, String>>): Pair<String, String>? {
        val exact = subfolders.firstOrNull { it.second.trim().equals(DIR_MUSIC_EXACT, ignoreCase = true) }
        if (exact != null) {
            return exact
        }
        return subfolders.firstOrNull {
            val n = it.second.trim().lowercase()
            n.contains("lunartune") || n == "music" || n.contains("music data")
        }
    }

    internal fun matchUserDataSubfolder(subfolders: List<Pair<String, String>>): Pair<String, String>? {
        val exact = subfolders.firstOrNull { it.second.trim().equals(DIR_USER_DATA_EXACT, ignoreCase = true) }
        if (exact != null) {
            return exact
        }
        return subfolders.firstOrNull {
            val n = it.second.trim().lowercase()
            n == "userdata" || n == "user_data"
        }
    }

    /** 指定されたルートフォルダ配下の音声・イラスト・サムネ・スナップショット各フォルダを自動解決する */
    suspend fun resolveLayout(
        accessToken: String,
        rootFolderId: String,
        rootFolderName: String = "My digital record"
    ): DriveRootLayout = withContext(Dispatchers.IO) {
        val topSubs = runCatching {
            GoogleDriveClient.listSubfoldersDirect(accessToken, rootFolderId)
        }.getOrDefault(emptyList())

        val musicPair = matchMusicSubfolder(topSubs)
        val userDataPair = matchUserDataSubfolder(topSubs)

        var snapshotsId: String? = null
        var imagesMediaId: String? = null
        var thumbsMediaId: String? = null
        var diaryMediaId: String? = null
        var musicMetaId: String? = null

        if (userDataPair != null) {
            val udSubs = runCatching {
                GoogleDriveClient.listSubfoldersDirect(accessToken, userDataPair.first)
            }.getOrDefault(emptyList())

            snapshotsId = findByName(udSubs, DIR_SNAPSHOTS)
            musicMetaId = findByName(udSubs, DIR_MUSIC_META)

            val imagesId = findByName(udSubs, DIR_IMAGES)
            if (imagesId != null) {
                val imgSubs = runCatching {
                    GoogleDriveClient.listSubfoldersDirect(accessToken, imagesId)
                }.getOrDefault(emptyList())
                imagesMediaId = findByName(imgSubs, DIR_MEDIA) ?: imagesId
            }

            val thumbsId = findByName(udSubs, DIR_THUMBS)
            if (thumbsId != null) {
                val thSubs = runCatching {
                    GoogleDriveClient.listSubfoldersDirect(accessToken, thumbsId)
                }.getOrDefault(emptyList())
                thumbsMediaId = findByName(thSubs, DIR_MEDIA) ?: thumbsId
            }

            val diaryId = findByName(udSubs, DIR_DIARY)
            if (diaryId != null) {
                val dSubs = runCatching {
                    GoogleDriveClient.listSubfoldersDirect(accessToken, diaryId)
                }.getOrDefault(emptyList())
                diaryMediaId = findByName(dSubs, DIR_MEDIA) ?: diaryId
            }
        }

        DriveRootLayout(
            rootFolderId = rootFolderId,
            rootFolderName = rootFolderName,
            musicFolderId = musicPair?.first,
            musicFolderName = musicPair?.second,
            userDataFolderId = userDataPair?.first,
            snapshotsFolderId = snapshotsId,
            imagesMediaFolderId = imagesMediaId,
            thumbsMediaFolderId = thumbsMediaId,
            diaryMediaFolderId = diaryMediaId,
            musicMetaFolderId = musicMetaId
        )
    }

    private fun findByName(subs: List<Pair<String, String>>, target: String): String? {
        return subs.firstOrNull { it.second.trim().equals(target, ignoreCase = true) }?.first
    }
}
