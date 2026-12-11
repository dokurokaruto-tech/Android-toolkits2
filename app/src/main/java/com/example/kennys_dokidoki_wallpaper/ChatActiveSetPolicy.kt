package com.example.kennys_dokidoki_wallpaper

import java.util.Locale

/**
 * チャット用・ホーム用イメージセットの解決ポリシー。
 * active_album_name_chat が未設定でも、有効なチャット用セットがあれば自動でフォールバックする。
 */
object ChatActiveSetPolicy {

    fun hasActiveContent(
        set: ImageSet,
        allImages: List<ImageEntry>
    ): Boolean {
        return when (set.sourceKind) {
            WallpaperSourceKind.IMAGES -> set.filterImages(allImages).any { it.isActive }
            WallpaperSourceKind.THREE_JS,
            WallpaperSourceKind.MUSIC -> true
        }
    }

    fun isUsableForChat(set: ImageSet, allImages: List<ImageEntry>): Boolean {
        if (!set.isActive) return false
        if (set.usage != ImageSetUsage.CHAT && set.usage != ImageSetUsage.BOTH) return false
        return hasActiveContent(set, allImages)
    }

    fun isUsableForHomescreen(set: ImageSet, allImages: List<ImageEntry>): Boolean {
        if (!set.isActive) return false
        if (set.usage != ImageSetUsage.HOMESCREEN && set.usage != ImageSetUsage.BOTH) return false
        return hasActiveContent(set, allImages)
    }

    fun resolveChatSet(
        sets: List<ImageSet>,
        allImages: List<ImageEntry>,
        storedChatSetName: String?,
        storedLegacySetName: String?,
        storedHomescreenSetName: String? = null
    ): ImageSet? {
        if (!storedChatSetName.isNullOrBlank()) {
            sets.find { it.name == storedChatSetName }
                ?.takeIf { isUsableForChat(it, allImages) }
                ?.let { return it }
        }
        if (!storedLegacySetName.isNullOrBlank()) {
            sets.find { it.name == storedLegacySetName }
                ?.takeIf { isUsableForChat(it, allImages) }
                ?.let { return it }
        }
        sets.firstOrNull { isUsableForChat(it, allImages) }?.let { return it }

        // チャット用セットが1つも有効でない場合のみ、ホーム用や他の有効セットへフォールバックして黒画面を防ぐ
        if (!storedHomescreenSetName.isNullOrBlank()) {
            sets.find { it.name == storedHomescreenSetName }
                ?.takeIf { it.isActive && hasActiveContent(it, allImages) }
                ?.let { return it }
        }
        return sets.firstOrNull {
            it.isActive && it.sourceKind == WallpaperSourceKind.IMAGES && hasActiveContent(it, allImages)
        }
    }

    fun resolveHomescreenSet(
        sets: List<ImageSet>,
        allImages: List<ImageEntry>,
        storedHomescreenSetName: String?,
        storedLegacySetName: String?
    ): ImageSet? {
        if (!storedHomescreenSetName.isNullOrBlank()) {
            sets.find { it.name == storedHomescreenSetName }
                ?.takeIf { isUsableForHomescreen(it, allImages) }
                ?.let { return it }
        }
        if (!storedLegacySetName.isNullOrBlank()) {
            sets.find { it.name == storedLegacySetName }
                ?.takeIf { isUsableForHomescreen(it, allImages) }
                ?.let { return it }
        }
        return sets.firstOrNull { isUsableForHomescreen(it, allImages) }
    }

    fun formatBottomSetLabel(
        sets: List<ImageSet>,
        allImages: List<ImageEntry>,
        activeSet: ImageSet?,
        isChat: Boolean,
        threeJsCount: Int = 0,
        musicCount: Int = 0
    ): String? {
        val target = activeSet ?: return null
        val filteredSets = sets.filter { set ->
            if (!set.isActive) return@filter false
            if (isChat) {
                set.usage == ImageSetUsage.CHAT || set.usage == ImageSetUsage.BOTH
            } else {
                set.usage == ImageSetUsage.HOMESCREEN || set.usage == ImageSetUsage.BOTH
            }
        }
        val totalSets = filteredSets.size.coerceAtLeast(1)
        val rawIndex = filteredSets.indexOfFirst { it.name == target.name }
        val setIndex = if (rawIndex >= 0) rawIndex + 1 else 1
        val itemCount = when (target.sourceKind) {
            WallpaperSourceKind.THREE_JS -> threeJsCount
            WallpaperSourceKind.MUSIC -> musicCount
            WallpaperSourceKind.IMAGES -> target.filterImages(allImages).count { it.isActive }
        }
        return String.format(
            Locale.US,
            "IMAGE SET [ %02d / %02d ] : %s ( %d )",
            setIndex,
            totalSets,
            target.name.uppercase(Locale.US),
            itemCount
        )
    }
}
