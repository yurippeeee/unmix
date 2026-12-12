package app.unmix.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import app.unmix.audio.WavWriter
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * 元動画の映像はそのまま（再エンコードなし）、音声だけ加工済みの WAV に差し替えて MP4 を作る。
 * 音声は AAC にエンコードする。音の長さ・位置は元の音声と同じなので口パクはずれない。
 */
object VideoExport {
    private const val AUDIO_RATE = 44100
    private const val BIT_RATE = 192_000

    /** 元動画の音声トラックの開始時刻（µs）。加工後の音声もここから始める */
    fun audioStartUs(video: File): Long {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(video.absolutePath)
            val t = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: return 0
            ex.selectTrack(t)
            return maxOf(0L, ex.sampleTime)
        } finally {
            ex.release()
        }
    }

    fun hasVideoTrack(video: File): Boolean {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(video.absolutePath)
            (0 until ex.trackCount).any { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
        } catch (e: Exception) {
            false
        } finally {
            ex.release()
        }
    }

    fun export(video: File, wav: File, audioStartUs: Long, out: File, onProgress: (Float) -> Unit) {
        val ex = MediaExtractor()
        ex.setDataSource(video.absolutePath)
        val vTrack = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
        val vFormat = ex.getTrackFormat(vTrack)
        ex.selectTrack(vTrack)
        val durationUs = if (vFormat.containsKey(MediaFormat.KEY_DURATION)) vFormat.getLong(MediaFormat.KEY_DURATION) else 0L

        val encFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()

        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        if (vFormat.containsKey(MediaFormat.KEY_ROTATION)) muxer.setOrientationHint(vFormat.getInteger(MediaFormat.KEY_ROTATION))

        val raf = RandomAccessFile(wav, "r")
        val totalFrames = (raf.length() - WavWriter.HEADER_SIZE) / 4
        var readFrames = 0L
        var inputDone = false
        var muxStarted = false
        var vMux = -1
        var aMux = -1
        val info = MediaCodec.BufferInfo()
        val pending = ArrayList<Pair<ByteBuffer, MediaCodec.BufferInfo>>() // マクサー開始前の音声

        val maxIn = if (vFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) vFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
        val vBuf = ByteBuffer.allocate(maxOf(maxIn, 4 shl 20))
        val vInfo = MediaCodec.BufferInfo()
        var videoDone = false
        var lastAudioPts = 0L

        fun writeVideoUpTo(ptsUs: Long) {
            while (!videoDone) {
                val t = ex.sampleTime
                if (t < 0) { videoDone = true; return }
                if (t > ptsUs) return
                vBuf.clear()
                val size = ex.readSampleData(vBuf, 0)
                if (size < 0) { videoDone = true; return }
                vInfo.set(0, size, t, if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(vMux, vBuf, vInfo)
                ex.advance()
                if (durationUs > 0) onProgress((t.toFloat() / durationUs).coerceIn(0f, 1f))
            }
        }

        try {
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val idx = enc.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val buf = enc.getInputBuffer(idx)!!
                        val frames = minOf((buf.capacity() / 4).toLong(), totalFrames - readFrames).toInt()
                        val pts = audioStartUs + readFrames * 1_000_000 / AUDIO_RATE
                        if (frames <= 0) {
                            enc.queueInputBuffer(idx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            buf.clear()
                            buf.limit(frames * 4)
                            raf.channel.read(buf, WavWriter.HEADER_SIZE + readFrames * 4)
                            enc.queueInputBuffer(idx, 0, frames * 4, pts, 0)
                            readFrames += frames
                        }
                    }
                }
                val o = enc.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        vMux = muxer.addTrack(vFormat)
                        aMux = muxer.addTrack(enc.outputFormat)
                        muxer.start()
                        muxStarted = true
                        for ((b, i) in pending) muxer.writeSampleData(aMux, b, i)
                        pending.clear()
                    }
                    o >= 0 -> {
                        val b = enc.getOutputBuffer(o)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0) {
                            b.position(info.offset); b.limit(info.offset + info.size)
                            // AAC のタイムスタンプは単調増加にする
                            if (info.presentationTimeUs < lastAudioPts) info.presentationTimeUs = lastAudioPts
                            lastAudioPts = info.presentationTimeUs
                            if (muxStarted) {
                                writeVideoUpTo(info.presentationTimeUs)
                                muxer.writeSampleData(aMux, b, info)
                            } else {
                                val copy = ByteBuffer.allocate(info.size).put(b).also { it.flip() }
                                val ci = MediaCodec.BufferInfo().also { it.set(0, info.size, info.presentationTimeUs, info.flags) }
                                pending += copy to ci
                            }
                        }
                        enc.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            if (!muxStarted) error("音声のエンコードに失敗しました")
            writeVideoUpTo(Long.MAX_VALUE)
            onProgress(1f)
        } finally {
            raf.close()
            runCatching { enc.stop() }
            enc.release()
            runCatching { if (muxStarted) muxer.stop() }
            muxer.release()
            ex.release()
        }
    }
}
