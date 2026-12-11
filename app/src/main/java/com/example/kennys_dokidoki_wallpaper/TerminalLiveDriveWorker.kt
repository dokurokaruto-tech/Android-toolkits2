package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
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

    @Volatile private var cachedDeviceId: String? = null
    @Volatile private var cachedInboxId: String? = null
    @Volatile private var cachedOutboxId: String? = null
    @Volatile private var cachedArchiveId: String? = null
    @Volatile private var cachedLastResultId: String? = null

    private fun ensureCacheForDevice(deviceId: String) {
        if (cachedDeviceId != deviceId) {
            cachedDeviceId = deviceId
            cachedInboxId = null
            cachedOutboxId = null
            cachedArchiveId = null
            cachedLastResultId = null
        }
    }

    data class PollOutcome(
        val processed: Boolean,
        val cmdId: String = "",
        val summary: String = ""
    )

    private suspend fun getInboxId(accessToken: String, terminalId: String): String {
        cachedInboxId?.let { return it }
        val id = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = terminalId,
            defaultName = "inbox",
            aliasNames = listOf("inbox", "Inbox")
        )
        cachedInboxId = id
        return id
    }

    private suspend fun getOutboxId(accessToken: String, terminalId: String): String {
        cachedOutboxId?.let { return it }
        val id = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = terminalId,
            defaultName = "outbox",
            aliasNames = listOf("outbox", "Outbox")
        )
        cachedOutboxId = id
        return id
    }

    private suspend fun archiveProcessedCmdFile(
        accessToken: String,
        inboxId: String,
        cmdFileId: String,
        safeCmdId: String
    ) {
        runCatching {
            val archiveId = cachedArchiveId ?: GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = inboxId,
                defaultName = "archive",
                aliasNames = listOf("archive", "Archive")
            ).also { cachedArchiveId = it }

            val encAdd = URLEncoder.encode(archiveId, "UTF-8")
            val encRemove = URLEncoder.encode(inboxId, "UTF-8")
            val url = URL("https://www.googleapis.com/drive/v3/files/$cmdFileId?addParents=$encAdd&removeParents=$encRemove&fields=id")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("X-HTTP-Method-Override", "PATCH")
                setRequestProperty("Authorization", "Bearer $accessToken")
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connectTimeout = 8_000
                readTimeout = 8_000
                doOutput = true
            }
            val body = JSONObject().put("name", "done_${safeCmdId}.json").toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            conn.disconnect()
            if (code !in 200..299) {
                cachedArchiveId = null
            }
        }
    }

    private suspend fun writeLastResultFast(
        accessToken: String,
        outboxId: String,
        bytes: ByteArray
    ) {
        val knownId = cachedLastResultId
        if (!knownId.isNullOrBlank()) {
            val ok = runCatching {
                GoogleDriveClient.overwriteFileDirect(
                    accessToken,
                    knownId,
                    "live_last_result.json",
                    "application/json",
                    bytes
                )
                true
            }.getOrDefault(false)
            if (ok) return
            cachedLastResultId = null
        }
        val fid = TerminalBridgeEngine.uploadOrOverwrite(
            accessToken = accessToken,
            folderId = outboxId,
            fileName = "live_last_result.json",
            mimeType = "application/json",
            bytes = bytes
        )
        cachedLastResultId = fid
    }

    suspend fun pollAndProcessOnce(
        context: Context,
        readOnly: Boolean,
        onLog: (String) -> Unit
    ): PollOutcome = withContext(Dispatchers.IO) {
        if (!TerminalBridgeEngine.hasAllFilesAccess()) {
            return@withContext PollOutcome(false, "", "すべてのファイルアクセス権限が未許可")
        }

        val deviceId = DeviceProfileStore.getDeviceId(context)
        val deviceName = DeviceProfileStore.getDeviceNickname(context)
        ensureCacheForDevice(deviceId)
        TerminalBridgeEngine.withDriveTerminal(context) { accessToken, terminalId ->
            val inboxId = getInboxId(accessToken, terminalId)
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
            val safeCmdId = cmdId.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(48)
            if (cmdId == TerminalBridgePrefs.getLastLiveCmdId(context)) {
                archiveProcessedCmdFile(accessToken, inboxId, cmdFileId, safeCmdId)
                return@withDriveTerminal PollOutcome(false, cmdId, "待機中（処理済み: $cmdId）")
            }

            onLog("受信: $cmdId")

            val commandsArr = rootObj.optJSONArray("commands")
            val commandList = mutableListOf<JSONObject>()
            if (commandsArr != null && commandsArr.length() > 0) {
                for (i in 0 until commandsArr.length()) {
                    commandsArr.optJSONObject(i)?.let { commandList.add(it) }
                }
            } else {
                commandList.add(rootObj)
            }

            val saveHistory = rootObj.optBoolean("saveHistory", false)
            val stopOnError = rootObj.optBoolean("stopOnError", true)
            val autoStateOnError = rootObj.optBoolean("autoStateOnError", true)
            val autoStateOnEnd = rootObj.optBoolean("autoStateOnEnd", false)

            val needsOutboxFolder = saveHistory || commandList.any { cmd ->
                val act = cmd.optString("action", "health").lowercase(Locale.US)
                act == "image" || act == "video_thumb" || act == "gallery" ||
                    (act == "screen_state" && cmd.optBoolean("screenshot", true))
            }

            val outboxId = getOutboxId(accessToken, terminalId)
            val folderName = "live_$safeCmdId"
            val resultFolderId = if (needsOutboxFolder) {
                GoogleDriveClient.ensureSubfolderDirect(
                    accessToken = accessToken,
                    parentFolderId = outboxId,
                    defaultName = folderName,
                    aliasNames = listOf(folderName)
                )
            } else {
                outboxId
            }

            val resultsArr = JSONArray()
            val actionLabels = mutableListOf<String>()
            var abortedRemaining = 0
            var lastAction = ""

            for ((idx, cmd) in commandList.withIndex()) {
                val action = cmd.optString("action", "health").lowercase(Locale.US)
                actionLabels.add(action)
                lastAction = action
                if (action.startsWith("screen_") && LunarScreenAgentService.isEmergencyStopped()) {
                    resultsArr.put(
                        JSONObject()
                            .put("ok", false)
                            .put("action", action)
                            .put("error", "ユーザーにより緊急停止されたため中断しました")
                    )
                    abortedRemaining = commandList.size - 1 - idx
                    break
                }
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

                if (stopOnError && !res.optBoolean("ok", false) && idx < commandList.lastIndex) {
                    abortedRemaining = commandList.size - 1 - idx
                    if (autoStateOnError && action.startsWith("screen_") && !LunarScreenAgentService.isEmergencyStopped()) {
                        LunarScreenAgentService.getActiveInstance()?.let { svc ->
                            val autoState = svc.dumpUiState(maxNodes = 80)
                                .put("action", "screen_state")
                                .put("autoCaptured", true)
                            resultsArr.put(autoState)
                        }
                    }
                    break
                }
            }

            if (autoStateOnEnd && abortedRemaining == 0 && lastAction != "screen_state" && !LunarScreenAgentService.isEmergencyStopped()) {
                LunarScreenAgentService.getActiveInstance()?.let { svc ->
                    val autoState = svc.dumpUiState(maxNodes = 80)
                        .put("action", "screen_state")
                        .put("autoCaptured", true)
                    resultsArr.put(autoState)
                }
            }

            val completedAtMs = System.currentTimeMillis()
            val suffix = if (abortedRemaining > 0) " / 失敗により残り${abortedRemaining}件スキップ" else ""
            val summary = "${actionLabels.joinToString("+")} (${actionLabels.size}/${commandList.size}件実行$suffix)"
            val fullResult = JSONObject()
                .put("cmdId", cmdId)
                .put("deviceId", deviceId)
                .put("deviceName", deviceName)
                .put("completedAtMs", completedAtMs)
                .put("readOnly", readOnly)
                .put("fastMode", !needsOutboxFolder)
                .put("summary", summary)
                .put("results", resultsArr)
            if (needsOutboxFolder) {
                fullResult.put("outboxFolderName", folderName)
            }
            if (abortedRemaining > 0) {
                fullResult.put("abortedRemaining", abortedRemaining)
            }

            TerminalBridgePrefs.setLastLiveCmdId(context, cmdId)
            archiveProcessedCmdFile(accessToken, inboxId, cmdFileId, safeCmdId)

            val fullResultBytes = fullResult.toString(2).toByteArray(Charsets.UTF_8)
            writeLastResultFast(accessToken, outboxId, fullResultBytes)

            if (needsOutboxFolder) {
                TerminalBridgeEngine.uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = resultFolderId,
                    fileName = "result.json",
                    mimeType = "application/json",
                    bytes = fullResultBytes
                )
                val pointer = JSONObject()
                    .put("cmdId", cmdId)
                    .put("deviceId", deviceId)
                    .put("deviceName", deviceName)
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
            }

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
            "archive_to_drive" -> handleArchiveToDrive(context, root, cmd, readOnly, accessToken, onLog)
            "screen_state" -> handleScreenState(cmd, index, accessToken, resultFolderId, onLog)
            "screen_tap" -> handleScreenTap(cmd, onLog)
            "screen_swipe" -> handleScreenSwipe(cmd, onLog)
            "screen_text" -> handleScreenText(cmd, onLog)
            "screen_global" -> handleScreenGlobal(cmd, onLog)
            "screen_wait" -> handleScreenWait(cmd)
            "screen_launch" -> handleScreenLaunch(cmd, onLog)
            "screen_open_url" -> handleScreenOpenUrl(cmd, onLog)
            "screen_wait_and_tap" -> handleScreenWaitAndTap(cmd, onLog)
            "screen_scroll_to_tap" -> handleScreenScrollToTap(cmd, onLog)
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
            .put("screenAgentConnected", LunarScreenAgentService.isServiceConnected)
            .put("screenAgentArmed", LunarScreenAgentService.isArmed)
            .put("screenAgentEmergencyStopped", LunarScreenAgentService.isEmergencyStopped())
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

    /**
     * 指定ファイルを Google Drive の「My digital record/<archiveRoot>/<category>/」へ
     * 直接ストリーミングアップロードし、archive_catalog.json へ台帳記録する。
     * moveToTrash=true かつ !readOnly かつ ack=true の場合のみ、アップロード成功確認後に
     * スマホ側の元ファイルを .lunarterminal-trash へ安全退避する。
     */
    private suspend fun handleArchiveToDrive(
        context: Context,
        root: File,
        cmd: JSONObject,
        readOnly: Boolean,
        accessToken: String,
        onLog: (String) -> Unit
    ): JSONObject {
        val archiveRootName = cmd.optString("archiveRoot", "スマホ整理アーカイブ").trim().ifBlank { "スマホ整理アーカイブ" }
        val wantTrash = cmd.optBoolean("moveToTrash", false)
        val ack = cmd.optBoolean("ack", false)
        val canTrash = wantTrash && !readOnly && ack

        val rawItems = mutableListOf<JSONObject>()
        val itemsArr = cmd.optJSONArray("items")
        if (itemsArr != null && itemsArr.length() > 0) {
            for (i in 0 until itemsArr.length()) {
                itemsArr.optJSONObject(i)?.let { rawItems.add(it) }
            }
        } else if (cmd.optString("path", "").isNotBlank()) {
            rawItems.add(cmd)
        }
        if (rawItems.isEmpty()) {
            return JSONObject().put("ok", false).put("action", "archive_to_drive").put("error", "転送対象がありません")
        }

        val myDigitalRecordId = DriveRootResolver.getRootFolderId(context.applicationContext)
            ?: return JSONObject().put("ok", false).put("action", "archive_to_drive").put("error", "My digital record ルートフォルダが未設定です")

        val archiveRootId = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = myDigitalRecordId,
            defaultName = archiveRootName,
            aliasNames = listOf(archiveRootName)
        )

        // 既存カタログを読み込み（なければ新規作成）
        val rootFiles = GoogleDriveClient.listFolderFilesDirect(accessToken, archiveRootId)
        val catalogArr = runCatching {
            val existingCatId = rootFiles["archive_catalog.json"]
            if (!existingCatId.isNullOrBlank()) {
                JSONArray(GoogleDriveClient.downloadFileTextDirect(accessToken, existingCatId))
            } else {
                JSONArray()
            }
        }.getOrDefault(JSONArray())

        val categoryFolderCache = HashMap<String, String>()
        val resultsArr = JSONArray()
        var uploadedCount = 0
        var trashedCount = 0
        var totalUploadedBytes = 0L

        for (item in rawItems) {
            val rawPath = item.optString("path", "").trim()
            val category = item.optString("category", "05_その他・保留")
                .trim()
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .ifBlank { "05_その他・保留" }
            val note = item.optString("note", "").trim()
            val priority = item.optString("priority", "").trim()

            val safeRel = TerminalBridgePolicy.normalizeRelativePath(rawPath)
            val src = if (safeRel != null) TerminalBridgePolicy.resolveSafeFile(root, safeRel) else null
            if (safeRel == null || src == null || !src.exists() || !src.isFile) {
                resultsArr.put(
                    JSONObject()
                        .put("path", rawPath)
                        .put("ok", false)
                        .put("error", "ファイルが見つかりません")
                )
                continue
            }

            try {
                val catFolderId = categoryFolderCache.getOrPut(category) {
                    GoogleDriveClient.ensureSubfolderDirect(
                        accessToken = accessToken,
                        parentFolderId = archiveRootId,
                        defaultName = category,
                        aliasNames = listOf(category)
                    )
                }

                val existingInCat = GoogleDriveClient.listFolderFilesDirect(accessToken, catFolderId)
                val uploadName = if (existingInCat.containsKey(src.name)) {
                    val base = src.nameWithoutExtension
                    val ext = src.extension
                    val suffix = System.currentTimeMillis().toString().takeLast(5)
                    if (ext.isNotEmpty()) "${base}_${suffix}.${ext}" else "${base}_${suffix}"
                } else {
                    src.name
                }

                val fileBytes = src.length()
                val mime = guessMimeType(src.name)
                onLog("Drive へ転送中: ${src.name} (${TerminalBridgePolicy.formatBytes(fileBytes)}) -> $category")

                val driveFileId = GoogleDriveClient.uploadFileDirect(
                    accessToken = accessToken,
                    folderId = catFolderId,
                    fileName = uploadName,
                    mimeType = mime,
                    file = src
                )
                if (driveFileId.isBlank()) {
                    throw IllegalStateException("Drive アップロード ID が空です")
                }

                uploadedCount++
                totalUploadedBytes += fileBytes
                val driveUrl = "https://drive.google.com/file/d/$driveFileId/view"

                var movedToTrash = false
                var trashDetail = if (wantTrash && !canTrash) {
                    "読み取り専用または ack 未指定のためスマホ原本は保持"
                } else {
                    "スマホ原本は保持"
                }
                if (canTrash) {
                    val tr = TerminalBridgeEngine.trashSingleFileSync(
                        context = context,
                        root = root,
                        rawRelativePath = safeRel,
                        reason = "Drive($category)へアーカイブ済み: $note".trim()
                    )
                    movedToTrash = tr.first
                    trashDetail = tr.second
                    if (movedToTrash) trashedCount++
                }

                val entry = JSONObject()
                    .put("archivedAtMs", System.currentTimeMillis())
                    .put("originalPath", safeRel)
                    .put("fileName", uploadName)
                    .put("bytes", fileBytes)
                    .put("human", TerminalBridgePolicy.formatBytes(fileBytes))
                    .put("category", category)
                    .put("note", note)
                    .put("priority", priority)
                    .put("driveFileId", driveFileId)
                    .put("driveUrl", driveUrl)
                    .put("movedToTrash", movedToTrash)
                catalogArr.put(entry)

                resultsArr.put(
                    JSONObject()
                        .put("path", safeRel)
                        .put("ok", true)
                        .put("category", category)
                        .put("fileName", uploadName)
                        .put("human", TerminalBridgePolicy.formatBytes(fileBytes))
                        .put("driveFileId", driveFileId)
                        .put("driveUrl", driveUrl)
                        .put("movedToTrash", movedToTrash)
                        .put("trashDetail", trashDetail)
                )
                onLog("転送完了: $uploadName -> $category" + if (movedToTrash) " (安全退避済)" else "")
            } catch (e: Exception) {
                val msg = e.message ?: "転送エラー"
                onLog("転送失敗: ${src.name} ($msg)")
                resultsArr.put(
                    JSONObject()
                        .put("path", safeRel)
                        .put("ok", false)
                        .put("error", msg)
                )
            }
        }

        // 台帳 JSON を更新
        runCatching {
            TerminalBridgeEngine.uploadOrOverwrite(
                accessToken = accessToken,
                folderId = archiveRootId,
                fileName = "archive_catalog.json",
                mimeType = "application/json",
                bytes = catalogArr.toString(2).toByteArray(Charsets.UTF_8)
            )
        }

        return JSONObject()
            .put("ok", uploadedCount > 0)
            .put("action", "archive_to_drive")
            .put("archiveRoot", archiveRootName)
            .put("uploadedCount", uploadedCount)
            .put("trashedCount", trashedCount)
            .put("totalUploadedBytes", totalUploadedBytes)
            .put("totalUploadedHuman", TerminalBridgePolicy.formatBytes(totalUploadedBytes))
            .put("results", resultsArr)
    }

    private fun guessMimeType(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp3" -> "audio/mpeg"
            "ogg" -> "audio/ogg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "m4a" -> "audio/mp4"
            "pdf" -> "application/pdf"
            "txt", "md", "csv" -> "text/plain"
            "json" -> "application/json"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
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

    private suspend fun handleScreenState(
        cmd: JSONObject,
        index: Int,
        accessToken: String,
        resultFolderId: String,
        onLog: (String) -> Unit
    ): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_state").put("error", "画面操作エージェントのユーザー補助サービスがオフです")
        val maxNodes = cmd.optInt("maxNodes", 80).coerceIn(10, 160)
        val wantScreenshot = cmd.optBoolean("screenshot", true)
        val maxSide = cmd.optInt("maxSide", 960).coerceIn(320, 1600)

        val stateObj = svc.dumpUiState(maxNodes)
        stateObj.put("action", "screen_state")
        if (!stateObj.optBoolean("ok", false)) {
            return stateObj
        }

        if (wantScreenshot) {
            val (jpeg, err) = svc.captureScreenshotJpeg(maxSide)
            if (jpeg != null) {
                val fileName = "screen_${index}.jpg"
                val fileId = TerminalBridgeEngine.uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = resultFolderId,
                    fileName = fileName,
                    mimeType = "image/jpeg",
                    bytes = jpeg
                )
                stateObj.put("screenshotFile", fileName)
                stateObj.put("screenshotFileId", fileId)
                stateObj.put("screenshotBytes", jpeg.size)
                onLog("画面キャプチャ送信: $fileName (${TerminalBridgePolicy.formatBytes(jpeg.size.toLong())})")
            } else {
                stateObj.put("screenshotError", err ?: "スクショ取得失敗")
            }
        }
        return stateObj
    }

    private suspend fun handleScreenTap(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_tap").put("error", "画面操作エージェントが未接続です")
        val durationMs = cmd.optLong("durationMs", 60L)
        val targetText = cmd.optString("text", "").trim().ifBlank { null }
        val targetId = cmd.optString("id", "").trim().ifBlank { null }
        val exact = cmd.optBoolean("exact", false)
        val clickableOnly = cmd.optBoolean("clickableOnly", false)

        val (ok, msg) = if (targetText != null || targetId != null) {
            svc.performTapByTarget(targetText, targetId, durationMs, exact, clickableOnly)
        } else {
            val x = cmd.optDouble("x", -1.0).toFloat()
            val y = cmd.optDouble("y", -1.0).toFloat()
            if (x < 0f || y < 0f) {
                false to "座標 (x, y) または text/id を指定してください"
            } else {
                svc.performTap(x, y, durationMs)
            }
        }
        onLog("screen_tap: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_tap").put("detail", msg)
    }

    private suspend fun handleScreenSwipe(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_swipe").put("error", "画面操作エージェントが未接続です")
        val x1 = cmd.optDouble("x1", -1.0).toFloat()
        val y1 = cmd.optDouble("y1", -1.0).toFloat()
        val x2 = cmd.optDouble("x2", -1.0).toFloat()
        val y2 = cmd.optDouble("y2", -1.0).toFloat()
        val durationMs = cmd.optLong("durationMs", 320L)
        val settleMs = cmd.optLong("settleMs", 350L)
        if (x1 < 0f || y1 < 0f || x2 < 0f || y2 < 0f) {
            return JSONObject().put("ok", false).put("action", "screen_swipe").put("error", "座標 (x1, y1, x2, y2) を指定してください")
        }
        val (ok, msg) = svc.performSwipe(x1, y1, x2, y2, durationMs, settleMs)
        onLog("screen_swipe: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_swipe").put("detail", msg)
    }

    private suspend fun handleScreenText(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_text").put("error", "画面操作エージェントが未接続です")
        val text = cmd.optString("text", "")
        val targetText = cmd.optString("targetText", "").trim().ifBlank { null }
        val targetId = cmd.optString("targetId", "").trim().ifBlank { null }
        val tapX = if (cmd.has("x")) cmd.optDouble("x").toFloat() else null
        val tapY = if (cmd.has("y")) cmd.optDouble("y").toFloat() else null
        val submit = cmd.optBoolean("submit", false)
        val (ok, msg) = svc.performTextInput(text, targetText, targetId, tapX, tapY, submit)
        onLog("screen_text: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_text").put("detail", msg)
    }

    private fun handleScreenGlobal(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_global").put("error", "画面操作エージェントが未接続です")
        val key = cmd.optString("key", "").trim()
        val (ok, msg) = svc.performGlobalKey(key)
        onLog("screen_global: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_global").put("detail", msg)
    }

    private suspend fun handleScreenWait(cmd: JSONObject): JSONObject {
        val ms = cmd.optLong("ms", 800L).coerceIn(100L, 5_000L)
        delay(ms)
        return JSONObject().put("ok", true).put("action", "screen_wait").put("waitedMs", ms)
    }

    private suspend fun handleScreenWaitAndTap(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_wait_and_tap").put("error", "画面操作エージェントが未接続です")
        val targetText = cmd.optString("text", "").trim().ifBlank { null }
        val targetId = cmd.optString("id", "").trim().ifBlank { null }
        val timeoutMs = cmd.optLong("timeoutMs", 4_000L)
        val pollMs = cmd.optLong("pollMs", 250L)
        val durationMs = cmd.optLong("durationMs", 60L)
        val exact = cmd.optBoolean("exact", false)
        val clickableOnly = cmd.optBoolean("clickableOnly", false)
        val (ok, msg) = svc.waitAndTapTarget(targetText, targetId, timeoutMs, pollMs, durationMs, exact, clickableOnly)
        onLog("screen_wait_and_tap: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_wait_and_tap").put("detail", msg)
    }

    private suspend fun handleScreenScrollToTap(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_scroll_to_tap").put("error", "画面操作エージェントが未接続です")
        val targetText = cmd.optString("text", "").trim().ifBlank { null }
        val targetId = cmd.optString("id", "").trim().ifBlank { null }
        val direction = cmd.optString("direction", "down").trim()
        val maxSwipes = cmd.optInt("maxSwipes", 5)
        val swipeDurationMs = cmd.optLong("swipeDurationMs", 320L)
        val settleMs = cmd.optLong("settleMs", 450L)
        val durationMs = cmd.optLong("durationMs", 60L)
        val exact = cmd.optBoolean("exact", false)
        val clickableOnly = cmd.optBoolean("clickableOnly", false)
        val (ok, msg) = svc.scrollAndTapTarget(
            targetText = targetText,
            targetId = targetId,
            direction = direction,
            maxSwipes = maxSwipes,
            swipeDurationMs = swipeDurationMs,
            settleMs = settleMs,
            durationMs = durationMs,
            exact = exact,
            clickableOnly = clickableOnly
        )
        onLog("screen_scroll_to_tap: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_scroll_to_tap").put("detail", msg)
    }

    private fun handleScreenLaunch(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_launch").put("error", "画面操作エージェントが未接続です")
        val target = cmd.optString("package", "").trim().ifBlank { cmd.optString("app", "").trim() }
        val (ok, msg) = svc.launchApp(target)
        onLog("screen_launch: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_launch").put("detail", msg)
    }

    private fun handleScreenOpenUrl(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_open_url").put("error", "画面操作エージェントが未接続です")
        val url = cmd.optString("url", "").trim()
        val pkg = cmd.optString("package", "").trim().ifBlank { null }
        val (ok, msg) = svc.openUrl(url, pkg)
        onLog("screen_open_url: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_open_url").put("detail", msg)
    }

    /**
     * 画面操作オン中の継続スナップショット送信。
     * outbox/live_screen_latest.json と outbox/live_screen_latest.jpg を上書き更新する。
     */
    suspend fun pushLiveScreenSnapshotOnce(context: Context): Boolean = withContext(Dispatchers.IO) {
        val svc = LunarScreenAgentService.getActiveInstance() ?: return@withContext false
        if (!LunarScreenAgentService.isArmed || LunarScreenAgentService.isEmergencyStopped()) {
            return@withContext false
        }
        val stateObj = svc.dumpUiState(maxNodes = 60)
        if (!stateObj.optBoolean("ok", false)) {
            return@withContext false
        }
        val (jpeg, _) = svc.captureScreenshotJpeg(maxSide = 720)
        stateObj.put("deviceId", DeviceProfileStore.getDeviceId(context))
        stateObj.put("deviceName", DeviceProfileStore.getDeviceNickname(context))
        stateObj.put("capturedAtMs", System.currentTimeMillis())

        TerminalBridgeEngine.withDriveTerminal(context) { accessToken, terminalId ->
            val outboxId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = terminalId,
                defaultName = "outbox",
                aliasNames = listOf("outbox", "Outbox")
            )
            if (jpeg != null) {
                val jpgId = TerminalBridgeEngine.uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = outboxId,
                    fileName = "live_screen_latest.jpg",
                    mimeType = "image/jpeg",
                    bytes = jpeg
                )
                stateObj.put("screenshotFile", "live_screen_latest.jpg")
                stateObj.put("screenshotFileId", jpgId)
                stateObj.put("screenshotBytes", jpeg.size)
            }
            TerminalBridgeEngine.uploadOrOverwrite(
                accessToken = accessToken,
                folderId = outboxId,
                fileName = "live_screen_latest.json",
                mimeType = "application/json",
                bytes = stateObj.toString(2).toByteArray(Charsets.UTF_8)
            )
            true
        }
    }
}
