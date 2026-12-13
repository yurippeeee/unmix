package app.unmix.tools

import app.unmix.separation.Fft
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** チューナー用：周波数 → 音名・オクターブ・セント */
data class TunerNote(val name: String, val octave: Int, val midi: Int, val cents: Float) {
    companion object {
        private val NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

        fun of(hz: Float, a4: Float = 440f): TunerNote {
            val m = 69f + 12f * (ln(hz / a4) / ln(2f))
            val n = m.roundToInt()
            return TunerNote(NAMES[Math.floorMod(n, 12)], Math.floorDiv(n, 12) - 1, n, (m - n) * 100f)
        }

        fun hz(midi: Int, a4: Float = 440f) = a4 * 2f.pow((midi - 69) / 12f)

        /** ギターの開放弦（6弦→1弦） */
        val GUITAR = listOf(40 to "6弦 E", 45 to "5弦 A", 50 to "4弦 D", 55 to "3弦 G", 59 to "2弦 B", 64 to "1弦 E")
    }
}

/**
 * スペクトル計算。n 点の FFT の結果を、対数の周波数軸（minHz〜maxHz）に bins 本でまとめる（dB）。
 */
class SpectrumAnalyzer(val n: Int = 4096, val sampleRate: Int = 44100, val bins: Int = 256,
                       val minHz: Float = 30f, val maxHz: Float = 20000f) {
    private val fft = Fft(n)
    private val window = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / n)).toFloat() }
    private val re = FloatArray(n)
    private val im = FloatArray(n)
    // 対数ビンごとの FFT ビン範囲 [lo, hi)
    private val lo = IntArray(bins)
    private val hi = IntArray(bins)
    private val norm = 2f / (n * 0.5f) // ハン窓の補正込みで、振幅1のサイン波が 0dB 付近になるように

    init {
        for (b in 0 until bins) {
            val f0 = binHz(b.toFloat())
            val f1 = binHz(b + 1f)
            lo[b] = (f0 * n / sampleRate).toInt().coerceIn(1, n / 2 - 1)
            hi[b] = maxOf(lo[b] + 1, (f1 * n / sampleRate).toInt().coerceIn(1, n / 2))
        }
    }

    /** 対数ビン b（小数可）の下端の周波数 */
    fun binHz(b: Float): Float = minHz * (maxHz / minHz).pow(b / bins)

    /** 周波数 → 対数ビン位置（0〜bins） */
    fun hzToBin(hz: Float): Float = bins * (ln(hz / minHz) / ln(maxHz / minHz))

    /** x（長さ n）を解析して out（長さ bins）に dB を書く */
    fun analyze(x: FloatArray, offset: Int, out: FloatArray) {
        for (i in 0 until n) { re[i] = x[offset + i] * window[i]; im[i] = 0f }
        fft.transform(re, im, inverse = false)
        for (b in 0 until bins) {
            var m = 0f
            for (k in lo[b] until hi[b]) {
                val v = re[k] * re[k] + im[k] * im[k]
                if (v > m) m = v
            }
            out[b] = (10 * log10(m * norm * norm + 1e-12f)).coerceAtLeast(-120f)
        }
    }

    /** 一番強い周波数（放物線補間つき）。弱すぎるときは 0 */
    fun peakHz(x: FloatArray, offset: Int): Float {
        for (i in 0 until n) { re[i] = x[offset + i] * window[i]; im[i] = 0f }
        fft.transform(re, im, inverse = false)
        var best = 0
        var bestV = 0f
        val kMin = (minHz * n / sampleRate).toInt().coerceAtLeast(1)
        for (k in kMin until n / 2 - 1) {
            val v = re[k] * re[k] + im[k] * im[k]
            if (v > bestV) { bestV = v; best = k }
        }
        if (best == 0 || sqrt(bestV) * norm < 1e-4f) return 0f
        fun mag(k: Int) = sqrt(re[k] * re[k] + im[k] * im[k])
        val a = mag(best - 1); val b = mag(best); val c = mag(best + 1)
        val den = a - 2 * b + c
        val shift = if (den != 0f) 0.5f * (a - c) / den else 0f
        return (best + shift) * sampleRate / n
    }
}

/** dB（-90〜0）→ 色（暗い青 → 紫 → 赤 → 黄 → 白） */
fun spectrogramColor(db: Float, floor: Float = -90f): Int {
    val t = ((db - floor) / -floor).coerceIn(0f, 1f)
    val stops = arrayOf(
        floatArrayOf(0.02f, 0.02f, 0.08f), floatArrayOf(0.25f, 0.05f, 0.45f), floatArrayOf(0.75f, 0.15f, 0.35f),
        floatArrayOf(0.98f, 0.55f, 0.1f), floatArrayOf(1f, 0.95f, 0.6f), floatArrayOf(1f, 1f, 1f),
    )
    val p = t * (stops.size - 1)
    val i = p.toInt().coerceAtMost(stops.size - 2)
    val f = p - i
    val c = FloatArray(3) { stops[i][it] + (stops[i + 1][it] - stops[i][it]) * f }
    return (0xFF shl 24) or ((c[0] * 255).toInt() shl 16) or ((c[1] * 255).toInt() shl 8) or (c[2] * 255).toInt()
}

/** タップの間隔から BPM を求める。2秒以上あいたらリセット */
class TapTempo(private val maxTaps: Int = 12, private val resetMs: Long = 2000) {
    private val taps = ArrayDeque<Long>()

    val count get() = taps.size

    /** @return BPM（2回目のタップから） */
    fun tap(nowMs: Long): Float? {
        if (taps.isNotEmpty() && nowMs - taps.last() > resetMs) taps.clear()
        taps.addLast(nowMs)
        while (taps.size > maxTaps) taps.removeFirst()
        return bpm()
    }

    fun bpm(): Float? {
        if (taps.size < 2) return null
        val intervals = taps.zipWithNext { a, b -> (b - a).toFloat() }.sorted()
        // 外れたタップに強いよう、中央付近の平均を使う
        val k = intervals.size / 4
        val core = intervals.subList(k, intervals.size - k).ifEmpty { intervals }
        return 60000f / core.average().toFloat()
    }

    fun reset() = taps.clear()
}
