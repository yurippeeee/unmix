package app.unmix.split

import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * 分割の計算部分（Android 依存なし）。
 * 入力は WavWriter 形式（44バイトヘッダ・16bitステレオ・44.1kHz）の WAV。
 */
object SplitCore {
    const val RATE = 44100
    const val HEADER = 44

    /** 区切り位置（フレーム）から区間 [start, end) の一覧を作る */
    fun segments(markers: List<Long>, total: Long): List<LongRange> {
        val cuts = (listOf(0L) + markers.filter { it in 1 until total }.distinct().sorted() + total)
        return cuts.zipWithNext { a, b -> a until b }.filter { !it.isEmpty() }
    }

    /** WAV ヘッダ（16bit ステレオ） */
    fun wavHeader(frames: Long, rate: Int = RATE): ByteArray {
        val data = frames * 4
        return ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt((36 + data).toInt()); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(2)
            putInt(rate); putInt(rate * 4); putShort(4); putShort(16)
            put("data".toByteArray()); putInt(data.toInt())
        }.array()
    }

    /**
     * src の区間 [start, end) を WAV として out に書く。
     * @param fadeFrames 両端のフェード（つなぎ目のプツッという音を防ぐ）
     */
    fun writeSegment(src: RandomAccessFile, start: Long, end: Long, out: OutputStream, fadeFrames: Int) {
        val frames = end - start
        out.write(wavHeader(frames))
        val n = 1 shl 15
        val bb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0L
        val fade = minOf(fadeFrames.toLong(), frames / 2)
        while (pos < frames) {
            val c = minOf(n.toLong(), frames - pos).toInt()
            bb.clear(); bb.limit(c * 4)
            src.channel.read(bb, HEADER + (start + pos) * 4)
            bb.flip()
            if (fade > 0 && (pos < fade || pos + c > frames - fade)) {
                val sb = bb.asShortBuffer()
                for (i in 0 until c) {
                    val f = pos + i
                    val g = when {
                        f < fade -> f.toFloat() / fade
                        f >= frames - fade -> (frames - 1 - f).toFloat() / fade
                        else -> 1f
                    }
                    if (g < 1f) {
                        sb.put(2 * i, (sb.get(2 * i) * g).toInt().toShort())
                        sb.put(2 * i + 1, (sb.get(2 * i + 1) * g).toInt().toShort())
                    }
                }
            }
            out.write(bb.array(), 0, c * 4)
            pos += c
        }
    }

    /** 全体の波形（bins 個に分けた各区間の最大振幅 0〜1） */
    fun overview(src: RandomAccessFile, total: Long, bins: Int): FloatArray {
        val out = FloatArray(bins)
        if (total <= 0) return out
        val n = 1 shl 15
        val bb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0L
        while (pos < total) {
            val c = minOf(n.toLong(), total - pos).toInt()
            bb.clear(); bb.limit(c * 4)
            src.channel.read(bb, HEADER + pos * 4)
            bb.flip()
            val sb = bb.asShortBuffer()
            for (i in 0 until c) {
                val b = ((pos + i) * bins / total).toInt()
                val v = maxOf(kotlin.math.abs(sb.get(2 * i).toInt()), kotlin.math.abs(sb.get(2 * i + 1).toInt())) / 32768f
                if (v > out[b]) out[b] = v
            }
            pos += c
        }
        return out
    }

    /** [from, to) の波形（bins 個の最大振幅）。範囲外は 0 */
    fun window(src: RandomAccessFile, total: Long, from: Long, to: Long, bins: Int): FloatArray {
        val out = FloatArray(bins)
        val a = from.coerceIn(0, total)
        val b = to.coerceIn(0, total)
        if (b <= a) return out
        val bb = ByteBuffer.allocate(((b - a) * 4).toInt()).order(ByteOrder.LITTLE_ENDIAN)
        src.channel.read(bb, HEADER + a * 4)
        bb.flip()
        val sb = bb.asShortBuffer()
        val span = (to - from).toDouble()
        for (i in 0 until (b - a).toInt()) {
            val k = (((a + i - from) / span) * bins).toInt().coerceIn(0, bins - 1)
            val v = maxOf(kotlin.math.abs(sb.get(2 * i).toInt()), kotlin.math.abs(sb.get(2 * i + 1).toInt())) / 32768f
            if (v > out[k]) out[k] = v
        }
        return out
    }

    /** around の前後 radius フレームで、10ms ごとの音量が一番小さい位置（その中心）を返す */
    fun quietestNear(src: RandomAccessFile, total: Long, around: Long, radius: Long): Long {
        val a = (around - radius).coerceIn(0, total)
        val b = (around + radius).coerceIn(0, total)
        if (b - a < 441) return around
        val bb = ByteBuffer.allocate(((b - a) * 4).toInt()).order(ByteOrder.LITTLE_ENDIAN)
        src.channel.read(bb, HEADER + a * 4)
        bb.flip()
        val sb = bb.asShortBuffer()
        val win = 441
        var best = around
        var bestE = Double.MAX_VALUE
        var i = 0
        while (i + win <= (b - a).toInt()) {
            var e = 0.0
            for (k in i until i + win) {
                val l = sb.get(2 * k).toDouble(); val r = sb.get(2 * k + 1).toDouble()
                e += l * l + r * r
            }
            // 同じくらい静かなら元の位置に近いほうを選ぶ
            val dist = kotlin.math.abs(a + i + win / 2 - around).toDouble() / radius
            val score = sqrt(e / win) * (1 + 0.2 * dist)
            if (score < bestE) { bestE = score; best = a + i + win / 2 }
            i += win / 2
        }
        return best
    }
}
