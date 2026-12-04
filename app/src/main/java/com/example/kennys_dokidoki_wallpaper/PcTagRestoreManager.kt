package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class PcTagRescueScope {
    MATCHED_IMAGES_ONLY,
    INCLUDE_ALL_PC_TAGS
}

data class PcTagRestoreReport(
    val checkedImages: Int,
    val matchedImages: Int,
    val tagsRestoredToImages: Int,
    val rescuedMasterTags: Int
)

/**
 * SD 稼働 PC の generation-agent に残るメタデータ・生成履歴と端末内画像を照合し、
 * 失われた画像タグおよび迷子タグを一括復元するサービス層。
 */
internal object PcTagRestoreManager {

    private const val CHUNK_SIZE = 500
    private val DATE_NAME_REGEX = Regex("""(\d{4}-\d{2}-\d{2})/([^/]+)$""")

    suspend fun restoreAllFromPc(
        context: Context,
        scope: PcTagRescueScope = PcTagRescueScope.INCLUDE_ALL_PC_TAGS
    ): PcTagRestoreReport = withContext(Dispatchers.IO) {
        val entries = DataManager.allImages.toList()
        val (matchedCount, addedTagCount, pcAllTags) = applyPcTagsToEntries(context, entries)

        if (addedTagCount > 0) {
            DataManager.saveData(context, createBackup = true)
        }

        var rescued = TagManager.resurrectHiddenTags(context)
        if (scope == PcTagRescueScope.INCLUDE_ALL_PC_TAGS && pcAllTags.isNotEmpty()) {
            rescued += rescueExtraTags(context, pcAllTags)
        }

        PcTagRestoreReport(
            checkedImages = entries.size,
            matchedImages = matchedCount,
            tagsRestoredToImages = addedTagCount,
            rescuedMasterTags = rescued
        )
    }

    // フォルダ一括取り込み直後に呼ばれ、PC エージェントが設定済みなら新規画像のタグを自動復元する。
    suspend fun enrichImportedEntries(context: Context, entries: List<ImageEntry>): Int = withContext(Dispatchers.IO) {
        if (entries.isEmpty()) {
            return@withContext 0
        }
        val (_, addedTags, _) = applyPcTagsToEntries(context, entries)
        addedTags
    }

    private suspend fun applyPcTagsToEntries(
        context: Context,
        entries: List<ImageEntry>
    ): Triple<Int, Int, Set<String>> {
        if (entries.isEmpty()) {
            val resp = GenerationAgentClient.resolveMetadataByNames(context, emptyList())
            return Triple(0, 0, resp.allKnownTags.toSet())
        }

        val entryKeys = entries.map { it to lookupKeyFor(it.uri) }
        val uniqueKeys = entryKeys.mapNotNull { it.second }.distinct()
        if (uniqueKeys.isEmpty()) {
            val resp = GenerationAgentClient.resolveMetadataByNames(context, emptyList())
            return Triple(0, 0, resp.allKnownTags.toSet())
        }

        val resolvedMap = HashMap<String, GenerationAgentClient.PcResolvedMetadata>()
        val allPcTags = LinkedHashSet<String>()

        for (chunk in uniqueKeys.chunked(CHUNK_SIZE)) {
            val resp = GenerationAgentClient.resolveMetadataByNames(context, chunk)
            resolvedMap.putAll(resp.matched)
            allPcTags.addAll(resp.allKnownTags)
        }

        var matchedImages = 0
        var addedTagCount = 0
        for ((entry, key) in entryKeys) {
            if (key == null) {
                continue
            }
            val meta = resolvedMap[key] ?: continue
            if (meta.tags.isEmpty()) {
                continue
            }
            matchedImages++
            var changed = false
            for (tag in meta.tags) {
                if (entry.tags.add(tag)) {
                    addedTagCount++
                    changed = true
                }
            }
            if (changed) {
                DataManager.sortEntryTags(context, entry)
            }
        }
        return Triple(matchedImages, addedTagCount, allPcTags)
    }

    private fun rescueExtraTags(context: Context, pcTags: Set<String>): Int {
        val existing = TagManager.allTags.mapTo(HashSet()) { it.trim() }
        val missing = pcTags.map { it.trim() }.filter { it.isNotEmpty() && it !in existing }
        if (missing.isEmpty()) {
            return 0
        }

        var targetCategory = TagManager.categories.find { it.name == "復旧されたタグ" }
        if (targetCategory == null) {
            targetCategory = TagCategory("復旧されたタグ")
            val otherIdx = TagManager.categories.indexOfFirst { it.name == "その他" }
            if (otherIdx != -1) {
                TagManager.categories.add(otherIdx, targetCategory)
            } else {
                TagManager.categories.add(targetCategory)
            }
        }

        var added = 0
        for (tag in missing) {
            if (!targetCategory.tags.contains(tag)) {
                targetCategory.tags.add(tag)
                added++
            }
        }
        if (added > 0) {
            TagManager.forceSetLoaded()
            TagManager.saveTags(context)
        }
        return added
    }

    private fun lookupKeyFor(uri: Uri): String? {
        val decoded = Uri.decode(uri.toString()).replace('\\', '/')
        val afterColon = decoded.substringAfterLast(':', "")
        val path = when {
            afterColon.isNotEmpty() && !afterColon.startsWith("//") -> afterColon
            !uri.path.isNullOrBlank() -> Uri.decode(uri.path).replace('\\', '/')
            else -> ""
        }.trim().trimStart('/')
        if (path.isEmpty()) {
            return null
        }
        DATE_NAME_REGEX.find(path)?.let { match ->
            return "${match.groupValues[1]}/${match.groupValues[2]}"
        }
        val fileName = path.substringAfterLast('/', path)
        return fileName.takeIf { it.contains('.') }
    }
}
