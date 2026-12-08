package com.example.kennys_dokidoki_wallpaper

/**
 * 再生中キューにおける「現在曲 + 次の曲 + 前の曲（最大3曲）」のメモリ保持ウィンドウと
 * 先読み順序（次曲 → 前曲）および解放判定（距離2以上で解放）を担う純粋ポリシー層。
 *
 *   Queue: [ ..., idx-2 (解放), idx-1 (前曲:保持), idx (再生中:保持), idx+1 (次曲:保持), idx+2 (解放), ... ]
 *   Preload priority: 1st = idx+1 (次曲) ──完了後──▶ 2nd = idx-1 (前曲)
 */
internal enum class QueueWrapMode {
    CIRCULAR,
    LINEAR
}

internal data class PreloadWindowPlan(
    val keepTrackIds: Set<String>,
    val orderedPreloadTargets: List<MusicTrack>
)

internal object MusicPreloadWindowPolicy {

    const val MAX_WINDOW_SLOTS = 3
    const val EVICT_DISTANCE = 2
    const val MAX_RAM_FILE_BYTES = 24L * 1024L * 1024L
    const val MAX_TOTAL_RAM_BYTES = 48L * 1024L * 1024L

    /**
     * 現在曲を中心とする保持ウィンドウ（最大3曲）と、
     * 「次曲 → 前曲」の厳密な先読み順リストを返す。
     */
    fun buildWindowPlan(
        queue: List<MusicTrack>,
        currentIndex: Int,
        wrapMode: QueueWrapMode = QueueWrapMode.CIRCULAR
    ): PreloadWindowPlan {
        if (queue.isEmpty() || currentIndex !in queue.indices) {
            return PreloadWindowPlan(emptySet(), emptyList())
        }

        val current = queue[currentIndex]
        val keepIds = LinkedHashSet<String>(MAX_WINDOW_SLOTS)
        keepIds.add(current.id)

        val nextIdx = resolveNeighborIndex(queue.size, currentIndex, delta = 1, wrapMode = wrapMode)
        val prevIdx = resolveNeighborIndex(queue.size, currentIndex, delta = -1, wrapMode = wrapMode)

        val targets = ArrayList<MusicTrack>(2)
        if (nextIdx != null) {
            val nextTrack = queue[nextIdx]
            if (keepIds.add(nextTrack.id)) {
                targets.add(nextTrack)
            }
        }
        if (prevIdx != null) {
            val prevTrack = queue[prevIdx]
            if (keepIds.add(prevTrack.id)) {
                targets.add(prevTrack)
            }
        }

        return PreloadWindowPlan(
            keepTrackIds = keepIds,
            orderedPreloadTargets = targets
        )
    }

    /** 現在曲から距離 2 以上離れた（保持ウィンドウ外の）キャッシュ済みIDを抽出する */
    fun evictableIds(cachedIds: Set<String>, keepIds: Set<String>): Set<String> {
        if (cachedIds.isEmpty()) {
            return emptySet()
        }
        val out = LinkedHashSet<String>()
        for (id in cachedIds) {
            if (id !in keepIds) {
                out.add(id)
            }
        }
        return out
    }

    /** 単曲サイズ上限および 3 曲合計 RAM 上限内に収まるかを判定する */
    fun shouldBufferBytesInRam(fileBytes: Long, currentPoolBytes: Long): Boolean {
        if (fileBytes <= 0L || fileBytes > MAX_RAM_FILE_BYTES) {
            return false
        }
        return currentPoolBytes + fileBytes <= MAX_TOTAL_RAM_BYTES
    }

    private fun resolveNeighborIndex(
        size: Int,
        currentIndex: Int,
        delta: Int,
        wrapMode: QueueWrapMode
    ): Int? {
        if (size <= 1) {
            return null
        }
        val raw = currentIndex + delta
        if (wrapMode == QueueWrapMode.LINEAR) {
            return if (raw in 0 until size) raw else null
        }
        return ((raw % size) + size) % size
    }
}
