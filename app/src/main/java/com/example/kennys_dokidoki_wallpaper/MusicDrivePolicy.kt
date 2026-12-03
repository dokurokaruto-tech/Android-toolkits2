package com.example.kennys_dokidoki_wallpaper

import java.net.URLEncoder

/**
 * Google Drive 公開フォルダリンクの解析・音声ファイル判定・時間フォーマットを担う純粋ポリシー。
 * Android SDK に依存しないため、単体テストで直接検証できる。
 */
object MusicDrivePolicy {

    private const val MIN_ID_LENGTH = 15
    private const val MS_PER_SECOND = 1000L
    private const val SECONDS_PER_MINUTE = 60L

    private val AUDIO_EXTENSIONS = setOf(
        "mp3", "m4a", "flac", "wav", "ogg", "opus", "aac", "webm", "3gp"
    )
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

    private val FOLDER_PATH_REGEX = Regex("""/folders/([a-zA-Z0-9_-]{10,})""")
    private val FILE_PATH_REGEX = Regex("""/file/d/([a-zA-Z0-9_-]{10,})""")
    private val QUERY_ID_REGEX = Regex("""[?&]id=([a-zA-Z0-9_-]{10,})""")
    private val BARE_ID_REGEX = Regex("""^[a-zA-Z0-9_-]{15,}$""")

    private val TITLE_TAG_REGEX = Regex("""<title>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val ENTRY_BLOCK_REGEX = Regex(
        """<div\s+class="flip-entry"[^>]*id="entry-([a-zA-Z0-9_-]+)"[^>]*>(.*?)</div>\s*</div>\s*</div>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val ENTRY_SPLIT_REGEX = Regex("""(?=<div\s+class="flip-entry")""", RegexOption.IGNORE_CASE)
    private val ENTRY_ID_REGEX = Regex("""id="entry-([a-zA-Z0-9_-]+)"""")
    private val ENTRY_TITLE_REGEX = Regex(
        """<div\s+class="flip-entry-title"[^>]*>(.*?)</div>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val HREF_FOLDER_REGEX = Regex("""/folders/[a-zA-Z0-9_-]+""", RegexOption.IGNORE_CASE)
    private val FORM_ACTION_REGEX = Regex("""<form[^>]*id="download-form"[^>]*action="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val HIDDEN_INPUT_REGEX = Regex(
        """<input[^>]*type="hidden"[^>]*name="([^"]+)"[^>]*value="([^"]*)"""",
        RegexOption.IGNORE_CASE
    )
    private val NUMERIC_ENTITY_REGEX = Regex("""&#(x?[0-9a-fA-F]+);""")

    /** Google Drive のフォルダURLまたは素のフォルダIDからIDを取り出す */
    fun extractFolderId(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        FOLDER_PATH_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
        if (!trimmed.contains("/file/d/")) {
            QUERY_ID_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
        }
        if (trimmed.length >= MIN_ID_LENGTH && BARE_ID_REGEX.matches(trimmed)) {
            return trimmed
        }
        return null
    }

    /** Google Drive の単体ファイルURLからファイルIDを取り出す */
    fun extractFileId(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        FILE_PATH_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
        if (trimmed.contains("/uc?") || trimmed.contains("/download?")) {
            QUERY_ID_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
        }
        return null
    }

    fun embeddedFolderUrl(folderId: String): String =
        "https://drive.google.com/embeddedfolderview?id=$folderId#list"

    fun directDownloadUrl(fileId: String): String =
        "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"

    fun folderShareUrl(folderId: String): String =
        "https://drive.google.com/drive/folders/$folderId"

    fun classifyEntry(name: String, isFolder: Boolean): DriveEntryKind {
        if (isFolder) {
            return DriveEntryKind.FOLDER
        }
        val ext = extensionOf(name)
        if (ext in AUDIO_EXTENSIONS) {
            return DriveEntryKind.AUDIO
        }
        if (ext in IMAGE_EXTENSIONS) {
            return DriveEntryKind.IMAGE
        }
        return DriveEntryKind.OTHER
    }

    fun extensionOf(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot >= fileName.length - 1) {
            return ""
        }
        return fileName.substring(dot + 1).lowercase()
    }

    /**
     * `embeddedfolderview` のHTMLからフォルダ名とファイル/サブフォルダ一覧を抽出する。
     * 公開共有フォルダであればAPIキーなしで一覧を取得できる。
     */
    fun parseEmbeddedFolderHtml(folderId: String, html: String): DriveFolderListing {
        val rawTitle = TITLE_TAG_REGEX.find(html)?.groupValues?.getOrNull(1).orEmpty()
        val folderName = unescapeHtml(rawTitle)
            .removeSuffix(" - Google Drive")
            .removeSuffix(" - Google ドライブ")
            .trim()
            .ifEmpty { "Google Drive" }

        val entries = mutableListOf<DriveRemoteEntry>()
        val seenIds = mutableSetOf<String>()

        val chunks = ENTRY_SPLIT_REGEX.split(html).drop(1)
        for (chunk in chunks) {
            val id = ENTRY_ID_REGEX.find(chunk)?.groupValues?.getOrNull(1) ?: continue
            if (!seenIds.add(id)) {
                continue
            }
            val rawName = ENTRY_TITLE_REGEX.find(chunk)?.groupValues?.getOrNull(1) ?: continue
            val name = unescapeHtml(rawName).trim()
            if (name.isEmpty()) {
                continue
            }
            val isFolder = HREF_FOLDER_REGEX.containsMatchIn(chunk) ||
                chunk.contains("flip-entry-folder", ignoreCase = true)
            entries.add(DriveRemoteEntry(id = id, name = name, kind = classifyEntry(name, isFolder)))
        }

        if (entries.isEmpty()) {
            for (match in ENTRY_BLOCK_REGEX.findAll(html)) {
                val id = match.groupValues[1]
                if (!seenIds.add(id)) {
                    continue
                }
                val body = match.groupValues[2]
                val name = unescapeHtml(ENTRY_TITLE_REGEX.find(body)?.groupValues?.getOrNull(1).orEmpty()).trim()
                if (name.isEmpty()) {
                    continue
                }
                val isFolder = HREF_FOLDER_REGEX.containsMatchIn(body)
                entries.add(DriveRemoteEntry(id = id, name = name, kind = classifyEntry(name, isFolder)))
            }
        }

        return DriveFolderListing(folderId = folderId, folderName = folderName, entries = entries)
    }

    /** 大容量ファイルでGoogleのウイルススキャン確認HTMLが返った場合、本ダウンロードURLを組み立てる */
    fun extractConfirmDownloadUrl(html: String, fileId: String): String? {
        val action = FORM_ACTION_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?.let(::unescapeHtml)
            ?: return null
        val params = LinkedHashMap<String, String>()
        for (match in HIDDEN_INPUT_REGEX.findAll(html)) {
            params[match.groupValues[1]] = unescapeHtml(match.groupValues[2])
        }
        if (!params.containsKey("id")) {
            params["id"] = fileId
        }
        val query = params.entries.joinToString("&") { (key, value) ->
            "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }
        val sep = if (action.contains('?')) "&" else "?"
        return "$action$sep$query"
    }

    /** ファイル名から `(曲名, アーティスト)` を推定する（例: `"彩音 - 不規則性エントロピー.mp3"`） */
    fun parseFileNameMeta(fileName: String, fallbackArtist: String): Pair<String, String> {
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot).trim() else fileName.trim()
        val cleaned = base.replace(Regex("""^\d{1,3}\s*[-._]\s*"""), "").trim()
        val sepIndex = cleaned.indexOf(" - ")
        if (sepIndex > 0 && sepIndex + 3 < cleaned.length) {
            val artist = cleaned.substring(0, sepIndex).trim()
            val title = cleaned.substring(sepIndex + 3).trim()
            if (artist.isNotEmpty() && title.isNotEmpty()) {
                return title to artist
            }
        }
        return cleaned.ifEmpty { base } to fallbackArtist.ifBlank { "Unknown Artist" }
    }

    fun formatDuration(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) / MS_PER_SECOND)
        val minutes = totalSec / SECONDS_PER_MINUTE
        val seconds = totalSec % SECONDS_PER_MINUTE
        return "%d:%02d".format(minutes, seconds)
    }

    fun unescapeHtml(raw: String): String {
        val named = raw
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
        return NUMERIC_ENTITY_REGEX.replace(named) { match ->
            val token = match.groupValues[1]
            val code = if (token.startsWith("x", ignoreCase = true)) {
                token.substring(1).toIntOrNull(16)
            } else {
                token.toIntOrNull(10)
            }
            if (code != null && code in 1..0x10FFFF) {
                String(Character.toChars(code))
            } else {
                match.value
            }
        }
    }
}
