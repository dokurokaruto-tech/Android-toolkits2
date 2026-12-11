package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLEncoder

data class ColabCcuInfo(
    val currentBalance: Double,
    val consumptionRateHourly: Double,
    val assignmentsCount: Int,
    val eligibleGpus: List<String>,
    val ineligibleGpus: List<String>,
    val eligibleTpus: List<String>,
    val fetchedAtMs: Long
) {
    val estimatedHoursRemaining: Double?
        get() = if (consumptionRateHourly > 0.001) currentBalance / consumptionRateHourly else null
}

data class ColabAssignment(
    val endpoint: String,
    val accelerator: String,
    val variantLabel: String,
    val machineShapeLabel: String
)

data class ColabDashboardSnapshot(
    val ccu: ColabCcuInfo,
    val assignments: List<ColabAssignment>,
    val accountEmail: String
)

/**
 * Google Colab 公式 CLI (googlecolab/google-colab-cli) と同一の
 * OAuth2 + セッションバックエンド (/tun/m/ccu-info, /tun/m/assignments, /tun/m/unassign)
 * を使って、コンピュートユニット (CU) 残高・消費レート・稼働ランタイムの取得と停止を行うクライアント。
 */
object ColabComputeClient {

    private const val PREFS_NAME = "colab_compute_prefs"
    private const val KEY_ACCESS_TOKEN = "access_token"
    private const val KEY_REFRESH_TOKEN = "refresh_token"
    private const val KEY_EXPIRES_AT_MS = "expires_at_ms"
    private const val KEY_ACCOUNT_EMAIL = "account_email"
    private const val KEY_CACHED_CCU_JSON = "cached_ccu_json"
    private const val KEY_CACHED_CCU_TS = "cached_ccu_ts"

    private const val AUTH_URI = "https://accounts.google.com/o/oauth2/auth"
    private const val TOKEN_URI = "https://oauth2.googleapis.com/token"
    private const val TOKEN_INFO_URI = "https://oauth2.googleapis.com/tokeninfo"
    private const val DEFAULT_LOOPBACK_PORT = 8085
    private const val DEFAULT_REDIRECT_URI = "http://localhost:$DEFAULT_LOOPBACK_PORT/"
    private const val LOOPBACK_TIMEOUT_MS = 180_000

    @Volatile private var lastAuthRedirectUri: String = DEFAULT_REDIRECT_URI
    @Volatile private var activeLoopbackSocket: ServerSocket? = null
    private const val COLAB_DOMAIN = "https://colab.research.google.com"
    private const val TUN_PREFIX = "/tun/m"
    private const val CLIENT_AGENT = "colab-cli"

    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000

    private val SCOPES = listOf(
        "openid",
        "https://www.googleapis.com/auth/userinfo.email",
        "https://www.googleapis.com/auth/colaboratory"
    )

    // Google Cloud SDK / official google-colab-cli public installed-app OAuth client
    private val publicClientId: String by lazy {
        decodeB64("NzY0MDg2MDUxODUwLTZxcjRwNmdwaTZobjUwNnB0OGVqdXE4M2RpMzQxaHVyLmFwcHMuZ29vZ2xldXNlcmNvbnRlbnQuY29t")
    }

    private val publicClientSecret: String by lazy {
        decodeB64("ZC1GTDk1UTE5cTdNUW1GcGQ3aEhEMFR5")
    }

    private fun decodeB64(encoded: String): String =
        String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isConnected(context: Context): Boolean {
        val p = prefs(context)
        val refresh = p.getString(KEY_REFRESH_TOKEN, "").orEmpty()
        val access = p.getString(KEY_ACCESS_TOKEN, "").orEmpty()
        return refresh.isNotBlank() || access.isNotBlank()
    }

    fun getConnectedEmail(context: Context): String =
        prefs(context).getString(KEY_ACCOUNT_EMAIL, "").orEmpty()

    fun disconnect(context: Context) {
        prefs(context).edit().clear().apply()
    }

    fun getCachedCcuInfo(context: Context): ColabCcuInfo? {
        val p = prefs(context)
        val raw = p.getString(KEY_CACHED_CCU_JSON, null) ?: return null
        val ts = p.getLong(KEY_CACHED_CCU_TS, 0L)
        return runCatching { parseCcuJson(JSONObject(raw), ts) }.getOrNull()
    }

    /**
     * ループバック（http://localhost:<port>/）の一時受信サーバーを起動し、
     * ブラウザで開く Google 認証 URL を返す。
     * 許可後のリダイレクトを自動キャッチして onCodeReceived(code, redirectUri) を呼ぶ。
     */
    fun startLoopbackAuthSession(
        onCodeReceived: (code: String, redirectUri: String) -> Unit
    ): String {
        stopLoopbackAuthSession()
        val server = runCatching {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply {
                soTimeout = LOOPBACK_TIMEOUT_MS
            }
        }.getOrNull()

        val redirectUri = if (server != null) {
            "http://localhost:${server.localPort}/"
        } else {
            DEFAULT_REDIRECT_URI
        }
        lastAuthRedirectUri = redirectUri

        if (server != null) {
            activeLoopbackSocket = server
            Thread({
                try {
                    val socket = server.accept()
                    socket.use { s ->
                        s.soTimeout = 5_000
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                        val requestLine = reader.readLine().orEmpty()
                        val path = requestLine.split(" ").getOrNull(1).orEmpty()
                        val parsed = runCatching { Uri.parse("http://localhost$path") }.getOrNull()
                        val code = parsed?.getQueryParameter("code")?.trim().orEmpty()
                        val err = parsed?.getQueryParameter("error")?.trim().orEmpty()

                        val html = if (code.isNotBlank()) {
                            "<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>" +
                                "<title>LunarTerminal 認証完了</title></head>" +
                                "<body style='background:#0B0B0D;color:#F5F5F7;font-family:-apple-system,sans-serif;text-align:center;padding:48px 20px'>" +
                                "<h2 style='color:#30D158'>✅ 認証コードを受け取りました</h2>" +
                                "<p style='color:#A1A1AA'>LunarTerminal アプリへ戻ると自動で連携が完了します。</p></body></html>"
                        } else {
                            "<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>" +
                                "<title>LunarTerminal 認証エラー</title></head>" +
                                "<body style='background:#0B0B0D;color:#F5F5F7;font-family:-apple-system,sans-serif;text-align:center;padding:48px 20px'>" +
                                "<h2 style='color:#FF453A'>認証がキャンセルまたは失敗しました</h2>" +
                                "<p style='color:#A1A1AA'>${err.ifBlank { "アプリへ戻ってやり直してください。" }}</p></body></html>"
                        }
                        val bodyBytes = html.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/html; charset=UTF-8\r\n" +
                            "Content-Length: ${bodyBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        s.getOutputStream().apply {
                            write(resp.toByteArray(Charsets.UTF_8))
                            write(bodyBytes)
                            flush()
                        }
                        if (code.isNotBlank()) {
                            onCodeReceived(code, redirectUri)
                        }
                    }
                } catch (_: Exception) {
                    // タイムアウトまたは手動停止
                } finally {
                    runCatching { server.close() }
                    if (activeLoopbackSocket === server) {
                        activeLoopbackSocket = null
                    }
                }
            }, "ColabOAuthLoopback").apply {
                isDaemon = true
                start()
            }
        }
        return buildAuthorizationUrl(redirectUri)
    }

    fun stopLoopbackAuthSession() {
        val prev = activeLoopbackSocket
        activeLoopbackSocket = null
        runCatching { prev?.close() }
    }

    fun buildAuthorizationUrl(redirectUri: String = lastAuthRedirectUri): String {
        val targetRedirect = redirectUri.ifBlank { DEFAULT_REDIRECT_URI }
        lastAuthRedirectUri = targetRedirect
        val scopeJoined = SCOPES.joinToString(" ")
        return Uri.parse(AUTH_URI).buildUpon()
            .appendQueryParameter("client_id", publicClientId)
            .appendQueryParameter("redirect_uri", targetRedirect)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", scopeJoined)
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent")
            .build()
            .toString()
    }

    /**
     * ブラウザで取得した認可コードをトークンに交換して端末内へ保存する。
     * 誤ってリダイレクトURL全体（http://localhost:<port>/?code=...）が貼り付けられた場合も
     * code と redirect_uri を自動抽出して交換する。
     */
    suspend fun exchangeAuthorizationCode(
        context: Context,
        rawInput: String,
        redirectUriOverride: String? = null
    ): ColabDashboardSnapshot =
        withContext(Dispatchers.IO) {
            val code = extractCode(rawInput)
            if (code.isBlank()) {
                throw IOException("認証コードが空です。ブラウザのURLまたは認証コードを貼り付けてください。")
            }
            val effectiveRedirectUri = redirectUriOverride?.takeIf { it.isNotBlank() }
                ?: extractRedirectUriFromInput(rawInput)
                ?: lastAuthRedirectUri.ifBlank { DEFAULT_REDIRECT_URI }

            val form = buildFormBody(
                mapOf(
                    "code" to code,
                    "client_id" to publicClientId,
                    "client_secret" to publicClientSecret,
                    "redirect_uri" to effectiveRedirectUri,
                    "grant_type" to "authorization_code"
                )
            )
            val tokenJson = postFormJson(TOKEN_URI, form)
            val accessToken = tokenJson.optString("access_token").trim()
            if (accessToken.isBlank()) {
                val err = tokenJson.optString("error_description")
                    .ifBlank { tokenJson.optString("error", "トークン取得に失敗しました") }
                throw IOException(err)
            }
            val refreshToken = tokenJson.optString("refresh_token").trim()
            val expiresInSec = tokenJson.optLong("expires_in", 3500L).coerceAtLeast(60L)
            val expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L

            val email = runCatching { fetchEmailFromTokenInfo(accessToken) }.getOrDefault("")
            prefs(context).edit().apply {
                putString(KEY_ACCESS_TOKEN, accessToken)
                if (refreshToken.isNotBlank()) {
                    putString(KEY_REFRESH_TOKEN, refreshToken)
                }
                putLong(KEY_EXPIRES_AT_MS, expiresAtMs)
                if (email.isNotBlank()) {
                    putString(KEY_ACCOUNT_EMAIL, email)
                }
            }.apply()

            fetchDashboardSnapshot(context)
        }

    suspend fun fetchDashboardSnapshot(context: Context): ColabDashboardSnapshot =
        withContext(Dispatchers.IO) {
            val token = getValidAccessToken(context)
            val ccuObj = requestColabJson(
                token = token,
                path = "$TUN_PREFIX/ccu-info",
                method = "GET"
            )
            val now = System.currentTimeMillis()
            val ccu = parseCcuJson(ccuObj, now)
            prefs(context).edit()
                .putString(KEY_CACHED_CCU_JSON, ccuObj.toString())
                .putLong(KEY_CACHED_CCU_TS, now)
                .apply()

            val assignments = runCatching { fetchAssignmentsInternal(token) }.getOrDefault(emptyList())
            val email = getConnectedEmail(context)
            ColabDashboardSnapshot(
                ccu = ccu,
                assignments = assignments,
                accountEmail = email
            )
        }

    suspend fun unassignRuntime(context: Context, endpoint: String): Boolean =
        withContext(Dispatchers.IO) {
            val cleanEndpoint = endpoint.trim()
            if (cleanEndpoint.isBlank()) return@withContext false
            val token = getValidAccessToken(context)
            val path = "$TUN_PREFIX/unassign/$cleanEndpoint"

            // Step 1: GET で XSRF トークンを取得
            val getResp = requestColabJson(token = token, path = path, method = "GET")
            val xsrfToken = getResp.optString("token").trim()
            if (xsrfToken.isBlank()) {
                throw IOException("停止トークンの取得に失敗しました")
            }

            // Step 2: X-Goog-Colab-Token を付けて POST で解放
            requestColabRaw(
                token = token,
                path = path,
                method = "POST",
                extraHeaders = mapOf("X-Goog-Colab-Token" to xsrfToken),
                body = "{}"
            )
            true
        }

    suspend fun unassignAllRuntimes(context: Context): Int = withContext(Dispatchers.IO) {
        val token = getValidAccessToken(context)
        val list = fetchAssignmentsInternal(token)
        var stopped = 0
        for (item in list) {
            if (runCatching { unassignRuntime(context, item.endpoint) }.getOrDefault(false)) {
                stopped++
            }
        }
        stopped
    }

    private fun fetchAssignmentsInternal(token: String): List<ColabAssignment> {
        val obj = requestColabJson(
            token = token,
            path = "$TUN_PREFIX/assignments",
            method = "GET"
        )
        val arr = obj.optJSONArray("assignments") ?: return emptyList()
        val out = ArrayList<ColabAssignment>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val endpoint = item.optString("endpoint").trim()
            if (endpoint.isBlank()) continue
            val acc = item.optString("accelerator", "CPU").ifBlank { "CPU" }
            val variantRaw = item.opt("variant")
            val variantLabel = when (variantRaw) {
                1, "1", "GPU" -> "GPU"
                2, "2", "TPU" -> "TPU"
                else -> "CPU"
            }
            val shapeRaw = item.opt("machineShape")
            val shapeLabel = when (shapeRaw) {
                1, "1", "HIGH_RAM", "SHAPE_HIGH_RAM" -> "High-RAM"
                else -> "Standard"
            }
            out.add(
                ColabAssignment(
                    endpoint = endpoint,
                    accelerator = acc,
                    variantLabel = variantLabel,
                    machineShapeLabel = shapeLabel
                )
            )
        }
        return out
    }

    private fun getValidAccessToken(context: Context): String {
        val p = prefs(context)
        val cached = p.getString(KEY_ACCESS_TOKEN, "").orEmpty()
        val expiresAt = p.getLong(KEY_EXPIRES_AT_MS, 0L)
        if (cached.isNotBlank() && System.currentTimeMillis() + 120_000L < expiresAt) {
            return cached
        }
        val refresh = p.getString(KEY_REFRESH_TOKEN, "").orEmpty()
        if (refresh.isBlank()) {
            if (cached.isNotBlank()) return cached
            throw IOException("Google Colab アカウントが未連携です。")
        }
        val form = buildFormBody(
            mapOf(
                "client_id" to publicClientId,
                "client_secret" to publicClientSecret,
                "refresh_token" to refresh,
                "grant_type" to "refresh_token"
            )
        )
        val json = postFormJson(TOKEN_URI, form)
        val newAccess = json.optString("access_token").trim()
        if (newAccess.isBlank()) {
            val err = json.optString("error_description")
                .ifBlank { json.optString("error", "トークンの自動更新に失敗しました。再連携してください。") }
            throw IOException(err)
        }
        val expiresInSec = json.optLong("expires_in", 3500L).coerceAtLeast(60L)
        val newExpiresAt = System.currentTimeMillis() + expiresInSec * 1000L
        p.edit()
            .putString(KEY_ACCESS_TOKEN, newAccess)
            .putLong(KEY_EXPIRES_AT_MS, newExpiresAt)
            .apply()
        return newAccess
    }

    private fun requestColabJson(
        token: String,
        path: String,
        method: String,
        extraHeaders: Map<String, String> = emptyMap(),
        body: String? = null
    ): JSONObject {
        val text = requestColabRaw(token, path, method, extraHeaders, body)
        val stripped = stripXssiPrefix(text).trim()
        if (stripped.isEmpty()) return JSONObject()
        return JSONObject(stripped)
    }

    private fun requestColabRaw(
        token: String,
        path: String,
        method: String,
        extraHeaders: Map<String, String> = emptyMap(),
        body: String? = null
    ): String {
        val separator = if (path.contains("?")) "&" else "?"
        val fullUrl = "$COLAB_DOMAIN$path${separator}authuser=0"
        val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Colab-Client-Agent", CLIENT_AGENT)
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            if (method.equals("POST", ignoreCase = true)) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
        }
        try {
            if (method.equals("POST", ignoreCase = true)) {
                val payload = (body ?: "{}").toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(payload.size)
                conn.outputStream.use { it.write(payload) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED || code == HttpURLConnection.HTTP_FORBIDDEN) {
                throw IOException("認証エラー (HTTP $code)。Colab アカウントを再連携してください。")
            }
            if (code !in 200..299) {
                throw IOException("Colab API エラー (HTTP $code): ${text.take(160)}")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchEmailFromTokenInfo(accessToken: String): String {
        val url = "$TOKEN_INFO_URI?access_token=${URLEncoder.encode(accessToken, "UTF-8")}"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
        }
        return try {
            if (conn.responseCode !in 200..299) return ""
            val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            JSONObject(raw).optString("email", "").trim()
        } finally {
            conn.disconnect()
        }
    }

    private fun postFormJson(url: String, formBody: String): JSONObject {
        val payload = formBody.toByteArray(Charsets.UTF_8)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            setRequestProperty("Accept", "application/json")
            setFixedLengthStreamingMode(payload.size)
        }
        return try {
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (text.isBlank()) {
                throw IOException("OAuth サーバーから空の応答 (HTTP $code)")
            }
            val obj = runCatching { JSONObject(text) }.getOrElse {
                throw IOException("OAuth 応答の解析に失敗 (HTTP $code)")
            }
            if (code !in 200..299) {
                val err = obj.optString("error_description")
                    .ifBlank { obj.optString("error", "HTTP $code") }
                throw IOException("OAuth エラー: $err")
            }
            obj
        } finally {
            conn.disconnect()
        }
    }

    private fun parseCcuJson(obj: JSONObject, fetchedAtMs: Long): ColabCcuInfo {
        return ColabCcuInfo(
            currentBalance = obj.optDouble("currentBalance", 0.0),
            consumptionRateHourly = obj.optDouble("consumptionRateHourly", 0.0),
            assignmentsCount = obj.optInt("assignmentsCount", 0),
            eligibleGpus = jsonArrayToStrings(obj.optJSONArray("eligibleGpus")),
            ineligibleGpus = jsonArrayToStrings(obj.optJSONArray("ineligibleGpus")),
            eligibleTpus = jsonArrayToStrings(obj.optJSONArray("eligibleTpus")),
            fetchedAtMs = fetchedAtMs
        )
    }

    private fun jsonArrayToStrings(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val list = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optString(i).trim()
            if (v.isNotBlank()) list.add(v)
        }
        return list
    }

    private fun stripXssiPrefix(raw: String): String {
        val trimmed = raw.trimStart()
        return when {
            trimmed.startsWith(")]}'\n") -> trimmed.removePrefix(")]}'\n")
            trimmed.startsWith(")]}'") -> trimmed.removePrefix(")]}'").trimStart('\r', '\n')
            else -> raw
        }
    }

    private fun extractCode(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.contains("code=")) {
            val uri = runCatching { Uri.parse(trimmed) }.getOrNull()
            val qCode = uri?.getQueryParameter("code")
            if (!qCode.isNullOrBlank()) return qCode.trim()
        }
        return trimmed
    }

    private fun extractRedirectUriFromInput(raw: String): String? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("http://localhost", ignoreCase = true) &&
            !trimmed.startsWith("http://127.0.0.1", ignoreCase = true)
        ) {
            return null
        }
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        val port = uri.port
        return if (port > 0) "http://$host:$port/" else "http://$host/"
    }

    private fun buildFormBody(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
}
