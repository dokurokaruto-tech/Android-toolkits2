package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android 単体（PC不要・アカウント不要）で Cloudflare Quick Tunnel を自動開通するマネージャ。
 *
 * Android 10+ の W^X 制限および Go の /etc/resolv.conf 問題を回避するため、
 * 1) nativeLibraryDir/libcloudflared.so からバイナリを実行
 * 2) Quick Tunnel 登録 API (api.trycloudflare.com/tunnel) とエッジ IP 解決は Java/Kotlin 側で実行
 * 3) cloudflared へ --edge IPv4:7844 を直接渡して DNS ゼロで接続
 */
class CloudflaredTunnelManager {

    enum class TunnelState {
        STOPPED,
        STARTING,
        CONNECTED,
        ERROR
    }

    @Volatile
    var state: TunnelState = TunnelState.STOPPED
        private set

    @Volatile
    var publicUrl: String = ""
        private set

    @Volatile
    var statusMessage: String = ""
        private set

    @Volatile
    private var process: Process? = null

    private var workerThread: Thread? = null
    private val stopRequested = AtomicBoolean(false)
    private val logsLock = Any()
    private val tunnelLogs = ArrayDeque<String>()

    fun getRecentLogs(): List<String> = synchronized(logsLock) { tunnelLogs.toList() }

    private fun appendLog(line: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        synchronized(logsLock) {
            tunnelLogs.addLast("[$stamp] $line")
            while (tunnelLogs.size > 80) tunnelLogs.removeFirst()
        }
    }

    fun start(
        context: Context,
        localPort: Int,
        onStateChanged: (TunnelState, String, String) -> Unit
    ) {
        stop()
        stopRequested.set(false)
        state = TunnelState.STARTING
        publicUrl = ""
        statusMessage = "Cloudflare Quick Tunnel を準備中..."
        onStateChanged(state, publicUrl, statusMessage)

        val appCtx = context.applicationContext
        workerThread = Thread({
            runTunnelLifecycle(appCtx, localPort, onStateChanged)
        }, "LunarCloudflaredTunnel").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        stopRequested.set(true)
        val p = process
        process = null
        if (p != null) {
            runCatching { p.destroy() }
            runCatching {
                if (p.isAlive) p.destroyForcibly()
            }
        }
        workerThread?.interrupt()
        workerThread = null
        state = TunnelState.STOPPED
        publicUrl = ""
        statusMessage = "停止中"
    }

    private fun runTunnelLifecycle(
        context: Context,
        localPort: Int,
        onStateChanged: (TunnelState, String, String) -> Unit
    ) {
        val credsFile = File(context.cacheDir, "lunar_cf_creds.json")
        val configFile = File(context.cacheDir, "lunar_cf_config.yml")
        try {
            val binary = File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so")
            if (!binary.exists()) {
                fail("内蔵トンネルバイナリ (libcloudflared.so) が見つかりません", onStateChanged)
                return
            }
            appendLog("バイナリ確認OK: ${binary.name} (${binary.length() / (1024 * 1024)} MB)")

            // Phase 1: Register Quick Tunnel via Java/Android native DNS
            statusMessage = "公開 URL を発行中..."
            onStateChanged(TunnelState.STARTING, "", statusMessage)
            val lease = registerQuickTunnel()
            if (stopRequested.get()) return

            val url = "https://${lease.hostname}"
            publicUrl = url
            statusMessage = "エッジサーバーへ接続中..."
            appendLog("Quick Tunnel 発行完了: $url")
            onStateChanged(TunnelState.STARTING, url, statusMessage)

            // Phase 2: Write credentials JSON
            val credsJson = JSONObject()
                .put("AccountTag", lease.accountTag)
                .put("TunnelID", lease.tunnelId)
                .put("TunnelSecret", lease.secret)
                .toString()
            credsFile.writeText(credsJson, Charsets.UTF_8)

            // Phase 3: Write config YAML
            val configYaml = """
                tunnel: ${lease.tunnelId}
                credentials-file: ${credsFile.absolutePath}
                protocol: http2
                ingress:
                  - hostname: ${lease.hostname}
                    service: http://127.0.0.1:$localPort
                  - service: http_status:404
            """.trimIndent()
            configFile.writeText(configYaml, Charsets.UTF_8)

            // Phase 4: Resolve Cloudflare Edge IPv4 addresses via Java DNS
            val edgeIps = resolveEdgeIps()
            if (edgeIps.isEmpty()) {
                fail("Cloudflare エッジサーバーの IP 解決に失敗しました（通信状況を確認してください）", onStateChanged)
                return
            }
            appendLog("エッジ IP 解決: ${edgeIps.joinToString(", ")}")
            if (stopRequested.get()) return

            // Phase 5: Launch libcloudflared.so with explicit --edge flags (zero Go DNS)
            val cmd = mutableListOf(
                binary.absolutePath,
                "tunnel",
                "--config", configFile.absolutePath,
                "--edge-ip-version", "4",
                "--no-autoupdate"
            )
            for (edge in edgeIps.take(4)) {
                cmd.add("--edge")
                cmd.add(edge)
            }
            cmd.add("run")
            cmd.add(lease.tunnelId)

            val proc = ProcessBuilder(cmd)
                .directory(context.cacheDir)
                .redirectErrorStream(true)
                .start()
            process = proc
            appendLog("cloudflared プロセスを起動しました")

            var announcedConnected = false
            BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                while (!stopRequested.get()) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        appendLog(trimmed.take(220))
                        if (!announcedConnected && trimmed.contains("Registered tunnel connection", ignoreCase = true)) {
                            announcedConnected = true
                            state = TunnelState.CONNECTED
                            statusMessage = "接続完了（リアルタイム探索可能）"
                            onStateChanged(state, url, statusMessage)
                        }
                    }
                }
            }

            val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
            if (!stopRequested.get()) {
                fail("トンネルプロセスが終了しました (code=$exitCode)", onStateChanged)
            }
        } catch (e: Exception) {
            if (!stopRequested.get()) {
                fail(e.message ?: "トンネル接続エラー", onStateChanged)
            }
        } finally {
            runCatching { credsFile.delete() }
            runCatching { configFile.delete() }
        }
    }

    private fun fail(
        message: String,
        onStateChanged: (TunnelState, String, String) -> Unit
    ) {
        appendLog("ERROR: $message")
        state = TunnelState.ERROR
        statusMessage = message
        onStateChanged(state, publicUrl, message)
    }

    private data class QuickTunnelLease(
        val tunnelId: String,
        val hostname: String,
        val accountTag: String,
        val secret: String
    )

    private fun registerQuickTunnel(): QuickTunnelLease {
        val conn = (URL("https://api.trycloudflare.com/tunnel").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "LunarTerminal/1.0")
        }
        try {
            conn.outputStream.use { it.write(ByteArray(0)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("Quick Tunnel API エラー (HTTP $code)")
            }
            val root = JSONObject(body)
            val result = root.getJSONObject("result")
            val tunnelId = result.getString("id")
            val hostname = result.getString("hostname")
            val accountTag = result.getString("account_tag")
            val secret = result.getString("secret")
            if (tunnelId.isBlank() || hostname.isBlank() || secret.isBlank()) {
                throw IllegalStateException("Quick Tunnel 応答が不完全です")
            }
            return QuickTunnelLease(tunnelId, hostname, accountTag, secret)
        } finally {
            conn.disconnect()
        }
    }

    private fun resolveEdgeIps(): List<String> {
        val result = LinkedHashSet<String>()
        val hosts = listOf("region1.v2.argotunnel.com", "region2.v2.argotunnel.com")
        for (host in hosts) {
            runCatching {
                InetAddress.getAllByName(host)
                    .filterIsInstance<Inet4Address>()
                    .forEach { addr ->
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) {
                            result.add("$ip:7844")
                        }
                    }
            }
        }
        return result.toList()
    }
}
