package app.unmix.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.nio.ByteOrder
import kotlin.math.floor

/**
 * 端末内の音声ファイル（mp3/wav/m4a/動画の音声など）をデコードする。
 * 曲全体をメモリに載せず、まとめて（ブロック単位で）流しながら処理するので、長いファイルでも速い。
 */
object AudioDecoder {
    const val TARGET_RATE = 44100

    class Info(val sampleRate: Int, val channels: Int, val durationUs: Long)

    /**
     * デコードした PCM をブロックごとに渡す。
     * @param onPcm (インターリーブの16bit, フレーム数, チャンネル数, サンプリング周波数)
     */
    fun decodePcm(
        context: Context,
        uri: Uri,
        isCancelled: () -> Boolean,
        onProgress: (Float) -> Unit,
        onPcm: (ShortArray, Int, Int, Int) -> Unit,
    ): Info {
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

        var sampleRate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var pcmFloat = false
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var shorts = ShortArray(16384)
        var floats = FloatArray(16384)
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
                        sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        pcmFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    outIdx >= 0 -> {
                        if (info.size > 0) {
                            val buf = codec.getOutputBuffer(outIdx)!!
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val ordered = buf.slice().order(ByteOrder.nativeOrder())
                            val samples = info.size / (if (pcmFloat) 4 else 2)
                            if (shorts.size < samples) shorts = ShortArray(samples)
                            if (pcmFloat) {
                                if (floats.size < samples) floats = FloatArray(samples)
                                ordered.asFloatBuffer().get(floats, 0, samples)
                                for (i in 0 until samples) shorts[i] = (floats[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                            } else {
                                ordered.asShortBuffer().get(shorts, 0, samples)
                            }
                            onPcm(shorts, samples / channels, channels, sampleRate)
                            if (durationUs > 0) {
                                val p = (info.presentationTimeUs * 1000 / durationUs).toInt()
                                if (p != lastReport) { lastReport = p; onProgress((p / 1000f).coerceIn(0f, 1f)) }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
        } finally {
            codec.stop()
            codec.release()
            extractor.release()
        }
        onProgress(1f)
        return Info(sampleRate, channels, durationUs)
    }

    /**
     * startUs に飛んで seconds 秒だけデコードし、10ms ごとの音量（Envelope と同じ計算）を返す。
     * @return (デコーダーが言う開始時刻 µs, 音量) 。読めなければ null
     */
    fun snippetRms(context: Context, uri: Uri, startUs: Long, seconds: Float): Pair<Long, FloatArray>? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, uri, null)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(fmt, null, null, 0)
            codec.start()
            var sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var isFloat = false
            val info = MediaCodec.BufferInfo()
            var firstPts = -1L
            val bins = ArrayList<Float>()
            var sum = 0.0; var cnt = 0; var pos = 0L; var bin = 0L
            var inputDone = false
            val deadline = System.currentTimeMillis() + 3000
            try {
                while (System.currentTimeMillis() < deadline) {
                    if (!inputDone) {
                        val i = codec.dequeueInputBuffer(5_000)
                        if (i >= 0) {
                            val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                            if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                            else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 5_000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = codec.outputFormat
                        sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    } else if (o >= 0) {
                        if (info.size > 0) {
                            if (firstPts < 0) firstPts = info.presentationTimeUs
                            val b = codec.getOutputBuffer(o)!!
                            b.position(info.offset); b.limit(info.offset + info.size)
                            val bb = b.slice().order(ByteOrder.nativeOrder())
                            val frames = info.size / ((if (isFloat) 4 else 2) * ch)
                            for (k in 0 until frames) {
                                var a = 0f
                                for (c in 0 until minOf(ch, 2)) {
                                    val v = if (isFloat) kotlin.math.abs(bb.getFloat((k * ch + c) * 4))
                                    else kotlin.math.abs(bb.getShort((k * ch + c) * 2).toInt()) / 32768f
                                    if (v > a) a = v
                                }
                                val nb = pos * 100 / sr
                                if (nb != bin) { bins += if (cnt > 0) kotlin.math.sqrt(sum / cnt).toFloat() else 0f; sum = 0.0; cnt = 0; bin = nb }
                                sum += (a * a).toDouble(); cnt++; pos++
                            }
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || pos >= sr * seconds) break
                    }
                }
            } finally {
                codec.stop(); codec.release()
            }
            return if (firstPts < 0) null else firstPts to bins.toFloatArray()
        } catch (e: Exception) {
            return null
        } finally {
            ex.release()
        }
    }

    /** 44.1kHz ステレオの float ブロックにして渡す（リサンプル込み） */
    private fun decodeStereo44(
        context: Context, uri: Uri, isCancelled: () -> Boolean, onProgress: (Float) -> Unit,
        sink: (FloatArray, FloatArray, Int) -> Unit,
    ) {
        var resampler: StereoResampler? = null
        var rate = -1
        var l = FloatArray(8192); var r = FloatArray(8192)
        var ol = FloatArray(8192); var or = FloatArray(8192)
        decodePcm(context, uri, isCancelled, onProgress) { pcm, frames, ch, sr ->
            if (sr != rate) { rate = sr; resampler = StereoResampler(sr, TARGET_RATE) }
            if (l.size < frames) { l = FloatArray(frames); r = FloatArray(frames) }
            for (i in 0 until frames) {
                l[i] = pcm[i * ch] / 32768f
                r[i] = if (ch > 1) pcm[i * ch + 1] / 32768f else l[i]
            }
            val need = (frames.toLong() * TARGET_RATE / sr + 4).toInt()
            if (ol.size < need) { ol = FloatArray(need); or = FloatArray(need) }
            val n = resampler!!.processBulk(l, r, frames, ol, or)
            sink(ol, or, n)
        }
    }

    /** 音声ファイルを 44.1kHz・16bitステレオの WAV（WavWriter 形式）にする */
    fun decodeToWav(context: Context, uri: Uri, wav: File, onProgress: (Float) -> Unit) {
        WavWriter(wav).use { w ->
            decodeStereo44(context, uri, { false }, onProgress) { l, r, n -> w.write(l, r, n) }
        }
    }

    /** 44.1kHz・ステレオ・float32 のインターリーブ生データとしてファイルに書き出す。@return フレーム数 */
    fun decodeToRawFile(
        context: Context,
        uri: Uri,
        out: File,
        isCancelled: () -> Boolean,
        onProgress: (Float) -> Unit,
    ): Long {
        val writer = RawStereoWriter(out)
        try {
            decodeStereo44(context, uri, isCancelled, onProgress) { l, r, n -> writer.write(l, r, n) }
        } finally {
            writer.close()
        }
        return writer.frames
    }
}

/** 線形補間によるストリーミング・ステレオリサンプラ。 */
class StereoResampler(inRate: Int, outRate: Int) {
    private val passthrough = inRate == outRate
    private val step = inRate.toDouble() / outRate
    // 現在ブロック先頭を0とした入力位置。-1 は前ブロック最後のサンプル。
    private var pos = -1.0
    private var prevL = 0f
    private var prevR = 0f
    private var first = true

    /** @return 出力したフレーム数（outL/outR は n * outRate / inRate + 4 以上の長さが必要） */
    fun processBulk(l: FloatArray, r: FloatArray, n: Int, outL: FloatArray, outR: FloatArray): Int {
        if (n <= 0) return 0
        if (passthrough) {
            System.arraycopy(l, 0, outL, 0, n)
            System.arraycopy(r, 0, outR, 0, n)
            return n
        }
        if (first) {
            prevL = l[0]; prevR = r[0]; first = false
        }
        var k = 0
        while (pos < n - 1) {
            val i = floor(pos).toInt()
            val frac = (pos - i).toFloat()
            val aL = if (i < 0) prevL else l[i]
            val aR = if (i < 0) prevR else r[i]
            outL[k] = aL + (l[i + 1] - aL) * frac
            outR[k] = aR + (r[i + 1] - aR) * frac
            k++
            pos += step
        }
        pos -= n
        prevL = l[n - 1]; prevR = r[n - 1]
        return k
    }
}
