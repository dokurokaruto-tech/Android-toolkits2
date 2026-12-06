package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

internal enum class CoverQualityStatus {
    MISSING,
    LOW_RES,
    OK
}

internal data class TrackCoverAudit(
    val track: MusicTrack,
    val artWidth: Int,
    val artHeight: Int,
    val status: CoverQualityStatus
)

internal data class ItunesCoverCandidate(
    val title: String,
    val artist: String,
    val album: String,
    val thumbUrl: String,
    val imageUrl: String
)

/**
 * スマホ内ライブラリのジャケット品質検査（無し / 低画質 / 正常）と、
 * iTunes Search API による高画質ジャケット候補検索を担うサービス層。
 */
internal object MusicCoverAuditService {

    private const val LOW_RES_THRESHOLD_PX = 300
    private const val ITUNES_TIMEOUT_MS = 12_000
    private const val ITUNES_LIMIT = 15
    private const val USER_AGENT = "LunarTuneArtworkManager/1.0"
    private val ITUNES_SIZE_REGEX = Regex("""/\d+x\d+bb\.""")

    fun classifyQuality(width: Int, height: Int): CoverQualityStatus {
        if (width <= 0 || height <= 0) {
            return CoverQualityStatus.MISSING
        }
        if (maxOf(width, height) < LOW_RES_THRESHOLD_PX) {
            return CoverQualityStatus.LOW_RES
        }
        return CoverQualityStatus.OK
    }

    suspend fun auditLibrary(tracks: List<MusicTrack>): List<TrackCoverAudit> = withContext(Dispatchers.IO) {
        tracks.map { track ->
            val (w, h) = resolveTrackArtDimensions(track)
            TrackCoverAudit(
                track = track,
                artWidth = w,
                artHeight = h,
                status = classifyQuality(w, h)
            )
        }
    }

    suspend fun searchItunes(query: String): List<ItunesCoverCandidate> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) {
            return@withContext emptyList()
        }
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val urlStr = "https://itunes.apple.com/search?term=$encoded&media=music&entity=song&country=JP&limit=$ITUNES_LIMIT"
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = ITUNES_TIMEOUT_MS
            readTimeout = ITUNES_TIMEOUT_MS
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        val body = try {
            if (conn.responseCode !in 200..299) {
                return@withContext emptyList()
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }

        val arr = JSONObject(body).optJSONArray("results") ?: return@withContext emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<ItunesCoverCandidate>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val art100 = item.optString("artworkUrl100", "").trim()
            if (art100.isEmpty()) {
                continue
            }
            val art600 = ITUNES_SIZE_REGEX.replace(art100, "/600x600bb.")
            if (!seen.add(art600)) {
                continue
            }
            out.add(
                ItunesCoverCandidate(
                    title = item.optString("trackName", ""),
                    artist = item.optString("artistName", ""),
                    album = item.optString("collectionName", ""),
                    thumbUrl = art100,
                    imageUrl = art600
                )
            )
        }
        out
    }

    suspend fun downloadImageBytes(urlStr: String): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = ITUNES_TIMEOUT_MS
                readTimeout = ITUNES_TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
            }
            try {
                if (conn.responseCode !in 200..299) {
                    return@runCatching null
                }
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    suspend fun applyCoverToTrack(
        context: Context,
        track: MusicTrack,
        rawBytes: ByteArray
    ): TrackEditResult {
        val result = MusicTrackEditor.saveEdits(
            context = context,
            track = track,
            newTitle = track.title,
            newArtist = track.artist,
            newAlbum = track.album,
            newCoverRawBytes = rawBytes
        )
        MusicPlayerController.syncLibrary(MusicLibraryStore.snapshot.value.tracks)
        return result
    }

    private fun resolveTrackArtDimensions(track: MusicTrack): Pair<Int, Int> {
        val artPath = track.artPath
        if (!artPath.isNullOrBlank()) {
            val artFile = File(artPath)
            if (artFile.isFile) {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(artFile.absolutePath, opts)
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    return opts.outWidth to opts.outHeight
                }
            }
        }
        val audioFile = File(track.localPath)
        if (!audioFile.isFile) {
            return 0 to 0
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(audioFile.absolutePath)
            val pic = retriever.embeddedPicture ?: return 0 to 0
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(pic, 0, pic.size, opts)
            opts.outWidth.coerceAtLeast(0) to opts.outHeight.coerceAtLeast(0)
        } catch (_: Exception) {
            0 to 0
        } finally {
            runCatching { retriever.release() }
        }
    }
}
