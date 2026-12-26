package app.unmix.split

import app.unmix.audio.PtsTimeline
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
    @Volatile private var peaks = FloatArray(1 shl 16)
    @Volatile private var rms = FloatArray(1 shl 15)
    @Volatile var peakCount = 0
        private set
    @Volatile private var rmsCount = 0

    // 作成中の状態（単一デコードスレッドからのみ書き込み）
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
            if (pb > peakBin) {
                addPeak(curPeak); curPeak = 0f; peakBin++
                while (peakBin < pb) { addPeak(0f); peakBin++ }
            }
            if (a > curPeak) curPeak = a
            val rb = srcPos * RMS_HZ / sampleRate
            if (rb > rmsBin) {
                addRms(if (curN > 0) sqrt(curSum / curN).toFloat() else 0f); curSum = 0.0; curN = 0; rmsBin++
                while (rmsBin < rb) { addRms(0f); rmsBin++ }
            }
            curSum += (a * a).toDouble(); curN++
            srcPos++
        }
    }

    fun finish() {
        addPeak(curPeak)
        addRms(if (curN > 0) sqrt(curSum / curN).toFloat() else 0f)
    }

    private fun addPeak(v: Float) {
        var arr = peaks
        if (peakCount == arr.size) {
            arr = arr.copyOf(arr.size * 2)
            peaks = arr
        }
        arr[peakCount] = v
        peakCount++
    }

    private fun addRms(v: Float) {
        var arr = rms
        if (rmsCount == arr.size) {
            arr = arr.copyOf(arr.size * 2)
            rms = arr
        }
        arr[rmsCount] = v
        rmsCount++
    }

    /** 全体 total フレームを bins 個に分けた波形（未作成の部分は 0） */
    fun overview(total: Long, bins: Int): FloatArray = window(0, total, bins)

    /** [from, to) を bins 個に分けた波形 */
    fun window(from: Long, to: Long, bins: Int): FloatArray {
        val out = FloatArray(bins)
        if (to <= from) return out
        val p = peaks
        val n = minOf(peakCount, p.size)
        for (b in 0 until bins) {
            val a = ((from + (to - from) * b / bins) * PEAK_HZ / SplitCore.RATE)
            val e = maxOf(a + 1, (from + (to - from) * (b + 1) / bins) * PEAK_HZ / SplitCore.RATE)
            var m = 0f
            var k = maxOf(0L, a)
            while (k < e && k < n) { if (p[k.toInt()] > m) m = p[k.toInt()]; k++ }
            out[b] = m
        }
        return out
    }

    /** 10ms ごとの音量（作成済みの数と値） */
    val rmsReady: Int get() = rmsCount
    fun rmsAt(i: Int): Float = rms[i]

    /** around の前後 radius フレームで一番音が小さい位置（10ms 単位）。波形未作成なら around のまま */
    fun quietestNear(around: Long, radius: Long): Long {
        val r = rms
        val count = minOf(rmsCount, r.size)
        val a = maxOf(0L, (around - radius) * RMS_HZ / SplitCore.RATE)
        val b = minOf(count.toLong(), (around + radius) * RMS_HZ / SplitCore.RATE + 1)
        if (b <= a) return around
        var best = around
        var bestScore = Float.MAX_VALUE
        for (k in a until b) {
            val center = (k * SplitCore.RATE / RMS_HZ) + SplitCore.RATE / RMS_HZ / 2
            val dist = kotlin.math.abs(center - around).toFloat() / radius
            val score = r[k.toInt()] * (1 + 0.2f * dist)
            if (score < bestScore) { bestScore = score; best = center }
        }
        return best
    }

    data class Cache(val envelope: Envelope, val totalFrames44: Long, val timeline: PtsTimeline)

    fun save(f: File, totalFrames44: Long, timeline: PtsTimeline = PtsTimeline()) {
        DataOutputStream(f.outputStream().buffered()).use { o ->
            o.writeInt(CACHE_MAGIC)
            o.writeInt(CACHE_VERSION)
            o.writeLong(totalFrames44)
            val p = peaks; val pn = minOf(peakCount, p.size)
            o.writeInt(pn); for (i in 0 until pn) o.writeFloat(p[i])
            val r = rms; val rn = minOf(rmsCount, r.size)
            o.writeInt(rn); for (i in 0 until rn) o.writeFloat(r[i])
            timeline.writeTo(o)
        }
    }

    companion object {
        const val PEAK_HZ = 200
        const val RMS_HZ = 100
        private const val CACHE_MAGIC = 0x554E4D58 // "UNMX"
        private const val CACHE_VERSION = 2

        /** 保存済みキャッシュを読み込む。古い形式や壊れたファイルなら null を返して作り直す */
        fun loadCache(f: File): Cache? = runCatching {
            DataInputStream(f.inputStream().buffered()).use { i ->
                if (i.readInt() != CACHE_MAGIC) return null
                if (i.readInt() != CACHE_VERSION) return null
                val totalFrames44 = i.readLong()
                val env = Envelope().apply {
                    val p = i.readInt(); peaks = FloatArray(maxOf(p, 1)) { if (it < p) i.readFloat() else 0f }; peakCount = p
                    val r = i.readInt(); rms = FloatArray(maxOf(r, 1)) { if (it < r) i.readFloat() else 0f }; rmsCount = r
                }
                val timeline = PtsTimeline.readFrom(i)
                Cache(env, totalFrames44, timeline)
            }
        }.getOrNull()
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
