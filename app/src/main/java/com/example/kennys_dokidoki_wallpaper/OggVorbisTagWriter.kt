package com.example.kennys_dokidoki_wallpaper

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

enum class CoverUpdateMode {
    KEEP,
    REPLACE,
    CLEAR
}

data class OggCustomMeta(
    val loopEnabled: Boolean = false,
    val loopStartMs: Long = 0L,
    val loopEndMs: Long = 0L,
    val tags: List<String> = emptyList(),
    val hasLoopTags: Boolean = false,
    val hasCustomTags: Boolean = false,
    val leadingSilenceMs: Long = MusicLeadingSilencePolicy.UNANALYZED_MS,
    val hasLeadingSilenceTag: Boolean = false
)

/**
 * OGG Vorbis ファイルの Vorbis Comment（曲名・アーティスト・アルバム・埋め込みジャケット）を
 * 外部ライブラリなしで書き換えるドライバ層。
 */
object OggVorbisTagWriter {

    private const val OGG_MAGIC = "OggS"
    private const val OGG_HEADER_SIZE = 27
    private const val MAX_SEGMENTS_PER_PAGE = 255
    private const val MAX_SEGMENT_SIZE = 255
    private const val FLAG_CONTINUATION = 0x01
    private const val FLAG_BOS = 0x02
    private const val MIN_VALID_OGG_BYTES = 64L
    private const val VORBIS_ID_PACKET_TYPE = 0x01
    private const val VORBIS_COMMENT_PACKET_TYPE = 0x03
    private const val VORBIS_SETUP_PACKET_TYPE = 0x05
    private const val VORBIS_SIGNATURE = "vorbis"
    private const val OPUS_HEAD_MAGIC = "OpusHead"
    private const val OPUS_TAGS_MAGIC = "OpusTags"
    private const val FLAC_FRONT_COVER_TYPE = 3
    private const val FLAC_COLOR_DEPTH = 24
    private const val MIME_JPEG = "image/jpeg"
    private const val KEY_TITLE = "TITLE"
    private const val KEY_ARTIST = "ARTIST"
    private const val KEY_ALBUM = "ALBUM"
    private const val KEY_PICTURE = "METADATA_BLOCK_PICTURE"
    private const val KEY_LOOP_ENABLED = "LUNARTUNE_LOOP_ENABLED"
    private const val KEY_LOOP_START_MS = "LUNARTUNE_LOOP_START_MS"
    private const val KEY_LOOP_END_MS = "LUNARTUNE_LOOP_END_MS"
    private const val KEY_TAGS = "LUNARTUNE_TAGS"
    private const val KEY_INTRO_SKIP_MS = "LUNARTUNE_INTRO_SKIP_MS"
    private const val CRC_POLY = 0x04C11DB7

    private val crcTable: IntArray = buildCrcTable()

    private class OggPage(
        val version: Int,
        val headerType: Int,
        val granulePosition: Long,
        val serialNumber: Int,
        val pageSequence: Int,
        val segments: ByteArray,
        val payload: ByteArray
    )

    /**
     * 同期前後の破損混入を防ぐための軽量整合性チェック。
     * .ogg の場合は先頭マジックバイト・BOS 識別ページ・コメントヘッダーまでを検証し、
     * それ以外の音声拡張子は空ファイルでないことのみを確認する。
     */
    fun isValidAudioFileForSync(file: File, expectedFileName: String = file.name): Boolean {
        if (!file.isFile || file.length() <= 0L) {
            return false
        }
        return if (expectedFileName.endsWith(".ogg", ignoreCase = true)) {
            isValidOggAudioFile(file)
        } else {
            true
        }
    }

    /** .ogg ファイルの先頭 OggS 同期・BOS 識別ヘッダー（Vorbis/Opus）・コメントヘッダーを軽量検証する */
    fun isValidOggAudioFile(oggFile: File): Boolean = validateOggAudioFile(oggFile) == null

    /** 不正な場合は理由文字列を返し、正常なら null を返す */
    fun validateOggAudioFile(oggFile: File): String? {
        if (!oggFile.isFile) {
            return "ファイルが存在しません。"
        }
        if (oggFile.length() < MIN_VALID_OGG_BYTES) {
            return "OGG ファイルサイズが小さすぎます (${oggFile.length()} bytes)。"
        }
        return runCatching {
            val magic = ByteArray(4)
            oggFile.inputStream().use { input ->
                if (!readExact(input, magic, 4)) {
                    return@runCatching "OGG 先頭バイトを読み取れません。"
                }
            }
            if (magic[0] != 'O'.code.toByte() ||
                magic[1] != 'g'.code.toByte() ||
                magic[2] != 'g'.code.toByte() ||
                magic[3] != 'S'.code.toByte()
            ) {
                return@runCatching "OGG マジックバイト (OggS) が先頭にありません。"
            }
            val pages = readHeaderPages(oggFile)
            if (pages.size < 2) {
                return@runCatching "OGG ヘッダーページが不足しています。"
            }
            val idPage = pages[0]
            if ((idPage.headerType and FLAG_BOS) == 0 || idPage.pageSequence != 0) {
                return@runCatching "OGG 先頭ページ (BOS) フラグまたはシーケンス番号が不正です。"
            }
            val isOpus = isOpusHeadPage(idPage)
            val isVorbis = isVorbisIdPage(idPage)
            if (!isOpus && !isVorbis) {
                return@runCatching "Vorbis / Opus 識別ヘッダーが見つかりません。"
            }
            val (headerPackets, _) = extractHeaderPackets(pages, 1)
            val commentPacket = headerPackets.firstOrNull()
                ?: return@runCatching "コメントヘッダーパケットを抽出できません。"
            val commentValid = if (isOpus) {
                commentPacket.size >= 8 &&
                    String(commentPacket, 0, 8, Charsets.US_ASCII) == OPUS_TAGS_MAGIC
            } else {
                commentPacket.size >= 7 &&
                    (commentPacket[0].toInt() and 0xFF) == VORBIS_COMMENT_PACKET_TYPE &&
                    String(commentPacket, 1, 6, Charsets.US_ASCII) == VORBIS_SIGNATURE
            }
            if (!commentValid) {
                return@runCatching "Vorbis / Opus コメントヘッダー署名が不正です。"
            }
            null
        }.getOrElse { err ->
            "OGG ヘッダー解析エラー: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    private fun isVorbisIdPage(idPage: OggPage): Boolean {
        return idPage.payload.size >= 7 &&
            (idPage.payload[0].toInt() and 0xFF) == VORBIS_ID_PACKET_TYPE &&
            String(idPage.payload, 1, 6, Charsets.US_ASCII) == VORBIS_SIGNATURE
    }

    fun readCustomMeta(oggFile: File): OggCustomMeta {
        if (!oggFile.isFile || !oggFile.name.endsWith(".ogg", ignoreCase = true)) {
            return OggCustomMeta()
        }
        return runCatching {
            val pages = readHeaderPages(oggFile)
            if (pages.size < 2) {
                return OggCustomMeta()
            }
            val isOpus = isOpusHeadPage(pages[0])
            val expectedHeaderCount = if (isOpus) 1 else 2
            val (headerPackets, _) = extractHeaderPackets(pages, expectedHeaderCount)
            if (headerPackets.isEmpty()) {
                return OggCustomMeta()
            }
            val (_, comments) = parseCommentPacket(headerPackets[0], isOpus)
            var loopEnabled = false
            var loopStart = 0L
            var loopEnd = 0L
            var hasLoop = false
            var hasTags = false
            var tags = emptyList<String>()
            var leadingSilenceMs = MusicLeadingSilencePolicy.UNANALYZED_MS
            var hasLeadingSilence = false
            for ((k, v) in comments) {
                when (k.uppercase()) {
                    KEY_LOOP_ENABLED -> {
                        loopEnabled = v == "1" || v.equals("true", ignoreCase = true)
                        hasLoop = true
                    }
                    KEY_LOOP_START_MS -> {
                        loopStart = v.toLongOrNull() ?: 0L
                        hasLoop = true
                    }
                    KEY_LOOP_END_MS -> {
                        loopEnd = v.toLongOrNull() ?: 0L
                        hasLoop = true
                    }
                    KEY_TAGS -> {
                        tags = v.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                        hasTags = true
                    }
                    KEY_INTRO_SKIP_MS -> {
                        val parsed = v.toLongOrNull()
                        if (parsed != null && parsed >= 0L) {
                            leadingSilenceMs = parsed
                            hasLeadingSilence = true
                        }
                    }
                }
            }
            OggCustomMeta(
                loopEnabled = loopEnabled,
                loopStartMs = loopStart,
                loopEndMs = loopEnd,
                tags = tags,
                hasLoopTags = hasLoop,
                hasCustomTags = hasTags,
                leadingSilenceMs = leadingSilenceMs,
                hasLeadingSilenceTag = hasLeadingSilence
            )
        }.getOrDefault(OggCustomMeta())
    }

    fun updateTags(
        oggFile: File,
        title: String,
        artist: String,
        album: String,
        coverMode: CoverUpdateMode,
        coverJpeg: ByteArray? = null,
        customMeta: OggCustomMeta? = null
    ) {
        val raw = oggFile.readBytes()
        val pages = parsePages(raw)
        if (pages.size < 2) {
            throw IOException("OGG ファイル構造が不正です。")
        }

        val idPage = pages[0]
        val isOpus = isOpusHeadPage(idPage)
        val expectedHeaderCount = if (isOpus) 1 else 2
        val (headerPackets, audioPageStartIndex) = extractHeaderPackets(pages, expectedHeaderCount)
        if (headerPackets.size < expectedHeaderCount) {
            throw IOException(if (isOpus) "OpusTags ヘッダーが見つかりません。" else "Vorbis ヘッダーが見つかりません。")
        }

        val commentPacket = headerPackets[0]
        val newCommentPacket = rebuildCommentPacket(
            oldPacket = commentPacket,
            isOpus = isOpus,
            title = title,
            artist = artist,
            album = album,
            coverMode = coverMode,
            coverJpeg = coverJpeg,
            customMeta = customMeta
        )

        val rebuiltHeaders = if (isOpus) {
            listOf(newCommentPacket)
        } else {
            listOf(newCommentPacket, headerPackets[1])
        }
        writeRebuiltOgg(oggFile, idPage, rebuiltHeaders, pages, audioPageStartIndex)
    }

    /**
     * .ogg ファイルからアプリ独自の無音時間タグ（LUNARTUNE_INTRO_SKIP_MS）のみを削除する。
     * 他の全タグ（TITLE / ARTIST / ALBUM / ジャケット等）と音声ページは一切変更せず保持する。
     * 対象タグが存在しない場合はファイルへ一切書き込まず false を返す。
     */
    fun removeIntroSkipTag(oggFile: File): Boolean {
        if (!oggFile.isFile || !oggFile.name.endsWith(".ogg", ignoreCase = true)) {
            return false
        }
        val headerPages = readHeaderPages(oggFile)
        if (headerPages.size < 2) {
            return false
        }
        val isOpusHeader = isOpusHeadPage(headerPages[0])
        val expectedHeaderCount = if (isOpusHeader) 1 else 2
        val (quickPackets, _) = extractHeaderPackets(headerPages, expectedHeaderCount)
        if (quickPackets.isEmpty()) {
            return false
        }
        val (_, quickComments) = parseCommentPacket(quickPackets[0], isOpusHeader)
        val hasTarget = quickComments.any { it.first.equals(KEY_INTRO_SKIP_MS, ignoreCase = true) }
        if (!hasTarget) {
            return false
        }

        val pages = parsePages(oggFile.readBytes())
        if (pages.size < 2) {
            throw IOException("OGG ファイル構造が不正です。")
        }
        val idPage = pages[0]
        val isOpus = isOpusHeadPage(idPage)
        val fullExpected = if (isOpus) 1 else 2
        val (headerPackets, audioPageStartIndex) = extractHeaderPackets(pages, fullExpected)
        if (headerPackets.size < fullExpected) {
            throw IOException(if (isOpus) "OpusTags ヘッダーが見つかりません。" else "Vorbis ヘッダーが見つかりません。")
        }

        val (vendor, comments) = parseCommentPacket(headerPackets[0], isOpus)
        val kept = comments.filterNot { it.first.equals(KEY_INTRO_SKIP_MS, ignoreCase = true) }
        if (kept.size == comments.size) {
            return false
        }

        val newCommentPacket = serializeCommentPacket(vendor, kept, isOpus)
        val rebuiltHeaders = if (isOpus) {
            listOf(newCommentPacket)
        } else {
            listOf(newCommentPacket, headerPackets[1])
        }
        writeRebuiltOgg(oggFile, idPage, rebuiltHeaders, pages, audioPageStartIndex)
        return true
    }

    private fun writeRebuiltOgg(
        oggFile: File,
        idPage: OggPage,
        rebuiltHeaders: List<ByteArray>,
        pages: List<OggPage>,
        audioPageStartIndex: Int
    ) {
        val newHeaderPages = buildHeaderPages(
            serialNumber = idPage.serialNumber,
            startSequence = 1,
            packets = rebuiltHeaders
        )

        val seqOffset = (1 + newHeaderPages.size) - audioPageStartIndex
        val tmpFile = File(oggFile.parentFile, "${oggFile.name}.tagtmp")
        FileOutputStream(tmpFile).use { out ->
            out.write(serializePage(idPage, idPage.pageSequence))
            for (page in newHeaderPages) {
                out.write(serializePage(page, page.pageSequence))
            }
            for (i in audioPageStartIndex until pages.size) {
                val page = pages[i]
                out.write(serializePage(page, page.pageSequence + seqOffset))
            }
            out.flush()
        }

        // POSIX (Android) の renameTo は既存ファイルを原子的に置換するため、先に delete() しない。
        // 先に delete() すると再生切替時に !file.isFile となる競合窓が生じる。
        if (!tmpFile.renameTo(oggFile)) {
            tmpFile.copyTo(oggFile, overwrite = true)
            tmpFile.delete()
        }
    }

    /** コメントパケット終端までの OGG ヘッダーページだけを逐次読み込み、音声本体の読込を省く */
    private fun readHeaderPages(oggFile: File): List<OggPage> {
        val pages = mutableListOf<OggPage>()
        oggFile.inputStream().buffered().use { input ->
            val headerBuf = ByteArray(OGG_HEADER_SIZE)
            var commentPacketDone = false
            while (!commentPacketDone) {
                if (!readExact(input, headerBuf, OGG_HEADER_SIZE)) {
                    break
                }
                if (headerBuf[0] != 'O'.code.toByte() ||
                    headerBuf[1] != 'g'.code.toByte() ||
                    headerBuf[2] != 'g'.code.toByte() ||
                    headerBuf[3] != 'S'.code.toByte()
                ) {
                    break
                }
                val buf = ByteBuffer.wrap(headerBuf).order(ByteOrder.LITTLE_ENDIAN)
                val version = buf.get(4).toInt() and 0xFF
                val headerType = buf.get(5).toInt() and 0xFF
                val granule = buf.getLong(6)
                val serial = buf.getInt(14)
                val sequence = buf.getInt(18)
                val segCount = buf.get(26).toInt() and 0xFF

                val segments = ByteArray(segCount)
                if (!readExact(input, segments, segCount)) {
                    break
                }
                var payloadSize = 0
                for (seg in segments) {
                    payloadSize += seg.toInt() and 0xFF
                }
                val payload = ByteArray(payloadSize)
                if (!readExact(input, payload, payloadSize)) {
                    break
                }
                val page = OggPage(version, headerType, granule, serial, sequence, segments, payload)
                pages.add(page)
                if (pages.size >= 2 && segments.any { (it.toInt() and 0xFF) < MAX_SEGMENT_SIZE }) {
                    commentPacketDone = true
                }
            }
        }
        return pages
    }

    private fun readExact(input: java.io.InputStream, dest: ByteArray, length: Int): Boolean {
        var offset = 0
        while (offset < length) {
            val read = input.read(dest, offset, length - offset)
            if (read <= 0) {
                return false
            }
            offset += read
        }
        return true
    }

    private fun parsePages(raw: ByteArray): List<OggPage> {
        val pages = mutableListOf<OggPage>()
        var offset = 0
        while (offset + OGG_HEADER_SIZE <= raw.size) {
            if (raw[offset] != 'O'.code.toByte() ||
                raw[offset + 1] != 'g'.code.toByte() ||
                raw[offset + 2] != 'g'.code.toByte() ||
                raw[offset + 3] != 'S'.code.toByte()
            ) {
                throw IOException("OGG ページヘッダーが不正です (offset=$offset)。")
            }
            val buf = ByteBuffer.wrap(raw, offset, OGG_HEADER_SIZE)
                .slice()
                .order(ByteOrder.LITTLE_ENDIAN)
            val version = buf.get(4).toInt() and 0xFF
            val headerType = buf.get(5).toInt() and 0xFF
            val granule = buf.getLong(6)
            val serial = buf.getInt(14)
            val sequence = buf.getInt(18)
            val segCount = buf.get(26).toInt() and 0xFF

            val segStart = offset + OGG_HEADER_SIZE
            val segEnd = segStart + segCount
            if (segEnd > raw.size) {
                throw IOException("OGG セグメントテーブルが途中で切れています。")
            }
            val segments = raw.copyOfRange(segStart, segEnd)
            var payloadSize = 0
            for (seg in segments) {
                payloadSize += seg.toInt() and 0xFF
            }
            val payloadEnd = segEnd + payloadSize
            if (payloadEnd > raw.size) {
                throw IOException("OGG ペイロードが途中で切れています。")
            }
            val payload = raw.copyOfRange(segEnd, payloadEnd)
            pages.add(OggPage(version, headerType, granule, serial, sequence, segments, payload))
            offset = payloadEnd
        }
        return pages
    }

    private fun isOpusHeadPage(idPage: OggPage): Boolean {
        return idPage.payload.size >= 8 &&
            String(idPage.payload, 0, 8, Charsets.US_ASCII) == OPUS_HEAD_MAGIC
    }

    // Page 1 以降から Vorbis (Comment+Setup) または Opus (OpusTags) パケットを組み立て、最初の音声ページ位置を返す。
    private fun extractHeaderPackets(pages: List<OggPage>, targetPacketCount: Int = 2): Pair<List<ByteArray>, Int> {
        val packets = mutableListOf<ByteArray>()
        var current = ByteArrayOutputStream()
        var pageIndex = 1

        while (pageIndex < pages.size && packets.size < targetPacketCount) {
            val page = pages[pageIndex]
            var pos = 0
            for (segByte in page.segments) {
                val len = segByte.toInt() and 0xFF
                current.write(page.payload, pos, len)
                pos += len
                if (len < MAX_SEGMENT_SIZE) {
                    packets.add(current.toByteArray())
                    current = ByteArrayOutputStream()
                }
            }
            pageIndex++
        }
        return packets to pageIndex
    }

    private fun rebuildCommentPacket(
        oldPacket: ByteArray,
        isOpus: Boolean,
        title: String,
        artist: String,
        album: String,
        coverMode: CoverUpdateMode,
        coverJpeg: ByteArray?,
        customMeta: OggCustomMeta?
    ): ByteArray {
        val (vendor, existingComments) = parseCommentPacket(oldPacket, isOpus)
        val filtered = mutableListOf<Pair<String, String>>()

        for ((key, value) in existingComments) {
            val upper = key.uppercase()
            if (upper == KEY_TITLE || upper == KEY_ARTIST || upper == KEY_ALBUM) {
                continue
            }
            if (upper == KEY_PICTURE && coverMode != CoverUpdateMode.KEEP) {
                continue
            }
            val stripLoop = customMeta != null && customMeta.hasLoopTags &&
                (upper == KEY_LOOP_ENABLED || upper == KEY_LOOP_START_MS || upper == KEY_LOOP_END_MS)
            val stripTags = customMeta != null && customMeta.hasCustomTags && upper == KEY_TAGS
            val stripIntroSkip = customMeta != null && customMeta.hasLeadingSilenceTag && upper == KEY_INTRO_SKIP_MS
            if (stripLoop || stripTags || stripIntroSkip) {
                continue
            }
            filtered.add(key to value)
        }

        if (title.isNotBlank()) {
            filtered.add(KEY_TITLE to title.trim())
        }
        if (artist.isNotBlank()) {
            filtered.add(KEY_ARTIST to artist.trim())
        }
        if (album.isNotBlank()) {
            filtered.add(KEY_ALBUM to album.trim())
        }
        if (coverMode == CoverUpdateMode.REPLACE && coverJpeg != null && coverJpeg.isNotEmpty()) {
            filtered.add(KEY_PICTURE to encodeFlacPicture(coverJpeg))
        }
        if (customMeta != null && customMeta.hasLoopTags) {
            filtered.add(KEY_LOOP_ENABLED to if (customMeta.loopEnabled) "1" else "0")
            filtered.add(KEY_LOOP_START_MS to customMeta.loopStartMs.toString())
            filtered.add(KEY_LOOP_END_MS to customMeta.loopEndMs.toString())
        }
        if (customMeta != null && customMeta.hasCustomTags) {
            filtered.add(KEY_TAGS to customMeta.tags.joinToString(","))
        }
        if (customMeta != null && customMeta.hasLeadingSilenceTag && customMeta.leadingSilenceMs >= 0L) {
            filtered.add(KEY_INTRO_SKIP_MS to customMeta.leadingSilenceMs.toString())
        }

        return serializeCommentPacket(vendor, filtered, isOpus)
    }

    private fun parseCommentPacket(packet: ByteArray, isOpus: Boolean): Pair<String, List<Pair<String, String>>> {
        val headerSize: Int
        if (isOpus) {
            if (packet.size < 16 || String(packet, 0, 8, Charsets.US_ASCII) != OPUS_TAGS_MAGIC) {
                throw IOException("OpusTags パケットではありません。")
            }
            headerSize = 8
        } else {
            if (packet.size < 15 || packet[0].toInt() != VORBIS_COMMENT_PACKET_TYPE) {
                throw IOException("Vorbis Comment パケットではありません。")
            }
            val sig = String(packet, 1, 6, Charsets.US_ASCII)
            if (sig != VORBIS_SIGNATURE) {
                throw IOException("Vorbis シグネチャが一致しません。")
            }
            headerSize = 7
        }

        val buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        var pos = headerSize
        val vendorLen = buf.getInt(pos)
        pos += 4
        val vendor = String(packet, pos, vendorLen, Charsets.UTF_8)
        pos += vendorLen

        val count = buf.getInt(pos)
        pos += 4
        val comments = mutableListOf<Pair<String, String>>()
        for (i in 0 until count) {
            if (pos + 4 > packet.size) {
                break
            }
            val len = buf.getInt(pos)
            pos += 4
            if (len < 0 || pos + len > packet.size) {
                break
            }
            val entry = String(packet, pos, len, Charsets.UTF_8)
            pos += len
            val eq = entry.indexOf('=')
            if (eq > 0) {
                comments.add(entry.substring(0, eq) to entry.substring(eq + 1))
            }
        }
        return vendor to comments
    }

    private fun serializeCommentPacket(
        vendor: String,
        comments: List<Pair<String, String>>,
        isOpus: Boolean
    ): ByteArray {
        val out = ByteArrayOutputStream()
        if (isOpus) {
            out.write(OPUS_TAGS_MAGIC.toByteArray(Charsets.US_ASCII))
        } else {
            out.write(VORBIS_COMMENT_PACKET_TYPE)
            out.write(VORBIS_SIGNATURE.toByteArray(Charsets.US_ASCII))
        }

        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        writeIntLE(out, vendorBytes.size)
        out.write(vendorBytes)

        writeIntLE(out, comments.size)
        for ((k, v) in comments) {
            val entryBytes = "$k=$v".toByteArray(Charsets.UTF_8)
            writeIntLE(out, entryBytes.size)
            out.write(entryBytes)
        }
        if (!isOpus) {
            // Framing bit (required by Vorbis spec; omitted in OpusTags)
            out.write(0x01)
        }
        return out.toByteArray()
    }

    private fun encodeFlacPicture(jpegBytes: ByteArray): String {
        val (width, height) = readJpegDimensions(jpegBytes)
        val mimeBytes = MIME_JPEG.toByteArray(Charsets.US_ASCII)
        val descBytes = "Front Cover".toByteArray(Charsets.UTF_8)

        val out = ByteArrayOutputStream(32 + mimeBytes.size + descBytes.size + jpegBytes.size)
        writeIntBE(out, FLAC_FRONT_COVER_TYPE)
        writeIntBE(out, mimeBytes.size)
        out.write(mimeBytes)
        writeIntBE(out, descBytes.size)
        out.write(descBytes)
        writeIntBE(out, width)
        writeIntBE(out, height)
        writeIntBE(out, FLAC_COLOR_DEPTH)
        writeIntBE(out, 0)
        writeIntBE(out, jpegBytes.size)
        out.write(jpegBytes)
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }

    // JPEG SOF マーカーから幅・高さを取得する（Android BitmapFactory 非依存）。
    private fun readJpegDimensions(data: ByteArray): Pair<Int, Int> {
        if (data.size < 4 || (data[0].toInt() and 0xFF) != 0xFF || (data[1].toInt() and 0xFF) != 0xD8) {
            return 0 to 0
        }
        var pos = 2
        while (pos + 9 < data.size) {
            if ((data[pos].toInt() and 0xFF) != 0xFF) {
                pos++
                continue
            }
            val marker = data[pos + 1].toInt() and 0xFF
            pos += 2
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || (marker in 0xD0..0xD7)) {
                continue
            }
            if (pos + 2 > data.size) {
                break
            }
            val segLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            val isSof = marker in listOf(0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB)
            if (isSof && pos + 7 < data.size) {
                val height = ((data[pos + 3].toInt() and 0xFF) shl 8) or (data[pos + 4].toInt() and 0xFF)
                val width = ((data[pos + 5].toInt() and 0xFF) shl 8) or (data[pos + 6].toInt() and 0xFF)
                return width to height
            }
            if (segLen < 2) {
                break
            }
            pos += segLen
        }
        return 0 to 0
    }

    private fun buildHeaderPages(
        serialNumber: Int,
        startSequence: Int,
        packets: List<ByteArray>
    ): List<OggPage> {
        val pages = mutableListOf<OggPage>()
        var seq = startSequence
        var segList = ByteArrayOutputStream()
        var payloadBuf = ByteArrayOutputStream()
        var pageStartsContinued = false
        var pageHasCompletedPacket = false

        fun flushPage() {
            if (segList.size() == 0) {
                return
            }
            val granule = if (pageHasCompletedPacket) 0L else -1L
            val flags = if (pageStartsContinued) FLAG_CONTINUATION else 0
            pages.add(
                OggPage(
                    version = 0,
                    headerType = flags,
                    granulePosition = granule,
                    serialNumber = serialNumber,
                    pageSequence = seq++,
                    segments = segList.toByteArray(),
                    payload = payloadBuf.toByteArray()
                )
            )
            segList = ByteArrayOutputStream()
            payloadBuf = ByteArrayOutputStream()
            pageHasCompletedPacket = false
        }

        for ((packetIdx, packet) in packets.withIndex()) {
            var pos = 0
            while (true) {
                val remaining = packet.size - pos
                val chunk = minOf(remaining, MAX_SEGMENT_SIZE)
                if (segList.size() >= MAX_SEGMENTS_PER_PAGE) {
                    flushPage()
                    pageStartsContinued = pos > 0
                }
                segList.write(chunk)
                if (chunk > 0) {
                    payloadBuf.write(packet, pos, chunk)
                    pos += chunk
                }
                if (chunk < MAX_SEGMENT_SIZE) {
                    pageHasCompletedPacket = true
                    break
                }
            }
            val isLastPacket = packetIdx == packets.lastIndex
            if (isLastPacket) {
                flushPage()
            }
        }
        return pages
    }

    private fun serializePage(page: OggPage, sequenceNumber: Int): ByteArray {
        val totalSize = OGG_HEADER_SIZE + page.segments.size + page.payload.size
        val out = ByteArray(totalSize)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        out[0] = OGG_MAGIC[0].code.toByte()
        out[1] = OGG_MAGIC[1].code.toByte()
        out[2] = OGG_MAGIC[2].code.toByte()
        out[3] = OGG_MAGIC[3].code.toByte()
        out[4] = page.version.toByte()
        out[5] = page.headerType.toByte()
        buf.putLong(6, page.granulePosition)
        buf.putInt(14, page.serialNumber)
        buf.putInt(18, sequenceNumber)
        buf.putInt(22, 0)
        out[26] = page.segments.size.toByte()

        System.arraycopy(page.segments, 0, out, OGG_HEADER_SIZE, page.segments.size)
        System.arraycopy(page.payload, 0, out, OGG_HEADER_SIZE + page.segments.size, page.payload.size)

        val crc = computeOggCrc(out)
        buf.putInt(22, crc)
        return out
    }

    private fun computeOggCrc(data: ByteArray): Int {
        var crc = 0
        for (b in data) {
            val idx = ((crc ushr 24) xor (b.toInt() and 0xFF)) and 0xFF
            crc = (crc shl 8) xor crcTable[idx]
        }
        return crc
    }

    private fun buildCrcTable(): IntArray {
        val table = IntArray(256)
        for (i in 0 until 256) {
            var r = i shl 24
            for (j in 0 until 8) {
                r = if ((r and Int.MIN_VALUE) != 0) {
                    (r shl 1) xor CRC_POLY
                } else {
                    r shl 1
                }
            }
            table[i] = r
        }
        return table
    }

    private fun writeIntLE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun writeIntBE(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }
}
