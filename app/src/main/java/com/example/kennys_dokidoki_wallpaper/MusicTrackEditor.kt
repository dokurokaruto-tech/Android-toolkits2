package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

data class TrackEditResult(
    val track: MusicTrack,
    val embeddedInAudio: Boolean
)

/**
 * 楽曲メタデータ・ジャケット画像のローカル保存（単体画像＋JSON管理）と
 * Google Drive へのジャケット単体送信・リネームを調整するサービス層。
 * 音声ファイル本体（.ogg 等）は一切書き換えない。
 */
internal object MusicTrackEditor {

    private const val EXT_OGG = "ogg"
    private const val MIME_JPEG = "image/jpeg"
    private const val JACKET_FOLDER_DEFAULT = "ジャケット"
    private val JACKET_FOLDER_ALIASES = listOf("jacket", "covers")
    private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024

    private val INVALID_FILENAME_CHARS = Regex("""[\\/:*?"<>|]""")

    suspend fun saveEdits(
        context: Context,
        track: MusicTrack,
        newTitle: String,
        newArtist: String,
        newAlbum: String,
        newCoverRawBytes: ByteArray?,
        customMeta: OggCustomMeta? = null
    ): TrackEditResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val cleanTitle = newTitle.trim().ifEmpty { track.title }
        val cleanArtist = newArtist.trim().ifEmpty { track.artist }
        val cleanAlbum = newAlbum.trim()

        var nextArtPath = track.artPath
        var nextThumbPath = track.thumbPath
        var nextArtDriveFileId = track.artDriveFileId
        var nextArtMd5 = track.artMd5

        // 新ジャケットは .ogg へ埋め込まず単体 .jpg（artPath/thumbPath）として保存し、MD5 変化時は Drive 紐付けを再同期対象にする
        if (newCoverRawBytes != null && newCoverRawBytes.isNotEmpty()) {
            val artKey = "${track.id}_${System.currentTimeMillis()}"
            val artFile = MusicLibraryStore.artFileFor(app, artKey)
            val thumbFile = MusicLibraryStore.thumbFileFor(app, artKey)
            val (savedArt, savedThumb) = MusicMetadataReader.saveArtFromBytes(
                bytes = newCoverRawBytes,
                artDestFile = artFile,
                thumbDestFile = thumbFile
            )
            if (savedArt != null) {
                deleteIfChanged(track.artPath, savedArt)
                deleteIfChanged(track.thumbPath, savedThumb)
                nextArtPath = savedArt
                nextThumbPath = savedThumb
                val computedMd5 = computeFileMd5(File(savedArt))
                if (computedMd5 != track.artMd5) {
                    nextArtDriveFileId = null
                }
                nextArtMd5 = computedMd5
            }
        }

        val titleChanged = cleanTitle != track.title
        val nextSilenceMs = if (customMeta != null && customMeta.hasLeadingSilenceTag && customMeta.leadingSilenceMs >= 0L) {
            customMeta.leadingSilenceMs
        } else {
            track.leadingSilenceMs
        }
        val updated = track.copy(
            title = cleanTitle,
            artist = cleanArtist,
            album = cleanAlbum,
            artPath = nextArtPath,
            thumbPath = nextThumbPath,
            artDriveFileId = nextArtDriveFileId,
            artMd5 = nextArtMd5,
            titleEditedLocally = track.titleEditedLocally || titleChanged,
            leadingSilenceMs = nextSilenceMs
        )
        val saved = MusicLibraryStore.upsertTrack(app, updated)
        TrackEditResult(track = saved, embeddedInAudio = false)
    }

    /**
     * .ogg 音声本体は再アップロードせず、変更されたジャケット単体画像（ジャケットフォルダ）のアップロードと
     * 必要に応じた Drive 音声ファイルのリネームのみを実行する。
     */
    suspend fun overwriteOnDrive(
        context: Context,
        track: MusicTrack,
        previousTitle: String? = null
    ): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Configure Drive Sync Settings (GAS URL & Token) first.")
        }

        val syncedParts = ArrayList<String>(2)
        val needArtUpload = !track.artPath.isNullOrBlank() &&
            File(track.artPath).isFile &&
            track.artDriveFileId.isNullOrBlank()
        val needRename = track.titleEditedLocally ||
            (!previousTitle.isNullOrBlank() && previousTitle != track.title)

        DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            if (needArtUpload) {
                val musicFolderId = resolveMusicFolderId(app, session.accessToken, track)
                    ?: throw IOException("Google Drive の音楽フォルダが設定されていません。")
                val jacketFolderId = GoogleDriveClient.ensureSubfolderDirect(
                    accessToken = session.accessToken,
                    parentFolderId = musicFolderId,
                    defaultName = JACKET_FOLDER_DEFAULT,
                    aliasNames = JACKET_FOLDER_ALIASES
                )
                val artFile = File(track.artPath!!)
                val artBytes = artFile.readBytes()
                val localMd5 = computeBytesMd5(artBytes)
                val existingJackets = runCatching {
                    GoogleDriveClient.listFolderFileMetaDirect(session.accessToken, jacketFolderId)
                }.getOrDefault(emptyList())
                val reused = existingJackets.firstOrNull {
                    it.md5Checksum.isNotBlank() && it.md5Checksum.equals(localMd5, ignoreCase = true)
                }
                val resolvedArtId = if (reused != null) {
                    reused.id
                } else {
                    val jacketFileName = "${sanitizeFileName(track.title)}.jpg"
                    GoogleDriveClient.uploadFileDirect(
                        accessToken = session.accessToken,
                        folderId = jacketFolderId,
                        fileName = jacketFileName,
                        mimeType = MIME_JPEG,
                        bytes = artBytes
                    )
                }
                if (resolvedArtId.isNotBlank()) {
                    MusicLibraryStore.updateTrackArtLinks(
                        context = app,
                        linksByTrackId = mapOf(track.id to (resolvedArtId to localMd5)),
                        triggerAutoBackup = true
                    )
                    syncedParts.add("ジャケット")
                }
            }

            if (needRename) {
                val fileId = resolveDriveFileId(app, track, previousTitle)
                if (!fileId.isNullOrBlank()) {
                    val ext = MusicDrivePolicy.extensionOf(File(track.localPath).name).ifEmpty { EXT_OGG }
                    val remoteFileName = "${sanitizeFileName(track.title)}.$ext"
                    GoogleDriveClient.renameFileDirect(session.accessToken, fileId, remoteFileName)
                    MusicLibraryStore.upsertTrack(app, track.copy(titleEditedLocally = false))
                    syncedParts.add(remoteFileName)
                }
            }
        }

        if (syncedParts.isEmpty()) {
            track.title
        } else {
            syncedParts.joinToString(" · ")
        }
    }

    private suspend fun resolveMusicFolderId(
        app: Context,
        accessToken: String,
        track: MusicTrack
    ): String? {
        if (!track.driveFolderId.isNullOrBlank()) {
            return track.driveFolderId
        }
        val firstSaved = MusicLibraryStore.snapshot.value.driveFolders.firstOrNull()?.folderId
        if (!firstSaved.isNullOrBlank()) {
            return firstSaved
        }
        val root = DriveRootResolver.getRootFolder(app) ?: return null
        return runCatching {
            DriveRootResolver.resolveLayoutCached(app, accessToken, root.first, root.second).musicFolderId
        }.getOrNull()
    }

    private fun computeFileMd5(file: File): String? {
        if (!file.isFile) {
            return null
        }
        return runCatching { computeBytesMd5(file.readBytes()) }.getOrNull()
    }

    private fun computeBytesMd5(bytes: ByteArray): String {
        val md = java.security.MessageDigest.getInstance("MD5")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    /**
     * 曲名変更後も確実に上書きできるよう、まず不変の driveFileId を使い、
     * 未紐づけの場合のみ登録済み Drive フォルダから変更前・変更後の曲名で自動検索して紐づける。
     */
    private suspend fun resolveDriveFileId(
        context: Context,
        track: MusicTrack,
        previousTitle: String?
    ): String? {
        val directId = track.driveFileId?.trim()
        if (!directId.isNullOrEmpty()) {
            return directId
        }
        val candidates = listOfNotNull(previousTitle, track.title)
            .map { normalizeMatchKey(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        if (candidates.isEmpty()) {
            return null
        }
        val folders = MusicLibraryStore.snapshot.value.driveFolders
        for (folder in folders) {
            val listing = runCatching { GoogleDriveClient.fetchFolderListing(folder.folderId) }.getOrNull()
                ?: continue
            val matched = findMatchingEntry(listing.audioEntries(), candidates)
            if (matched != null) {
                MusicLibraryStore.updateTrackDriveId(context, track.id, matched.id)
                return matched.id
            }
            for (sub in listing.folderEntries()) {
                val subListing = runCatching { GoogleDriveClient.fetchFolderListing(sub.id) }.getOrNull()
                    ?: continue
                val subMatched = findMatchingEntry(subListing.audioEntries(), candidates)
                if (subMatched != null) {
                    MusicLibraryStore.updateTrackDriveId(context, track.id, subMatched.id)
                    return subMatched.id
                }
            }
        }
        return null
    }

    private fun findMatchingEntry(
        entries: List<DriveRemoteEntry>,
        candidateKeys: List<String>
    ): DriveRemoteEntry? {
        return entries.firstOrNull { entry ->
            val raw = entry.name.trim()
            val dot = raw.lastIndexOf('.')
            val base = if (dot > 0) raw.substring(0, dot) else raw
            normalizeMatchKey(base) in candidateKeys
        }
    }

    private fun normalizeMatchKey(raw: String): String =
        raw.trim().lowercase().replace(Regex("""[\s_\-]+"""), "")

    suspend fun readImageBytes(context: Context, uri: Uri): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            context.applicationContext.contentResolver.openInputStream(uri)?.use { input ->
                val bytes = input.readBytes()
                if (bytes.size > MAX_IMAGE_BYTES) null else bytes
            }
        }.getOrNull()
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = INVALID_FILENAME_CHARS.replace(raw.trim(), "_")
            .trim()
            .trimEnd('.', ' ')
        return cleaned.ifEmpty { "track" }
    }

    private fun deleteIfChanged(oldPath: String?, newPath: String?) {
        if (!oldPath.isNullOrBlank() && oldPath != newPath) {
            runCatching { File(oldPath).delete() }
        }
    }
}
