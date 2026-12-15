package app.unmix.split

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import app.unmix.audio.AudioDecoder
import java.util.concurrent.Executors

/**
 * 元のファイルをそのまま再生する（変換不要なので長いファイルでもすぐ開ける）。
 * mp3 などは標準プレーヤーの飛び先が推測でずれるので、envelope（頭から正確に読んだ波形）と
 * 照らし合わせてずれを測り、補正する。位置はすべて正しい時間（44.1kHz 換算フレーム）で扱う。
 */
class UriPlayer(private val context: Context, private val uri: Uri, private val envelope: () -> Envelope? = { null }) {
    private val mp = MediaPlayer().apply {
        setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        )
        setDataSource(context, uri)
        prepare()
    }
    @Volatile private var seekTarget = -1L
    /** 正しい位置 = プレーヤーの位置 + correction */
    @Volatile private var correction = 0L
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var seekSeq = 0
    @Volatile private var released = false

    var onEnded: (() -> Unit)? = null

    init {
        mp.setOnCompletionListener { onEnded?.invoke() }
        mp.setOnSeekCompleteListener { seekTarget = -1 }
    }

    /** 44.1kHz 換算の長さ */
    val totalFrames: Long = mp.duration.toLong() * SplitCore.RATE / 1000

    val isPlaying: Boolean get() = mp.isPlaying

    val positionFrames: Long
        get() = if (seekTarget >= 0) seekTarget else mp.currentPosition.toLong() * SplitCore.RATE / 1000 + correction

    fun play() = mp.start()
    fun pause() { if (mp.isPlaying) mp.pause() }

    fun seekTo(frames: Long) {
        val f = frames.coerceIn(0, totalFrames)
        seekTarget = f
        rawSeek(f - correction)
        // 飛んだ先のずれを測って、必要なら飛び直す
        val seq = ++seekSeq
        val env = envelope() ?: return
        val claimed = (f - correction).coerceAtLeast(0)
        worker.execute {
            if (seq != seekSeq || released) return@execute
            val snip = AudioDecoder.snippetRms(context, uri, claimed * 1_000_000 / SplitCore.RATE, 3f) ?: return@execute
            val claimedBin = (snip.first / 10_000).toInt()
            val off = SeekAlign.findOffset(snip.second, env, claimedBin) ?: return@execute
            val newCorr = off.toLong() * SplitCore.RATE / Envelope.RMS_HZ
            if (seq != seekSeq || released) return@execute
            if (kotlin.math.abs(newCorr - correction) > SplitCore.RATE / 50) {
                correction = newCorr
                // 再生位置を保ったまま飛び直す（測っている間に進んだ分も考慮）
                val now = if (mp.isPlaying) mp.currentPosition.toLong() * SplitCore.RATE / 1000 - (claimed) else 0L
                val target = (f + maxOf(0L, now)).coerceIn(0, totalFrames)
                seekTarget = target
                rawSeek(target - correction)
            }
        }
    }

    private fun rawSeek(claimedFrames: Long) {
        mp.seekTo(claimedFrames.coerceAtLeast(0) * 1000 / SplitCore.RATE, MediaPlayer.SEEK_CLOSEST)
    }

    fun release() {
        released = true
        worker.shutdownNow()
        mp.release()
    }
}
