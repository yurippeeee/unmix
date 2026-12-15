package app.unmix.split

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * 分割の計算部分（Android 依存なし）。
 * 位置はすべて「44.1kHz 換算のフレーム」で扱う（元のサンプリング周波数に関係なく共通の目盛り）。
 */
object SplitCore {
    const val RATE = 44100

    /** 区切り位置から区間 [start, end) の一覧を作る */
    fun segments(markers: List<Long>, total: Long): List<LongRange> {
        val cuts = (listOf(0L) + markers.filter { it in 1 until total }.distinct().sorted() + total)
        return cuts.zipWithNext { a, b -> a until b }.filter { !it.isEmpty() }
    }

    /** WAV ヘッダ（16bit） */
    fun wavHeader(frames: Long, rate: Int, channels: Int): ByteArray {
        val data = frames * 2 * channels
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt((36 + data).toInt()); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(channels.toShort())
            putInt(rate); putInt(rate * 2 * channels); putShort((2 * channels).toShort()); putShort(16)
            put("data".toByteArray()); putInt(data.toInt())
        }.array()
    }
}

/**
 * 波形の概略（5ms ごとの最大振幅と 10ms ごとの音量）。デコードしながら少しずつ作れる。
 * 2時間でも数MB なのでメモリに置ける。
 */
class Envelope {
    private var peaks = FloatArray(1 shl 16)
    private var rms = FloatArray(1 shl 15)
    @Volatile var peakCount = 0
        private set
    private var rmsCount = 0

    // 作成中の状態
    private var srcPos = 0L
    private var curPeak = 0f
    private var curSum = 0.0
    private var curN = 0
    private var peakBin = 0L
    private var rmsBin = 0L

    /** 44.1kHz 換算で、ここまで波形ができている位置 */
    val readyFrames: Long get() = peakCount.toLong() * SplitCore.RATE / PEAK_HZ

    fun push(pcm: ShortArray, frames: Int, channels: Int, sampleRate: Int) {
        for (i in 0 until frames) {
            var v = 0
            for (c in 0 until minOf(channels, 2)) v = maxOf(v, kotlin.math.abs(pcm[i * channels + c].toInt()))
            val a = v / 32768f
            val pb = srcPos * PEAK_HZ / sampleRate
            if (pb != peakBin) { addPeak(curPeak); curPeak = 0f; peakBin = pb }
            if (a > curPeak) curPeak = a
            val rb = srcPos * RMS_HZ / sampleRate
            if (rb != rmsBin) { addRms(if (curN > 0) sqrt(curSum / curN).toFloat() else 0f); curSum = 0.0; curN = 0; rmsBin = rb }
            curSum += (a * a).toDouble(); curN++
            srcPos++
        }
    }

    fun finish() {
        addPeak(curPeak)
        addRms(if (curN > 0) sqrt(curSum / curN).toFloat() else 0f)
    }

    private fun addPeak(v: Float) {
        if (peakCount == peaks.size) peaks = peaks.copyOf(peaks.size * 2)
        peaks[peakCount] = v
        peakCount++
    }

    private fun addRms(v: Float) {
        if (rmsCount == rms.size) rms = rms.copyOf(rms.size * 2)
        rms[rmsCount++] = v
    }

    /** 全体 total フレームを bins 個に分けた波形（未作成の部分は 0） */
    fun overview(total: Long, bins: Int): FloatArray = window(0, total, bins)

    /** [from, to) を bins 個に分けた波形 */
    fun window(from: Long, to: Long, bins: Int): FloatArray {
        val out = FloatArray(bins)
        if (to <= from) return out
        val n = peakCount
        for (b in 0 until bins) {
            val a = ((from + (to - from) * b / bins) * PEAK_HZ / SplitCore.RATE)
            val e = maxOf(a + 1, (from + (to - from) * (b + 1) / bins) * PEAK_HZ / SplitCore.RATE)
            var m = 0f
            var k = maxOf(0L, a)
            while (k < e && k < n) { if (peaks[k.toInt()] > m) m = peaks[k.toInt()]; k++ }
            out[b] = m
        }
        return out
    }

    /** 10ms ごとの音量（作成済みの数と値） */
    val rmsReady: Int get() = rmsCount
    fun rmsAt(i: Int): Float = rms[i]

    /** around の前後 radius フレームで一番音が小さい位置（10ms 単位）。波形未作成なら around のまま */
    fun quietestNear(around: Long, radius: Long): Long {
        val a = maxOf(0L, (around - radius) * RMS_HZ / SplitCore.RATE)
        val b = minOf(rmsCount.toLong(), (around + radius) * RMS_HZ / SplitCore.RATE + 1)
        if (b <= a) return around
        var best = around
        var bestScore = Float.MAX_VALUE
        for (k in a until b) {
            val center = (k * SplitCore.RATE / RMS_HZ) + SplitCore.RATE / RMS_HZ / 2
            val dist = kotlin.math.abs(center - around).toFloat() / radius
            val score = rms[k.toInt()] * (1 + 0.2f * dist)
            if (score < bestScore) { bestScore = score; best = center }
        }
        return best
    }

    fun save(f: File) = DataOutputStream(f.outputStream().buffered()).use { o ->
        o.writeInt(peakCount); for (i in 0 until peakCount) o.writeFloat(peaks[i])
        o.writeInt(rmsCount); for (i in 0 until rmsCount) o.writeFloat(rms[i])
    }

    companion object {
        const val PEAK_HZ = 200
        const val RMS_HZ = 100

        fun load(f: File): Envelope = Envelope().apply {
            DataInputStream(f.inputStream().buffered()).use { i ->
                val p = i.readInt(); peaks = FloatArray(maxOf(p, 1)) { if (it < p) i.readFloat() else 0f }; peakCount = p
                val r = i.readInt(); rms = FloatArray(maxOf(r, 1)) { if (it < r) i.readFloat() else 0f }; rmsCount = r
            }
        }
    }
}

/**
 * デコードしながら一度に全区間へ振り分ける。区切りは 44.1kHz 換算のフレームで受け取り、元の周波数に直して切る。
 * 区間の始まりはフェードイン、途中の区切りの手前はフェードアウトする（プツッ音防止）。
 */
class SegmentSplitter(
    private val markers44: List<Long>,
    private val fadeMs: Int,
    private val sink: Sink,
) {
    interface Sink {
        fun begin(index: Int, sampleRate: Int, channels: Int)
        fun write(index: Int, pcm: ShortArray, frames: Int)
        fun end(index: Int)
    }

    private var cuts: LongArray? = null      // 元の周波数での区切り
    private var rate = 0
    private var outCh = 0
    private var fade = 0L
    private var pos = 0L
    private var seg = -1
    private var buf = ShortArray(0)

    fun push(pcm: ShortArray, frames: Int, channels: Int, sampleRate: Int) {
        if (cuts == null) {
            rate = sampleRate
            outCh = minOf(channels, 2)
            fade = fadeMs.toLong() * sampleRate / 1000
            cuts = markers44.filter { it > 0 }.distinct().sorted().map { it * sampleRate / SplitCore.RATE }.toLongArray()
        }
        val c = cuts!!
        if (buf.size < frames * outCh) buf = ShortArray(frames * outCh)
        var i = 0
        while (i < frames) {
            val segIdx = c.count { it <= pos }
            if (segIdx != seg) {
                if (seg >= 0) sink.end(seg)
                seg = segIdx
                sink.begin(seg, rate, outCh)
            }
            val segStart = if (seg == 0) 0L else c[seg - 1]
            val segEnd = if (seg < c.size) c[seg] else Long.MAX_VALUE
            val n = minOf((frames - i).toLong(), segEnd - pos).toInt()
            for (k in 0 until n) {
                val f = pos + k
                val g = when {
                    seg > 0 && f - segStart < fade -> (f - segStart).toFloat() / fade
                    segEnd != Long.MAX_VALUE && segEnd - 1 - f < fade -> (segEnd - 1 - f).toFloat() / fade
                    else -> 1f
                }
                for (ch in 0 until outCh) {
                    val v = pcm[(i + k) * channels + ch]
                    buf[k * outCh + ch] = if (g < 1f) (v * g).toInt().toShort() else v
                }
            }
            sink.write(seg, buf, n)
            pos += n
            i += n
        }
    }

    fun finish() {
        if (seg >= 0) sink.end(seg)
    }
}

/**
 * 再生の飛び先のずれを測る。
 * mp3（特に可変ビットレート）は、標準プレーヤーが飛び先の時刻を推測で決めるので、長いファイルでは数秒ずれる。
 * 飛んだ先を少しだけデコードして、その音量の形が波形（頭から正確に読んだもの）のどこに一致するかを探す。
 */
object SeekAlign {
    /**
     * @param snippet 飛んだ先から読んだ 10ms ごとの音量
     * @param claimedBin プレーヤーが「ここだ」と思っている位置（10ms 単位）
     * @return 本当の位置 - claimedBin（10ms 単位）。はっきりしないときは null
     */
    fun findOffset(snippet: FloatArray, env: Envelope, claimedBin: Int, searchBins: Int = 1500): Int? {
        val n = snippet.size
        if (n < 50) return null
        val a = FloatArray(n) { kotlin.math.ln(snippet[it] + 1e-4f) }
        val ma = a.average().toFloat()
        var va = 0f
        for (i in 0 until n) { a[i] -= ma; va += a[i] * a[i] }
        if (va < n * 0.05f) return null   // ほぼ一定（無音など）では決められない
        val ready = env.rmsReady
        var best = Int.MIN_VALUE
        var bestScore = -1f
        var second = -1f
        val b = FloatArray(n)
        for (lag in -searchBins..searchBins) {
            val start = claimedBin + lag
            if (start < 0 || start + n > ready) continue
            var mb = 0f
            for (i in 0 until n) { b[i] = kotlin.math.ln(env.rmsAt(start + i) + 1e-4f); mb += b[i] }
            mb /= n
            var dot = 0f; var vb = 0f
            for (i in 0 until n) { val x = b[i] - mb; dot += a[i] * x; vb += x * x }
            if (vb <= 0f) continue
            val score = dot / kotlin.math.sqrt(va * vb)
            if (score > bestScore) {
                if (kotlin.math.abs(lag - best) > 20) second = bestScore
                bestScore = score; best = lag
            } else if (kotlin.math.abs(lag - best) > 20 && score > second) second = score
        }
        // 一致がはっきりしているときだけ採用（くり返しの多い曲で別の小節に合ってしまうのを防ぐ）
        return if (bestScore > 0.7f && bestScore - second > 0.03f) best else null
    }
}
