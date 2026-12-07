package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * 音楽プレイヤーの再生キュー・直前再生曲・再生モードの永続化と復元を担うストア。
 *
 *   MusicPlayerController ──▶ MusicPlaybackStateStore ──▶ AtomicFiles (playback_state.json)
 */
internal data class PersistedPlaybackState(
    val queueTrackIds: List<String>,
    val originalQueueTrackIds: List<String>,
    val currentTrackId: String?,
    val queueIndex: Int,
    val queueLabel: String,
    val playbackMode: PlaybackMode
)

internal data class RestoredPlayback(
    val state: MusicPlaybackState,
    val originalQueue: List<MusicTrack>
)

internal object MusicPlaybackStateStore {

    private const val DIR_MUSIC = "music"
    private const val FILE_PLAYBACK_STATE = "playback_state.json"
    private const val DEFAULT_QUEUE_LABEL = "Local Songs"

    private const val KEY_QUEUE_IDS = "queueTrackIds"
    private const val KEY_ORIGINAL_QUEUE_IDS = "originalQueueTrackIds"
    private const val KEY_CURRENT_TRACK_ID = "currentTrackId"
    private const val KEY_QUEUE_INDEX = "queueIndex"
    private const val KEY_QUEUE_LABEL = "queueLabel"
    private const val KEY_PLAYBACK_MODE = "playbackMode"
    private const val PERSIST_THREAD_NAME = "MusicPlaybackPersist"

    private val persistExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, PERSIST_THREAD_NAME).apply { isDaemon = true }
    }
    private val pendingSave = AtomicReference<Pair<Context, PersistedPlaybackState>?>(null)

    fun save(context: Context, state: MusicPlaybackState, originalQueue: List<MusicTrack>) {
        val app = context.applicationContext
        val persisted = PersistedPlaybackState(
            queueTrackIds = state.queue.map { it.id },
            originalQueueTrackIds = originalQueue.map { it.id },
            currentTrackId = state.currentTrack?.id,
            queueIndex = state.queueIndex,
            queueLabel = state.queueLabel.ifBlank { DEFAULT_QUEUE_LABEL },
            playbackMode = state.playbackMode
        )
        // Persist asynchronously and coalesce rapid track skips to prevent main-thread ANRs.
        val prev = pendingSave.getAndSet(app to persisted)
        if (prev != null) {
            return
        }
        persistExecutor.execute {
            while (true) {
                val item = pendingSave.getAndSet(null) ?: break
                runCatching {
                    AtomicFiles.writeUtf8(stateFile(item.first), encode(item.second))
                }
            }
        }
    }

    fun load(context: Context): PersistedPlaybackState? {
        val raw = runCatching { AtomicFiles.readUtf8(stateFile(context)) }.getOrNull() ?: return null
        return decode(raw)
    }

    fun clear(context: Context) {
        val app = context.applicationContext
        pendingSave.set(null)
        persistExecutor.execute {
            runCatching {
                val file = stateFile(app)
                if (file.exists()) {
                    file.delete()
                }
            }
        }
    }

    fun encode(state: PersistedPlaybackState): String {
        val root = JSONObject()
        root.put(KEY_QUEUE_IDS, JSONArray(state.queueTrackIds))
        root.put(KEY_ORIGINAL_QUEUE_IDS, JSONArray(state.originalQueueTrackIds))
        if (state.currentTrackId != null) {
            root.put(KEY_CURRENT_TRACK_ID, state.currentTrackId)
        }
        root.put(KEY_QUEUE_INDEX, state.queueIndex)
        root.put(KEY_QUEUE_LABEL, state.queueLabel.ifBlank { DEFAULT_QUEUE_LABEL })
        root.put(KEY_PLAYBACK_MODE, state.playbackMode.name)
        return root.toString()
    }

    fun decode(raw: String): PersistedPlaybackState? {
        return runCatching {
            val root = JSONObject(raw)
            val queueIds = readStringList(root.optJSONArray(KEY_QUEUE_IDS))
            val originalIds = readStringList(root.optJSONArray(KEY_ORIGINAL_QUEUE_IDS))
            val currentId = root.optString(KEY_CURRENT_TRACK_ID, "").ifBlank { null }
            val queueIndex = root.optInt(KEY_QUEUE_INDEX, -1)
            val queueLabel = root.optString(KEY_QUEUE_LABEL, DEFAULT_QUEUE_LABEL)
                .ifBlank { DEFAULT_QUEUE_LABEL }
            val modeName = root.optString(KEY_PLAYBACK_MODE, PlaybackMode.REPEAT_ALL.name)
            val mode = PlaybackMode.entries.firstOrNull { it.name == modeName }
                ?: PlaybackMode.REPEAT_ALL

            PersistedPlaybackState(
                queueTrackIds = queueIds,
                originalQueueTrackIds = originalIds,
                currentTrackId = currentId,
                queueIndex = queueIndex,
                queueLabel = queueLabel,
                playbackMode = mode
            )
        }.getOrNull()
    }

    /**
     * 永続化済み状態と現在のライブラリ楽曲一覧から、再生可能な初期状態を組み立てる。
     * 復元時は自動再生せず停止状態 (isPlaying = false) にする。
     */
    fun resolve(
        persisted: PersistedPlaybackState,
        libraryTracks: List<MusicTrack>
    ): RestoredPlayback? {
        if (libraryTracks.isEmpty()) {
            return null
        }

        val byId = libraryTracks.associateBy { it.id }
        val restoredQueue = persisted.queueTrackIds.mapNotNull { byId[it] }
        if (restoredQueue.isEmpty()) {
            return null
        }

        val restoredOriginal = persisted.originalQueueTrackIds
            .mapNotNull { byId[it] }
            .ifEmpty { restoredQueue }

        val byCurrentId = persisted.currentTrackId?.let { id ->
            restoredQueue.indexOfFirst { it.id == id }
        } ?: -1

        val activeIndex = when {
            byCurrentId in restoredQueue.indices -> byCurrentId
            persisted.queueIndex in restoredQueue.indices -> persisted.queueIndex
            else -> 0
        }
        val activeTrack = restoredQueue[activeIndex]
        val mode = persisted.playbackMode

        val playbackState = MusicPlaybackState(
            currentTrack = activeTrack,
            queue = restoredQueue,
            queueIndex = activeIndex,
            queueLabel = persisted.queueLabel.ifBlank { DEFAULT_QUEUE_LABEL },
            isPlaying = false,
            positionMs = 0L,
            durationMs = activeTrack.durationMs.coerceAtLeast(0L),
            playbackMode = mode,
            shuffleEnabled = mode == PlaybackMode.SHUFFLE,
            repeatMode = if (mode == PlaybackMode.REPEAT_ONE) RepeatMode.ONE else RepeatMode.ALL
        )
        return RestoredPlayback(
            state = playbackState,
            originalQueue = restoredOriginal
        )
    }

    private fun readStringList(array: JSONArray?): List<String> {
        if (array == null) {
            return emptyList()
        }
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val value = array.optString(i, "")
            if (value.isNotBlank()) {
                out.add(value)
            }
        }
        return out
    }

    private fun stateFile(context: Context): File {
        val dir = PersistentStorageResolver.musicDir(context.applicationContext)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, FILE_PLAYBACK_STATE)
    }
}
