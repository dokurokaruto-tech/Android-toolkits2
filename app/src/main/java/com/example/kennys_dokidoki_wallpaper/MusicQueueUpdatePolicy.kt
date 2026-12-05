package com.example.kennys_dokidoki_wallpaper

/**
 * Playing Next キュー一覧の更新種別を判定するポリシー。
 *
 * 再生位置 (positionMs) 等の頻繁な StateFlow 更新で毎回 notifyDataSetChanged() を
 * 呼ぶと RecyclerView のタップがキャンセルされるため、差分種別を最小化する。
 */
internal enum class QueueUpdateKind {
    NONE,
    ACTIVE_ONLY,
    FULL
}

internal data class QueueUpdatePlan(
    val kind: QueueUpdateKind,
    val oldActiveIndex: Int = MusicQueueUpdatePolicy.NO_ACTIVE_INDEX,
    val newActiveIndex: Int = MusicQueueUpdatePolicy.NO_ACTIVE_INDEX
)

internal object MusicQueueUpdatePolicy {

    const val NO_ACTIVE_INDEX = -1

    /**
     * 前回と今回のキュー内容・再生中インデックスから最小の更新計画を返す。
     *
     * 例: positionMs のみ更新 -> NONE (再バインドしない)
     * 例: 曲のみ切替 -> ACTIVE_ONLY (旧/新の2行のみ更新)
     * 例: 曲順・リスト変更 -> FULL
     */
    fun planUpdate(
        prevItems: List<MusicTrack>,
        prevActiveIndex: Int,
        nextItems: List<MusicTrack>,
        nextActiveIndex: Int
    ): QueueUpdatePlan {
        if (prevItems == nextItems && prevActiveIndex == nextActiveIndex) {
            return QueueUpdatePlan(QueueUpdateKind.NONE)
        }

        if (prevItems == nextItems) {
            return QueueUpdatePlan(
                kind = QueueUpdateKind.ACTIVE_ONLY,
                oldActiveIndex = prevActiveIndex,
                newActiveIndex = nextActiveIndex
            )
        }

        return QueueUpdatePlan(
            kind = QueueUpdateKind.FULL,
            newActiveIndex = nextActiveIndex
        )
    }
}
