package app.unmix.split

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri

/** 元のファイルをそのまま再生する（変換不要なので長いファイルでもすぐ開ける） */
class UriPlayer(context: Context, uri: Uri) {
    private val mp = MediaPlayer().apply {
        setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        )
        setDataSource(context, uri)
        prepare()
    }
    private var seekTarget = -1L

    var onEnded: (() -> Unit)? = null

    init {
        mp.setOnCompletionListener { onEnded?.invoke() }
        mp.setOnSeekCompleteListener { seekTarget = -1 }
    }

    /** 44.1kHz 換算の長さ */
    val totalFrames: Long = mp.duration.toLong() * SplitCore.RATE / 1000

    val isPlaying: Boolean get() = mp.isPlaying

    val positionFrames: Long
        get() = if (seekTarget >= 0) seekTarget else mp.currentPosition.toLong() * SplitCore.RATE / 1000

    fun play() = mp.start()
    fun pause() { if (mp.isPlaying) mp.pause() }

    fun seekTo(frames: Long) {
        val f = frames.coerceIn(0, totalFrames)
        seekTarget = f
        mp.seekTo(f * 1000 / SplitCore.RATE, MediaPlayer.SEEK_CLOSEST)
    }

    fun release() = mp.release()
}
