package app.unmix.tune

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import app.unmix.audio.WavWriter
import java.io.File

/**
 * マイク入力を読み取り、リアルタイムに音程を通知する。out を渡すと WAV に録音もする。
 * onFrame(hz, rms) は録音スレッドから 10ms ごとに呼ばれる。
 */
class LiveRecorder(private val out: File?, private val onFrame: (Float, Float) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile var frames = 0L
        private set

    /** RECORD_AUDIO の許可を得てから呼ぶこと */
    @SuppressLint("MissingPermission")
    fun start() {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 8192) * 2,
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            error("マイクを開けませんでした")
        }
        running = true
        rec.startRecording()
        thread = Thread({
            val writer = out?.let { WavWriter(it) }
            val live = PitchDetector.Live()
            val buf = ShortArray(1024)
            val f = FloatArray(1024)
            try {
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    for (i in 0 until n) {
                        f[i] = buf[i] / 32768f
                        live.push(f[i], onFrame)
                    }
                    writer?.write(f, f, n)
                    frames += n
                }
            } finally {
                rec.stop()
                rec.release()
                writer?.close()
            }
        }, "LiveRecorder").also { it.start() }
    }

    /** 停止して、録音したフレーム数を返す */
    fun stop(): Long {
        running = false
        thread?.join()
        thread = null
        return frames
    }
}
