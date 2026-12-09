package com.example.kennys_dokidoki_wallpaper

import org.json.JSONObject
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.security.MessageDigest

internal enum class SessionFetchMode {
    USE_CACHE,
    FORCE_REFRESH
}

internal enum class SessionCacheState {
    FRESH,
    REFRESH_SOON,
    EXPIRED
}

/**
 * Google Drive OAuth セッションキャッシュの有効判定・先読み更新判定・シリアライズを担う純粋ポリシー層。
 *
 *   now < expiresAt - 10min  -> FRESH        (即利用、通信なし)
 *   expiresAt - 10min <= now < expiresAt -> REFRESH_SOON (即利用しつつ裏で1回更新)
 *   expiresAt <= now         -> EXPIRED      (再取得が必要)
 */
internal object DriveSessionCachePolicy {

    const val PROACTIVE_REFRESH_MARGIN_MS = 10 * 60 * 1000L
    const val HARD_EXPIRY_MARGIN_MS = 5 * 60 * 1000L
    const val MAX_TRANSIENT_RETRIES = 3
    const val BASE_RETRY_DELAY_MS = 1_000L
    const val MAX_RETRY_DELAY_MS = 16_000L
    const val REAUTH_REQUIRED_MESSAGE =
        "Google Drive の再認証が必要です。同期設定（GAS URL・トークン）を確認して再試行してください。"

    private const val KEY_FINGERPRINT = "fingerprint"
    private const val KEY_ACCESS_TOKEN = "accessToken"
    private const val KEY_EXPIRES_AT_MS = "expiresAtMs"
    private const val KEY_FOLDERS = "folders"

    data class StoredSession(
        val fingerprint: String,
        val session: DriveDirectSession
    )

    fun fingerprint(webAppUrl: String, token: String): String {
        val raw = "${webAppUrl.trim()}\n${token.trim()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun evaluate(
        stored: StoredSession?,
        expectedFingerprint: String,
        nowMs: Long
    ): SessionCacheState {
        if (stored == null || expectedFingerprint.isEmpty()) {
            return SessionCacheState.EXPIRED
        }
        if (stored.fingerprint != expectedFingerprint) {
            return SessionCacheState.EXPIRED
        }
        if (stored.session.accessToken.isBlank()) {
            return SessionCacheState.EXPIRED
        }
        val remainingMs = stored.session.expiresAtMs - nowMs
        if (remainingMs <= HARD_EXPIRY_MARGIN_MS) {
            return SessionCacheState.EXPIRED
        }
        if (remainingMs <= PROACTIVE_REFRESH_MARGIN_MS) {
            return SessionCacheState.REFRESH_SOON
        }
        return SessionCacheState.FRESH
    }

    fun shouldReuse(state: SessionCacheState, mode: SessionFetchMode): Boolean {
        if (mode == SessionFetchMode.FORCE_REFRESH) {
            return false
        }
        return state != SessionCacheState.EXPIRED
    }

    fun shouldWarmUp(state: SessionCacheState): Boolean = state != SessionCacheState.FRESH

    fun isAuthError(errorMessage: String?): Boolean {
        if (errorMessage.isNullOrBlank()) {
            return false
        }
        val lower = errorMessage.lowercase()
        return lower.contains("http 401") ||
            lower.contains("invalid_token") ||
            lower.contains("unauthorized") ||
            lower.contains("invalid credentials") ||
            lower.contains("unauthenticated") ||
            lower.contains("token expired")
    }

    /** 混雑・一時障害（429 / 5xx / 403レート制限 / タイムアウト）のみ再試行対象と判定する */
    fun isTransientRetryableError(exc: Throwable): Boolean {
        if (exc is SocketTimeoutException || exc is InterruptedIOException) {
            return true
        }
        val msg = exc.message
        if (msg.isNullOrBlank()) {
            return false
        }
        val lower = msg.lowercase()
        if (lower.contains("http 429") ||
            lower.contains("http 500") ||
            lower.contains("http 502") ||
            lower.contains("http 503") ||
            lower.contains("http 504")
        ) {
            return true
        }
        if (lower.contains("http 403")) {
            return lower.contains("ratelimitexceeded") ||
                lower.contains("userratelimitexceeded") ||
                lower.contains("sharingratelimitexceeded") ||
                lower.contains("backenderror") ||
                lower.contains("too many requests")
        }
        return false
    }

    /** 指数バックオフ待機時間（1s -> 2s -> 4s ... 上限 16s）を返す */
    fun retryDelayMs(attemptIndex: Int): Long {
        val shift = attemptIndex.coerceIn(0, 10)
        return (BASE_RETRY_DELAY_MS shl shift).coerceAtMost(MAX_RETRY_DELAY_MS)
    }

    fun serialize(stored: StoredSession): String {
        val foldersObj = JSONObject()
        for ((category, id) in stored.session.folderIds) {
            if (id.isNotBlank()) {
                foldersObj.put(category.wireName, id)
            }
        }
        return JSONObject().apply {
            put(KEY_FINGERPRINT, stored.fingerprint)
            put(KEY_ACCESS_TOKEN, stored.session.accessToken)
            put(KEY_EXPIRES_AT_MS, stored.session.expiresAtMs)
            put(KEY_FOLDERS, foldersObj)
        }.toString()
    }

    fun deserialize(raw: String?): StoredSession? {
        if (raw.isNullOrBlank()) {
            return null
        }
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val fingerprint = obj.optString(KEY_FINGERPRINT, "").trim()
        val accessToken = obj.optString(KEY_ACCESS_TOKEN, "").trim()
        val expiresAtMs = obj.optLong(KEY_EXPIRES_AT_MS, 0L)
        if (fingerprint.isEmpty() || accessToken.isEmpty() || expiresAtMs <= 0L) {
            return null
        }
        val foldersObj = obj.optJSONObject(KEY_FOLDERS)
        val folders = HashMap<VaultMediaCategory, String>()
        if (foldersObj != null) {
            for (cat in VaultMediaCategory.entries) {
                val id = foldersObj.optString(cat.wireName, "").trim()
                if (id.isNotEmpty()) {
                    folders[cat] = id
                }
            }
        }
        return StoredSession(
            fingerprint = fingerprint,
            session = DriveDirectSession(
                accessToken = accessToken,
                folderIds = folders,
                expiresAtMs = expiresAtMs
            )
        )
    }
}
