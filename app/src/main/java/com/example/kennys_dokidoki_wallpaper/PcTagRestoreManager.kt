package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class PcTagRescueScope {
    MATCHED_IMAGES_ONLY,
    INCLUDE_ALL_PC_TAGS
}

enum class PcResolveStrategy {
    BULK_ENDPOINT,
    LEGACY_DATE_SCAN
}

data class PcTagRestoreReport(
    val checkedImages: Int,
    val matchedImages: Int,
    val tagsRestoredToImages: Int,
    val rescuedMasterTags: Int,
    val strategy: PcResolveStrategy
)

/**
 * SD 稼働 PC の generation-agent に残るメタデータ・生成履歴と端末内画像を照合し、
 * 失われた画像タグおよび迷子タグを一括復元するサービス層。
 *
 * 新エンドポイント (/api/v1/library/resolve-metadata) を優先し、
 * PC 側が未更新で 404 を返した場合は既存の日付一覧 API へ自動フォールバックする。
 */
internal object PcTagRestoreManager {

    private const val CHUNK_SIZE = 4000
    private val DATE_NAME_REGEX = Regex("""(\d{4}-\d{2}-\d{2})/([^/]+)$""")

    suspend fun restoreAllFromPc(
        context: Context,
        scope: PcTagRescueScope = PcTagRescueScope.INCLUDE_ALL_PC_TAGS,
        onProgress: (String) -> Unit = {}
    ): PcTagRestoreReport = withContext(Dispatchers.IO) {
        val entries = DataManager.allImages.toList()
        val (matchedCount, addedTagCount, pcAllTags, strategy) =
            applyPcTagsToEntries(context, entries, onProgress)

        if (addedTagCount > 0) {
            onProgress("復元したタグを保存中...")
            DataManager.saveData(context, createBackup = true)
        }

        onProgress("迷子タグを救出中...")
        var rescued = TagManager.resurrectHiddenTags(context)
        if (scope == PcTagRescueScope.INCLUDE_ALL_PC_TAGS && pcAllTags.isNotEmpty()) {
            rescued += rescueExtraTags(context, pcAllTags)
        }

        PcTagRestoreReport(
            checkedImages = entries.size,
            matchedImages = matchedCount,
            tagsRestoredToImages = addedTagCount,
            rescuedMasterTags = rescued,
            strategy = strategy
        )
    }

    // フォルダ一括取り込み直後に呼ばれ、PC エージェントが設定済みなら新規画像のタグを自動復元する。
    suspend fun enrichImportedEntries(context: Context, entries: List<ImageEntry>): Int = withContext(Dispatchers.IO) {
        if (entries.isEmpty()) {
            return@withContext 0
        }
        val (_, addedTags, _, _) = applyPcTagsToEntries(context, entries) {}
        addedTags
    }

    private data class ApplyResult(
        val matchedImages: Int,
        val addedTags: Int,
        val allPcTags: Set<String>,
        val strategy: PcResolveStrategy
    )

    private suspend fun applyPcTagsToEntries(
        context: Context,
        entries: List<ImageEntry>,
        onProgress: (String) -> Unit
    ): ApplyResult {
        val entryKeys = entries.map { it to lookupKeyFor(it.uri) }
        val uniqueKeys = entryKeys.mapNotNull { it.second }.distinct()

        val (resolvedMap, allPcTags, strategy) = fetchResolvedMetadata(context, uniqueKeys, onProgress)

        var matchedImages = 0
        var addedTagCount = 0
        for ((entry, key) in entryKeys) {
            if (key == null) {
                continue
            }
            val meta = resolvedMap[key] ?: resolvedMap[key.lowercase()] ?: continue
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
        return ApplyResult(matchedImages, addedTagCount, allPcTags, strategy)
    }

    private suspend fun fetchResolvedMetadata(
        context: Context,
        uniqueKeys: List<String>,
        onProgress: (String) -> Unit
    ): Triple<Map<String, GenerationAgentClient.PcResolvedMetadata>, Set<String>, PcResolveStrategy> {
        onProgress("PC 履歴を一括照合中 (${uniqueKeys.size} 件)...")
        try {
            val resolvedMap = HashMap<String, GenerationAgentClient.PcResolvedMetadata>()
            val allPcTags = LinkedHashSet<String>()
            val chunks = if (uniqueKeys.isEmpty()) listOf(emptyList()) else uniqueKeys.chunked(CHUNK_SIZE)
            for ((idx, chunk) in chunks.withIndex()) {
                if (chunks.size > 1) {
                    onProgress("PC 履歴を照合中 (${idx + 1} / ${chunks.size})...")
                }
                val resp = GenerationAgentClient.resolveMetadataByNames(context, chunk)
                resolvedMap.putAll(resp.matched)
                allPcTags.addAll(resp.allKnownTags)
            }
            return Triple(resolvedMap, allPcTags, PcResolveStrategy.BULK_ENDPOINT)
        } catch (error: Exception) {
            val msg = error.message.orEmpty()
            val isNotFound = msg.contains("HTTP 404") || msg.contains("route not found", ignoreCase = true)
            if (!isNotFound) {
                throw error
            }
            // 旧バージョンの PC エージェントでも動作するよう、既存の日付一覧 API へフォールバックする。
            return fetchViaLegacyDateFolders(context, uniqueKeys, onProgress)
        }
    }

    private suspend fun fetchViaLegacyDateFolders(
        context: Context,
        uniqueKeys: List<String>,
        onProgress: (String) -> Unit
    ): Triple<Map<String, GenerationAgentClient.PcResolvedMetadata>, Set<String>, PcResolveStrategy> {
        onProgress("互換モードで PC の日付フォルダ一覧を取得中...")
        val folders = GenerationAgentClient.fetchFolders(context)
        val byRel = HashMap<String, GenerationAgentClient.PcResolvedMetadata>()
        val byName = HashMap<String, GenerationAgentClient.PcResolvedMetadata>()
        val allPcTags = LinkedHashSet<String>()

        for ((index, folder) in folders.withIndex()) {
            onProgress("互換モード: ${folder.date} を取得中 (${index + 1} / ${folders.size})...")
            val images = runCatching { GenerationAgentClient.fetchImages(context, folder.date) }
                .getOrDefault(emptyList())
            for (img in images) {
                allPcTags.addAll(img.tags)
                if (img.tags.isEmpty()) {
                    continue
                }
                val meta = GenerationAgentClient.PcResolvedMetadata(img.tags, folder.date)
                byRel.putIfAbsent("${folder.date}/${img.name}".lowercase(), meta)
                byName.putIfAbsent(img.name.lowercase(), meta)
            }
        }

        val matched = HashMap<String, GenerationAgentClient.PcResolvedMetadata>()
        for (key in uniqueKeys) {
            val norm = key.replace('\\', '/').trim('/').lowercase()
            val base = norm.substringAfterLast('/')
            val hit = byRel[norm] ?: byName[base]
            if (hit != null) {
                matched[key] = hit
            }
        }
        return Triple(matched, allPcTags, PcResolveStrategy.LEGACY_DATE_SCAN)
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
