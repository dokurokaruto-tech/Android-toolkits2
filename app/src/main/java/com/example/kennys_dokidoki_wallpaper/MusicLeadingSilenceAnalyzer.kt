package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 音声ファイル先頭の無音時間を解析し、キャッシュおよびバックグラウンド先読みを行うドライバ層。
 *
 *   WAV (PCM 16/8bit) ──▶ 直接チャンク走査 (MediaCodec 不要・<1ms)
 *   OGG / MP3 / M4A 等 ──▶ MediaExtractor + MediaCodec で先頭のみ部分デコード
 *                             └─ 音を検出した瞬間に即終了し、結果をメモリ＆library.json へ保存
 */
internal object MusicLeadingSilenceAnalyzer {

    private const val CODEC_TIMEOUT_US = 8_000L
    private const val MAX_WALL_TIME_MS = 2_500L
    private const val MAX_TRY_AGAIN_STREAK = 120
    private const val DEFAULT_SAMPLE_RATE = 44_100
    private const val DEFAULT_CHANNELS = 2
    private const val WAV_HEADER_MIN_BYTES = 44
    private const val WAV_READ_CHUNK_BYTES = 16 * 1024
    private const val WAV_PCM_FORMAT = 1
    private const val WAV_IEEE_FLOAT_FORMAT = 3
    private const val SCANNER_THREAD_NAME = "MusicSilenceScan"

    private data class CacheKey(
        val path: String,
        val length: Long,
        val lastModified: Long
    )

    private val scanDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, SCANNER_THREAD_NAME).apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }.asCoroutineDispatcher()

    private val scope = CoroutineScope(SupervisorJob() + scanDispatcher)
    private val cache = ConcurrentHashMap<CacheKey, Long>()
    private val inFlight = ConcurrentHashMap<CacheKey, CompletableDeferred<Long>>()

    fun cachedSilenceMs(file: File): Long? {
        if (!file.isFile) {
            return null
        }
        return cache[cacheKey(file)]
    }

    /**
     * ファイル先頭の無音スキップ時間（ms）を同期解析して返す。
     * 解析不能・エラー時は安全に 0ms を返す。
     */
    fun analyzeFile(file: File, durationMs: Long = 0L): Long {
        if (!file.isFile || file.length() <= 0L) {
            return 0L
        }
        val key = cacheKey(file)
        cache[key]?.let { return it }

        val wavResult = runCatching { analyzeWavDirect(file, durationMs) }.getOrNull()
        if (wavResult != null) {
            cache[key] = wavResult
            return wavResult
        }

        val codecResult = runCatching { analyzeViaMediaCodec(file, durationMs) }.getOrDefault(0L)
        cache[key] = codecResult
        return codecResult
    }

    /**
     * 初回再生用の時間制限付き解析。
     * 予算内に完了すれば即スキップ値を返し、超過しても裏で解析を完走させて永続化する。
     */
    suspend fun resolveWithBudget(
        context: Context?,
        track: MusicTrack,
        file: File,
        durationMs: Long,
        budgetMs: Long,
        onLateResolved: (Long) -> Unit = {}
    ): Long? {
        if (track.leadingSilenceMs >= 0L) {
            return track.leadingSilenceMs
        }
        if (!file.isFile || file.length() <= 0L) {
            return 0L
        }
        val key = cacheKey(file)
        cache[key]?.let { cached ->
            persistIfNeeded(context, track, cached)
            return cached
        }

        val deferred = startOrJoinJob(key, file, durationMs)
        val fastResult = withTimeoutOrNull(budgetMs) { deferred.await() }
        if (fastResult != null) {
            persistIfNeeded(context, track, fastResult)
            return fastResult
        }

        scope.launch {
            val lateResult = runCatching { deferred.await() }.getOrDefault(0L)
            persistIfNeeded(context, track, lateResult)
            onLateResolved(lateResult)
        }
        return null
    }

    /** 現在曲の直後に控えるキュー楽曲の無音位置を裏で先読み解析する */
    fun prefetchQueue(context: Context, queue: List<MusicTrack>, currentIndex: Int) {
        val app = context.applicationContext
        val targets = MusicLeadingSilencePolicy.prefetchTargets(queue, currentIndex)
        if (targets.isEmpty()) {
            return
        }
        scope.launch {
            for (track in targets) {
                analyzeAndPersistTrack(app, track)
            }
        }
    }

    /** ライブラリ読込後に未解析の保存済み楽曲をバックグラウンドで順次解析する */
    fun scheduleLibraryScan(context: Context, tracks: List<MusicTrack>) {
        val app = context.applicationContext
        val pending = tracks.filter { !it.isEphemeralStream && it.leadingSilenceMs < 0L }
        if (pending.isEmpty()) {
            return
        }
        scope.launch {
            for (track in pending) {
                analyzeAndPersistTrack(app, track)
            }
        }
    }

    private fun startOrJoinJob(
        key: CacheKey,
        file: File,
        durationMs: Long
    ): CompletableDeferred<Long> {
        inFlight[key]?.let { return it }
        val created = CompletableDeferred<Long>()
        val existing = inFlight.putIfAbsent(key, created)
        if (existing != null) {
            return existing
        }
        scope.launch {
            val result = runCatching { analyzeFile(file, durationMs) }.getOrDefault(0L)
            cache[key] = result
            inFlight.remove(key, created)
            created.complete(result)
        }
        return created
    }

    private fun analyzeAndPersistTrack(app: Context, track: MusicTrack) {
        val file = File(track.localPath)
        if (!file.isFile || file.length() <= 0L) {
            return
        }
        val silenceMs = analyzeFile(file, track.durationMs)
        persistIfNeeded(app, track, silenceMs)
    }

    private fun persistIfNeeded(context: Context?, track: MusicTrack, silenceMs: Long) {
        if (context == null || track.isEphemeralStream) {
            return
        }
        if (track.leadingSilenceMs == silenceMs) {
            return
        }
        MusicLibraryStore.updateLeadingSilence(context, track.id, silenceMs)
    }

    private fun cacheKey(file: File): CacheKey =
        CacheKey(file.absolutePath, file.length(), file.lastModified())

    /**
     * 非圧縮 WAV (RIFF/WAVE) を MediaCodec なしで直接走査する高速パス。
     * WAV 以外のファイルは null を返して MediaCodec パスへ委譲する。
     */
    private fun analyzeWavDirect(file: File, durationMs: Long): Long? {
        if (file.length() < WAV_HEADER_MIN_BYTES) {
            return null
        }
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(12)
            raf.readFully(header)
            if (!matchesAscii(header, 0, "RIFF") || !matchesAscii(header, 8, "WAVE")) {
                return null
            }

            var audioFormat = -1
            var channels = 0
            var sampleRate = 0
            var bitsPerSample = 0
            var dataOffset = -1L
            var dataSize = 0L

            val chunkHeader = ByteArray(8)
            while (raf.filePointer + 8 <= raf.length()) {
                raf.readFully(chunkHeader)
                val size = ByteBuffer.wrap(chunkHeader, 4, 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .int
                    .toLong() and 0xFFFFFFFFL
                val bodyStart = raf.filePointer

                if (matchesAscii(chunkHeader, 0, "fmt ") && size >= 16L) {
                    val fmtBytes = ByteArray(16)
                    raf.readFully(fmtBytes)
                    val bb = ByteBuffer.wrap(fmtBytes).order(ByteOrder.LITTLE_ENDIAN)
                    audioFormat = bb.short.toInt() and 0xFFFF
                    channels = bb.short.toInt() and 0xFFFF
                    sampleRate = bb.int
                    bb.int // byteRate
                    bb.short // blockAlign
                    bitsPerSample = bb.short.toInt() and 0xFFFF
                } else if (matchesAscii(chunkHeader, 0, "data")) {
                    dataOffset = bodyStart
                    dataSize = minOf(size, raf.length() - bodyStart)
                    break
                }

                val paddedSize = size + (size and 1L)
                val nextPos = bodyStart + paddedSize
                if (nextPos > raf.length() || nextPos < bodyStart) {
                    break
                }
                raf.seek(nextPos)
            }

            if (dataOffset < 0L || channels <= 0 || sampleRate <= 0) {
                return null
            }
            val encoding = when {
                audioFormat == WAV_PCM_FORMAT && bitsPerSample == 16 -> PcmEncoding.PCM_16
                audioFormat == WAV_PCM_FORMAT && bitsPerSample == 8 -> PcmEncoding.PCM_8
                audioFormat == WAV_IEEE_FLOAT_FORMAT && bitsPerSample == 32 -> PcmEncoding.PCM_FLOAT
                else -> return null
            }

            val bytesPerSample = bitsPerSample / 8
            val bytesPerFrame = bytesPerSample * channels
            val wavDurationMs = if (durationMs > 0L) {
                durationMs
            } else {
                val totalFrames = dataSize / bytesPerFrame.coerceAtLeast(1)
                (totalFrames * 1000L) / sampleRate
            }

            val scanner = MusicLeadingSilencePolicy.LeadingSilenceScanner(sampleRate, channels)
            raf.seek(dataOffset)
            val buffer = ByteArray(WAV_READ_CHUNK_BYTES)
            var remaining = dataSize
            var totalBytesRead = 0L

            while (remaining > 0L && !scanner.isFinished()) {
                val alignedLimit = (minOf(remaining, buffer.size.toLong()).toInt() / bytesPerFrame) * bytesPerFrame
                if (alignedLimit <= 0) {
                    break
                }
                val read = raf.read(buffer, 0, alignedLimit)
                if (read <= 0) {
                    break
                }
                val ptsMs = ((totalBytesRead / bytesPerFrame) * 1000L) / sampleRate
                scanner.feed(buffer, read, ptsMs, encoding)
                totalBytesRead += read
                remaining -= read
            }
            return scanner.resultMs(wavDurationMs)
        }
    }

    private fun analyzeViaMediaCodec(file: File, fallbackDurationMs: Long): Long {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            val audioIndex = findAudioTrack(extractor)
            if (audioIndex < 0) {
                return 0L
            }
            extractor.selectTrack(audioIndex)
            val inputFormat = extractor.getTrackFormat(audioIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.isBlank()) {
                return 0L
            }

            val formatDurationMs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inputFormat.getLong(MediaFormat.KEY_DURATION) / 1000L
            } else {
                0L
            }
            val effectiveDurationMs = maxOf(fallbackDurationMs, formatDurationMs)

            var sampleRate = readIntOrDefault(inputFormat, MediaFormat.KEY_SAMPLE_RATE, DEFAULT_SAMPLE_RATE)
            var channels = readIntOrDefault(inputFormat, MediaFormat.KEY_CHANNEL_COUNT, DEFAULT_CHANNELS)
            var encoding = readPcmEncoding(inputFormat)
            var scanner = MusicLeadingSilencePolicy.LeadingSilenceScanner(sampleRate, channels)

            val codec = MediaCodec.createDecoderByType(mime)
            decoder = codec
            codec.configure(inputFormat, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var tryAgainStreak = 0
            val deadlineMs = System.currentTimeMillis() + MAX_WALL_TIME_MS
            var reusableBytes = ByteArray(0)

            while (!outputDone && !scanner.isFinished()) {
                if (System.currentTimeMillis() > deadlineMs) {
                    break
                }

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val size = extractor.readSampleData(inBuf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                codec.queueInputBuffer(inIdx, 0, size, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        tryAgainStreak = 0
                        val outFmt = codec.outputFormat
                        val newRate = readIntOrDefault(outFmt, MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                        val newChannels = readIntOrDefault(outFmt, MediaFormat.KEY_CHANNEL_COUNT, channels)
                        encoding = readPcmEncoding(outFmt)
                        if (newRate != sampleRate || newChannels != channels) {
                            sampleRate = newRate
                            channels = newChannels
                            scanner = MusicLeadingSilencePolicy.LeadingSilenceScanner(sampleRate, channels)
                        }
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        tryAgainStreak++
                        if (inputDone && tryAgainStreak >= MAX_TRY_AGAIN_STREAK) {
                            break
                        }
                    }
                    outIdx >= 0 -> {
                        tryAgainStreak = 0
                        if (info.size > 0) {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                if (reusableBytes.size < info.size) {
                                    reusableBytes = ByteArray(info.size)
                                }
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                outBuf.get(reusableBytes, 0, info.size)
                                val ptsMs = (info.presentationTimeUs / 1000L).coerceAtLeast(0L)
                                scanner.feed(reusableBytes, info.size, ptsMs, encoding)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
            return scanner.resultMs(effectiveDurationMs)
        } finally {
            decoder?.let { codec ->
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
            runCatching { extractor.release() }
        }
    }

    private fun findAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) {
                return i
            }
        }
        return -1
    }

    private fun readIntOrDefault(format: MediaFormat, key: String, fallback: Int): Int {
        if (!format.containsKey(key)) {
            return fallback
        }
        return runCatching { format.getInteger(key) }.getOrDefault(fallback)
    }

    private fun readPcmEncoding(format: MediaFormat): PcmEncoding {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return PcmEncoding.PCM_16
        }
        if (!format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            return PcmEncoding.PCM_16
        }
        return when (runCatching { format.getInteger(MediaFormat.KEY_PCM_ENCODING) }.getOrNull()) {
            AudioFormat.ENCODING_PCM_8BIT -> PcmEncoding.PCM_8
            AudioFormat.ENCODING_PCM_FLOAT -> PcmEncoding.PCM_FLOAT
            else -> PcmEncoding.PCM_16
        }
    }

    private fun matchesAscii(bytes: ByteArray, offset: Int, text: String): Boolean {
        if (offset + text.length > bytes.size) {
            return false
        }
        for (i in text.indices) {
            if (bytes[offset + i].toInt() != text[i].code) {
                return false
            }
        }
        return true
    }
}
