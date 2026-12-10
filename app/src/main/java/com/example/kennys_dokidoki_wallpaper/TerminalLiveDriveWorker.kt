package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * Drive 自動リアルタイム中継（Live Bridge）のコマンド実行ワーカー。
 *
 * My digital record/terminal/inbox/live_cmd.json を監視し、
 * Gemini からの探索・サムネイル・動画フレーム・テキスト／バイナリ確認・安全退避コマンドを実行して
 * My digital record/terminal/outbox/live_<cmdId>/ と outbox/live_latest.json へ即時返却する。
 */
internal object TerminalLiveDriveWorker {

    private val VIDEO_EXTS = setOf("mp4", "mkv", "mov", "avi", "webm", "m4v", "3gp", "ts")

    data class PollOutcome(
        val processed: Boolean,
        val cmdId: String = "",
        val summary: String = ""
    )

    suspend fun pollAndProcessOnce(
        context: Context,
        readOnly: Boolean,
        onLog: (String) -> Unit
    ): PollOutcome = withContext(Dispatchers.IO) {
        if (!TerminalBridgeEngine.hasAllFilesAccess()) {
            return@withContext PollOutcome(false, "", "すべてのファイルアクセス権限が未許可")
        }

        TerminalBridgeEngine.withDriveTerminal(context) { accessToken, terminalId ->
            val inboxId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = terminalId,
                defaultName = "inbox",
                aliasNames = listOf("inbox", "Inbox")
            )
            val inboxFiles = GoogleDriveClient.listFolderFilesDirect(accessToken, inboxId)
            val cmdFileId = inboxFiles["live_cmd.json"]
            if (cmdFileId.isNullOrBlank()) {
                return@withDriveTerminal PollOutcome(false, "", "待機中（新着リクエストなし）")
            }

            val rawJson = GoogleDriveClient.downloadFileTextDirect(accessToken, cmdFileId)
            val rootObj = JSONObject(rawJson)
            val cmdId = rootObj.optString("cmdId", "").trim()
            if (cmdId.isBlank()) {
                return@withDriveTerminal PollOutcome(false, "", "live_cmd.json に cmdId がありません")
            }
            if (cmdId == TerminalBridgePrefs.getLastLiveCmdId(context)) {
                return@withDriveTerminal PollOutcome(false, cmdId, "待機中（処理済み: $cmdId）")
            }

            onLog("受信: $cmdId")

            val outboxId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = terminalId,
                defaultName = "outbox",
                aliasNames = listOf("outbox", "Outbox")
            )
            val safeCmdId = cmdId.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(48)
            val folderName = "live_$safeCmdId"
            val resultFolderId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = outboxId,
                defaultName = folderName,
                aliasNames = listOf(folderName)
            )

            val commandsArr = rootObj.optJSONArray("commands")
            val commandList = mutableListOf<JSONObject>()
            if (commandsArr != null && commandsArr.length() > 0) {
                for (i in 0 until commandsArr.length()) {
                    commandsArr.optJSONObject(i)?.let { commandList.add(it) }
                }
            } else {
                commandList.add(rootObj)
            }

            val resultsArr = JSONArray()
            val actionLabels = mutableListOf<String>()
            commandList.forEachIndexed { idx, cmd ->
                val action = cmd.optString("action", "health").lowercase(Locale.US)
                actionLabels.add(action)
                val res = try {
                    executeSingleCommand(
                        context = context,
                        cmd = cmd,
                        index = idx,
                        readOnly = readOnly,
                        accessToken = accessToken,
                        resultFolderId = resultFolderId,
                        onLog = onLog
                    )
                } catch (e: Exception) {
                    JSONObject()
                        .put("ok", false)
                        .put("action", action)
                        .put("error", e.message ?: "コマンド実行エラー")
                }
                resultsArr.put(res)
            }

            val completedAtMs = System.currentTimeMillis()
            val summary = "${actionLabels.joinToString("+")} (${commandList.size}件完了)"
            val fullResult = JSONObject()
                .put("cmdId", cmdId)
                .put("completedAtMs", completedAtMs)
                .put("readOnly", readOnly)
                .put("outboxFolderName", folderName)
                .put("summary", summary)
                .put("results", resultsArr)

            TerminalBridgeEngine.uploadOrOverwrite(
                accessToken = accessToken,
                folderId = resultFolderId,
                fileName = "result.json",
                mimeType = "application/json",
                bytes = fullResult.toString(2).toByteArray(Charsets.UTF_8)
            )

            val pointer = JSONObject()
                .put("cmdId", cmdId)
                .put("completedAtMs", completedAtMs)
                .put("readOnly", readOnly)
                .put("outboxFolderName", folderName)
                .put("outboxFolderId", resultFolderId)
                .put("summary", summary)
                .put("ok", true)

            TerminalBridgeEngine.uploadOrOverwrite(
                accessToken = accessToken,
                folderId = outboxId,
                fileName = "live_latest.json",
                mimeType = "application/json",
                bytes = pointer.toString(2).toByteArray(Charsets.UTF_8)
            )

            TerminalBridgePrefs.setLastLiveCmdId(context, cmdId)
            onLog("返送完了: $cmdId ($summary)")
            PollOutcome(true, cmdId, summary)
        }
    }

    private suspend fun executeSingleCommand(
        context: Context,
        cmd: JSONObject,
        index: Int,
        readOnly: Boolean,
        accessToken: String,
        resultFolderId: String,
        onLog: (String) -> Unit
    ): JSONObject {
        val action = cmd.optString("action", "health").lowercase(Locale.US)
        val root = TerminalBridgeEngine.storageRoot()
        return when (action) {
            "health" -> handleHealth(context, root, readOnly)
            "du" -> handleDu(root, cmd.optString("path", ""), cmd.optInt("depth", 2).coerceIn(1, 4))
            "list" -> handleList(root, cmd.optString("path", ""), cmd.optInt("limit", 120).coerceIn(1, 500))
            "top" -> handleTop(root, cmd.optInt("n", 40).coerceIn(1, 150))
            "find" -> handleFind(
                root = root,
                q = cmd.optString("q", "").trim().lowercase(Locale.US),
                ext = cmd.optString("ext", "").trim().trimStart('.').lowercase(Locale.US),
                minBytes = (cmd.optDouble("minMb", 0.0) * 1024 * 1024).toLong().coerceAtLeast(0L),
                limit = cmd.optInt("limit", 80).coerceIn(1, 300)
            )
            "stat" -> handleStat(root, cmd.optString("path", ""))
            "read" -> handleRead(root, cmd.optString("path", ""), cmd.optInt("maxBytes", 65536).coerceIn(256, 256 * 1024))
            "hex" -> handleHex(root, cmd.optString("path", ""), cmd.optInt("maxBytes", 2048).coerceIn(64, 16 * 1024))
            "image" -> handleImage(
                root = root,
                rawPath = cmd.optString("path", ""),
                maxSide = cmd.optInt("maxSide", 960).coerceIn(200, 1800),
                index = index,
                accessToken = accessToken,
                resultFolderId = resultFolderId,
                onLog = onLog
            )
            "video_thumb" -> handleVideoThumb(
                root = root,
                rawPath = cmd.optString("path", ""),
                maxSide = cmd.optInt("maxSide", 960).coerceIn(200, 1600),
                index = index,
                accessToken = accessToken,
                resultFolderId = resultFolderId,
                onLog = onLog
            )
            "gallery" -> handleGallery(
                root = root,
                rawPath = cmd.optString("path", ""),
                limit = cmd.optInt("limit", 12).coerceIn(1, 24),
                maxSide = cmd.optInt("maxSide", 640).coerceIn(200, 1200),
                accessToken = accessToken,
                resultFolderId = resultFolderId,
                onLog = onLog
            )
            "trash" -> handleTrash(context, root, cmd, readOnly, onLog)
            else -> JSONObject().put("ok", false).put("action", action).put("error", "未対応のアクション: $action")
        }
    }

    private fun handleHealth(context: Context, root: File, readOnly: Boolean): JSONObject {
        var total = 0L
        var free = 0L
        runCatching {
            val stat = StatFs(root.path)
            total = stat.totalBytes
            free = stat.availableBytes
        }
        val used = (total - free).coerceAtLeast(0L)
        val trashItems = TerminalBridgeEngine.listTrashItems(context)
        return JSONObject()
            .put("ok", true)
            .put("action", "health")
            .put("mode", if (readOnly) "READ_ONLY" else "READ_WRITE_TRASH_ONLY")
            .put("totalBytes", total)
            .put("usedBytes", used)
            .put("freeBytes", free)
            .put("freeHuman", TerminalBridgePolicy.formatBytes(free))
            .put("usedPercent", if (total > 0L) ((used * 100L) / total).toInt() else 0)
            .put("trashCount", trashItems.size)
            .put("trashBytes", trashItems.sumOf { it.sizeBytes })
    }

    private fun resolveDirOrRoot(root: File, rawPath: String): File? {
        if (rawPath.isBlank()) return root
        return TerminalBridgePolicy.resolveSafeFile(root, rawPath)?.takeIf { it.exists() && it.isDirectory }
    }

    private fun handleDu(root: File, rawPath: String, depth: Int): JSONObject {
        val base = resolveDirOrRoot(root, rawPath)
            ?: return JSONObject().put("ok", false).put("action", "du").put("error", "フォルダが見つかりません: $rawPath")
        val rootPath = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
        val buckets = HashMap<String, LongArray>()

        fun walk(dir: File, curDepth: Int) {
            val children = dir.listFiles() ?: return
            for (c in children) {
                val rel = c.canonicalPath.removePrefix(rootPath).replace('\\', '/')
                if (TerminalBridgePolicy.normalizeRelativePath(rel) == null) continue
                if (c.isDirectory) {
                    walk(c, curDepth + 1)
                } else if (c.isFile) {
                    val segs = rel.split('/')
                    val bucketKey = if (segs.size <= 1) "(root)" else segs.take(minOf(depth, segs.size - 1)).joinToString("/")
                    val arr = buckets.getOrPut(bucketKey) { LongArray(2) }
                    arr[0] += c.length()
                    arr[1] += 1L
                }
            }
        }
        walk(base, 0)

        val sorted = buckets.entries.sortedByDescending { it.value[0] }.take(80)
        val arr = JSONArray()
        for ((k, v) in sorted) {
            arr.put(
                JSONObject()
                    .put("path", k)
                    .put("bytes", v[0])
                    .put("human", TerminalBridgePolicy.formatBytes(v[0]))
                    .put("files", v[1])
            )
        }
        return JSONObject().put("ok", true).put("action", "du").put("path", rawPath).put("depth", depth).put("items", arr)
    }

    private fun handleList(root: File, rawPath: String, limit: Int): JSONObject {
        val dir = resolveDirOrRoot(root, rawPath)
            ?: return JSONObject().put("ok", false).put("action", "list").put("error", "フォルダが見つかりません: $rawPath")
        val rootPath = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
        val children = (dir.listFiles() ?: emptyArray())
            .filter {
                val rel = it.canonicalPath.removePrefix(rootPath).replace('\\', '/')
                TerminalBridgePolicy.normalizeRelativePath(rel) != null
            }
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenByDescending { if (it.isFile) it.length() else 0L })

        val arr = JSONArray()
        for (c in children.take(limit)) {
            val rel = c.canonicalPath.removePrefix(rootPath).replace('\\', '/')
            arr.put(
                JSONObject()
                    .put("name", c.name)
                    .put("path", rel)
                    .put("isDir", c.isDirectory)
                    .put("bytes", if (c.isFile) c.length() else 0L)
                    .put("human", if (c.isFile) TerminalBridgePolicy.formatBytes(c.length()) else "DIR")
                    .put("modifiedMs", c.lastModified())
                    .put("category", if (c.isFile) TerminalBridgePolicy.classifyCategory(c.name) else "Dir")
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "list")
            .put("path", rawPath)
            .put("totalCount", children.size)
            .put("items", arr)
    }

    private fun handleTop(root: File, n: Int): JSONObject {
        val rootPath = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
        val list = ArrayList<Pair<String, File>>()
        fun walk(dir: File, d: Int) {
            if (d > 14 || list.size > 60_000) return
            val children = dir.listFiles() ?: return
            for (c in children) {
                val rel = c.canonicalPath.removePrefix(rootPath).replace('\\', '/')
                if (TerminalBridgePolicy.normalizeRelativePath(rel) == null) continue
                if (c.isDirectory) walk(c, d + 1)
                else if (c.isFile) list.add(rel to c)
            }
        }
        walk(root, 0)
        val top = list.sortedByDescending { it.second.length() }.take(n)
        val arr = JSONArray()
        for ((rel, f) in top) {
            arr.put(
                JSONObject()
                    .put("path", rel)
                    .put("bytes", f.length())
                    .put("human", TerminalBridgePolicy.formatBytes(f.length()))
                    .put("modifiedMs", f.lastModified())
                    .put("category", TerminalBridgePolicy.classifyCategory(f.name))
            )
        }
        return JSONObject().put("ok", true).put("action", "top").put("count", arr.length()).put("items", arr)
    }

    private fun handleFind(root: File, q: String, ext: String, minBytes: Long, limit: Int): JSONObject {
        val rootPath = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
        val matches = ArrayList<Pair<String, File>>()
        fun walk(dir: File, d: Int) {
            if (d > 14 || matches.size >= limit * 4) return
            val children = dir.listFiles() ?: return
            for (c in children) {
                val rel = c.canonicalPath.removePrefix(rootPath).replace('\\', '/')
                if (TerminalBridgePolicy.normalizeRelativePath(rel) == null) continue
                if (c.isDirectory) {
                    walk(c, d + 1)
                } else if (c.isFile) {
                    if (c.length() < minBytes) continue
                    if (ext.isNotEmpty() && c.extension.lowercase(Locale.US) != ext) continue
                    if (q.isNotEmpty() && !rel.lowercase(Locale.US).contains(q)) continue
                    matches.add(rel to c)
                }
            }
        }
        walk(root, 0)
        val sorted = matches.sortedByDescending { it.second.length() }.take(limit)
        val arr = JSONArray()
        for ((rel, f) in sorted) {
            arr.put(
                JSONObject()
                    .put("path", rel)
                    .put("bytes", f.length())
                    .put("human", TerminalBridgePolicy.formatBytes(f.length()))
                    .put("modifiedMs", f.lastModified())
            )
        }
        return JSONObject().put("ok", true).put("action", "find").put("count", arr.length()).put("items", arr)
    }

    private fun handleStat(root: File, rawPath: String): JSONObject {
        val file = TerminalBridgePolicy.resolveSafeFile(root, rawPath)
            ?: return JSONObject().put("ok", false).put("action", "stat").put("error", "不正または対象外のパス")
        if (!file.exists()) {
            return JSONObject().put("ok", false).put("action", "stat").put("error", "存在しません: $rawPath")
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "stat")
            .put("path", rawPath)
            .put("isDir", file.isDirectory)
            .put("bytes", if (file.isFile) file.length() else 0L)
            .put("human", if (file.isFile) TerminalBridgePolicy.formatBytes(file.length()) else "DIR")
            .put("modifiedMs", file.lastModified())
            .put("headSha256", if (file.isFile) computeHeadHash(file) else "")
    }

    private fun handleRead(root: File, rawPath: String, maxBytes: Int): JSONObject {
        val file = TerminalBridgePolicy.resolveSafeFile(root, rawPath)
            ?: return JSONObject().put("ok", false).put("action", "read").put("error", "不正または対象外のパス")
        if (!file.exists() || !file.isFile) {
            return JSONObject().put("ok", false).put("action", "read").put("error", "ファイルが見つかりません: $rawPath")
        }
        val toRead = minOf(file.length(), maxBytes.toLong()).toInt()
        val buf = ByteArray(toRead)
        val n = FileInputStream(file).use { it.read(buf) }.coerceAtLeast(0)
        val text = String(buf, 0, n, Charsets.UTF_8)
        return JSONObject()
            .put("ok", true)
            .put("action", "read")
            .put("path", rawPath)
            .put("totalBytes", file.length())
            .put("returnedBytes", n)
            .put("truncated", file.length() > n)
            .put("text", text)
    }

    private fun handleHex(root: File, rawPath: String, maxBytes: Int): JSONObject {
        val file = TerminalBridgePolicy.resolveSafeFile(root, rawPath)
            ?: return JSONObject().put("ok", false).put("action", "hex").put("error", "不正または対象外のパス")
        if (!file.exists() || !file.isFile) {
            return JSONObject().put("ok", false).put("action", "hex").put("error", "ファイルが見つかりません: $rawPath")
        }
        val toRead = minOf(file.length(), maxBytes.toLong()).toInt()
        val buf = ByteArray(toRead)
        val n = FileInputStream(file).use { it.read(buf) }.coerceAtLeast(0)
        val sb = StringBuilder()
        var i = 0
        while (i < n) {
            sb.append(String.format(Locale.US, "%08x: ", i))
            val ascii = StringBuilder()
            for (j in 0 until 16) {
                if (i + j < n) {
                    val b = buf[i + j].toInt() and 0xFF
                    sb.append(String.format(Locale.US, "%02x ", b))
                    ascii.append(if (b in 32..126) b.toChar() else '.')
                } else {
                    sb.append("   ")
                }
            }
            sb.append(" |").append(ascii).append("|\n")
            i += 16
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "hex")
            .put("path", rawPath)
            .put("totalBytes", file.length())
            .put("returnedBytes", n)
            .put("hexDump", sb.toString())
    }

    private suspend fun handleImage(
        root: File,
        rawPath: String,
        maxSide: Int,
        index: Int,
        accessToken: String,
        resultFolderId: String,
        onLog: (String) -> Unit
    ): JSONObject {
        val file = TerminalBridgePolicy.resolveSafeFile(root, rawPath)
            ?: return JSONObject().put("ok", false).put("action", "image").put("error", "不正または対象外のパス")
        if (!file.exists() || !file.isFile) {
            return JSONObject().put("ok", false).put("action", "image").put("error", "ファイルが見つかりません: $rawPath")
        }
        val jpeg = TerminalBridgeEngine.encodeThumbnailJpeg(file, maxSide)
            ?: return JSONObject().put("ok", false).put("action", "image").put("error", "画像デコードに失敗しました")
        val safeName = file.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(40)
        val outName = "${index + 1}_${safeName}.jpg"
        val fid = TerminalBridgeEngine.uploadOrOverwrite(accessToken, resultFolderId, outName, "image/jpeg", jpeg)
        onLog("画像サムネ送信: $outName")
        return JSONObject()
            .put("ok", true)
            .put("action", "image")
            .put("path", rawPath)
            .put("bytes", file.length())
            .put("human", TerminalBridgePolicy.formatBytes(file.length()))
            .put("thumbnailName", outName)
            .put("driveFileId", fid)
    }

    private suspend fun handleVideoThumb(
        root: File,
        rawPath: String,
        maxSide: Int,
        index: Int,
        accessToken: String,
        resultFolderId: String,
        onLog: (String) -> Unit
    ): JSONObject {
        val file = TerminalBridgePolicy.resolveSafeFile(root, rawPath)
            ?: return JSONObject().put("ok", false).put("action", "video_thumb").put("error", "不正または対象外のパス")
        if (!file.exists() || !file.isFile) {
            return JSONObject().put("ok", false).put("action", "video_thumb").put("error", "ファイルが見つかりません: $rawPath")
        }
        val jpeg = encodeVideoThumbJpeg(file, maxSide)
            ?: return JSONObject().put("ok", false).put("action", "video_thumb").put("error", "動画フレーム抽出に失敗しました")
        val safeName = file.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(40)
        val outName = "${index + 1}_${safeName}_vthumb.jpg"
        val fid = TerminalBridgeEngine.uploadOrOverwrite(accessToken, resultFolderId, outName, "image/jpeg", jpeg)
        onLog("動画サムネ送信: $outName")
        return JSONObject()
            .put("ok", true)
            .put("action", "video_thumb")
            .put("path", rawPath)
            .put("bytes", file.length())
            .put("human", TerminalBridgePolicy.formatBytes(file.length()))
            .put("thumbnailName", outName)
            .put("driveFileId", fid)
    }

    private suspend fun handleGallery(
        root: File,
        rawPath: String,
        limit: Int,
        maxSide: Int,
        accessToken: String,
        resultFolderId: String,
        onLog: (String) -> Unit
    ): JSONObject {
        val dir = resolveDirOrRoot(root, rawPath)
            ?: return JSONObject().put("ok", false).put("action", "gallery").put("error", "フォルダが見つかりません: $rawPath")
        val rootPath = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
        val mediaFiles = (dir.listFiles() ?: emptyArray())
            .filter {
                it.isFile && (TerminalBridgePolicy.isImageFileName(it.name) || it.extension.lowercase(Locale.US) in VIDEO_EXTS)
            }
            .sortedByDescending { it.length() }
            .take(limit)

        val arr = JSONArray()
        mediaFiles.forEachIndexed { idx, f ->
            val rel = f.canonicalPath.removePrefix(rootPath).replace('\\', '/')
            val isVid = f.extension.lowercase(Locale.US) in VIDEO_EXTS
            val jpeg = if (isVid) encodeVideoThumbJpeg(f, maxSide) else TerminalBridgeEngine.encodeThumbnailJpeg(f, maxSide)
            if (jpeg != null) {
                val safeName = f.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(36)
                val outName = String.format(Locale.US, "g%02d_%s.jpg", idx + 1, safeName)
                val fid = TerminalBridgeEngine.uploadOrOverwrite(accessToken, resultFolderId, outName, "image/jpeg", jpeg)
                arr.put(
                    JSONObject()
                        .put("path", rel)
                        .put("name", f.name)
                        .put("type", if (isVid) "video" else "image")
                        .put("bytes", f.length())
                        .put("human", TerminalBridgePolicy.formatBytes(f.length()))
                        .put("thumbnailName", outName)
                        .put("driveFileId", fid)
                )
            }
        }
        onLog("ギャラリー送信: ${arr.length()} 件 ($rawPath)")
        return JSONObject()
            .put("ok", true)
            .put("action", "gallery")
            .put("path", rawPath)
            .put("count", arr.length())
            .put("items", arr)
    }

    private fun handleTrash(
        context: Context,
        root: File,
        cmd: JSONObject,
        readOnly: Boolean,
        onLog: (String) -> Unit
    ): JSONObject {
        if (readOnly) {
            return JSONObject().put("ok", false).put("action", "trash").put("error", "読み取り専用モードのため退避できません")
        }
        if (!cmd.optBoolean("ack", false)) {
            return JSONObject().put("ok", false).put("action", "trash").put("error", "ack=true が必要です")
        }
        val reason = cmd.optString("reason", "Live Bridge 経由で安全退避")
        val paths = mutableListOf<String>()
        val single = cmd.optString("path", "").trim()
        if (single.isNotEmpty()) paths.add(single)
        val arr = cmd.optJSONArray("paths")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val p = arr.optString(i, "").trim()
                if (p.isNotEmpty()) paths.add(p)
            }
        }
        if (paths.isEmpty()) {
            return JSONObject().put("ok", false).put("action", "trash").put("error", "対象パスがありません")
        }
        val outcomes = JSONArray()
        var moved = 0
        for (p in paths) {
            val res = TerminalBridgeEngine.trashSingleFileSync(context, root, p, reason)
            if (res.first) moved++
            onLog(res.second)
            outcomes.put(JSONObject().put("path", p).put("ok", res.first).put("detail", res.second))
        }
        return JSONObject()
            .put("ok", moved > 0)
            .put("action", "trash")
            .put("movedCount", moved)
            .put("results", outcomes)
    }

    private fun encodeVideoThumbJpeg(file: File, maxSide: Int): ByteArray? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val bmp = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime
                ?: return null
            val scale = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height).toFloat())
            val finalBmp = if (scale < 1f) {
                val w = (bmp.width * scale).toInt().coerceAtLeast(1)
                val h = (bmp.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bmp, w, h, true).also {
                    if (it !== bmp) bmp.recycle()
                }
            } else {
                bmp
            }
            val out = ByteArrayOutputStream()
            finalBmp.compress(Bitmap.CompressFormat.JPEG, 76, out)
            finalBmp.recycle()
            out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun computeHeadHash(file: File): String {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(minOf(file.length(), 64 * 1024L).toInt())
                val n = input.read(buf)
                if (n > 0) md.update(buf, 0, n)
            }
            md.digest().take(8).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }
}
