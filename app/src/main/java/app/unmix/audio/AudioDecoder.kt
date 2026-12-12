package app.unmix.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.nio.ByteOrder

/**
 * 端末内の音声ファイル（mp3/wav/m4a など）をデコードし、
 * 44.1kHz・ステレオ・float32 のインターリーブ生データとしてファイルに書き出す。
 * 曲全体をメモリに載せないよう、ストリーミングで処理する。
 */
object AudioDecoder {
    const val TARGET_RATE = 44100

    /** 音声ファイルを 44.1kHz・16bitステレオの WAV（WavWriter 形式）にする */
    fun decodeToWav(context: Context, uri: Uri, wav: File, onProgress: (Float) -> Unit) {
        val raw = File(context.cacheDir, "decode_${System.nanoTime()}.f32")
        try {
            decodeToRawFile(context, uri, raw, { false }, onProgress)
            RawStereoReader(raw).use { reader ->
                WavWriter(wav).use { w ->
                    val n = 1 shl 16
                    val l = FloatArray(n)
                    val r = FloatArray(n)
                    var pos = 0L
                    while (pos < reader.frames) {
                        reader.read(pos, l, r)
                        w.write(l, r, minOf(n.toLong(), reader.frames - pos).toInt())
                        pos += n
                    }
                }
            }
        } finally {
            raw.delete()
        }
    }

    /** @return 書き出したフレーム数 */
    fun decodeToRawFile(
        context: Context,
        uri: Uri,
        out: File,
        isCancelled: () -> Boolean,
        onProgress: (Float) -> Unit,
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

        var sampleRate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var pcmFloat = false
        var resampler = StereoResampler(sampleRate, TARGET_RATE)

        val writer = RawStereoWriter(out)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var left = FloatArray(4096)
        var right = FloatArray(4096)

        try {
            while (!outputDone) {
                if (isCancelled()) throw InterruptedException("cancelled")
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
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

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        pcmFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        resampler = StereoResampler(sampleRate, TARGET_RATE)
                    }
                    outIdx >= 0 -> {
                        if (info.size > 0) {
                            val buf = codec.getOutputBuffer(outIdx)!!
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val ordered = buf.slice().order(ByteOrder.nativeOrder())
                            val bytesPerSample = if (pcmFloat) 4 else 2
                            val frames = info.size / (bytesPerSample * channels)
                            if (left.size < frames) {
                                left = FloatArray(frames)
                                right = FloatArray(frames)
                            }
                            if (pcmFloat) {
                                val fb = ordered.asFloatBuffer()
                                for (i in 0 until frames) {
                                    left[i] = fb.get(i * channels)
                                    right[i] = if (channels > 1) fb.get(i * channels + 1) else left[i]
                                }
                            } else {
                                val sb = ordered.asShortBuffer()
                                for (i in 0 until frames) {
                                    left[i] = sb.get(i * channels) / 32768f
                                    right[i] = if (channels > 1) sb.get(i * channels + 1) / 32768f else left[i]
                                }
                            }
                            resampler.process(left, right, frames, writer::write)
                            if (durationUs > 0) {
                                onProgress((info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
        } finally {
            writer.close()
            codec.stop()
            codec.release()
            extractor.release()
        }
        onProgress(1f)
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

    fun process(l: FloatArray, r: FloatArray, n: Int, emit: (Float, Float) -> Unit) {
        if (n <= 0) return
        if (passthrough) {
            for (i in 0 until n) emit(l[i], r[i])
            return
        }
        if (first) {
            prevL = l[0]; prevR = r[0]; first = false
        }
        while (pos < n - 1) {
            val i = kotlin.math.floor(pos).toInt()
            val frac = (pos - i).toFloat()
            val aL = if (i < 0) prevL else l[i]
            val aR = if (i < 0) prevR else r[i]
            val bL = l[i + 1]
            val bR = r[i + 1]
            emit(aL + (bL - aL) * frac, aR + (bR - aR) * frac)
            pos += step
        }
        pos -= n
        prevL = l[n - 1]; prevR = r[n - 1]
    }
}
