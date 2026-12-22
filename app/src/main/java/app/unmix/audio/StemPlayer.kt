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

    /** 次に書き込むファイル上の位置 */
    @Volatile private var writePos: Long = 0L
    /** 止まっているときの位置 */
    @Volatile private var idlePos: Long = 0L
    @Volatile var isPlaying = false
        private set
    private val clock = PlaybackClock()
    private val ts = android.media.AudioTimestamp()
    /** トラックに書き込んだ総フレーム数（トラック上の位置） */
    @Volatile private var written = 0L

    /**
     * いま耳に届いている位置。スピーカーに送った位置ではなく、Android が教えてくれる「実際に出ている位置」から求める
     * （送ってためている分や Bluetooth の遅れでグラフが先に進まないように）。
     */
    val positionFrames: Long
        get() = if (!isPlaying) idlePos else heardPosition()

    private fun heardPosition(): Long {
        val played = synchronized(ts) {
            if (runCatching { track.getTimestamp(ts) }.getOrDefault(false) && ts.nanoTime > 0) {
                ts.framePosition + (System.nanoTime() - ts.nanoTime) * AudioDecoder.TARGET_RATE / 1_000_000_000L
            } else {
                runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
            }
        }
        val f = clock.fileAt(played.coerceIn(0, written)) ?: return idlePos
        return f.coerceIn(0, minOf(totalFrames, writePos))
    }

    var onEnded: (() -> Unit)? = null

    /** 出力先と遅れ（画面表示用） */
    @Volatile var outputInfo: String? = null
        private set
    private val infoTs = android.media.AudioTimestamp()
    private var lastInfoAt = 0L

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
        if (idlePos >= totalFrames) idlePos = 0
        writePos = idlePos
        // flush 後のトラック上の位置から数え直す
        written = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
        clock.reset()
        clock.mark(written, writePos)
        isPlaying = true
        track.play()
        thread = Thread(::loop, "StemPlayer").also { it.start() }
    }

    fun pause() {
        if (!isPlaying) return
        val heard = heardPosition()   // 聞こえていた位置で止める（送ってためていた分は捨てる）
        isPlaying = false
        thread?.join()
        thread = null
        track.pause()
        track.flush()
        idlePos = heard
    }

    fun seekTo(frame: Long) {
        val f = frame.coerceIn(0, totalFrames)
        idlePos = f
        writePos = f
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
            val pos = writePos
            val n = minOf(CHUNK.toLong(), totalFrames - pos).toInt()
            if (n <= 0) {
                isPlaying = false
                track.stop()
                idlePos = 0
                writePos = 0
                onEnded?.invoke()
                return
            }
            clock.mark(written, pos)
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
            val w = track.write(mix, 0, n * 2, AudioTrack.WRITE_BLOCKING)
            if (w > 0) written += w / 2
            val now = System.currentTimeMillis()
            if (now - lastInfoAt > 500) {
                lastInfoAt = now
                outputInfo = OutputInfo.describe(track, written, infoTs, AudioDecoder.TARGET_RATE)
            }
            // 書き込み中にシークされていたら、そちらを優先する
            if (writePos == pos) writePos = pos + n
        }
    }

    companion object {
        private const val CHUNK = 1024
    }
}
