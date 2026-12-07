package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger

internal enum class SyncDomain {
    MUSIC,
    VISUAL
}

/**
 * 音楽とビジュアルのローカル変更を領域ごとに独立して記録し、
 * 各画面右上のクラウドアイコンに未同期件数をリアルタイム表示するためのトラッカー。
 */
internal object CloudDirtyTracker {

    private const val PREFS_NAME = "cloud_dirty_tracker_prefs"
    private const val KEY_MUSIC_IDS = "music_dirty_ids"
    private const val KEY_VISUAL_IDS = "visual_dirty_ids"

    private val lock = Any()
    private var loaded = false
    private val musicDirty = LinkedHashSet<String>()
    private val visualDirty = LinkedHashSet<String>()
    private val musicSuppressDepth = AtomicInteger(0)
    private val visualSuppressDepth = AtomicInteger(0)

    private val _musicCount = MutableStateFlow(0)
    val musicCount: StateFlow<Int> = _musicCount.asStateFlow()

    private val _visualCount = MutableStateFlow(0)
    val visualCount: StateFlow<Int> = _visualCount.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            ensureLoadedLocked(context.applicationContext)
        }
    }

    fun isSuppressed(domain: SyncDomain): Boolean {
        return suppressCounter(domain).get() > 0
    }

    inline fun <T> runSuppressed(domain: SyncDomain, block: () -> T): T {
        beginSuppress(domain)
        return try {
            block()
        } finally {
            endSuppress(domain)
        }
    }

    @PublishedApi
    internal fun beginSuppress(domain: SyncDomain) {
        suppressCounter(domain).incrementAndGet()
    }

    @PublishedApi
    internal fun endSuppress(domain: SyncDomain) {
        suppressCounter(domain).decrementAndGet()
    }

    fun markDirty(context: Context, domain: SyncDomain, itemId: String) {
        val clean = itemId.trim()
        if (clean.isEmpty() || isSuppressed(domain)) {
            return
        }
        val app = context.applicationContext
        synchronized(lock) {
            ensureLoadedLocked(app)
            val target = setFor(domain)
            if (target.add(clean)) {
                persistLocked(app, domain, target)
                flowFor(domain).value = target.size
            }
        }
    }

    fun clearItem(context: Context, domain: SyncDomain, itemId: String) {
        val clean = itemId.trim()
        if (clean.isEmpty()) {
            return
        }
        val app = context.applicationContext
        synchronized(lock) {
            ensureLoadedLocked(app)
            val target = setFor(domain)
            if (target.remove(clean)) {
                persistLocked(app, domain, target)
                flowFor(domain).value = target.size
            }
        }
    }

    fun clearAll(context: Context, domain: SyncDomain) {
        val app = context.applicationContext
        synchronized(lock) {
            ensureLoadedLocked(app)
            val target = setFor(domain)
            if (target.isEmpty() && flowFor(domain).value == 0) {
                return
            }
            target.clear()
            persistLocked(app, domain, target)
            flowFor(domain).value = 0
        }
    }

    fun dirtyIds(context: Context, domain: SyncDomain): Set<String> {
        val app = context.applicationContext
        synchronized(lock) {
            ensureLoadedLocked(app)
            return LinkedHashSet(setFor(domain))
        }
    }

    private fun ensureLoadedLocked(app: Context) {
        if (loaded) {
            return
        }
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        musicDirty.clear()
        prefs.getStringSet(KEY_MUSIC_IDS, null)?.let { musicDirty.addAll(it) }
        visualDirty.clear()
        prefs.getStringSet(KEY_VISUAL_IDS, null)?.let { visualDirty.addAll(it) }
        _musicCount.value = musicDirty.size
        _visualCount.value = visualDirty.size
        loaded = true
    }

    private fun persistLocked(app: Context, domain: SyncDomain, set: Set<String>) {
        val key = if (domain == SyncDomain.MUSIC) KEY_MUSIC_IDS else KEY_VISUAL_IDS
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(key, LinkedHashSet(set))
            .apply()
    }

    private fun setFor(domain: SyncDomain): LinkedHashSet<String> {
        return if (domain == SyncDomain.MUSIC) musicDirty else visualDirty
    }

    private fun flowFor(domain: SyncDomain): MutableStateFlow<Int> {
        return if (domain == SyncDomain.MUSIC) _musicCount else _visualCount
    }

    private fun suppressCounter(domain: SyncDomain): AtomicInteger {
        return if (domain == SyncDomain.MUSIC) musicSuppressDepth else visualSuppressDepth
    }
}
