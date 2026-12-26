package app.unmix.split

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.net.Uri
import app.unmix.audio.AudioSource
import app.unmix.audio.PlaybackClock
import app.unmix.audio.PtsTimeline
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * 波形作成・書き出しと完全に同一のサンプル座標系で再生する高精度プレーヤー。
 *
 * MediaPlayer（VBR MP3 等でシークが大きくずれる）を使わず、AudioSource（MP3/WAV/ADTS は
 * 全フレームインデックス、M4A/FLAC/OGG 等は MediaExtractor + PtsTimeline）から直接デコードして
 * AudioTrack で鳴らし、AudioTimestamp + PlaybackClock で「いま耳に届いている位置」を返す。
 */
class UriPlayer(
    private val context: Context,
    private val uri: Uri,
    val source: AudioSource = AudioSource.open(context, uri),
    private val timeline: () -> PtsTimeline? = { null },
) {
    private val outRate = source.sampleRate.coerceIn(4000, 192000)
    private val outChannels = if (source.channels == 1) 1 else 2
    private val channelMask = if (outChannels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO

    private val track: AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(outRate)
                .setChannelMask(channelMask)
                .build()
        )
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(
            maxOf(
                AudioTrack.getMinBufferSize(outRate, channelMask, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096),
                2048 * outChannels * 2,
            )
        )
        .build()

    private val stateLock = Any()
    private val clock = PlaybackClock()
    private val ts = AudioTimestamp()

    @Volatile private var playing = false
    @Volatile private var released = false
    @Volatile private var idleSrcPos = 0L
    @Volatile private var seekingToSrc = -1L
    private val pendingSeekSrc = AtomicLong(-1L)

    @Volatile private var baseHead = 0L
    @Volatile private var written = 0L
    @Volatile private var resumeNano = 0L

    private var thread: Thread? = null

    var onEnded: (() -> Unit)? = null

    /** 44.1kHz 換算の総フレーム数 */
    val totalFrames: Long
        get() = source.totalFrames44

    val isPlaying: Boolean
        get() = playing

    /** 44.1kHz 換算の現在位置（再生中はいま耳に届いている位置） */
    val positionFrames: Long
        get() {
            val max44 = maxOf(0L, totalFrames)
            val pending = pendingSeekSrc.get()
            if (pending >= 0L) return source.toFrames44(pending).coerceIn(0L, max44)
            val seeking = seekingToSrc
            if (seeking >= 0L) return source.toFrames44(seeking).coerceIn(0L, max44)
            val srcPos = if (playing) heardSrcPosition() else idleSrcPos
            return source.toFrames44(srcPos).coerceIn(0L, max44)
        }

    private fun heardSrcPosition(): Long {
        val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(baseHead)
        val played = synchronized(ts) {
            val ok = runCatching { track.getTimestamp(ts) }.getOrDefault(false)
            if (ok && ts.nanoTime > resumeNano) {
                val dtNs = (System.nanoTime() - ts.nanoTime).coerceIn(0L, 500_000_000L)
                val est = ts.framePosition + dtNs * outRate / 1_000_000_000L
                // flush 後に AudioTimestamp がリセットされない機種での乖離を防ぐ安全チェック
                if (abs(est - head) <= outRate * 2L) est else head
            } else {
                head
            }
        }
        val clamped = played.coerceIn(baseHead, maxOf(baseHead, written))
        val pos = clock.fileAt(clamped) ?: return idleSrcPos
        val maxSrc = source.totalSamples
        return if (maxSrc > 0) pos.coerceIn(0L, maxSrc) else pos.coerceAtLeast(0L)
    }

    fun play() {
        synchronized(stateLock) {
            if (released || playing) return
            val maxSrc = source.totalSamples
            if (maxSrc > 0 && idleSrcPos >= maxSrc) idleSrcPos = 0L
            val startSrc = idleSrcPos.coerceAtLeast(0L)
            pendingSeekSrc.set(startSrc)
            seekingToSrc = startSrc
            playing = true
            thread = Thread(::loop, "UriPlayer").also { it.start() }
        }
    }

    fun pause() {
        synchronized(stateLock) {
            if (!playing) return
            val pos = pendingSeekSrc.get().takeIf { it >= 0L }
                ?: seekingToSrc.takeIf { it >= 0L }
                ?: heardSrcPosition()
            idleSrcPos = pos
            playing = false
            pendingSeekSrc.set(-1L)
            seekingToSrc = -1L
            runCatching { track.pause() }
            thread?.join()
            thread = null
            runCatching { track.flush() }
        }
    }

    fun seekTo(frames: Long) {
        val clamped44 = if (totalFrames > 0) frames.coerceIn(0L, totalFrames) else frames.coerceAtLeast(0L)
        val targetSrc = source.fromFrames44(clamped44)
        idleSrcPos = targetSrc
        if (playing) {
            pendingSeekSrc.set(targetSrc)
        }
    }

    fun release() {
        synchronized(stateLock) {
            if (released) return
            released = true
            playing = false
            pendingSeekSrc.set(-1L)
            seekingToSrc = -1L
            runCatching { track.pause() }
            thread?.join()
            thread = null
            runCatching { track.flush() }
            runCatching { track.release() }
        }
    }

    private fun loop() {
        var stream: AudioSource.SampleStream? = null
        try {
            stream = source.openStream(context, timeline)
            val pcm = ShortArray(2048 * maxOf(stream.channels, outChannels))
            var mix = ShortArray(2048 * outChannels)
            var justSeeked = false

            while (playing) {
                val req = pendingSeekSrc.getAndSet(-1L)
                if (req >= 0L) {
                    seekingToSrc = req
                    runCatching { track.pause(); track.flush() }
                    val base = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
                    baseHead = base
                    written = base
                    resumeNano = System.nanoTime()
                    clock.reset()
                    stream.seekTo(req)
                    runCatching { track.play() }
                    justSeeked = true
                }

                val chunk = stream.readNext(pcm)
                if (chunk == null) {
                    // 末尾に到達: AudioTrack のバッファに積んだ最後の音が鳴り終わるまで待つ
                    val drainStart = System.currentTimeMillis()
                    while (playing && pendingSeekSrc.get() < 0L && System.currentTimeMillis() - drainStart < 1500L) {
                        val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(written)
                        if (head >= written) break
                        try { Thread.sleep(15) } catch (_: InterruptedException) { break }
                    }
                    if (!playing) break
                    if (pendingSeekSrc.get() >= 0L) continue
                    idleSrcPos = 0L
                    seekingToSrc = -1L
                    playing = false
                    runCatching { track.pause(); track.flush() }
                    onEnded?.invoke()
                    return
                }

                if (!playing) break
                if (pendingSeekSrc.get() >= 0L) continue

                if (justSeeked) {
                    clock.reset()
                    clock.mark(written, chunk.startSample)
                    seekingToSrc = -1L
                    justSeeked = false
                } else {
                    clock.mark(written, chunk.startSample)
                }

                val srcCh = stream.channels
                val outBuf: ShortArray
                val sampleCount = chunk.frames * outChannels
                if (srcCh == outChannels) {
                    outBuf = pcm
                } else {
                    if (mix.size < sampleCount) mix = ShortArray(sampleCount)
                    if (srcCh == 1 && outChannels == 2) {
                        for (i in 0 until chunk.frames) {
                            val v = pcm[i]
                            mix[i * 2] = v
                            mix[i * 2 + 1] = v
                        }
                    } else {
                        for (i in 0 until chunk.frames) {
                            for (c in 0 until outChannels) {
                                mix[i * outChannels + c] = pcm[i * srcCh + minOf(c, srcCh - 1)]
                            }
                        }
                    }
                    outBuf = mix
                }

                val w = track.write(outBuf, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
                if (w > 0) written += w / outChannels
            }
        } catch (_: Throwable) {
            if (playing) {
                playing = false
                seekingToSrc = -1L
                runCatching { track.pause(); track.flush() }
                onEnded?.invoke()
            }
        } finally {
            runCatching { stream?.close() }
        }
    }
}
