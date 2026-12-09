package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Google Drive ダイレクト接続用の短命 OAuth セッションを
 * メモリ＋アプリ専用 SharedPreferences で共有・永続キャッシュするドライバ層。
 *
 * - 複数画面（音楽・ビジュアル・タグ・Vault）の同時認証を1回の GAS 通信へ合流
 * - 起動時／復帰時に期限切れまたは残り10分未満のときだけ裏で1回プリウォーム
 * - 定期ポーリングや常駐サービスは使わず端末負荷ゼロで認証待ち時間を省く
 */
internal object DriveSessionCache {

    private const val PREFS_NAME = "drive_session_cache_prefs"
    private const val KEY_STORED_SESSION = "stored_direct_session_v1"

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fetchMutex = Mutex()
    private val memoryLock = Any()
    private val warmUpRunning = AtomicBoolean(false)

    @Volatile
    private var memoryLoaded = false

    @Volatile
    private var cachedEntry: DriveSessionCachePolicy.StoredSession? = null

    @Volatile
    internal var sessionFetcher: suspend (String, String) -> DriveDirectSession = { url, tok ->
        GoogleDriveClient.requestDirectUploadSession(url, tok)
    }

    /** 通信せずに有効なキャッシュ済みセッションを即座に返す（期限切れなら null） */
    fun peekValid(
        context: Context,
        webAppUrl: String,
        token: String
    ): DriveDirectSession? {
        if (webAppUrl.isBlank() || token.isBlank()) {
            return null
        }
        val fp = DriveSessionCachePolicy.fingerprint(webAppUrl, token)
        val entry = loadEntry(context.applicationContext)
        val state = DriveSessionCachePolicy.evaluate(entry, fp, System.currentTimeMillis())
        if (!DriveSessionCachePolicy.shouldReuse(state, SessionFetchMode.USE_CACHE)) {
            return null
        }
        return entry?.session
    }

    /** キャッシュを優先利用して DriveDirectSession を取得する。同時呼び出しは1回へ合流する */
    suspend fun acquire(
        context: Context,
        webAppUrl: String,
        token: String,
        mode: SessionFetchMode = SessionFetchMode.USE_CACHE
    ): DriveDirectSession {
        val app = context.applicationContext
        val fp = DriveSessionCachePolicy.fingerprint(webAppUrl, token)

        if (mode == SessionFetchMode.USE_CACHE) {
            val fastEntry = loadEntry(app)
            val fastState = DriveSessionCachePolicy.evaluate(fastEntry, fp, System.currentTimeMillis())
            if (DriveSessionCachePolicy.shouldReuse(fastState, mode) && fastEntry != null) {
                if (fastState == SessionCacheState.REFRESH_SOON) {
                    launchSilentRefresh(app, webAppUrl, token)
                }
                return fastEntry.session
            }
        }

        return fetchMutex.withLock {
            val lockedEntry = loadEntry(app)
            val lockedState = DriveSessionCachePolicy.evaluate(lockedEntry, fp, System.currentTimeMillis())
            if (DriveSessionCachePolicy.shouldReuse(lockedState, mode) && lockedEntry != null) {
                return@withLock lockedEntry.session
            }

            val fresh = sessionFetcher(webAppUrl, token)
            saveEntry(app, DriveSessionCachePolicy.StoredSession(fp, fresh))
            fresh
        }
    }

    /** キャッシュ済みセッションで処理を実行し、HTTP 401 時だけキャッシュ破棄→再取得→1回リトライする */
    suspend fun <T> withValidSession(
        context: Context,
        webAppUrl: String,
        token: String,
        block: suspend (DriveDirectSession) -> T
    ): T {
        val firstSession = acquire(context, webAppUrl, token, SessionFetchMode.USE_CACHE)
        return try {
            block(firstSession)
        } catch (exc: IOException) {
            if (!DriveSessionCachePolicy.isAuthError(exc.message)) {
                throw exc
            }
            invalidate(context)
            val refreshed = try {
                acquire(context, webAppUrl, token, SessionFetchMode.FORCE_REFRESH)
            } catch (refreshExc: IOException) {
                if (DriveSessionCachePolicy.isAuthError(refreshExc.message)) {
                    throw IOException(DriveSessionCachePolicy.REAUTH_REQUIRED_MESSAGE, refreshExc)
                }
                throw refreshExc
            }
            try {
                block(refreshed)
            } catch (retryExc: IOException) {
                if (DriveSessionCachePolicy.isAuthError(retryExc.message)) {
                    invalidate(context)
                    throw IOException(DriveSessionCachePolicy.REAUTH_REQUIRED_MESSAGE, retryExc)
                }
                throw retryExc
            }
        }
    }

    /**
     * 401 時のトークン自動再取得に加え、429 / 5xx / 403 レート制限 / タイムアウト時は
     * 指数バックオフで自動再試行する。大量並列転送の中断耐性を高める。
     */
    suspend fun <T> withRetryableSession(
        context: Context,
        webAppUrl: String,
        token: String,
        maxTransientRetries: Int = DriveSessionCachePolicy.MAX_TRANSIENT_RETRIES,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        block: suspend (DriveDirectSession) -> T
    ): T {
        var attempt = 0
        while (true) {
            try {
                return withValidSession(context, webAppUrl, token, block)
            } catch (ce: CancellationException) {
                throw ce
            } catch (exc: Exception) {
                val canRetry = attempt < maxTransientRetries &&
                    DriveSessionCachePolicy.isTransientRetryableError(exc)
                if (!canRetry) {
                    throw exc
                }
                delayFn(DriveSessionCachePolicy.retryDelayMs(attempt))
                attempt++
            }
        }
    }

    /** 起動時・フォアグラウンド復帰時に期限切れまたは残り10分未満のときだけ裏で1回認証を済ませる */
    fun warmUpInBackground(context: Context) {
        val app = context.applicationContext
        val (url, token) = MusicLibraryStore.loadDriveSyncConfigRaw(app)
        if (url.isBlank() || token.isBlank()) {
            return
        }
        val fp = DriveSessionCachePolicy.fingerprint(url, token)
        val entry = loadEntry(app)
        val state = DriveSessionCachePolicy.evaluate(entry, fp, System.currentTimeMillis())
        if (!DriveSessionCachePolicy.shouldWarmUp(state)) {
            return
        }
        launchSilentRefresh(app, url, token)
    }

    fun invalidate(context: Context) {
        val app = context.applicationContext
        synchronized(memoryLock) {
            cachedEntry = null
            memoryLoaded = true
        }
        GoogleDriveClient.invalidateFolderCache()
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_STORED_SESSION)
            .apply()
    }

    private fun launchSilentRefresh(app: Context, webAppUrl: String, token: String) {
        if (!warmUpRunning.compareAndSet(false, true)) {
            return
        }
        bgScope.launch {
            try {
                val session = acquire(app, webAppUrl, token, SessionFetchMode.FORCE_REFRESH)
                val configuredRoot = DriveRootResolver.getRootFolder(app)
                if (configuredRoot != null && DriveRootResolver.getCachedLayout(app, configuredRoot.first) == null) {
                    DriveRootResolver.resolveLayoutCached(
                        app,
                        session.accessToken,
                        configuredRoot.first,
                        configuredRoot.second
                    )
                }
            } catch (_: Exception) {
                // 裏プリウォームの失敗は無視し、実際の同期ボタン押下時に通常エラーを返す
            } finally {
                warmUpRunning.set(false)
            }
        }
    }

    private fun loadEntry(app: Context): DriveSessionCachePolicy.StoredSession? {
        if (memoryLoaded) {
            return cachedEntry
        }
        synchronized(memoryLock) {
            if (memoryLoaded) {
                return cachedEntry
            }
            val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = SecureSecretStore.readSecret(app, prefs, KEY_STORED_SESSION).ifBlank { null }
            cachedEntry = DriveSessionCachePolicy.deserialize(raw)
            memoryLoaded = true
            return cachedEntry
        }
    }

    private fun saveEntry(app: Context, entry: DriveSessionCachePolicy.StoredSession) {
        synchronized(memoryLock) {
            cachedEntry = entry
            memoryLoaded = true
        }
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        SecureSecretStore.writeSecret(app, prefs, KEY_STORED_SESSION, DriveSessionCachePolicy.serialize(entry))
    }
}
