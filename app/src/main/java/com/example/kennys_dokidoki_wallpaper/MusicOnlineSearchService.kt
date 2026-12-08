package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

internal data class ResolvedAudioStream(
    val url: String,
    val extension: String,
    val userAgent: String? = null,
    val isHls: Boolean = false,
    val contentLength: Long = -1L,
    val useChunkedRange: Boolean = false
)

/**
 * YouTube Music / SoundCloud のオンライン検索・ストリーム解決・
 * 一時キャッシュ再生（再起動時自動削除）・端末への正式ダウンロードを担うサービス層。
 */
internal object MusicOnlineSearchService {

    private const val DIR_EPHEMERAL_STREAM = "music_stream_ephemeral"
    private const val PREFS_SC = "music_sc_client_prefs"
    private const val KEY_SC_CLIENT_ID = "sc_client_id"
    private const val TIMEOUT_MS = 14_000
    private const val DOWNLOAD_TIMEOUT_MS = 30_000
    private const val MAX_RESULTS_PER_ADDON = 12
    private const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val ANDROID_VR_UA =
        "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    private const val IOS_UA =
        "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"

    private val DURATION_REGEX = Regex("""^\d{1,2}:\d{2}(:\d{2})?$""")
    private val SC_ASSET_SCRIPT_REGEX = Regex("""https://a-v2\.sndcdn\.com/assets/[^"'\s]+\.js""")
    private val SC_CLIENT_ID_REGEX = Regex("""client_id\s*[:=]\s*["']([a-zA-Z0-9]{20,40})["']""")
    private val HLS_MAP_URI_REGEX = Regex("""URI="([^"]+)"""")
    private val INVALID_FILE_CHARS = Regex("""[\\/:*?"<>|]""")

    @Volatile
    private var cachedScClientId: String? = null

    @Volatile
    private var newPipeInitialized: Boolean = false

    private fun ensureNewPipeInitialized() {
        if (newPipeInitialized) return
        synchronized(this) {
            if (newPipeInitialized) return
            NewPipe.init(object : Downloader() {
                override fun execute(request: Request): Response {
                    val conn = (URL(request.url()).openConnection() as HttpURLConnection).apply {
                        requestMethod = request.httpMethod()
                        instanceFollowRedirects = true
                        connectTimeout = TIMEOUT_MS
                        readTimeout = TIMEOUT_MS
                        var hasUa = false
                        for ((k, values) in request.headers()) {
                            if (k.equals("User-Agent", ignoreCase = true)) {
                                hasUa = true
                            }
                            if (values.size == 1) {
                                setRequestProperty(k, values[0])
                            } else {
                                for (v in values) {
                                    addRequestProperty(k, v)
                                }
                            }
                        }
                        if (!hasUa) {
                            setRequestProperty("User-Agent", WEB_UA)
                        }
                    }
                    try {
                        val data = request.dataToSend()
                        if (data != null && data.isNotEmpty()) {
                            conn.doOutput = true
                            conn.outputStream.use { it.write(data) }
                        }
                        val code = conn.responseCode
                        val msg = conn.responseMessage.orEmpty()
                        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
                        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                        val respHeaders = LinkedHashMap<String, List<String>>()
                        for ((k, v) in conn.headerFields) {
                            if (k != null && v != null) {
                                respHeaders[k] = v
                            }
                        }
                        return Response(code, msg, respHeaders, body, conn.url.toString())
                    } finally {
                        conn.disconnect()
                    }
                }
            })
            newPipeInitialized = true
        }
    }

    /** ストリーム再生用の一時キャッシュを全削除する（アプリ起動時・終了時に呼び出す） */
    fun clearEphemeralCache(context: Context) {
        val dir = File(context.applicationContext.cacheDir, DIR_EPHEMERAL_STREAM)
        if (dir.exists()) {
            runCatching { dir.deleteRecursively() }
        }
    }

    suspend fun search(
        context: Context,
        addon: MusicSearchAddon,
        query: String
    ): List<OnlineTrackResult> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) {
            return@withContext emptyList()
        }
        when (addon) {
            MusicSearchAddon.YOUTUBE_MUSIC -> searchYouTubeMusic(clean)
            MusicSearchAddon.SOUNDCLOUD -> searchSoundCloud(context.applicationContext, clean)
        }
    }

    /**
     * 検索結果をアプリ再起動時に破棄される一時キャッシュへ取得し、
     * ライブラリには一切登録せず再生可能な一時 MusicTrack を返す。
     */
    suspend fun prepareEphemeralStreamTrack(
        context: Context,
        item: OnlineTrackResult
    ): MusicTrack = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val dir = File(app.cacheDir, DIR_EPHEMERAL_STREAM).apply { mkdirs() }
        val safeKey = INVALID_FILE_CHARS.replace(item.id, "_")

        val stream = resolveAudioStream(app, item)
            ?: throw IOException("音声ストリームの取得に失敗しました。")

        val audioFile = File(dir, "$safeKey.${stream.extension}")
        if (!audioFile.isFile || audioFile.length() <= 0L) {
            downloadResolvedStream(stream, audioFile)
        }

        var artPath: String? = null
        var thumbPath: String? = null
        val artDest = File(dir, "${safeKey}_art.jpg")
        val thumbDest = File(dir, "${safeKey}_thumb.jpg")
        if (artDest.isFile && thumbDest.isFile) {
            artPath = artDest.absolutePath
            thumbPath = thumbDest.absolutePath
        } else if (!item.artworkUrl.isNullOrBlank()) {
            val bytes = downloadBytes(item.artworkUrl)
            if (bytes != null && bytes.isNotEmpty()) {
                val (savedArt, savedThumb) = MusicMetadataReader.saveArtFromBytes(
                    bytes = bytes,
                    artDestFile = artDest,
                    thumbDestFile = thumbDest
                )
                artPath = savedArt
                thumbPath = savedThumb
            }
        }

        MusicTrack(
            id = "stream_${item.id}",
            driveFileId = null,
            title = item.title,
            artist = item.artist.ifBlank { item.addon.displayName },
            album = item.album,
            durationMs = item.durationMs.coerceAtLeast(0L),
            localPath = audioFile.absolutePath,
            artPath = artPath,
            thumbPath = thumbPath,
            driveFolderId = null,
            isEphemeralStream = true
        )
    }

    /**
     * オンライン検索結果を端末へ正式にダウンロードし、
     * すべて .ogg 形式へ変換した上で曲名・アーティスト・アルバム・ジャケットを埋め込んでライブラリへ登録する。
     */
    suspend fun downloadToLibrary(
        context: Context,
        item: OnlineTrackResult
    ): MusicTrack = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val stream = resolveAudioStream(app, item)
            ?: throw IOException("ダウンロード用音声ストリームの取得に失敗しました。")

        val trackId = "dl_${item.addon.id}_${item.sourceId}"
        val cleanTitle = INVALID_FILE_CHARS.replace(item.title.trim(), "_").ifEmpty { trackId }
        val audioDir = PersistentStorageResolver.musicAudioDir(app)
        var destOgg = File(audioDir, "$cleanTitle.ogg")
        if (destOgg.exists()) {
            destOgg = File(audioDir, "${cleanTitle}_${item.sourceId.take(6)}.ogg")
        }

        // 一時ファイルへ取得（既存の一時キャッシュがあれば再利用）
        val safeKey = INVALID_FILE_CHARS.replace(item.id, "_")
        val tempDir = File(app.cacheDir, DIR_EPHEMERAL_STREAM).apply { mkdirs() }
        val rawInput = File(tempDir, "${safeKey}_dl.${stream.extension}")
        val cachedAudio = File(tempDir, "$safeKey.${stream.extension}")
        if (cachedAudio.isFile && cachedAudio.length() > 0L) {
            cachedAudio.copyTo(rawInput, overwrite = true)
        } else {
            downloadResolvedStream(stream, rawInput)
        }

        // すべて .ogg (Ogg Opus) へ統一変換
        try {
            OggAudioConverter.convertToOgg(rawInput, destOgg)
        } finally {
            runCatching { rawInput.delete() }
        }

        val artKey = "${trackId}_${System.currentTimeMillis()}"
        val artDest = MusicLibraryStore.artFileFor(app, artKey)
        val thumbDest = MusicLibraryStore.thumbFileFor(app, artKey)
        var savedArt: String? = null
        var savedThumb: String? = null
        var coverJpegBytes: ByteArray? = null
        if (!item.artworkUrl.isNullOrBlank()) {
            val imgBytes = downloadBytes(item.artworkUrl)
            if (imgBytes != null && imgBytes.isNotEmpty()) {
                val (a, t) = MusicMetadataReader.saveArtFromBytes(
                    bytes = imgBytes,
                    artDestFile = artDest,
                    thumbDestFile = thumbDest
                )
                savedArt = a
                savedThumb = t
                if (savedArt != null) {
                    coverJpegBytes = runCatching { File(savedArt).readBytes() }.getOrNull()
                }
            }
        }

        val cleanArtist = item.artist.trim().ifEmpty { item.addon.displayName }
        val cleanAlbum = item.album.trim()

        // 変換済み .ogg ファイルへ曲名・アーティスト・アルバム・ジャケットを直接埋め込む
        runCatching {
            OggVorbisTagWriter.updateTags(
                oggFile = destOgg,
                title = item.title.trim().ifEmpty { cleanTitle },
                artist = cleanArtist,
                album = cleanAlbum,
                coverMode = if (coverJpegBytes != null) CoverUpdateMode.REPLACE else CoverUpdateMode.KEEP,
                coverJpeg = coverJpegBytes
            )
        }

        val extracted = MusicMetadataReader.extract(
            audioFile = destOgg,
            artDestFile = if (savedArt == null) artDest else File(app.cacheDir, "unused_art.tmp"),
            thumbDestFile = if (savedThumb == null) thumbDest else File(app.cacheDir, "unused_thumb.tmp"),
            fallbackTitle = item.title,
            fallbackArtist = cleanArtist,
            fallbackAlbum = cleanAlbum
        )

        val finalDuration = if (extracted.durationMs > 0L) extracted.durationMs else item.durationMs
        val leadingSilenceMs = MusicLeadingSilenceAnalyzer.analyzeFile(destOgg, finalDuration)
        if (leadingSilenceMs > 0L) {
            runCatching { OggVorbisTagWriter.updateIntroSkipTag(destOgg, leadingSilenceMs) }
        }
        MusicFileHashCache.recordFileHash(app, destOgg)

        val newTrack = MusicTrack(
            id = trackId,
            driveFileId = null,
            title = item.title.trim().ifEmpty { extracted.title },
            artist = cleanArtist,
            album = cleanAlbum.ifEmpty { extracted.album },
            durationMs = finalDuration.coerceAtLeast(0L),
            localPath = destOgg.absolutePath,
            artPath = savedArt ?: extracted.artPath,
            thumbPath = savedThumb ?: extracted.thumbPath,
            driveFolderId = null,
            addedAtMs = System.currentTimeMillis(),
            isEphemeralStream = false,
            leadingSilenceMs = leadingSilenceMs
        )
        MusicLibraryStore.upsertTrack(app, newTrack)
    }

    // -------------------------------------------------------------------------
    // YouTube Music (Innertube WEB_REMIX search + ANDROID_VR / IOS player)
    // -------------------------------------------------------------------------

    private fun searchYouTubeMusic(query: String): List<OnlineTrackResult> {
        val payload = JSONObject().apply {
            put("query", query)
            // Songs filter (タイトル・アーティスト・アルバム・再生時間が揃う)
            put("params", "EgWKAQIIAWoKEAMQBBAJEAoQBQ%3D%3D")
            put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject().apply {
                        put("clientName", "WEB_REMIX")
                        put("clientVersion", "1.20250101.01.00")
                        put("hl", "ja")
                        put("gl", "JP")
                    }
                )
            )
        }
        val body = httpPostJson(
            urlStr = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false",
            jsonBody = payload.toString(),
            headers = mapOf(
                "User-Agent" to WEB_UA,
                "Origin" to "https://music.youtube.com",
                "Referer" to "https://music.youtube.com/"
            )
        ) ?: return emptyList()

        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val renderers = ArrayList<JSONObject>()
        collectObjectsByKey(root, "musicResponsiveListItemRenderer", renderers)

        val out = ArrayList<OnlineTrackResult>(MAX_RESULTS_PER_ADDON)
        val seenIds = HashSet<String>()
        for (renderer in renderers) {
            if (out.size >= MAX_RESULTS_PER_ADDON) {
                break
            }
            val parsed = parseYtmSongRenderer(renderer) ?: continue
            if (seenIds.add(parsed.sourceId)) {
                out.add(parsed)
            }
        }
        return out
    }

    private fun parseYtmSongRenderer(renderer: JSONObject): OnlineTrackResult? {
        val videoId = renderer.optJSONObject("playlistItemData")?.optString("videoId").orEmpty().ifBlank {
            renderer.optJSONObject("overlay")
                ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                ?.optJSONObject("content")
                ?.optJSONObject("musicPlayButtonRenderer")
                ?.optJSONObject("playNavigationEndpoint")
                ?.optJSONObject("watchEndpoint")
                ?.optString("videoId")
                .orEmpty()
        }
        if (videoId.isBlank()) {
            return null
        }

        val flexCols = renderer.optJSONArray("flexColumns") ?: return null
        val title = extractFlexColumnText(flexCols.optJSONObject(0)).trim()
        if (title.isEmpty()) {
            return null
        }

        val artists = ArrayList<String>()
        var album = ""
        var durationMs = 0L

        val metaRuns = flexCols.optJSONObject(1)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")
            ?.optJSONArray("runs")

        if (metaRuns != null) {
            val plainCandidates = ArrayList<String>()
            for (i in 0 until metaRuns.length()) {
                val run = metaRuns.optJSONObject(i) ?: continue
                val txt = run.optString("text", "").trim()
                if (txt.isEmpty() || txt == "•" || txt == "・" || txt == "&" || txt == "," ||
                    txt.equals("曲", ignoreCase = true) || txt.equals("Song", ignoreCase = true)
                ) {
                    continue
                }
                if (DURATION_REGEX.matches(txt)) {
                    durationMs = parseDurationMs(txt)
                    continue
                }
                val pageType = run.optJSONObject("navigationEndpoint")
                    ?.optJSONObject("browseEndpoint")
                    ?.optJSONObject("browseEndpointContextSupportedConfigs")
                    ?.optJSONObject("browseEndpointContextMusicConfig")
                    ?.optString("pageType")
                    .orEmpty()
                when (pageType) {
                    "MUSIC_PAGE_TYPE_ARTIST" -> artists.add(txt)
                    "MUSIC_PAGE_TYPE_ALBUM" -> if (album.isEmpty()) album = txt
                    else -> {
                        if (!txt.contains("回視聴") && !txt.contains("plays") && !txt.contains("views")) {
                            plainCandidates.add(txt)
                        }
                    }
                }
            }
            if (artists.isEmpty() && plainCandidates.isNotEmpty()) {
                artists.add(plainCandidates.first())
            }
        }

        // Fixed columns 側に再生時間が入るケースにも対応
        if (durationMs <= 0L) {
            val fixedCols = renderer.optJSONArray("fixedColumns")
            if (fixedCols != null) {
                for (i in 0 until fixedCols.length()) {
                    val txt = fixedCols.optJSONObject(i)
                        ?.optJSONObject("musicResponsiveListItemFixedColumnRenderer")
                        ?.optJSONObject("text")
                        ?.optJSONArray("runs")
                        ?.optJSONObject(0)
                        ?.optString("text", "")
                        .orEmpty()
                        .trim()
                    if (DURATION_REGEX.matches(txt)) {
                        durationMs = parseDurationMs(txt)
                        break
                    }
                }
            }
        }

        val thumbs = renderer.optJSONObject("thumbnail")
            ?.optJSONObject("musicThumbnailRenderer")
            ?.optJSONObject("thumbnail")
            ?.optJSONArray("thumbnails")
        val rawThumb = if (thumbs != null && thumbs.length() > 0) {
            thumbs.optJSONObject(thumbs.length() - 1)?.optString("url", "").orEmpty()
        } else {
            ""
        }
        val artworkUrl = upgradeYtmArtworkUrl(rawThumb).ifBlank {
            "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        }

        return OnlineTrackResult(
            id = "ytm_$videoId",
            addon = MusicSearchAddon.YOUTUBE_MUSIC,
            sourceId = videoId,
            title = title,
            artist = artists.joinToString(", ").ifBlank { "YouTube Music" },
            album = album,
            durationMs = durationMs,
            artworkUrl = artworkUrl
        )
    }

    private fun resolveYouTubeStream(videoId: String): ResolvedAudioStream? {
        return runCatching {
            ensureNewPipeInitialized()
            val extractor = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$videoId")
            extractor.fetchPage()
            val streams = extractor.audioStreams.filter { !it.content.isNullOrBlank() }
            Log.d("MusicOnlineSearch", "NewPipe audioStreams=${streams.size} for $videoId")
            val bestOpus = streams
                .filter { it.format?.mimeType?.contains("opus", ignoreCase = true) == true || it.format?.suffix == "webm" }
                .maxByOrNull { it.averageBitrate }
            val bestM4a = streams
                .filter { it.format?.suffix == "m4a" || it.format?.mimeType?.contains("mp4", ignoreCase = true) == true }
                .maxByOrNull { it.averageBitrate }
            val chosen = bestOpus ?: bestM4a ?: streams.maxByOrNull { it.averageBitrate } ?: return@runCatching null
            val ext = chosen.format?.suffix?.takeIf { it.isNotBlank() } ?: "m4a"
            Log.d("MusicOnlineSearch", "NewPipe chosen=$ext bitrate=${chosen.averageBitrate}")
            // YouTube googlevideo は単一 GET だと約 30-50KB/s へ帯域制限されるため、Range チャンク取得を使う
            ResolvedAudioStream(
                url = chosen.content,
                extension = ext,
                userAgent = WEB_UA,
                isHls = false,
                contentLength = chosen.itagItem?.contentLength ?: -1L,
                useChunkedRange = true
            )
        }.onFailure { exc ->
            Log.w("MusicOnlineSearch", "NewPipe resolve failed for $videoId", exc)
        }.getOrNull()
    }

    // -------------------------------------------------------------------------
    // SoundCloud (API v2 with dynamic client_id discovery)
    // -------------------------------------------------------------------------

    private fun searchSoundCloud(context: Context, query: String): List<OnlineTrackResult> {
        var clientId = getSoundCloudClientId(context, forceRefresh = false) ?: return emptyList()
        val encoded = URLEncoder.encode(query, "UTF-8")
        var resp = httpGetWithCode(
            "https://api-v2.soundcloud.com/search/tracks?q=$encoded&client_id=$clientId&limit=$MAX_RESULTS_PER_ADDON",
            headers = mapOf("User-Agent" to WEB_UA)
        )
        if (resp.first == 401 || resp.first == 403) {
            clientId = getSoundCloudClientId(context, forceRefresh = true) ?: return emptyList()
            resp = httpGetWithCode(
                "https://api-v2.soundcloud.com/search/tracks?q=$encoded&client_id=$clientId&limit=$MAX_RESULTS_PER_ADDON",
                headers = mapOf("User-Agent" to WEB_UA)
            )
        }
        if (resp.first !in 200..299 || resp.second.isBlank()) {
            return emptyList()
        }

        val root = runCatching { JSONObject(resp.second) }.getOrNull() ?: return emptyList()
        val collection = root.optJSONArray("collection") ?: return emptyList()
        val out = ArrayList<OnlineTrackResult>(MAX_RESULTS_PER_ADDON)
        for (i in 0 until collection.length()) {
            if (out.size >= MAX_RESULTS_PER_ADDON) {
                break
            }
            val item = collection.optJSONObject(i) ?: continue
            val trackId = item.optLong("id", 0L)
            val title = item.optString("title", "").trim()
            if (trackId <= 0L || title.isEmpty()) {
                continue
            }
            val transcodings = item.optJSONObject("media")?.optJSONArray("transcodings")
            val streamHint = pickSoundCloudTranscodingHint(transcodings) ?: continue

            val user = item.optJSONObject("user")
            val artist = user?.optString("username", "").orEmpty().trim().ifEmpty { "SoundCloud" }
            val pubMeta = item.optJSONObject("publisher_metadata")
            val album = pubMeta?.optString("album_title", "").orEmpty().trim()
            val durationMs = item.optLong("duration", 0L).coerceAtLeast(0L)
            val rawArt = item.optString("artwork_url", "").ifBlank {
                user?.optString("avatar_url", "").orEmpty()
            }
            val artUrl = if (rawArt.isNotBlank()) {
                rawArt.replace("-large.", "-t500x500.")
            } else {
                null
            }

            out.add(
                OnlineTrackResult(
                    id = "sc_$trackId",
                    addon = MusicSearchAddon.SOUNDCLOUD,
                    sourceId = trackId.toString(),
                    title = title,
                    artist = artist,
                    album = album,
                    durationMs = durationMs,
                    artworkUrl = artUrl,
                    streamHintUrl = streamHint
                )
            )
        }
        return out
    }

    private fun resolveSoundCloudStream(context: Context, transcodingHint: String?): ResolvedAudioStream? {
        if (transcodingHint.isNullOrBlank()) {
            return null
        }
        val parts = transcodingHint.split("|", limit = 3)
        val protocol = if (parts.size == 3) parts[0] else "progressive"
        val extHint = if (parts.size == 3) parts[1] else "mp3"
        val transcodingUrl = if (parts.size == 3) parts[2] else transcodingHint

        var clientId = getSoundCloudClientId(context, forceRefresh = false) ?: return null
        val sep = if (transcodingUrl.contains("?")) "&" else "?"
        var resp = httpGetWithCode(
            "$transcodingUrl${sep}client_id=$clientId",
            headers = mapOf("User-Agent" to WEB_UA)
        )
        if (resp.first == 401 || resp.first == 403) {
            clientId = getSoundCloudClientId(context, forceRefresh = true) ?: return null
            resp = httpGetWithCode(
                "$transcodingUrl${sep}client_id=$clientId",
                headers = mapOf("User-Agent" to WEB_UA)
            )
        }
        if (resp.first !in 200..299 || resp.second.isBlank()) {
            return null
        }
        val streamUrl = runCatching { JSONObject(resp.second).optString("url", "") }.getOrDefault("")
        if (streamUrl.isBlank()) {
            return null
        }
        val isHls = protocol.equals("hls", ignoreCase = true) || streamUrl.contains(".m3u8")
        return ResolvedAudioStream(url = streamUrl, extension = extHint, userAgent = WEB_UA, isHls = isHls)
    }

    private fun pickSoundCloudTranscodingHint(transcodings: JSONArray?): String? {
        if (transcodings == null) {
            return null
        }
        var bestProgressive: String? = null
        var bestHlsMp4: String? = null
        var bestHlsMp3: String? = null
        var bestHlsOther: String? = null
        for (i in 0 until transcodings.length()) {
            val t = transcodings.optJSONObject(i) ?: continue
            val fmt = t.optJSONObject("format") ?: continue
            val protocol = fmt.optString("protocol", "").lowercase(Locale.ROOT)
            val mime = fmt.optString("mime_type", "").lowercase(Locale.ROOT)
            val url = t.optString("url", "")
            if (url.isBlank()) continue
            val ext = when {
                mime.contains("mp4") || mime.contains("aac") -> "m4a"
                mime.contains("ogg") || mime.contains("opus") -> "ogg"
                else -> "mp3"
            }
            if (protocol == "progressive") {
                if (bestProgressive == null) bestProgressive = "progressive|$ext|$url"
            } else if (protocol == "hls") {
                when {
                    mime.contains("mp4") -> if (bestHlsMp4 == null) bestHlsMp4 = "hls|m4a|$url"
                    mime.contains("mpeg") -> if (bestHlsMp3 == null) bestHlsMp3 = "hls|mp3|$url"
                    else -> if (bestHlsOther == null) bestHlsOther = "hls|$ext|$url"
                }
            }
        }
        return bestProgressive ?: bestHlsMp4 ?: bestHlsMp3 ?: bestHlsOther
    }

    private fun getSoundCloudClientId(context: Context, forceRefresh: Boolean): String? {
        if (!forceRefresh) {
            cachedScClientId?.takeIf { it.isNotBlank() }?.let { return it }
            val saved = context.getSharedPreferences(PREFS_SC, Context.MODE_PRIVATE)
                .getString(KEY_SC_CLIENT_ID, null)
            if (!saved.isNullOrBlank()) {
                cachedScClientId = saved
                return saved
            }
        }
        val (_, html) = httpGetWithCode("https://soundcloud.com/", headers = mapOf("User-Agent" to WEB_UA))
        if (html.isBlank()) {
            return null
        }
        val scripts = SC_ASSET_SCRIPT_REGEX.findAll(html).map { it.value }.toList().reversed()
        for (scriptUrl in scripts.take(8)) {
            val (code, js) = httpGetWithCode(scriptUrl, headers = mapOf("User-Agent" to WEB_UA))
            if (code !in 200..299 || js.isBlank()) {
                continue
            }
            val match = SC_CLIENT_ID_REGEX.find(js)
            val id = match?.groupValues?.getOrNull(1)?.trim()
            if (!id.isNullOrBlank()) {
                cachedScClientId = id
                context.getSharedPreferences(PREFS_SC, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_SC_CLIENT_ID, id)
                    .apply()
                return id
            }
        }
        return null
    }

    private fun resolveAudioStream(context: Context, item: OnlineTrackResult): ResolvedAudioStream? {
        return when (item.addon) {
            MusicSearchAddon.YOUTUBE_MUSIC -> resolveYouTubeStream(item.sourceId)
            MusicSearchAddon.SOUNDCLOUD -> resolveSoundCloudStream(context, item.streamHintUrl)
        }
    }

    // -------------------------------------------------------------------------
    // HTTP & JSON helpers
    // -------------------------------------------------------------------------

    private fun httpPostJson(
        urlStr: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap()
    ): String? {
        return runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
                for ((k, v) in headers) {
                    setRequestProperty(k, v)
                }
            }
            try {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode !in 200..299) {
                    return@runCatching null
                }
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun httpGetWithCode(
        urlStr: String,
        headers: Map<String, String> = emptyMap()
    ): Pair<Int, String> {
        return runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                for ((k, v) in headers) {
                    setRequestProperty(k, v)
                }
            }
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                code to body
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(-1 to "")
    }

    private fun downloadBytes(urlStr: String): ByteArray? {
        return runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", WEB_UA)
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

    private fun downloadResolvedStream(stream: ResolvedAudioStream, destFile: File) {
        when {
            stream.isHls -> downloadHlsToFile(stream.url, destFile, stream.userAgent)
            stream.useChunkedRange -> downloadChunkedRangeToFile(
                urlStr = stream.url,
                contentLength = stream.contentLength,
                destFile = destFile,
                userAgent = stream.userAgent
            )
            else -> downloadUrlToFile(stream.url, destFile, stream.userAgent)
        }
    }

    /** YouTube googlevideo の Range 必須ストリームを 512KB チャンク単位で HTTP 206 取得する */
    private fun downloadChunkedRangeToFile(
        urlStr: String,
        contentLength: Long,
        destFile: File,
        userAgent: String?
    ) {
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.part")
        val chunkSize = 512L * 1024L
        var offset = 0L
        var totalLength = contentLength

        FileOutputStream(tmp).use { output ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val end = if (totalLength > 0L) {
                    minOf(offset + chunkSize - 1L, totalLength - 1L)
                } else {
                    offset + chunkSize - 1L
                }
                if (totalLength > 0L && offset >= totalLength) {
                    break
                }
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = TIMEOUT_MS
                    readTimeout = DOWNLOAD_TIMEOUT_MS
                    setRequestProperty("User-Agent", userAgent ?: IOS_UA)
                    setRequestProperty("Range", "bytes=$offset-$end")
                }
                var chunkBytes = 0L
                try {
                    val code = conn.responseCode
                    if (code == 416 && offset > 0L) {
                        break
                    }
                    if (code !in 200..299) {
                        throw IOException("音声ストリーム取得エラー (HTTP $code)")
                    }
                    if (totalLength <= 0L) {
                        val cr = conn.getHeaderField("Content-Range").orEmpty()
                        val slash = cr.lastIndexOf('/')
                        if (slash > 0) {
                            totalLength = cr.substring(slash + 1).trim().toLongOrNull() ?: -1L
                        }
                    }
                    BufferedInputStream(conn.inputStream, 64 * 1024).use { input ->
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            chunkBytes += read
                        }
                    }
                    if (code == 200) {
                        // サーバーが全量を返した場合は1回で完了
                        break
                    }
                } finally {
                    conn.disconnect()
                }
                if (chunkBytes <= 0L) {
                    break
                }
                offset += chunkBytes
                if (totalLength > 0L && offset >= totalLength) {
                    break
                }
            }
            output.flush()
        }
        if (tmp.length() <= 0L) {
            runCatching { tmp.delete() }
            throw IOException("音声データが空でした。")
        }
        if (!tmp.renameTo(destAudioSafe(destFile))) {
            tmp.copyTo(destFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun downloadUrlToFile(urlStr: String, destFile: File, userAgent: String?) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = TIMEOUT_MS
            readTimeout = DOWNLOAD_TIMEOUT_MS
            setRequestProperty("User-Agent", userAgent ?: WEB_UA)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("音声取得エラー (HTTP $code)")
            }
            val tmp = File(destFile.parentFile, "${destFile.name}.part")
            BufferedInputStream(conn.inputStream, 64 * 1024).use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                    }
                    output.flush()
                }
            }
            if (!tmp.renameTo(destAudioSafe(destFile))) {
                tmp.copyTo(destFile, overwrite = true)
                tmp.delete()
            }
        } finally {
            conn.disconnect()
        }
    }

    /** HLS (.m3u8) プレイリストから init セグメント(#EXT-X-MAP)と各音声セグメントを連結して単一ファイルへ保存する */
    private fun downloadHlsToFile(playlistUrl: String, destFile: File, userAgent: String?) {
        val (code, m3u8) = httpGetWithCode(playlistUrl, headers = mapOf("User-Agent" to (userAgent ?: WEB_UA)))
        if (code !in 200..299 || m3u8.isBlank()) {
            throw IOException("HLS プレイリスト取得エラー (HTTP $code)")
        }
        val baseUrl = URL(playlistUrl)
        val segmentUrls = ArrayList<String>()
        for (rawLine in m3u8.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-MAP:")) {
                val mapUri = HLS_MAP_URI_REGEX.find(line)?.groupValues?.getOrNull(1)
                if (!mapUri.isNullOrBlank()) {
                    segmentUrls.add(URL(baseUrl, mapUri).toString())
                }
                continue
            }
            if (line.startsWith("#")) continue
            segmentUrls.add(URL(baseUrl, line).toString())
        }
        if (segmentUrls.isEmpty()) {
            throw IOException("HLS セグメントが見つかりません。")
        }

        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.part")
        FileOutputStream(tmp).use { output ->
            val buf = ByteArray(64 * 1024)
            for (segUrl in segmentUrls) {
                val conn = (URL(segUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = TIMEOUT_MS
                    readTimeout = DOWNLOAD_TIMEOUT_MS
                    setRequestProperty("User-Agent", userAgent ?: WEB_UA)
                }
                try {
                    if (conn.responseCode !in 200..299) {
                        throw IOException("HLS セグメント取得エラー (HTTP ${conn.responseCode})")
                    }
                    BufferedInputStream(conn.inputStream, 64 * 1024).use { input ->
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            }
            output.flush()
        }
        if (!tmp.renameTo(destAudioSafe(destFile))) {
            tmp.copyTo(destFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun destAudioSafe(file: File): File {
        file.parentFile?.mkdirs()
        return file
    }

    private fun extractFlexColumnText(colObj: JSONObject?): String {
        val runs = colObj?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")
            ?.optJSONArray("runs")
            ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text", "").orEmpty())
        }
        return sb.toString()
    }

    private fun collectObjectsByKey(node: Any?, targetKey: String, out: MutableList<JSONObject>) {
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = node.opt(k)
                    if (k == targetKey && v is JSONObject) {
                        out.add(v)
                    } else {
                        collectObjectsByKey(v, targetKey, out)
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectObjectsByKey(node.opt(i), targetKey, out)
                }
            }
        }
    }

    private fun upgradeYtmArtworkUrl(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.replace(Regex("""=w\d+-h\d+[^&\s]*"""), "=w544-h544-l90-rj")
    }

    private fun parseDurationMs(raw: String): Long {
        val parts = raw.split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> (parts[0] * 60L + parts[1]) * 1000L
            3 -> (parts[0] * 3600L + parts[1] * 60L + parts[2]) * 1000L
            else -> 0L
        }
    }
}
