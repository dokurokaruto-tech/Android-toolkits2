package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * pcbridge の思想を Android 特化で実装した軽量リアルタイム HTTP ブリッジサーバー。
 *
 * - 外部ライブラリ不要（純 Java ServerSocket ベース）
 * - 起動ごとにランダムトークン発行（定時間比較）
 * - すべてのパスを TerminalBridgePolicy.resolveSafeFile で厳格検証
 * - 既定は読み取り専用（readonly = true）。退避許可時のみ /trash?ack=1 で安全退避
 * - 画像サムネイル (/image)、動画フレーム抽出 (/video_thumb)、一覧ギャラリー (/gallery) をリアルタイム提供
 */
internal class TerminalHttpServer(
    private val context: Context,
    val port: Int = DEFAULT_PORT,
    val bindAllInterfaces: Boolean = true,
    @Volatile var readOnly: Boolean = true,
    val token: String = generateToken(),
    private val storageRootOverride: File? = null
) {

    companion object {
        const val DEFAULT_PORT = 8787
        private const val MAX_READ_BYTES = 128 * 1024
        private const val MAX_HEX_BYTES = 4096
        private const val MAX_GALLERY_ITEMS = 60

        fun generateToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null
    private val startedAtMs = System.currentTimeMillis()
    private val recentLogs = CopyOnWriteArrayList<String>()

    val isRunning: Boolean
        get() = running.get()

    val boundPort: Int
        get() = serverSocket?.localPort ?: port

    fun getRecentLogs(): List<String> = recentLogs.toList()

    private fun recordLog(line: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        recentLogs.add("[$ts] $line")
        while (recentLogs.size > 80) {
            recentLogs.removeAt(0)
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val bindAddr = if (bindAllInterfaces) {
            InetAddress.getByName("0.0.0.0")
        } else {
            InetAddress.getByName("127.0.0.1")
        }
        val ss = ServerSocket(port, 32, bindAddr)
        serverSocket = ss
        workerPool = Executors.newFixedThreadPool(6)
        recordLog("起動: ${bindAddr.hostAddress}:${ss.localPort} (readonly=$readOnly)")

        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = ss.accept()
                    workerPool?.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }, "TerminalHttpServer-Accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
        acceptThread = null
        recordLog("停止しました")
    }

    private fun rootDir(): File = storageRootOverride ?: TerminalBridgeEngine.storageRoot()

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 15_000
            val input = BufferedInputStream(s.getInputStream())
            val output = s.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                sendJson(output, 400, JSONObject().put("error", "bad_request"))
                return
            }
            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]

            // ヘッダ読み取り
            val headers = HashMap<String, String>()
            while (true) {
                val h = readLine(input) ?: break
                if (h.isEmpty()) break
                val idx = h.indexOf(':')
                if (idx > 0) {
                    headers[h.substring(0, idx).trim().lowercase(Locale.US)] = h.substring(idx + 1).trim()
                }
            }

            if (method != "GET" && method != "HEAD") {
                sendJson(output, 405, JSONObject().put("error", "method_not_allowed"))
                return
            }

            val qIdx = rawTarget.indexOf('?')
            val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
            val queryStr = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
            val query = parseQuery(queryStr)

            // トークン認証（?token= または X-Terminal-Token / X-PCB-Token ヘッダ）
            val providedToken = query["token"]
                ?: headers["x-terminal-token"]
                ?: headers["x-pcb-token"]
                ?: ""
            if (!isTokenValid(providedToken)) {
                recordLog("401 $path")
                sendJson(output, 401, JSONObject().put("error", "unauthorized").put("detail", "valid token required"))
                return
            }

            recordLog("200 $path${query["path"]?.let { " ($it)" } ?: ""}")

            try {
                when (path) {
                    "/", "/health" -> handleHealth(output)
                    "/help" -> handleHelp(output)
                    "/du" -> handleDu(output, query)
                    "/list" -> handleList(output, query)
                    "/top" -> handleTop(output, query)
                    "/find" -> handleFind(output, query)
                    "/stat" -> handleStat(output, query)
                    "/read" -> handleRead(output, query)
                    "/hex" -> handleHex(output, query)
                    "/image" -> handleImage(output, query)
                    "/video_thumb" -> handleVideoThumb(output, query)
                    "/gallery" -> handleGallery(output, query, providedToken)
                    "/trash" -> handleTrash(output, query)
                    else -> sendJson(output, 404, JSONObject().put("error", "not_found").put("path", path))
                }
            } catch (e: Exception) {
                recordLog("500 $path: ${e.message}")
                sendJson(output, 500, JSONObject().put("error", "internal_error").put("detail", e.message ?: "error"))
            }
        }
    }

    private fun isTokenValid(provided: String): Boolean {
        if (token.isBlank() || provided.isBlank()) return false
        return MessageDigest.isEqual(token.toByteArray(Charsets.UTF_8), provided.toByteArray(Charsets.UTF_8))
    }

    private fun handleHealth(out: OutputStream) {
        val root = rootDir()
        val obj = JSONObject()
            .put("ok", true)
            .put("service", "LunarTerminal Live Bridge")
            .put("version", "1.0.16")
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("readonly", readOnly)
            .put("port", boundPort)
            .put("storageRoot", root.absolutePath)
            .put("startedAtMs", startedAtMs)
            .put("nowMs", System.currentTimeMillis())
        if (storageRootOverride == null) {
            runCatching {
                val stat = android.os.StatFs(root.path)
                obj.put("totalBytes", stat.totalBytes)
                obj.put("freeBytes", stat.availableBytes)
                obj.put("usedBytes", (stat.totalBytes - stat.availableBytes).coerceAtLeast(0L))
            }
        }
        sendJson(out, 200, obj)
    }

    private fun handleHelp(out: OutputStream) {
        val endpoints = JSONArray()
            .put(JSONObject().put("path", "/health").put("desc", "稼働状態・空き容量・モード確認"))
            .put(JSONObject().put("path", "/du?path=&depth=2").put("desc", "フォルダ別容量集計"))
            .put(JSONObject().put("path", "/list?path=&sort=size|mtime|name&limit=200").put("desc", "フォルダ内ファイル一覧"))
            .put(JSONObject().put("path", "/top?path=&n=50").put("desc", "大容量ファイルランキング"))
            .put(JSONObject().put("path", "/find?q=&ext=&min_mb=0&limit=100").put("desc", "条件検索"))
            .put(JSONObject().put("path", "/stat?path=...").put("desc", "ファイル詳細・ハッシュ"))
            .put(JSONObject().put("path", "/read?path=...&max=65536").put("desc", "テキスト・JSON・ログ読取"))
            .put(JSONObject().put("path", "/hex?path=...&offset=0&len=256").put("desc", "バイナリ先頭ダンプ＋ハッシュ"))
            .put(JSONObject().put("path", "/image?path=...&max_side=900&quality=78").put("desc", "画像サムネイル (image/jpeg)"))
            .put(JSONObject().put("path", "/video_thumb?path=...&max_side=640").put("desc", "動画フレーム抽出サムネイル (image/jpeg)"))
            .put(JSONObject().put("path", "/gallery?path=...&limit=40").put("desc", "写真・動画のブラウザ目視ギャラリー (text/html)"))
            .put(JSONObject().put("path", "/trash?path=...&ack=1").put("desc", "安全退避 (.lunarterminal-trash へ移動。readonly=false 時のみ)"))
        sendJson(
            out,
            200,
            JSONObject()
                .put("ok", true)
                .put("readonly", readOnly)
                .put("endpoints", endpoints)
        )
    }

    private fun resolveTargetDir(rawPath: String?): File? {
        val root = rootDir()
        if (rawPath.isNullOrBlank() || rawPath == "/" || rawPath == ".") return root
        return TerminalBridgePolicy.resolveSafeFile(root, rawPath)
    }

    private fun handleDu(out: OutputStream, query: Map<String, String>) {
        val dir = resolveTargetDir(query["path"])
            ?: return sendJson(out, 403, JSONObject().put("error", "forbidden_path"))
        if (!dir.exists() || !dir.isDirectory) {
            return sendJson(out, 404, JSONObject().put("error", "not_a_directory"))
        }
        val depth = (query["depth"]?.toIntOrNull() ?: 2).coerceIn(1, 3)
        val rootPrefix = rootDir().canonicalPath.trimEnd(File.separatorChar) + File.separator
        val totals = HashMap<String, Long>()
        val counts = HashMap<String, Int>()
        var scanned = 0

        fun walk(curr: File, relBase: String, d: Int) {
            val children = curr.listFiles() ?: return
            for (c in children) {
                val rel = c.canonicalPath.removePrefix(rootPrefix).replace('\\', '/')
                if (TerminalBridgePolicy.normalizeRelativePath(rel) == null) continue
                if (c.isDirectory) {
                    if (scanned < 80_000) walk(c, rel, d + 1)
                } else if (c.isFile) {
                    scanned++
                    val len = c.length().coerceAtLeast(0L)
                    val segs = rel.split('/')
                    val maxLevel = minOf(depth, (segs.size - 1).coerceAtLeast(1))
                    for (lv in 1..maxLevel) {
                        val key = if (segs.size == 1) "(root)" else segs.take(lv).joinToString("/")
                        totals[key] = (totals[key] ?: 0L) + len
                        counts[key] = (counts[key] ?: 0) + 1
                    }
                }
            }
        }
        walk(dir, "", 0)

        val arr = JSONArray()
        totals.entries.sortedByDescending { it.value }.take(120).forEach { (folder, bytes) ->
            arr.put(
                JSONObject()
                    .put("folder", folder)
                    .put("sizeBytes", bytes)
                    .put("sizeLabel", TerminalBridgePolicy.formatBytes(bytes))
                    .put("fileCount", counts[folder] ?: 0)
            )
        }
        sendJson(out, 200, JSONObject().put("ok", true).put("scannedFiles", scanned).put("folders", arr))
    }

    private fun handleList(out: OutputStream, query: Map<String, String>) {
        val dir = resolveTargetDir(query["path"])
            ?: return sendJson(out, 403, JSONObject().put("error", "forbidden_path"))
        if (!dir.exists() || !dir.isDirectory) {
            return sendJson(out, 404, JSONObject().put("error", "not_a_directory"))
        }
        val sort = query["sort"]?.lowercase(Locale.US) ?: "size"
        val limit = (query["limit"]?.toIntOrNull() ?: 200).coerceIn(1, 1000)
        val rootPrefix = rootDir().canonicalPath.trimEnd(File.separatorChar) + File.separator

        val rawChildren = (dir.listFiles() ?: emptyArray()).mapNotNull { f ->
            val rel = runCatching { f.canonicalPath.removePrefix(rootPrefix).replace('\\', '/') }.getOrNull() ?: return@mapNotNull null
            if (TerminalBridgePolicy.normalizeRelativePath(rel) == null) return@mapNotNull null
            f to rel
        }

        val sorted = when (sort) {
            "mtime" -> rawChildren.sortedByDescending { it.first.lastModified() }
            "name" -> rawChildren.sortedBy { it.first.name.lowercase(Locale.US) }
            else -> rawChildren.sortedWith(compareBy<Pair<File, String>> { !it.first.isDirectory }.thenByDescending { it.first.length() })
        }

        val arr = JSONArray()
        sorted.take(limit).forEach { (f, rel) ->
            arr.put(
                JSONObject()
                    .put("name", f.name)
                    .put("path", rel)
                    .put("isDir", f.isDirectory)
                    .put("sizeBytes", if (f.isFile) f.length() else 0L)
                    .put("sizeLabel", if (f.isFile) TerminalBridgePolicy.formatBytes(f.length()) else "DIR")
                    .put("modifiedMs", f.lastModified())
                    .put("category", if (f.isDirOrFile()) "Dir" else TerminalBridgePolicy.classifyCategory(f.name))
            )
        }
        sendJson(out, 200, JSONObject().put("ok", true).put("total", rawChildren.size).put("items", arr))
    }

    private fun File.isDirOrFile(): Boolean = isDirectory

    private fun handleTop(out: OutputStream, query: Map<String, String>) {
        val dir = resolveTargetDir(query["path"])
            ?: return sendJson(out, 403, JSONObject().put("error", "forbidden_path"))
        val n = (query["n"]?.toIntOrNull() ?: 50).coerceIn(1, 300)
        val rootPrefix = rootDir().canonicalPath.trimEnd(File.separatorChar) + File.separator
        val list = ArrayList<Pair<File, String>>(2048)

        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty() && list.size < 80_000) {
            val d = stack.removeLast()
            val children = d.listFiles() ?: continue
            for (c in children) {
                val rel = runCatching { c.canonicalPath.removePrefix(rootPrefix).replace('\\', '/') }.getOrNull() ?: continue
                if (TerminalBridgePolicy.normalizeRelativePath(rel) == null) continue
                if (c.isDirectory) stack.add(c) else if (c.isFile) list.add(c to rel)
            }
        }

        val arr = JSONArray()
        list.sortedByDescending { it.first.length() }.take(n).forEach { (f, rel) ->
            arr.put(
                JSONObject()
                    .put("path", rel)
                    .put("sizeBytes", f.length())
                    .put("sizeLabel", TerminalBridgePolicy.formatBytes(f.length()))
                    .put("modifiedMs", f.lastModified())
                    .put("category", TerminalBridgePolicy.classifyCategory(f.name))
            )
        }
        sendJson(out, 200, JSONObject().put("ok", true).put("scannedFiles", list.size).put("items", arr))
    }

    private fun handleFind(out: OutputStream, query: Map<String, String>) {
        val dir = resolveTargetDir(query["path"])
            ?: return sendJson(out, 403, JSONObject().put("error", "forbidden_path"))
        val q = (query["q"] ?: "").trim().lowercase(Locale.US)
        val ext = (query["ext"] ?: "").trim().lowercase(Locale.US).trimStart('.')
        val minBytes = ((query["min_mb"]?.toDoubleOrNull() ?: 0.0) * 1024 * 1024).toLong().coerceAtLeast(0L)
        val limit = (query["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 500)
        val rootPrefix = rootDir().canonicalPath.trimEnd(File.separatorChar) + File.separator

        val matches = ArrayList<Pair<File, String>>()
        val stack = ArrayDeque<File>()
        stack.add(dir)
        var scanned = 0
        while (stack.isNotEmpty() && scanned < 80_000 && matches.size < limit) {
            val d = stack.removeLast()
            val children = d.listFiles() ?: continue
            for (c in children) {
                val rel = runCatching { c.canonicalPath.removePrefix(rootPrefix).replace('\\', '/') }.getOrNull() ?: continue
                if (TerminalBridgePolicy.normalizeRelativePath(rel) == null) continue
                if (c.isDirectory) {
                    stack.add(c)
                } else if (c.isFile) {
                    scanned++
                    if (c.length() < minBytes) continue
                    if (q.isNotBlank() && !rel.lowercase(Locale.US).contains(q)) continue
                    if (ext.isNotBlank() && c.extension.lowercase(Locale.US) != ext) continue
                    matches.add(c to rel)
                    if (matches.size >= limit) break
                }
            }
        }

        val arr = JSONArray()
        matches.sortedByDescending { it.first.length() }.forEach { (f, rel) ->
            arr.put(
                JSONObject()
                    .put("path", rel)
                    .put("sizeBytes", f.length())
                    .put("sizeLabel", TerminalBridgePolicy.formatBytes(f.length()))
                    .put("modifiedMs", f.lastModified())
                    .put("category", TerminalBridgePolicy.classifyCategory(f.name))
            )
        }
        sendJson(out, 200, JSONObject().put("ok", true).put("count", matches.size).put("items", arr))
    }

    private fun handleStat(out: OutputStream, query: Map<String, String>) {
        val rawPath = query["path"] ?: return sendJson(out, 400, JSONObject().put("error", "missing_path"))
        val file = TerminalBridgePolicy.resolveSafeFile(rootDir(), rawPath)
            ?: return sendJson(out, 403, JSONObject().put("error", "forbidden_path"))
        if (!file.exists()) return sendJson(out, 404, JSONObject().put("error", "not_found"))
        val obj = JSONObject()
            .put("ok", true)
            .put("path", TerminalBridgePolicy.normalizeRelativePath(rawPath))
            .put("name", file.name)
            .put("isDir", file.isDirectory)
            .put("sizeBytes", if (file.isFile) file.length() else 0L)
            .put("sizeLabel", if (file.isFile) TerminalBridgePolicy.formatBytes(file.length()) else "DIR")
            .put("modifiedMs", file.lastModified())
            .put("category", TerminalBridgePolicy.classifyCategory(file.name))
        if (file.isFile) {
            obj.put("sha256Head", computeHeadHash(file))
        }
        sendJson(out, 200, obj)
    }

    private fun handleRead(out: OutputStream, query: Map<String, String>) {
        val rawPath = query["path"] ?: return sendJson(out, 400, JSONObject().put("error", "missing_path"))
        val file = TerminalBridgePolicy.resolveSafeFile(rootDir(), rawPath)
            ?: return sendJson(out, 403, JSONObject().put("error", "forbidden_path"))
        if (!file.exists() || !file.isFile) return sendJson(out, 404, JSONObject().put("error", "not_found"))
        val max = (query["max"]?.toIntOrNull() ?: 65536).coerceIn(256, MAX_READ_BYTES)
        val raw = FileInputStream(file).use { input ->
            val buf = ByteArray(minOf(file.length(), max.toLong()).toInt())
            val n = input.read(buf)
            if (n > 0) buf.copyOf(n) else ByteArray(0)
        }
        sendJson(
            out,
            200,
            JSONObject()
                .put("ok", true)
                .put("path", TerminalBridgePolicy.normalizeRelativePath(rawPath))
                .put("sizeBytes", file.length())
                .put("truncated", file.length() > raw.size)
                .put("content", String(raw, Charsets.UTF_8))
        )
    }

    private fun handleHex(out: OutputStream, query: Map<String, String>) {
        val rawPath = query["path"] ?: return sendJson(out, 400, JSONObject().put("error", "missing_path"))
        val file = TerminalBridgePolicy.resolveSafeFile(rootDir(), rawPath)
            ?: return sendJson(out, 403, JSONObject().put("error", "forbidden_path"))
        if (!file.exists() || !file.isFile) return sendJson(out, 404, JSONObject().put("error", "not_found"))
        val offset = (query["offset"]?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
        val len = (query["len"]?.toIntOrNull() ?: 256).coerceIn(16, MAX_HEX_BYTES)
        val bytes = FileInputStream(file).use { input ->
            if (offset > 0) input.channel.position(minOf(offset, file.length()))
            val buf = ByteArray(len)
            val n = input.read(buf)
            if (n > 0) buf.copyOf(n) else ByteArray(0)
        }
        val hexStr = bytes.joinToString(" ") { "%02x".format(it) }
        val ascii = bytes.map { b ->
            val c = b.toInt() and 0xFF
            if (c in 32..126) c.toChar() else '.'
        }.joinToString("")
        sendJson(
            out,
            200,
            JSONObject()
                .put("ok", true)
                .put("path", TerminalBridgePolicy.normalizeRelativePath(rawPath))
                .put("sizeBytes", file.length())
                .put("offset", offset)
                .put("readBytes", bytes.size)
                .put("sha256Head", computeHeadHash(file))
                .put("hex", hexStr)
                .put("ascii", ascii)
        )
    }

    private fun handleImage(out: OutputStream, query: Map<String, String>) {
        val rawPath = query["path"] ?: return sendJson(out, 400, JSONObject().put("error", "missing_path"))
        val file = TerminalBridgePolicy.resolveSafeFile(rootDir(), rawPath)
            ?: return sendJson(out, 403, JSONObject().put("error", "forbidden_path"))
        if (!file.exists() || !file.isFile) return sendJson(out, 404, JSONObject().put("error", "not_found"))
        val maxSide = (query["max_side"]?.toIntOrNull() ?: 900).coerceIn(128, 1920)
        val quality = (query["quality"]?.toIntOrNull() ?: 78).coerceIn(30, 95)

        val jpeg = decodeImageThumbnail(file, maxSide, quality)
            ?: return sendJson(out, 422, JSONObject().put("error", "cannot_decode_image"))
        sendBytes(out, 200, "image/jpeg", jpeg)
    }

    private fun handleVideoThumb(out: OutputStream, query: Map<String, String>) {
        val rawPath = query["path"] ?: return sendJson(out, 400, JSONObject().put("error", "missing_path"))
        val file = TerminalBridgePolicy.resolveSafeFile(rootDir(), rawPath)
            ?: return sendJson(out, 403, JSONObject().put("error", "forbidden_path"))
        if (!file.exists() || !file.isFile) return sendJson(out, 404, JSONObject().put("error", "not_found"))
        val maxSide = (query["max_side"]?.toIntOrNull() ?: 640).coerceIn(128, 1280)

        val retriever = MediaMetadataRetriever()
        val jpeg: ByteArray? = try {
            retriever.setDataSource(file.absolutePath)
            val frame = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime
            if (frame != null) {
                scaleBitmapToJpeg(frame, maxSide, 78)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
        if (jpeg == null) {
            return sendJson(out, 422, JSONObject().put("error", "cannot_extract_video_frame"))
        }
        sendBytes(out, 200, "image/jpeg", jpeg)
    }

    private fun handleGallery(out: OutputStream, query: Map<String, String>, tokenStr: String) {
        val dir = resolveTargetDir(query["path"])
            ?: return sendJson(out, 403, JSONObject().put("error", "forbidden_path"))
        if (!dir.exists() || !dir.isDirectory) {
            return sendJson(out, 404, JSONObject().put("error", "not_a_directory"))
        }
        val limit = (query["limit"]?.toIntOrNull() ?: 40).coerceIn(1, MAX_GALLERY_ITEMS)
        val rootPrefix = rootDir().canonicalPath.trimEnd(File.separatorChar) + File.separator

        val mediaFiles = (dir.listFiles() ?: emptyArray())
            .filter { it.isFile }
            .mapNotNull { f ->
                val rel = runCatching { f.canonicalPath.removePrefix(rootPrefix).replace('\\', '/') }.getOrNull() ?: return@mapNotNull null
                if (TerminalBridgePolicy.normalizeRelativePath(rel) == null) return@mapNotNull null
                val cat = TerminalBridgePolicy.classifyCategory(f.name)
                if (cat == "Images" || cat == "Video") Triple(f, rel, cat) else null
            }
            .sortedByDescending { it.first.length() }
            .take(limit)

        val encToken = URLEncoder.encode(tokenStr, "UTF-8")
        val cards = StringBuilder()
        for ((f, rel, cat) in mediaFiles) {
            val encPath = URLEncoder.encode(rel, "UTF-8")
            val thumbUrl = if (cat == "Video") {
                "/video_thumb?path=$encPath&max_side=480&token=$encToken"
            } else {
                "/image?path=$encPath&max_side=480&quality=72&token=$encToken"
            }
            val safeTitle = escapeHtml(f.name)
            val safeRel = escapeHtml(rel)
            val sizeStr = TerminalBridgePolicy.formatBytes(f.length())
            cards.append(
                """
                <div class="card">
                  <img loading="lazy" src="$thumbUrl" alt="$safeTitle"/>
                  <div class="meta">
                    <div class="name">$safeTitle</div>
                    <div class="sub">$cat · $sizeStr</div>
                    <div class="path">$safeRel</div>
                  </div>
                </div>
                """.trimIndent()
            )
        }

        val titleText = escapeHtml(query["path"] ?: "/")
        val html = """
            <!doctype html>
            <html lang="ja"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>LunarTerminal Gallery — $titleText</title>
            <style>
              body{margin:0;background:#000;color:#fff;font-family:-apple-system,system-ui,sans-serif;padding:20px}
              h1{font-size:24px;margin:0 0 6px} .hint{color:#8e8e93;font-size:13px;margin-bottom:18px}
              .grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(220px,1fr));gap:14px}
              .card{background:#1c1c1e;border:1px solid #2c2c2e;border-radius:14px;overflow:hidden}
              .card img{width:100%;height:170px;object-fit:cover;display:block;background:#111}
              .meta{padding:10px 12px} .name{font-weight:600;font-size:13px;word-break:break-all}
              .sub{color:#fa2d48;font-size:12px;margin-top:3px} .path{color:#8e8e93;font-size:11px;margin-top:3px;word-break:break-all}
            </style></head>
            <body>
              <h1>Terminal Gallery: $titleText</h1>
              <div class="hint">${mediaFiles.size} 件を表示中（サイズ降順）</div>
              <div class="grid">$cards</div>
            </body></html>
        """.trimIndent()
        sendBytes(out, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
    }

    private fun handleTrash(out: OutputStream, query: Map<String, String>) {
        if (readOnly) {
            return sendJson(out, 403, JSONObject().put("error", "readonly_mode").put("detail", "読み取り専用モードのため退避できません"))
        }
        if (query["ack"] != "1") {
            return sendJson(out, 400, JSONObject().put("error", "ack_required").put("detail", "ack=1 が必要です"))
        }
        val rawPath = query["path"] ?: return sendJson(out, 400, JSONObject().put("error", "missing_path"))
        val reason = query["reason"] ?: "Live Bridge 経由で安全退避"
        val res = TerminalBridgeEngine.trashSingleFileSync(context, rootDir(), rawPath, reason)
        if (!res.first) {
            return sendJson(out, 404, JSONObject().put("error", "trash_failed").put("detail", res.second))
        }
        sendJson(out, 200, JSONObject().put("ok", true).put("detail", res.second))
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

    private fun decodeImageThumbnail(file: File, maxSide: Int, quality: Int): ByteArray? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            while ((opts.outWidth / sample) > maxSide * 2 || (opts.outHeight / sample) > maxSide * 2) {
                sample *= 2
            }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return null
            scaleBitmapToJpeg(bmp, maxSide, quality)
        } catch (_: Exception) {
            null
        }
    }

    private fun scaleBitmapToJpeg(bmp: Bitmap, maxSide: Int, quality: Int): ByteArray {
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
        finalBmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        finalBmp.recycle()
        return out.toByteArray()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) break
        }
        return sb.toString()
    }

    private fun parseQuery(qs: String): Map<String, String> {
        if (qs.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in qs.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            val v = if (eq >= 0) pair.substring(eq + 1) else ""
            runCatching {
                map[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
            }
        }
        return map
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun sendJson(out: OutputStream, status: Int, obj: JSONObject) {
        sendBytes(out, status, "application/json; charset=utf-8", obj.toString(2).toByteArray(Charsets.UTF_8))
    }

    private fun sendBytes(out: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            422 -> "Unprocessable Entity"
            else -> "Internal Server Error"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }
}
