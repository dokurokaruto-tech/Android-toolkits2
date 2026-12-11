package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * OpenRouter 無料枠の日次使用回数（JST 毎朝9:00 = UTC 0:00 リセット）を
 * Google Drive (My digital record/user data/openrouter_usage_latest.json) 経由で
 * 複数端末（スマホ・タブレット等）間でリアルタイム合算同期するモジュール。
 *
 * - APIキー本体は Drive に保存せず、SHA-256 ハッシュ先頭16文字のみで識別する
 * - 端末IDごとのカウントを保持し、合算（CRDT G-Counter）することで同時利用・オフライン利用でも取りこぼさない
 */
object OpenRouterUsageCloudSync {

    private const val PREFS_NAME = "openrouter_prefs"
    private const val KEY_DEVICE_ID = "usage_sync_device_id_v1"
    private const val KEY_CLOUD_STATE = "usage_sync_state_v1"
    private const val REMOTE_FILE_NAME = "openrouter_usage_latest.json"
    private const val PUSH_DEBOUNCE_MS = 3_500L
    private const val PULL_MIN_INTERVAL_MS = 10_000L

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val syncMutex = Mutex()

    @Volatile
    private var pushJob: Job? = null

    @Volatile
    private var lastPullMs: Long = 0L

    @Volatile
    private var hasPendingLocalChanges: Boolean = false

    private data class LocalSyncState(
        val utcDate: String,
        val deviceLabels: MutableMap<String, String>,
        val keyDevices: MutableMap<String, MutableMap<String, Int>>
    )

    fun currentUtcDateKey(nowMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(nowMs))
    }

    fun keyHash(apiKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(apiKey.trim().toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(23)
        sb.append("sha256:")
        for (i in 0 until 8) {
            sb.append(String.format(Locale.US, "%02x", digest[i]))
        }
        return sb.toString()
    }

    fun getDeviceId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)?.trim()
        if (!existing.isNullOrEmpty()) {
            return existing
        }
        val slug = Build.MODEL
            .orEmpty()
            .trim()
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .ifBlank { "android" }
        val suffix = UUID.randomUUID().toString().replace("-", "").take(4)
        val created = "${slug}_$suffix"
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun getDeviceLabel(): String {
        return Build.MODEL.orEmpty().trim().ifBlank { "Android" }
    }

    /** ローカルの無料枠使用回数が +1 されたときに呼び出し、合算後の合計回数を返す */
    fun onLocalIncrement(context: Context, apiKey: String, currentLocalFallback: Int): Int {
        val app = context.applicationContext
        val hash = keyHash(apiKey)
        val myId = getDeviceId(app)
        val myLabel = getDeviceLabel()
        val total = synchronized(stateLock) {
            val state = loadStateLocked(app)
            state.deviceLabels[myId] = myLabel
            val devices = state.keyDevices.getOrPut(hash) { LinkedHashMap() }
            val otherSum = devices.entries.filter { it.key != myId }.sumOf { it.value }
            val existingMine = devices[myId] ?: (currentLocalFallback - otherSum).coerceAtLeast(0)
            devices[myId] = existingMine + 1
            saveStateLocked(app, state)
            devices.values.sum()
        }
        hasPendingLocalChanges = true
        schedulePush(app)
        return total
    }

    /** 手動で合計回数が補正されたときに呼び出し、この端末のカウント差分を調整して合算後の合計を返す */
    fun onLocalSetTotal(context: Context, apiKey: String, desiredTotal: Int): Int {
        val app = context.applicationContext
        val hash = keyHash(apiKey)
        val myId = getDeviceId(app)
        val myLabel = getDeviceLabel()
        val safeDesired = desiredTotal.coerceAtLeast(0)
        val total = synchronized(stateLock) {
            val state = loadStateLocked(app)
            state.deviceLabels[myId] = myLabel
            val devices = state.keyDevices.getOrPut(hash) { LinkedHashMap() }
            val otherSum = devices.entries.filter { it.key != myId }.sumOf { it.value }
            devices[myId] = (safeDesired - otherSum).coerceAtLeast(0)
            saveStateLocked(app, state)
            devices.values.sum()
        }
        hasPendingLocalChanges = true
        schedulePush(app)
        return total
    }

    /** 日次リセット時にローカル同期状態も新しい UTC 日付へ初期化する */
    fun onLocalReset(context: Context) {
        val app = context.applicationContext
        val myId = getDeviceId(app)
        val myLabel = getDeviceLabel()
        synchronized(stateLock) {
            val fresh = LocalSyncState(
                utcDate = currentUtcDateKey(),
                deviceLabels = LinkedHashMap<String, String>().apply { put(myId, myLabel) },
                keyDevices = LinkedHashMap()
            )
            saveStateLocked(app, fresh)
        }
    }

    /** 指定 API キーに対する端末別内訳（回数 > 0 のみ、降順）を返す */
    fun getDeviceBreakdown(context: Context, apiKey: String): List<Pair<String, Int>> {
        val app = context.applicationContext
        val hash = keyHash(apiKey)
        return synchronized(stateLock) {
            val state = loadStateLocked(app)
            val devices = state.keyDevices[hash] ?: return@synchronized emptyList()
            devices.entries
                .filter { it.value > 0 }
                .sortedByDescending { it.value }
                .map { (devId, cnt) ->
                    val label = state.deviceLabels[devId]?.takeIf { it.isNotBlank() } ?: devId
                    label to cnt
                }
        }
    }

    fun schedulePush(context: Context) {
        val app = context.applicationContext
        pushJob?.cancel()
        pushJob = bgScope.launch {
            delay(PUSH_DEBOUNCE_MS)
            runCatching { syncWithDrive(app, forcePush = true) }
        }
    }

    /**
     * クラウドから最新の使用回数 JSON を取得して端末側とマージし、
     * 必要ならマージ済みデータを Drive へ書き戻す。
     * Drive 未設定時やオフライン時は例外を投げず false を返す。
     */
    suspend fun pullAndMerge(context: Context, force: Boolean = false): Boolean {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        if (!force && !hasPendingLocalChanges && (now - lastPullMs) < PULL_MIN_INTERVAL_MS) {
            return false
        }
        return runCatching { syncWithDrive(app, forcePush = false) }.getOrDefault(false)
    }

    private suspend fun syncWithDrive(app: Context, forcePush: Boolean): Boolean = withContext(Dispatchers.IO) {
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            return@withContext false
        }
        syncMutex.withLock {
            val todayUtc = currentUtcDateKey()
            val myId = getDeviceId(app)
            val myLabel = getDeviceLabel()
            val registeredEntries = OpenRouterManager.getApiKeys(app)

            // 同期前に、ローカル既存の OpenRouterManager カウントを自端末分として取り込んでおく
            synchronized(stateLock) {
                val state = loadStateLocked(app)
                state.deviceLabels[myId] = myLabel
                for (entry in registeredEntries) {
                    val hash = keyHash(entry.key)
                    val localTotal = OpenRouterManager.getRawUsageCountWithoutSync(app, entry.key)
                    if (localTotal > 0) {
                        val devices = state.keyDevices.getOrPut(hash) { LinkedHashMap() }
                        val otherSum = devices.entries.filter { it.key != myId }.sumOf { it.value }
                        val inferredMine = (localTotal - otherSum).coerceAtLeast(0)
                        val curMine = devices[myId] ?: 0
                        if (inferredMine > curMine) {
                            devices[myId] = inferredMine
                        }
                    }
                }
                saveStateLocked(app, state)
            }

            DriveSessionCache.withValidSession(app, url, token) { session ->
                val diaryMediaFolderId = session.folderIds[VaultMediaCategory.DIARY].orEmpty()
                if (diaryMediaFolderId.isBlank()) {
                    return@withValidSession
                }
                val remoteInfo = GoogleDriveClient.findUserDataJsonDirect(
                    accessToken = session.accessToken,
                    diaryMediaFolderId = diaryMediaFolderId,
                    fileName = REMOTE_FILE_NAME
                )
                val remoteState = if (remoteInfo != null) {
                    val rawText = runCatching {
                        GoogleDriveClient.downloadFileTextDirect(session.accessToken, remoteInfo.fileId)
                    }.getOrNull()
                    parseRemoteState(rawText, todayUtc)
                } else {
                    null
                }

                var shouldUpload = false
                val totalsByApiKey = LinkedHashMap<String, Int>()
                val mergedJsonText = synchronized(stateLock) {
                    val local = loadStateLocked(app)
                    local.deviceLabels[myId] = myLabel

                    if (remoteState != null) {
                        for ((devId, label) in remoteState.deviceLabels) {
                            if (label.isNotBlank() && devId != myId) {
                                local.deviceLabels[devId] = label
                            }
                        }
                        for ((hash, remoteDevs) in remoteState.keyDevices) {
                            val localDevs = local.keyDevices.getOrPut(hash) { LinkedHashMap() }
                            for ((devId, remoteCnt) in remoteDevs) {
                                val prev = localDevs[devId] ?: 0
                                if (remoteCnt > prev) {
                                    localDevs[devId] = remoteCnt
                                }
                            }
                        }
                    }

                    // クラウド側にまだ反映されていないローカル増分があるか確認
                    val localHasAnyUsage = local.keyDevices.values.any { devs -> devs.values.any { it > 0 } }
                    shouldUpload = when {
                        remoteState == null -> localHasAnyUsage
                        forcePush && localHasAnyUsage -> true
                        else -> hasNewerDataThanRemote(local, remoteState)
                    }

                    saveStateLocked(app, local)
                    for (entry in registeredEntries) {
                        val hash = keyHash(entry.key)
                        val sum = local.keyDevices[hash]?.values?.sum() ?: 0
                        totalsByApiKey[entry.key] = sum
                    }
                    serializeState(local).toString(2)
                }

                if (totalsByApiKey.isNotEmpty()) {
                    OpenRouterManager.applySyncedTotals(app, totalsByApiKey)
                }

                if (shouldUpload) {
                    GoogleDriveClient.upsertUserDataJsonDirect(
                        accessToken = session.accessToken,
                        diaryMediaFolderId = diaryMediaFolderId,
                        fileName = REMOTE_FILE_NAME,
                        jsonText = mergedJsonText
                    )
                }
                hasPendingLocalChanges = false
                lastPullMs = System.currentTimeMillis()
            }
            true
        }
    }

    private fun hasNewerDataThanRemote(local: LocalSyncState, remote: LocalSyncState): Boolean {
        if (local.utcDate != remote.utcDate) {
            return local.keyDevices.values.any { devs -> devs.values.any { it > 0 } }
        }
        for ((hash, localDevs) in local.keyDevices) {
            val remoteDevs = remote.keyDevices[hash]
            for ((devId, localCnt) in localDevs) {
                if (localCnt <= 0) continue
                val remoteCnt = remoteDevs?.get(devId) ?: 0
                if (localCnt > remoteCnt) {
                    return true
                }
            }
        }
        return false
    }

    private fun loadStateLocked(app: Context): LocalSyncState {
        val todayUtc = currentUtcDateKey()
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CLOUD_STATE, null)
        val parsed = parseRemoteState(raw, todayUtc)
        return parsed ?: LocalSyncState(
            utcDate = todayUtc,
            deviceLabels = LinkedHashMap(),
            keyDevices = LinkedHashMap()
        )
    }

    private fun saveStateLocked(app: Context, state: LocalSyncState) {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CLOUD_STATE, serializeState(state).toString()).apply()
    }

    private fun parseRemoteState(rawText: String?, expectedUtcDate: String): LocalSyncState? {
        if (rawText.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(rawText)
            val utcDate = root.optString("utc_date").trim()
            if (utcDate != expectedUtcDate) {
                return@runCatching null
            }
            val labels = LinkedHashMap<String, String>()
            val labelsObj = root.optJSONObject("device_labels")
            if (labelsObj != null) {
                val it = labelsObj.keys()
                while (it.hasNext()) {
                    val devId = it.next()
                    val label = labelsObj.optString(devId).trim()
                    if (devId.isNotBlank() && label.isNotBlank()) {
                        labels[devId] = label
                    }
                }
            }
            val keyDevices = LinkedHashMap<String, MutableMap<String, Int>>()
            val keysObj = root.optJSONObject("keys")
            if (keysObj != null) {
                val kit = keysObj.keys()
                while (kit.hasNext()) {
                    val hash = kit.next()
                    val entryObj = keysObj.optJSONObject(hash) ?: continue
                    val devsObj = entryObj.optJSONObject("devices") ?: continue
                    val devMap = LinkedHashMap<String, Int>()
                    val dit = devsObj.keys()
                    while (dit.hasNext()) {
                        val devId = dit.next()
                        val cnt = devsObj.optInt(devId, 0).coerceAtLeast(0)
                        if (devId.isNotBlank() && cnt > 0) {
                            devMap[devId] = cnt
                        }
                    }
                    if (devMap.isNotEmpty()) {
                        keyDevices[hash] = devMap
                    }
                }
            }
            LocalSyncState(
                utcDate = utcDate,
                deviceLabels = labels,
                keyDevices = keyDevices
            )
        }.getOrNull()
    }

    private fun serializeState(state: LocalSyncState): JSONObject {
        val root = JSONObject()
        root.put("version", 1)
        root.put("utc_date", state.utcDate)
        root.put("updated_at_ms", System.currentTimeMillis())

        val labelsObj = JSONObject()
        for ((devId, label) in state.deviceLabels) {
            if (devId.isNotBlank() && label.isNotBlank()) {
                labelsObj.put(devId, label)
            }
        }
        root.put("device_labels", labelsObj)

        val keysObj = JSONObject()
        for ((hash, devs) in state.keyDevices) {
            val devsObj = JSONObject()
            var hasPositive = false
            for ((devId, cnt) in devs) {
                if (devId.isNotBlank() && cnt > 0) {
                    devsObj.put(devId, cnt)
                    hasPositive = true
                }
            }
            if (hasPositive) {
                keysObj.put(hash, JSONObject().put("devices", devsObj))
            }
        }
        root.put("keys", keysObj)
        return root
    }
}
