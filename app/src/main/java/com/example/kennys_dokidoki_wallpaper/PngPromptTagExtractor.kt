package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * PNG 画像の tEXt / iTXt チャンクに埋め込まれた Stable Diffusion の `parameters`
 * プロンプトを読み取り、PromptCardManager のカード定義 (`mainPrompt -> appliedTags`) と
 * 照合して AI キャラチャット用タグをオフラインで自動復元するエクストラクタ。
 */
internal object PngPromptTagExtractor {

    private const val PNG_SIG_LEN = 8
    private const val MIN_PROMPT_LEN = 4
    private const val MAX_TEXT_CHUNK_BYTES = 128 * 1024
    private const val CHUNK_TEXT = "tEXt"
    private const val CHUNK_ITXT = "iTXt"
    private const val CHUNK_IEND = "IEND"
    private const val KEY_PARAMETERS = "parameters"
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val WEIGHT_REGEX = Regex(""":\s*-?\d+(?:\.\d+)?""")
    private val BRACKET_REGEX = Regex("""[()\[\]]""")
    private val COMMA_SPACE_REGEX = Regex("""\s*,\s*""")
    private val HYPHEN_REGEX = Regex("""[-_]+""")

    fun extractTagsFromFile(file: File, cards: List<PromptCard>): Set<String> {
        if (!file.isFile || file.length() < PNG_SIG_LEN || !file.name.endsWith(".png", ignoreCase = true)) {
            return emptySet()
        }
        val activeCards = cards.filter { it.appliedTags.isNotEmpty() && it.mainPrompt.trim().length >= MIN_PROMPT_LEN }
        if (activeCards.isEmpty()) {
            return emptySet()
        }
        val params = runCatching {
            FileInputStream(file).buffered().use { readParametersText(it) }
        }.getOrNull() ?: return emptySet()
        return matchCardsAgainstPrompt(params, activeCards)
    }

    fun extractTagsFromPngBytes(bytes: ByteArray, cards: List<PromptCard>): Set<String> {
        val activeCards = cards.filter { it.appliedTags.isNotEmpty() && it.mainPrompt.trim().length >= MIN_PROMPT_LEN }
        if (activeCards.isEmpty() || bytes.size < PNG_SIG_LEN) {
            return emptySet()
        }
        val params = runCatching {
            ByteArrayInputStream(bytes).use { readParametersText(it) }
        }.getOrNull() ?: return emptySet()
        return matchCardsAgainstPrompt(params, activeCards)
    }

    /**
     * タグが空の PNG エントリに対して PNG 埋め込みプロンプトからタグを一括復元する。
     * 戻り値はタグを復元できた画像件数。
     */
    fun enrichEmptyEntries(context: Context, entries: List<ImageEntry>): Int {
        val app = context.applicationContext
        if (PromptCardManager.promptCards.isEmpty()) {
            PromptCardManager.loadCards(app)
        }
        val cards = PromptCardManager.promptCards.filter {
            it.appliedTags.isNotEmpty() && it.mainPrompt.trim().length >= MIN_PROMPT_LEN
        }
        if (cards.isEmpty()) {
            return 0
        }
        var enrichedImages = 0
        for (entry in entries) {
            if (entry.tags.isNotEmpty()) {
                continue
            }
            if (!entry.uri.scheme.equals("file", ignoreCase = true)) {
                continue
            }
            val path = entry.uri.path ?: continue
            val file = File(path)
            val recovered = extractTagsFromFile(file, cards)
            if (recovered.isNotEmpty()) {
                entry.tags.addAll(recovered)
                enrichedImages++
            }
        }
        return enrichedImages
    }

    private fun readParametersText(input: InputStream): String? {
        val dis = DataInputStream(input)
        val sig = ByteArray(PNG_SIG_LEN)
        if (!readFully(dis, sig)) {
            return null
        }
        if (sig[0] != 0x89.toByte() || sig[1] != 0x50.toByte() || sig[2] != 0x4E.toByte() || sig[3] != 0x47.toByte()) {
            return null
        }
        val typeBuf = ByteArray(4)
        while (true) {
            val len = runCatching { dis.readInt() }.getOrNull() ?: break
            if (len < 0 || !readFully(dis, typeBuf)) {
                break
            }
            val type = String(typeBuf, Charsets.US_ASCII)
            if (type == CHUNK_IEND) {
                break
            }
            if ((type == CHUNK_TEXT || type == CHUNK_ITXT) && len in 1..MAX_TEXT_CHUNK_BYTES) {
                val data = ByteArray(len)
                if (!readFully(dis, data)) {
                    break
                }
                skipBytes(dis, 4L) // CRC
                val extracted = parseTextChunk(type, data)
                if (extracted != null) {
                    return extracted
                }
            } else {
                skipBytes(dis, len.toLong() + 4L)
            }
        }
        return null
    }

    private fun parseTextChunk(type: String, data: ByteArray): String? {
        val nullIdx = data.indexOf(0.toByte())
        if (nullIdx <= 0) {
            return null
        }
        val key = String(data, 0, nullIdx, Charsets.ISO_8859_1)
        if (!key.equals(KEY_PARAMETERS, ignoreCase = true)) {
            return null
        }
        if (type == CHUNK_TEXT) {
            return String(data, nullIdx + 1, data.size - nullIdx - 1, Charsets.UTF_8)
        }
        // iTXt: keyword \0 compressionFlag(1) compressionMethod(1) langTag \0 translatedKey \0 text
        var pos = nullIdx + 3
        if (pos >= data.size || data[nullIdx + 1] != 0.toByte()) {
            return null
        }
        while (pos < data.size && data[pos] != 0.toByte()) {
            pos++
        }
        pos++
        while (pos < data.size && data[pos] != 0.toByte()) {
            pos++
        }
        pos++
        if (pos >= data.size) {
            return null
        }
        return String(data, pos, data.size - pos, Charsets.UTF_8)
    }

    private fun matchCardsAgainstPrompt(paramsText: String, cards: List<PromptCard>): Set<String> {
        val positiveOnly = paramsText
            .substringBefore("Negative prompt:")
            .substringBefore("\nSteps:")
        val normalizedPrompt = normalize(positiveOnly)
        if (normalizedPrompt.isEmpty()) {
            return emptySet()
        }
        val matched = LinkedHashSet<String>()
        for (card in cards) {
            val needle = normalize(card.mainPrompt)
            if (needle.length >= MIN_PROMPT_LEN && normalizedPrompt.contains(needle)) {
                for (tag in card.appliedTags) {
                    val clean = tag.trim()
                    if (clean.isNotEmpty()) {
                        matched.add(clean)
                    }
                }
            }
        }
        return matched
    }

    private fun normalize(text: String): String =
        text.lowercase()
            .replace(WEIGHT_REGEX, "")
            .replace(BRACKET_REGEX, " ")
            .replace(HYPHEN_REGEX, " ")
            .replace(COMMA_SPACE_REGEX, ", ")
            .replace(WHITESPACE_REGEX, " ")
            .trim(' ', ',')

    private fun readFully(dis: DataInputStream, buf: ByteArray): Boolean {
        return runCatching {
            dis.readFully(buf)
            true
        }.getOrDefault(false)
    }

    private fun skipBytes(dis: DataInputStream, count: Long) {
        var remaining = count
        while (remaining > 0L) {
            val skipped = runCatching { dis.skip(remaining) }.getOrDefault(0L)
            if (skipped <= 0L) {
                if (runCatching { dis.read() }.getOrDefault(-1) < 0) {
                    break
                }
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }
}
