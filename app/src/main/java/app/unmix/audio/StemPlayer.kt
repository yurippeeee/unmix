package app.unmix.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 分離後の各パート（WavWriter 形式の16bitステレオWAV）を同期再生する。
 * ファイルから少しずつ読みながらミックスするので、メモリはほぼ使わない。
 */
class StemPlayer(files: List<File>) {
    private val rafs = files.map { RandomAccessFile(it, "r") }
    val totalFrames: Long = rafs.minOf { (it.length() - WavWriter.HEADER_SIZE) / 4 }
    private val muted = BooleanArray(files.size)
    private val gains = FloatArray(files.size) { 1f }

    @Volatile var positionFrames: Long = 0L
        private set
    @Volatile var isPlaying = false
        private set

    var onEnded: (() -> Unit)? = null

    private val track: AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(AudioDecoder.TARGET_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
        )
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(
            maxOf(
                AudioTrack.getMinBufferSize(AudioDecoder.TARGET_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT),
                CHUNK * 8 * 2,
            )
        )
        .build()

    private var thread: Thread? = null

    @Synchronized
    fun setMuted(index: Int, mute: Boolean) {
        muted[index] = mute
    }

    @Synchronized
    fun setGain(index: Int, gain: Float) {
        gains[index] = gain
    }

    fun play() {
        if (isPlaying) return
        if (positionFrames >= totalFrames) positionFrames = 0
        isPlaying = true
        track.play()
        thread = Thread(::loop, "StemPlayer").also { it.start() }
    }

    fun pause() {
        if (!isPlaying) return
        isPlaying = false
        thread?.join()
        thread = null
        track.pause()
        track.flush()
    }

    fun seekTo(frame: Long) {
        positionFrames = frame.coerceIn(0, totalFrames)
    }

    fun release() {
        pause()
        track.release()
        rafs.forEach { it.close() }
    }

    private fun loop() {
        val raw = ByteBuffer.allocate(CHUNK * 4).order(ByteOrder.LITTLE_ENDIAN)
        val mix = FloatArray(CHUNK * 2)
        while (isPlaying) {
            val pos = positionFrames
            val n = minOf(CHUNK.toLong(), totalFrames - pos).toInt()
            if (n <= 0) {
                isPlaying = false
                track.stop()
                positionFrames = 0
                onEnded?.invoke()
                return
            }
            mix.fill(0f, 0, n * 2)
            val mutedNow = synchronized(this) { muted.copyOf() }
            val gainsNow = synchronized(this) { gains.copyOf() }
            for ((s, raf) in rafs.withIndex()) {
                if (mutedNow[s]) continue
                raw.clear()
                raw.limit(n * 4)
                raf.channel.read(raw, WavWriter.HEADER_SIZE + pos * 4)
                raw.flip()
                val sb = raw.asShortBuffer()
                val g = gainsNow[s] / 32768f
                for (i in 0 until minOf(n * 2, sb.remaining())) mix[i] += sb.get(i) * g
            }
            for (i in 0 until n * 2) mix[i] = mix[i].coerceIn(-1f, 1f)
            track.write(mix, 0, n * 2, AudioTrack.WRITE_BLOCKING)
            // 書き込み中にシークされていたら、そちらを優先する
            if (positionFrames == pos) positionFrames = pos + n
        }
    }

    companion object {
        private const val CHUNK = 2048
    }
}
