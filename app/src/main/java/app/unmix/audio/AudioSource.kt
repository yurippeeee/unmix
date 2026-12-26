package app.unmix.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 波形作成・再生シーク・書き出しの 3 つが共有する統一音声ソース。
 * WAV / MP3 / ADTS は自前フレームインデックスで 0 サンプル誤差のシークを行い、
 * M4A / FLAC / OGG / 動画などは MediaExtractor + PtsTimeline で同じサンプル座標系に揃える。
 */
sealed class AudioSource(
    val uri: Uri,
    val sampleRate: Int,
    val channels: Int,
    @Volatile var totalSamples: Long,
    val isExactLength: Boolean,
    val kind: String,
) {
    /** 44.1kHz 換算の総フレーム数 */
    val totalFrames44: Long
        get() = if (sampleRate > 0) totalSamples * AudioDecoder.TARGET_RATE / sampleRate else 0L

    /** ソースのサンプル位置 → 44.1kHz 換算位置 */
    fun toFrames44(srcSample: Long): Long =
        if (sampleRate > 0) srcSample * AudioDecoder.TARGET_RATE / sampleRate else 0L

    /** 44.1kHz 換算位置 → ソースのサンプル位置 */
    fun fromFrames44(frames44: Long): Long =
        if (sampleRate > 0) frames44 * sampleRate / AudioDecoder.TARGET_RATE else 0L

    /**
     * 先頭から末尾まで全デコードして PCM を渡す（波形作成・書き出し共通）。
     * @return 実際に出力された総サンプル数（ソースの sampleRate 基準）
     */
    abstract fun decodeAll(
        context: Context,
        isCancelled: () -> Boolean,
        onProgress: (Float) -> Unit,
        timeline: PtsTimeline? = null,
        onPcm: (ShortArray, Int, Int, Int) -> Unit,
    ): Long

    /** 再生用のシーク可能デコードストリームを開く */
    abstract fun openStream(context: Context, timelineProvider: () -> PtsTimeline?): SampleStream

    data class Chunk(val startSample: Long, val frames: Int)

    interface SampleStream : Closeable {
        val sampleRate: Int
        val channels: Int
        fun seekTo(targetSample: Long)
        /** outPcm にインターリーブ 16bit PCM を書き込み、開始サンプル位置とフレーム数を返す（EOF なら null） */
        fun readNext(outPcm: ShortArray): Chunk?
    }

    companion object {
        fun open(context: Context, uri: Uri): AudioSource {
            // 1. シーク可能な FileChannel が取れるなら WAV / MP3 / ADTS を直接インデックス化
            openSeekable(context, uri)?.use { fd ->
                val rb = FileChannelRandomBytes(fd.channel, fd.size)
                WavParser.parse(rb)?.let { info ->
                    return WavSource(uri, info)
                }
                Mp3Scanner.scan(rb)?.let { idx ->
                    val probe = probeIndexed(fd, Mp3PacketIndex(idx))
                    if (probe != null) return IndexedSource(uri, Mp3PacketIndex(idx), probe, "MP3")
                }
                AdtsScanner.scan(rb)?.let { idx ->
                    val probe = probeIndexed(fd, AdtsPacketIndex(idx))
                    if (probe != null) return IndexedSource(uri, AdtsPacketIndex(idx), probe, "ADTS")
                }
            }
            // 2. それ以外（M4A / MP4 / FLAC / OGG / Opus / WebM / 動画など）は MediaExtractor
            return openExtractorSource(context, uri)
        }

        private class SeekableFd(
            val pfd: ParcelFileDescriptor,
            val fis: FileInputStream,
            val size: Long,
        ) : Closeable {
            val channel = fis.channel
            override fun close() {
                runCatching { fis.close() }
                runCatching { pfd.close() }
            }
        }

        private fun openSeekable(context: Context, uri: Uri): SeekableFd? {
            val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return null
            val fis = FileInputStream(pfd.fileDescriptor)
            val size = runCatching { fis.channel.size() }.getOrDefault(-1L)
            if (size <= 0L) {
                runCatching { fis.close() }
                runCatching { pfd.close() }
                return null
            }
            return SeekableFd(pfd, fis, size)
        }

        private fun openExtractorSource(context: Context, uri: Uri): ExtractorSource {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(context, uri, null)
                val track = (0 until ex.trackCount).firstOrNull {
                    ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: error("音声トラックが見つかりません")
                ex.selectTrack(track)
                val fmt = ex.getTrackFormat(track)
                var sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
                // HE-AAC (SBR) 等はデコード開始時に出力の sampleRate / channels が変わるため、先頭だけプローブして確定させる
                val mime = fmt.getString(MediaFormat.KEY_MIME)
                if (mime != null) {
                    val codec = runCatching { MediaCodec.createDecoderByType(mime) }.getOrNull()
                    if (codec != null) {
                        try {
                            codec.configure(fmt, null, null, 0)
                            codec.start()
                            val info = MediaCodec.BufferInfo()
                            var fed = 0
                            val deadline = System.currentTimeMillis() + 800L
                            while (System.currentTimeMillis() < deadline) {
                                if (fed < 8) {
                                    val inIdx = codec.dequeueInputBuffer(5_000)
                                    if (inIdx >= 0) {
                                        val buf = codec.getInputBuffer(inIdx)!!
                                        val size = ex.readSampleData(buf, 0)
                                        if (size < 0) {
                                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                            fed = 8
                                        } else {
                                            codec.queueInputBuffer(inIdx, 0, size, ex.sampleTime, 0)
                                            ex.advance()
                                            fed++
                                        }
                                    }
                                }
                                val outIdx = codec.dequeueOutputBuffer(info, 5_000)
                                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                    val f = codec.outputFormat
                                    sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                    ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                    break
                                } else if (outIdx >= 0) {
                                    codec.releaseOutputBuffer(outIdx, false)
                                    break
                                }
                            }
                        } catch (_: Exception) {
                        } finally {
                            runCatching { codec.stop() }
                            runCatching { codec.release() }
                        }
                    }
                }
                val estSamples = if (durUs > 0) (durUs.toDouble() * sr / 1_000_000.0).roundToLong() else 0L
                return ExtractorSource(uri, sr, ch, estSamples)
            } finally {
                ex.release()
            }
        }

        // ---- パケットインデックス共通 ----

        internal interface PacketIndex {
            val mime: String
            val nominalSampleRate: Int
            val nominalChannels: Int
            val frameCount: Int
            val totalNominalSamples: Long
            fun configureFormat(fmt: MediaFormat)
            fun frameOffset(idx: Int): Long
            fun frameSize(idx: Int): Int
            fun startSample(idx: Int): Long
            fun frameAtSample(sample: Long): Int
        }

        private class Mp3PacketIndex(private val idx: Mp3Index) : PacketIndex {
            override val mime: String = MediaFormat.MIMETYPE_AUDIO_MPEG
            override val nominalSampleRate: Int get() = idx.sampleRate
            override val nominalChannels: Int get() = idx.channels
            override val frameCount: Int get() = idx.frameCount
            override val totalNominalSamples: Long get() = idx.totalSamples
            override fun configureFormat(fmt: MediaFormat) {
                fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            override fun frameOffset(idx: Int): Long = this.idx.frameOffset(idx)
            override fun frameSize(idx: Int): Int = this.idx.frameSize(idx)
            override fun startSample(idx: Int): Long = this.idx.startSample(idx)
            override fun frameAtSample(sample: Long): Int = this.idx.frameAtSample(sample)
        }

        private class AdtsPacketIndex(private val idx: AdtsIndex) : PacketIndex {
            override val mime: String = MediaFormat.MIMETYPE_AUDIO_AAC
            override val nominalSampleRate: Int get() = idx.sampleRate
            override val nominalChannels: Int get() = idx.channels
            override val frameCount: Int get() = idx.frameCount
            override val totalNominalSamples: Long get() = idx.totalSamples
            override fun configureFormat(fmt: MediaFormat) {
                fmt.setInteger(MediaFormat.KEY_IS_ADTS, 1)
                fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(idx.csd0()))
            }
            override fun frameOffset(idx: Int): Long = this.idx.frameOffset(idx)
            override fun frameSize(idx: Int): Int = this.idx.frameSize(idx)
            override fun startSample(idx: Int): Long = this.idx.startSample(idx)
            override fun frameAtSample(sample: Long): Int = this.idx.frameAtSample(sample)
        }

        internal data class ProbeResult(
            val outSampleRate: Int,
            val outChannels: Int,
            val decoderOffsetSamples: Long,
        )

        /**
         * 先頭の数フレーム（約 0.2 秒分）だけを MediaCodec に通して、
         * 実際の出力 sampleRate・channels とデコーダ遅延オフセットを実測する（1〜3ms で完了）。
         */
        private fun probeIndexed(fd: SeekableFd, index: PacketIndex): ProbeResult? {
            val codec = runCatching { MediaCodec.createDecoderByType(index.mime) }.getOrNull() ?: return null
            val fmt = MediaFormat.createAudioFormat(index.mime, index.nominalSampleRate, index.nominalChannels)
            index.configureFormat(fmt)
            try {
                codec.configure(fmt, null, null, 0)
                codec.start()
                val rb = FileChannelRandomBytes(fd.channel, fd.size)
                var sr = index.nominalSampleRate
                var ch = index.nominalChannels
                var pcmFloat = false
                val info = MediaCodec.BufferInfo()
                val maxFramesToFeed = minOf(index.frameCount, 12)
                var fed = 0
                var inputDone = false
                var accOut = 0L
                var outCount = 0
                var measuredOffset = 0L
                var hasOffset = false
                val pktBuf = ByteArray(8192)
                val deadline = System.currentTimeMillis() + 1500L

                while (System.currentTimeMillis() < deadline) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(5_000)
                        if (inIdx >= 0) {
                            if (fed >= maxFramesToFeed) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val fSize = index.frameSize(fed)
                                val fOff = index.frameOffset(fed)
                                val ptsUs = index.startSample(fed) * 1_000_000L / index.nominalSampleRate
                                val buf = codec.getInputBuffer(inIdx)!!
                                buf.clear()
                                val need = minOf(fSize, buf.capacity())
                                val tmp = if (need <= pktBuf.size) pktBuf else ByteArray(need)
                                val read = rb.readAt(fOff, tmp, 0, need)
                                buf.put(tmp, 0, read)
                                codec.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                                fed++
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 5_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = codec.outputFormat
                            sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            pcmFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        }
                        outIdx >= 0 -> {
                            if (info.size > 0) {
                                val frames = info.size / ((if (pcmFloat) 4 else 2) * ch)
                                outCount++
                                // 3 番目以降の定常出力バッファで (累積出力位置 - PTS換算位置) を実測
                                if (outCount >= 3 && !hasOffset) {
                                    val expected = (info.presentationTimeUs.toDouble() * sr / 1_000_000.0).roundToLong()
                                    val diff = accOut - expected
                                    if (abs(diff) <= 16384L) {
                                        measuredOffset = diff
                                        hasOffset = true
                                    }
                                }
                                accOut += frames
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (hasOffset || (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                    }
                }
                if (outCount == 0) return null
                return ProbeResult(sr, ch, measuredOffset)
            } catch (_: Exception) {
                return null
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
        }

        // ---- 1. WAV バックエンド ----

        private class WavSource(uri: Uri, private val info: WavInfo) : AudioSource(
            uri = uri,
            sampleRate = info.sampleRate,
            channels = info.channels,
            totalSamples = info.totalFrames,
            isExactLength = true,
            kind = "WAV",
        ) {
            override fun decodeAll(
                context: Context,
                isCancelled: () -> Boolean,
                onProgress: (Float) -> Unit,
                timeline: PtsTimeline?,
                onPcm: (ShortArray, Int, Int, Int) -> Unit,
            ): Long {
                val fd = openSeekable(context, uri) ?: error("ファイルを開けませんでした")
                fd.use {
                    val rb = FileChannelRandomBytes(it.channel, it.size)
                    val blockFrames = 4096
                    val pcm = ShortArray(blockFrames * info.channels)
                    val scratch = ByteArray(blockFrames * info.blockAlign)
                    var pos = 0L
                    var lastReport = -1
                    while (pos < info.totalFrames) {
                        if (isCancelled()) throw InterruptedException("cancelled")
                        val n = info.readPcm16(rb, pos, blockFrames, pcm, scratch)
                        if (n <= 0) break
                        onPcm(pcm, n, info.channels, info.sampleRate)
                        pos += n
                        if (info.totalFrames > 0) {
                            val p = (pos * 1000 / info.totalFrames).toInt()
                            if (p != lastReport) { lastReport = p; onProgress((p / 1000f).coerceIn(0f, 1f)) }
                        }
                    }
                    onProgress(1f)
                    return pos
                }
            }

            override fun openStream(context: Context, timelineProvider: () -> PtsTimeline?): SampleStream {
                val fd = openSeekable(context, uri) ?: error("ファイルを開けませんでした")
                return object : SampleStream {
                    private val rb = FileChannelRandomBytes(fd.channel, fd.size)
                    private val scratch = ByteArray(2048 * info.blockAlign)
                    private var pos = 0L
                    override val sampleRate: Int = info.sampleRate
                    override val channels: Int = info.channels

                    override fun seekTo(targetSample: Long) {
                        pos = targetSample.coerceIn(0L, info.totalFrames)
                    }

                    override fun readNext(outPcm: ShortArray): Chunk? {
                        if (pos >= info.totalFrames) return null
                        val maxFrames = minOf(1024, outPcm.size / info.channels)
                        val start = pos
                        val n = info.readPcm16(rb, start, maxFrames, outPcm, scratch)
                        if (n <= 0) return null
                        pos += n
                        return Chunk(start, n)
                    }

                    override fun close() = fd.close()
                }
            }
        }

        // ---- 2. MP3 / ADTS インデックス付きバックエンド ----

        private class IndexedSource(
            uri: Uri,
            private val index: PacketIndex,
            private val probe: ProbeResult,
            kind: String,
        ) : AudioSource(
            uri = uri,
            sampleRate = probe.outSampleRate,
            channels = probe.outChannels,
            totalSamples = (index.totalNominalSamples * probe.outSampleRate / index.nominalSampleRate + probe.decoderOffsetSamples)
                .coerceAtLeast(0L),
            isExactLength = true,
            kind = kind,
        ) {
            override fun decodeAll(
                context: Context,
                isCancelled: () -> Boolean,
                onProgress: (Float) -> Unit,
                timeline: PtsTimeline?,
                onPcm: (ShortArray, Int, Int, Int) -> Unit,
            ): Long {
                val fd = openSeekable(context, uri) ?: error("ファイルを開けませんでした")
                val codec = MediaCodec.createDecoderByType(index.mime)
                val fmt = MediaFormat.createAudioFormat(index.mime, index.nominalSampleRate, index.nominalChannels)
                index.configureFormat(fmt)
                codec.configure(fmt, null, null, 0)
                codec.start()

                var sr = probe.outSampleRate
                var ch = probe.outChannels
                var pcmFloat = false
                val info = MediaCodec.BufferInfo()
                var shorts = ShortArray(16384)
                var floats = FloatArray(16384)
                var pktBuf = ByteArray(8192)
                var frameIdx = 0
                var inputDone = false
                var outputDone = false
                var totalOut = 0L
                var lastReport = -1
                val rb = FileChannelRandomBytes(fd.channel, fd.size)

                try {
                    while (!outputDone) {
                        if (isCancelled()) throw InterruptedException("cancelled")
                        if (!inputDone) {
                            val inIdx = codec.dequeueInputBuffer(5_000)
                            if (inIdx >= 0) {
                                if (frameIdx >= index.frameCount) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    val fSize = index.frameSize(frameIdx)
                                    val fOff = index.frameOffset(frameIdx)
                                    val ptsUs = index.startSample(frameIdx) * 1_000_000L / index.nominalSampleRate
                                    val buf = codec.getInputBuffer(inIdx)!!
                                    buf.clear()
                                    val need = minOf(fSize, buf.capacity())
                                    if (pktBuf.size < need) pktBuf = ByteArray(need)
                                    val read = rb.readAt(fOff, pktBuf, 0, need)
                                    buf.put(pktBuf, 0, read)
                                    codec.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                                    frameIdx++
                                }
                            }
                        }
                        val outIdx = codec.dequeueOutputBuffer(info, 5_000)
                        when {
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val f = codec.outputFormat
                                sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                pcmFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                    f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                            }
                            outIdx >= 0 -> {
                                if (info.size > 0) {
                                    val samples = decodeOutputToShorts(codec.getOutputBuffer(outIdx)!!, info, pcmFloat, shorts, floats).also {
                                        if (it.shorts !== shorts) shorts = it.shorts
                                        if (it.floats !== floats) floats = it.floats
                                    }.samples
                                    val frames = samples / ch
                                    timeline?.record(info.presentationTimeUs, totalOut)
                                    onPcm(shorts, frames, ch, sr)
                                    totalOut += frames
                                    if (index.frameCount > 0) {
                                        val p = (frameIdx * 1000L / index.frameCount).toInt()
                                        if (p != lastReport) { lastReport = p; onProgress((p / 1000f).coerceIn(0f, 1f)) }
                                    }
                                }
                                codec.releaseOutputBuffer(outIdx, false)
                                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                            }
                        }
                    }
                    totalSamples = totalOut
                    onProgress(1f)
                    return totalOut
                } finally {
                    runCatching { codec.stop() }
                    runCatching { codec.release() }
                    fd.close()
                }
            }

            override fun openStream(context: Context, timelineProvider: () -> PtsTimeline?): SampleStream {
                val fd = openSeekable(context, uri) ?: error("ファイルを開けませんでした")
                val codec = MediaCodec.createDecoderByType(index.mime)
                val fmt = MediaFormat.createAudioFormat(index.mime, index.nominalSampleRate, index.nominalChannels)
                index.configureFormat(fmt)
                codec.configure(fmt, null, null, 0)
                codec.start()

                return object : SampleStream {
                    private val rb = FileChannelRandomBytes(fd.channel, fd.size)
                    override var sampleRate: Int = probe.outSampleRate
                        private set
                    override var channels: Int = probe.outChannels
                        private set
                    private var pcmFloat = false
                    private val info = MediaCodec.BufferInfo()
                    private var pktBuf = ByteArray(8192)
                    private var tmpShorts = ShortArray(16384)
                    private var tmpFloats = FloatArray(16384)

                    // 余剰バッファ（1 回の出力が大きいときに分割して返す）
                    private var leftover = ShortArray(0)
                    private var leftoverStart = 0
                    private var leftoverFrames = 0
                    private var leftoverSamplePos = 0L

                    private var nextFrame = 0
                    private var inputDone = false
                    private var outputDone = false
                    private var targetOutSample = 0L
                    private var warmStartOutSample = 0L
                    private var warmFromZero = true
                    private var warmBufs = 0
                    private var warmAccSamples = 0L
                    private var locked = true
                    private var curOutSample = 0L

                    override fun seekTo(targetSample: Long) {
                        val clamped = targetSample.coerceIn(0L, totalSamples)
                        val nominalTarget = ((clamped - probe.decoderOffsetSamples) * index.nominalSampleRate / sampleRate)
                            .coerceAtLeast(0L)
                        val kTarget = index.frameAtSample(nominalTarget)
                        val kWarm = maxOf(0, kTarget - 10)
                        codec.flush()
                        leftoverFrames = 0
                        nextFrame = kWarm
                        inputDone = false
                        outputDone = false
                        targetOutSample = clamped
                        warmFromZero = (kWarm == 0)
                        warmStartOutSample = (index.startSample(kWarm) * sampleRate / index.nominalSampleRate + probe.decoderOffsetSamples)
                            .coerceAtLeast(0L)
                        warmBufs = 0
                        warmAccSamples = 0L
                        locked = warmFromZero
                        curOutSample = 0L
                    }

                    override fun readNext(outPcm: ShortArray): Chunk? {
                        if (leftoverFrames > 0) return drainLeftover(outPcm)
                        while (!outputDone) {
                            if (!inputDone) {
                                val inIdx = codec.dequeueInputBuffer(5_000)
                                if (inIdx >= 0) {
                                    if (nextFrame >= index.frameCount) {
                                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                        inputDone = true
                                    } else {
                                        val fSize = index.frameSize(nextFrame)
                                        val fOff = index.frameOffset(nextFrame)
                                        val ptsUs = index.startSample(nextFrame) * 1_000_000L / index.nominalSampleRate
                                        val buf = codec.getInputBuffer(inIdx)!!
                                        buf.clear()
                                        val need = minOf(fSize, buf.capacity())
                                        if (pktBuf.size < need) pktBuf = ByteArray(need)
                                        val read = rb.readAt(fOff, pktBuf, 0, need)
                                        buf.put(pktBuf, 0, read)
                                        codec.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                                        nextFrame++
                                    }
                                }
                            }
                            val outIdx = codec.dequeueOutputBuffer(info, 5_000)
                            when {
                                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                    val f = codec.outputFormat
                                    sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                    pcmFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                                }
                                outIdx >= 0 -> {
                                    var chunk: Chunk? = null
                                    if (info.size > 0) {
                                        val res = decodeOutputToShorts(codec.getOutputBuffer(outIdx)!!, info, pcmFloat, tmpShorts, tmpFloats)
                                        tmpShorts = res.shorts
                                        tmpFloats = res.floats
                                        val frames = res.samples / channels
                                        if (!locked) {
                                            warmBufs++
                                            val est = (info.presentationTimeUs.toDouble() * sampleRate / 1_000_000.0).roundToLong() + probe.decoderOffsetSamples
                                            val plausible = est in (warmStartOutSample - sampleRate)..(targetOutSample + sampleRate)
                                            if ((warmBufs >= 3 && plausible) || (warmBufs >= 1 && est >= targetOutSample && plausible)) {
                                                curOutSample = est
                                                locked = true
                                            } else if (warmBufs >= 10) {
                                                curOutSample = warmStartOutSample + warmAccSamples
                                                locked = true
                                            }
                                            warmAccSamples += frames
                                        }
                                        if (locked) {
                                            val bufStart = curOutSample
                                            curOutSample += frames
                                            if (bufStart + frames > targetOutSample) {
                                                val skip = if (bufStart < targetOutSample) (targetOutSample - bufStart).toInt() else 0
                                                val avail = frames - skip
                                                chunk = emit(tmpShorts, skip, avail, bufStart + skip, outPcm)
                                            }
                                        }
                                    }
                                    codec.releaseOutputBuffer(outIdx, false)
                                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                                    if (chunk != null) return chunk
                                }
                            }
                        }
                        return null
                    }

                    private fun emit(src: ShortArray, skipFrames: Int, availFrames: Int, startSample: Long, outPcm: ShortArray): Chunk {
                        val maxFrames = outPcm.size / channels
                        val take = minOf(availFrames, maxFrames)
                        System.arraycopy(src, skipFrames * channels, outPcm, 0, take * channels)
                        val rem = availFrames - take
                        if (rem > 0) {
                            if (leftover.size < rem * channels) leftover = ShortArray(rem * channels)
                            System.arraycopy(src, (skipFrames + take) * channels, leftover, 0, rem * channels)
                            leftoverStart = 0
                            leftoverFrames = rem
                            leftoverSamplePos = startSample + take
                        }
                        return Chunk(startSample, take)
                    }

                    private fun drainLeftover(outPcm: ShortArray): Chunk {
                        val take = minOf(leftoverFrames, outPcm.size / channels)
                        System.arraycopy(leftover, leftoverStart * channels, outPcm, 0, take * channels)
                        val pos = leftoverSamplePos
                        leftoverStart += take
                        leftoverFrames -= take
                        leftoverSamplePos += take
                        return Chunk(pos, take)
                    }

                    override fun close() {
                        runCatching { codec.stop() }
                        runCatching { codec.release() }
                        fd.close()
                    }
                }
            }
        }

        // ---- 3. MediaExtractor バックエンド（M4A / MP4 / FLAC / OGG / Opus / 動画など） ----

        private class ExtractorSource(
            uri: Uri,
            sampleRate: Int,
            channels: Int,
            estSamples: Long,
        ) : AudioSource(
            uri = uri,
            sampleRate = sampleRate,
            channels = channels,
            totalSamples = estSamples,
            isExactLength = false,
            kind = "EXTRACTOR",
        ) {
            override fun decodeAll(
                context: Context,
                isCancelled: () -> Boolean,
                onProgress: (Float) -> Unit,
                timeline: PtsTimeline?,
                onPcm: (ShortArray, Int, Int, Int) -> Unit,
            ): Long {
                val extractor = MediaExtractor()
                extractor.setDataSource(context, uri, null)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: run {
                    extractor.release()
                    error("音声トラックが見つかりません")
                }
                extractor.selectTrack(track)
                val inFormat = extractor.getTrackFormat(track)
                val mime = inFormat.getString(MediaFormat.KEY_MIME)!!
                val durationUs = if (inFormat.containsKey(MediaFormat.KEY_DURATION)) inFormat.getLong(MediaFormat.KEY_DURATION) else 0L

                val codec = MediaCodec.createDecoderByType(mime)
                codec.configure(inFormat, null, null, 0)
                codec.start()

                var sr = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                var ch = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                var pcmFloat = false
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                var shorts = ShortArray(16384)
                var floats = FloatArray(16384)
                var totalOut = 0L
                var lastReport = -1

                try {
                    while (!outputDone) {
                        if (isCancelled()) throw InterruptedException("cancelled")
                        if (!inputDone) {
                            val inIdx = codec.dequeueInputBuffer(5_000)
                            if (inIdx >= 0) {
                                val buf = codec.getInputBuffer(inIdx)!!
                                val size = extractor.readSampleData(buf, 0)
                                if (size < 0) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                    extractor.advance()
                                }
                            }
                        }
                        val outIdx = codec.dequeueOutputBuffer(info, 5_000)
                        when {
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val f = codec.outputFormat
                                sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                pcmFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                    f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                            }
                            outIdx >= 0 -> {
                                if (info.size > 0) {
                                    val res = decodeOutputToShorts(codec.getOutputBuffer(outIdx)!!, info, pcmFloat, shorts, floats)
                                    shorts = res.shorts
                                    floats = res.floats
                                    val frames = res.samples / ch
                                    timeline?.record(info.presentationTimeUs, totalOut)
                                    onPcm(shorts, frames, ch, sr)
                                    totalOut += frames
                                    if (durationUs > 0) {
                                        val p = (info.presentationTimeUs * 1000 / durationUs).toInt()
                                        if (p != lastReport) { lastReport = p; onProgress((p / 1000f).coerceIn(0f, 1f)) }
                                    }
                                }
                                codec.releaseOutputBuffer(outIdx, false)
                                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                            }
                        }
                    }
                    totalSamples = totalOut
                    onProgress(1f)
                    return totalOut
                } finally {
                    runCatching { codec.stop() }
                    runCatching { codec.release() }
                    extractor.release()
                }
            }

            override fun openStream(context: Context, timelineProvider: () -> PtsTimeline?): SampleStream {
                val extractor = MediaExtractor()
                extractor.setDataSource(context, uri, null)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: run {
                    extractor.release()
                    error("音声トラックが見つかりません")
                }
                extractor.selectTrack(track)
                val inFormat = extractor.getTrackFormat(track)
                val codec = MediaCodec.createDecoderByType(inFormat.getString(MediaFormat.KEY_MIME)!!)
                codec.configure(inFormat, null, null, 0)
                codec.start()

                return object : SampleStream {
                    override var sampleRate: Int = this@ExtractorSource.sampleRate
                        private set
                    override var channels: Int = this@ExtractorSource.channels
                        private set
                    private var pcmFloat = false
                    private val info = MediaCodec.BufferInfo()
                    private var tmpShorts = ShortArray(16384)
                    private var tmpFloats = FloatArray(16384)

                    private var leftover = ShortArray(0)
                    private var leftoverStart = 0
                    private var leftoverFrames = 0
                    private var leftoverSamplePos = 0L

                    private var inputDone = false
                    private var outputDone = false
                    private var targetOutSample = 0L
                    private var locked = true
                    private var curOutSample = 0L
                    private var skippedSamples = 0L

                    override fun seekTo(targetSample: Long) {
                        val clamped = targetSample.coerceAtLeast(0L)
                        val tl = timelineProvider()
                        val targetPtsUs = tl?.ptsUsForSample(clamped, sampleRate)
                            ?: (clamped.toDouble() * 1_000_000.0 / sampleRate).roundToLong()
                        // AAC / Opus / Vorbis 等のプリロール分（200ms）手前に飛んで、目標サンプルまで読み飛ばす
                        val seekUs = if (clamped <= 0L) 0L else maxOf(0L, targetPtsUs - 200_000L)
                        extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        codec.flush()
                        leftoverFrames = 0
                        inputDone = false
                        outputDone = false
                        targetOutSample = clamped
                        locked = (clamped <= 0L)
                        curOutSample = 0L
                        skippedSamples = 0L
                    }

                    override fun readNext(outPcm: ShortArray): Chunk? {
                        if (leftoverFrames > 0) return drainLeftover(outPcm)
                        val tl = timelineProvider()
                        val maxSkipSamples = sampleRate * 30L
                        while (!outputDone) {
                            if (!inputDone) {
                                val inIdx = codec.dequeueInputBuffer(5_000)
                                if (inIdx >= 0) {
                                    val buf = codec.getInputBuffer(inIdx)!!
                                    val size = extractor.readSampleData(buf, 0)
                                    if (size < 0) {
                                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                        inputDone = true
                                    } else {
                                        codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                        extractor.advance()
                                    }
                                }
                            }
                            val outIdx = codec.dequeueOutputBuffer(info, 5_000)
                            when {
                                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                    val f = codec.outputFormat
                                    sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                    pcmFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                                }
                                outIdx >= 0 -> {
                                    var chunk: Chunk? = null
                                    if (info.size > 0) {
                                        val res = decodeOutputToShorts(codec.getOutputBuffer(outIdx)!!, info, pcmFloat, tmpShorts, tmpFloats)
                                        tmpShorts = res.shorts
                                        tmpFloats = res.floats
                                        val frames = res.samples / channels
                                        if (!locked) {
                                            val est = tl?.sampleForPtsUs(info.presentationTimeUs, sampleRate)
                                                ?: (info.presentationTimeUs.toDouble() * sampleRate / 1_000_000.0).roundToLong().coerceAtLeast(0L)
                                            if (est + frames <= targetOutSample && skippedSamples < maxSkipSamples) {
                                                skippedSamples += frames
                                            } else {
                                                locked = true
                                                curOutSample = est + frames
                                                val skip = if (est < targetOutSample) (targetOutSample - est).coerceAtMost(frames.toLong()).toInt() else 0
                                                val avail = frames - skip
                                                if (avail > 0) chunk = emit(tmpShorts, skip, avail, est + skip, outPcm)
                                            }
                                        } else {
                                            val pos = curOutSample
                                            curOutSample += frames
                                            chunk = emit(tmpShorts, 0, frames, pos, outPcm)
                                        }
                                    }
                                    codec.releaseOutputBuffer(outIdx, false)
                                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                                    if (chunk != null) return chunk
                                }
                            }
                        }
                        return null
                    }

                    private fun emit(src: ShortArray, skipFrames: Int, availFrames: Int, startSample: Long, outPcm: ShortArray): Chunk {
                        val maxFrames = outPcm.size / channels
                        val take = minOf(availFrames, maxFrames)
                        System.arraycopy(src, skipFrames * channels, outPcm, 0, take * channels)
                        val rem = availFrames - take
                        if (rem > 0) {
                            if (leftover.size < rem * channels) leftover = ShortArray(rem * channels)
                            System.arraycopy(src, (skipFrames + take) * channels, leftover, 0, rem * channels)
                            leftoverStart = 0
                            leftoverFrames = rem
                            leftoverSamplePos = startSample + take
                        }
                        return Chunk(startSample, take)
                    }

                    private fun drainLeftover(outPcm: ShortArray): Chunk {
                        val take = minOf(leftoverFrames, outPcm.size / channels)
                        System.arraycopy(leftover, leftoverStart * channels, outPcm, 0, take * channels)
                        val pos = leftoverSamplePos
                        leftoverStart += take
                        leftoverFrames -= take
                        leftoverSamplePos += take
                        return Chunk(pos, take)
                    }

                    override fun close() {
                        runCatching { codec.stop() }
                        runCatching { codec.release() }
                        extractor.release()
                    }
                }
            }
        }

        private class DecodedShorts(val shorts: ShortArray, val floats: FloatArray, val samples: Int)

        private fun decodeOutputToShorts(
            buf: ByteBuffer,
            info: MediaCodec.BufferInfo,
            pcmFloat: Boolean,
            curShorts: ShortArray,
            curFloats: FloatArray,
        ): DecodedShorts {
            buf.position(info.offset)
            buf.limit(info.offset + info.size)
            val ordered = buf.slice().order(ByteOrder.nativeOrder())
            val samples = info.size / (if (pcmFloat) 4 else 2)
            val shorts = if (curShorts.size < samples) ShortArray(samples) else curShorts
            var floats = curFloats
            if (pcmFloat) {
                if (floats.size < samples) floats = FloatArray(samples)
                ordered.asFloatBuffer().get(floats, 0, samples)
                for (i in 0 until samples) shorts[i] = (floats[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            } else {
                ordered.asShortBuffer().get(shorts, 0, samples)
            }
            return DecodedShorts(shorts, floats, samples)
        }
    }
}
