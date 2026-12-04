package com.example.kennys_dokidoki_wallpaper

data class VaultMediaCounts(
    val uploadableTotal: Int,
    val syncedCount: Int,
    val missingOrUnreadableCount: Int
) {
    val pendingUploadCount: Int
        get() = (uploadableTotal - syncedCount).coerceAtLeast(0)
}

/**
 * クラウド未同期メディア件数の算出ポリシー。
 * 削除済み・読み取り不可・リモートURLのURIを未アップロード件数に含めない。
 */
internal object VaultPendingPolicy {

    fun classifyMediaUris(
        uris: List<String>,
        syncedKeys: Set<String>,
        isReadableLocal: (String) -> Boolean
    ): VaultMediaCounts {
        var uploadable = 0
        var synced = 0
        var missing = 0

        for (uri in uris.distinct()) {
            if (uri in syncedKeys) {
                uploadable++
                synced++
                continue
            }
            if (isRemoteHttpUri(uri)) {
                continue
            }
            if (isReadableLocal(uri)) {
                uploadable++
            } else {
                missing++
            }
        }

        return VaultMediaCounts(
            uploadableTotal = uploadable,
            syncedCount = synced,
            missingOrUnreadableCount = missing
        )
    }

    private fun isRemoteHttpUri(uri: String): Boolean {
        val lower = uri.trim().lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://")
    }
}
