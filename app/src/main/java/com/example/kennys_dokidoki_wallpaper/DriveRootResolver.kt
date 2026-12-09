package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

internal enum class LayoutFetchMode {
    USE_CACHE,
    FORCE_REFRESH
}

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
    val musicMetaFolderId: String? = null,
    val threeJsWorksFolderId: String? = null,
    val scriptsFolderId: String? = null
)

/**
 * Google Drive のルートフォルダ（例: My digital record）を 1 箇所だけ選択すれば、
 * 配下の音楽 (`LunarTune music data`)・イラスト (`user data/images/media`)・
 * サムネイル (`user data/thumbnails/media`)・設定/スナップショット (`user data/snapshots`) を
 * すべて包括的に解決し、永続キャッシュするリゾルバ。
 */
internal object DriveRootResolver {

    private const val PREFS_NAME = "persistent_storage_prefs"
    private const val KEY_ROOT_ID = "drive_root_folder_id"
    private const val KEY_ROOT_NAME = "drive_root_folder_name"
    private const val KEY_LAYOUT_ROOT_ID = "drive_resolved_layout_root_id"
    private const val KEY_MUSIC_ID = "drive_resolved_music_id"
    private const val KEY_MUSIC_NAME = "drive_resolved_music_name"
    private const val KEY_USER_DATA_ID = "drive_resolved_user_data_id"
    private const val KEY_IMAGES_ID = "drive_resolved_images_media_id"
    private const val KEY_THUMBS_ID = "drive_resolved_thumbs_media_id"
    private const val KEY_DIARY_ID = "drive_resolved_diary_media_id"
    private const val KEY_MUSIC_META_ID = "drive_resolved_music_meta_id"
    private const val KEY_SNAPSHOTS_ID = "drive_resolved_snapshots_id"
    private const val KEY_THREEJS_WORKS_ID = "drive_resolved_threejs_works_id"
    private const val KEY_SCRIPTS_ID = "drive_resolved_scripts_id"

    private const val DIR_MUSIC_EXACT = "lunartune music data"
    private const val DIR_USER_DATA_EXACT = "user data"
    private const val DIR_THREEJS_WORKS_DEFAULT = "ThreeJsWorks"
    private const val DIR_SCRIPTS_DEFAULT = "scripts"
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

    fun getCachedThreeJsWorksFolderId(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_THREEJS_WORKS_ID, null)?.takeIf { it.isNotBlank() }

    fun getCachedScriptsFolderId(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SCRIPTS_ID, null)?.takeIf { it.isNotBlank() }

    /** 指定 rootFolderId に対する解決済みレイアウトキャッシュを返す（未解決なら null） */
    fun getCachedLayout(context: Context, rootFolderId: String): DriveRootLayout? {
        val cleanRootId = rootFolderId.trim()
        if (cleanRootId.isEmpty()) {
            return null
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedRootId = prefs.getString(KEY_LAYOUT_ROOT_ID, "").orEmpty().trim()
        if (cachedRootId != cleanRootId) {
            return null
        }
        val musicId = prefs.getString(KEY_MUSIC_ID, null)?.takeIf { it.isNotBlank() }
        val userDataId = prefs.getString(KEY_USER_DATA_ID, null)?.takeIf { it.isNotBlank() }
        val snapshotsId = prefs.getString(KEY_SNAPSHOTS_ID, null)?.takeIf { it.isNotBlank() }
        val imagesId = prefs.getString(KEY_IMAGES_ID, null)?.takeIf { it.isNotBlank() }
        val thumbsId = prefs.getString(KEY_THUMBS_ID, null)?.takeIf { it.isNotBlank() }
        val diaryId = prefs.getString(KEY_DIARY_ID, null)?.takeIf { it.isNotBlank() }
        val musicMetaId = prefs.getString(KEY_MUSIC_META_ID, null)?.takeIf { it.isNotBlank() }
        val threeJsWorksId = prefs.getString(KEY_THREEJS_WORKS_ID, null)?.takeIf { it.isNotBlank() }
        val scriptsId = prefs.getString(KEY_SCRIPTS_ID, null)?.takeIf { it.isNotBlank() }
        if (musicId == null && imagesId == null && thumbsId == null && userDataId == null && threeJsWorksId == null) {
            return null
        }
        val rootName = prefs.getString(KEY_ROOT_NAME, "").orEmpty().trim().ifEmpty { "My digital record" }
        val musicName = prefs.getString(KEY_MUSIC_NAME, null)?.takeIf { it.isNotBlank() }
        return DriveRootLayout(
            rootFolderId = cleanRootId,
            rootFolderName = rootName,
            musicFolderId = musicId,
            musicFolderName = musicName,
            userDataFolderId = userDataId,
            snapshotsFolderId = snapshotsId,
            imagesMediaFolderId = imagesId,
            thumbsMediaFolderId = thumbsId,
            diaryMediaFolderId = diaryId,
            musicMetaFolderId = musicMetaId,
            threeJsWorksFolderId = threeJsWorksId,
            scriptsFolderId = scriptsId
        )
    }

    fun saveRootFolder(
        context: Context,
        rootFolderId: String,
        rootFolderName: String,
        persistToExternal: Boolean = true
    ) {
        val app = context.applicationContext
        val cleanId = rootFolderId.trim()
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prevLayoutRoot = prefs.getString(KEY_LAYOUT_ROOT_ID, "").orEmpty().trim()
        val editor = prefs.edit()
            .putString(KEY_ROOT_ID, cleanId)
            .putString(KEY_ROOT_NAME, rootFolderName.trim().ifEmpty { "My digital record" })
        if (prevLayoutRoot != cleanId) {
            editor.remove(KEY_LAYOUT_ROOT_ID)
        }
        editor.apply()
        if (persistToExternal) {
            PersistentSyncConfigStore.saveCurrentConfig(app)
        }
    }

    fun saveResolvedLayout(context: Context, layout: DriveRootLayout) {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_ROOT_ID, layout.rootFolderId)
            .putString(KEY_ROOT_NAME, layout.rootFolderName)
            .putString(KEY_LAYOUT_ROOT_ID, layout.rootFolderId)
            .putString(KEY_MUSIC_ID, layout.musicFolderId.orEmpty())
            .putString(KEY_MUSIC_NAME, layout.musicFolderName.orEmpty())
            .putString(KEY_USER_DATA_ID, layout.userDataFolderId.orEmpty())
            .putString(KEY_IMAGES_ID, layout.imagesMediaFolderId.orEmpty())
            .putString(KEY_THUMBS_ID, layout.thumbsMediaFolderId.orEmpty())
            .putString(KEY_DIARY_ID, layout.diaryMediaFolderId.orEmpty())
            .putString(KEY_MUSIC_META_ID, layout.musicMetaFolderId.orEmpty())
            .putString(KEY_SNAPSHOTS_ID, layout.snapshotsFolderId.orEmpty())
            .putString(KEY_THREEJS_WORKS_ID, layout.threeJsWorksFolderId.orEmpty())
            .putString(KEY_SCRIPTS_ID, layout.scriptsFolderId.orEmpty())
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

    /** キャッシュ済みのフォルダ構成があれば即返し、未キャッシュ時のみ Drive API で解決・保存する */
    suspend fun resolveLayoutCached(
        context: Context,
        accessToken: String,
        rootFolderId: String,
        rootFolderName: String = "My digital record",
        mode: LayoutFetchMode = LayoutFetchMode.USE_CACHE
    ): DriveRootLayout {
        val app = context.applicationContext
        if (mode == LayoutFetchMode.USE_CACHE) {
            val cached = getCachedLayout(app, rootFolderId)
            if (cached != null) {
                return cached
            }
        }
        val resolved = resolveLayout(accessToken, rootFolderId, rootFolderName)
        if (!resolved.musicFolderId.isNullOrBlank() ||
            !resolved.imagesMediaFolderId.isNullOrBlank() ||
            !resolved.userDataFolderId.isNullOrBlank()
        ) {
            saveResolvedLayout(app, resolved)
        }
        return resolved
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

    internal fun matchThreeJsWorksSubfolder(subfolders: List<Pair<String, String>>): Pair<String, String>? {
        val exact = subfolders.firstOrNull { it.second.trim().equals(DIR_THREEJS_WORKS_DEFAULT, ignoreCase = true) }
        if (exact != null) {
            return exact
        }
        return subfolders.firstOrNull {
            val n = it.second.trim().lowercase()
            n == "threejs_works" || n == "three.js works" || n == "threejs" || n == "threejs works"
        }
    }

    /** My digital record 直下の ThreeJsWorks フォルダを解決（未作成なら作成）してキャッシュする */
    suspend fun resolveOrEnsureThreeJsWorksFolderId(
        context: Context,
        accessToken: String,
        rootFolderId: String
    ): String? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val cleanRootId = rootFolderId.trim()
        if (cleanRootId.isEmpty()) {
            return@withContext null
        }
        val cached = getCachedLayout(app, cleanRootId)?.threeJsWorksFolderId
        if (!cached.isNullOrBlank()) {
            return@withContext cached
        }
        val resolvedId = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = cleanRootId,
            defaultName = DIR_THREEJS_WORKS_DEFAULT,
            aliasNames = listOf("threejs_works", "three.js works", "threejs works", "threejs")
        )
        if (resolvedId.isNotBlank()) {
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_THREEJS_WORKS_ID, resolvedId)
                .apply()
        }
        resolvedId.takeIf { it.isNotBlank() }
    }

    /** My digital record 直下の scripts フォルダを解決（未作成なら作成）してキャッシュする */
    suspend fun resolveOrEnsureScriptsFolderId(
        context: Context,
        accessToken: String,
        rootFolderId: String
    ): String? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val cleanRootId = rootFolderId.trim()
        if (cleanRootId.isEmpty()) {
            return@withContext null
        }
        val cached = getCachedLayout(app, cleanRootId)?.scriptsFolderId
        if (!cached.isNullOrBlank()) {
            return@withContext cached
        }
        val resolvedId = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = cleanRootId,
            defaultName = DIR_SCRIPTS_DEFAULT,
            aliasNames = listOf("Scripts", "scripts", "lunar_scripts")
        )
        if (resolvedId.isNotBlank()) {
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_SCRIPTS_ID, resolvedId)
                .apply()
        }
        resolvedId.takeIf { it.isNotBlank() }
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
        var threeJsWorksId = matchThreeJsWorksSubfolder(topSubs)?.first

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
            if (threeJsWorksId.isNullOrBlank()) {
                threeJsWorksId = matchThreeJsWorksSubfolder(udSubs)?.first
            }

            val imagesId = findByName(udSubs, DIR_IMAGES)
            val thumbsId = findByName(udSubs, DIR_THUMBS)
            val diaryId = findByName(udSubs, DIR_DIARY)

            // 3つの配下メディアフォルダ探索を並列化して待ち時間を短縮する
            coroutineScope {
                val imgDef = async(Dispatchers.IO) { resolveMediaSubfolder(accessToken, imagesId) }
                val thumbDef = async(Dispatchers.IO) { resolveMediaSubfolder(accessToken, thumbsId) }
                val diaryDef = async(Dispatchers.IO) { resolveMediaSubfolder(accessToken, diaryId) }
                imagesMediaId = imgDef.await()
                thumbsMediaId = thumbDef.await()
                diaryMediaId = diaryDef.await()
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
            musicMetaFolderId = musicMetaId,
            threeJsWorksFolderId = threeJsWorksId
        )
    }

    private suspend fun resolveMediaSubfolder(accessToken: String, parentId: String?): String? {
        if (parentId == null) {
            return null
        }
        val subs = runCatching {
            GoogleDriveClient.listSubfoldersDirect(accessToken, parentId)
        }.getOrDefault(emptyList())
        return findByName(subs, DIR_MEDIA) ?: parentId
    }

    private fun findByName(subs: List<Pair<String, String>>, target: String): String? {
        return subs.firstOrNull { it.second.trim().equals(target, ignoreCase = true) }?.first
    }
}
