package app.unmix.tune

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

const val SAMPLE_RATE = 44100

/** 解析フレームの間隔（10ms） */
const val HOP = 441

/** 歌声の音程（基本周波数）を YIN 法で求める。 */
object PitchDetector {
    private const val DS = 4                       // 11025Hz に間引いて計算
    private const val DS_RATE = SAMPLE_RATE / DS
    private const val WINDOW = 512
    private const val MIN_LAG = DS_RATE / 1000     // 1000Hz
    private const val MAX_LAG = DS_RATE / 65       // 65Hz
    private const val THRESHOLD = 0.12f

    /** 44.1kHz モノラル → 11025Hz（簡易ローパス＋間引き）。曲全体を持つとメモリを食うので段階的に作れるようにする */
    class Downsampler {
        private val out = FloatArrayBuilder()
        private var acc = 0f
        private var n = 0
        fun push(x: Float) {
            acc += x; n++
            if (n == DS) { out.add(acc / DS); acc = 0f; n = 0 }
        }
        fun result(): FloatArray = out.toArray()
    }

    /** @return フレームごとの基本周波数（Hz）。0 は無声（息・子音・無音） */
    fun detect(ds: FloatArray, totalFrames: Long, onProgress: (Float) -> Unit = {}): FloatArray {
        val nFrames = (totalFrames / HOP + 1).toInt()
        val f0 = FloatArray(nFrames)
        val rms = FloatArray(nFrames)
        val d = FloatArray(MAX_LAG + 2)
        val span = WINDOW + MAX_LAG
        for (i in 0 until nFrames) {
            val center = (i.toLong() * HOP / DS).toInt()
            val start = center - span / 2
            if (start < 0 || start + span > ds.size) continue
            var e = 0f
            for (j in 0 until WINDOW) e += ds[start + j] * ds[start + j]
            rms[i] = sqrt(e / WINDOW)
            f0[i] = yin(ds, start, d)
            if (i % 500 == 0) onProgress(i.toFloat() / nFrames)
        }
        // 小さすぎる音は無声扱い
        val loud = rms.filter { it > 0 }.sorted()
        if (loud.isNotEmpty()) {
            val ref = loud[(loud.size * 0.95).toInt().coerceAtMost(loud.size - 1)]
            for (i in f0.indices) if (rms[i] < ref * 0.03f) f0[i] = 0f
        }
        return cleanup(f0)
    }

    /** ds[start ..< start + WINDOW + MAX_LAG] の基本周波数（Hz）。周期が見つからなければ 0 */
    fun yin(ds: FloatArray, start: Int, d: FloatArray = FloatArray(MAX_LAG + 2)): Float {
        // 差分関数
        for (tau in 1..MAX_LAG) {
            var s = 0f
            for (j in 0 until WINDOW) {
                val diff = ds[start + j] - ds[start + j + tau]
                s += diff * diff
            }
            d[tau] = s
        }
        // 累積平均正規化
        var sum = 0f
        var found = -1
        var bestTau = -1
        var bestVal = Float.MAX_VALUE
        for (tau in 1..MAX_LAG) {
            sum += d[tau]
            d[tau] = if (sum > 0) d[tau] * tau / sum else 1f
            if (tau >= MIN_LAG && d[tau] < bestVal) { bestVal = d[tau]; bestTau = tau }
        }
        var tau = MIN_LAG
        while (tau <= MAX_LAG) {
            if (d[tau] < THRESHOLD) {
                while (tau + 1 <= MAX_LAG && d[tau + 1] < d[tau]) tau++
                found = tau
                break
            }
            tau++
        }
        if (found < 0) {
            if (bestVal < 0.2f) found = bestTau else return 0f
        }
        // 放物線補間
        val t = found
        val refined = if (t in 2 until MAX_LAG) {
            val a = d[t - 1]; val b = d[t]; val c = d[t + 1]
            val den = a - 2 * b + c
            if (abs(den) > 1e-9f) t + 0.5f * (a - c) / den else t.toFloat()
        } else t.toFloat()
        return DS_RATE / refined
    }

    /**
     * マイク入力用のリアルタイム版。44.1kHz のサンプルを少しずつ入れると、
     * 10ms ごとに音程（Hz、無声なら 0）と音量を返す。
     */
    class Live(private val gate: Float = 0.01f) {
        private val span = WINDOW + MAX_LAG
        private val ring = FloatArray(span)
        private val lin = FloatArray(span)
        private val d = FloatArray(MAX_LAG + 2)
        private var acc = 0f
        private var n = 0
        private var sinceHop = 0
        private var filled = 0
        private var w = 0
        private val recent = FloatArray(3)
        private var ri = 0

        /** @param onFrame (hz, rms) が 10ms ごとに呼ばれる */
        fun push(x: Float, onFrame: (Float, Float) -> Unit) {
            acc += x; n++
            if (n < DS) return
            ring[w] = acc / DS; acc = 0f; n = 0
            w = (w + 1) % span
            if (filled < span) filled++
            sinceHop += DS
            if (sinceHop < HOP || filled < span) return
            sinceHop -= HOP
            for (i in 0 until span) lin[i] = ring[(w + i) % span]
            var e = 0f
            for (i in span - WINDOW until span) e += lin[i] * lin[i]
            val rms = sqrt(e / WINDOW)
            val hz = if (rms < gate) 0f else yin(lin, 0, d)
            // 直近3つの中央値でちらつきを抑える
            recent[ri] = hz; ri = (ri + 1) % 3
            val sorted = recent.sorted()
            val out = if (hz == 0f) 0f else sorted.filter { it > 0 }.let { if (it.isEmpty()) hz else it[it.size / 2] }
            onFrame(out, rms)
        }
    }

    /** オクターブ誤りや短い途切れを取り除く */
    private fun cleanup(f0: FloatArray): FloatArray {
        val out = f0.copyOf()
        // メディアンフィルタ（有声部分のみ）
        for (i in f0.indices) {
            if (f0[i] <= 0) continue
            val w = (maxOf(0, i - 2)..minOf(f0.size - 1, i + 2)).map { f0[it] }.filter { it > 0 }.sorted()
            out[i] = w[w.size / 2]
        }
        // 50ms 未満の有声区間は無声に
        var i = 0
        while (i < out.size) {
            if (out[i] > 0) {
                var j = i
                while (j < out.size && out[j] > 0) j++
                if (j - i < 5) for (k in i until j) out[k] = 0f
                i = j
            } else i++
        }
        return out
    }
}

enum class Scale(val label: String, val intervals: IntArray) {
    MAJOR("メジャー", intArrayOf(0, 2, 4, 5, 7, 9, 11)),
    MINOR("マイナー", intArrayOf(0, 2, 3, 5, 7, 8, 10)),
    CHROMATIC("全半音", IntArray(12) { it }),
}

/**
 * @param strength 0〜1（どれだけ目標の音に寄せるか）
 * @param speedMs 0 で瞬時（ケロケロ）、大きいほどゆっくり自然に寄せる。ビブラートは残る
 */
data class TuneParams(val keyRoot: Int, val scale: Scale, val strength: Float, val speedMs: Float)

object PitchCorrector {
    fun hzToMidi(hz: Float) = 69f + 12f * (ln(hz / 440f) / ln(2f))
    fun midiToHz(m: Float) = 440f * 2f.pow((m - 69f) / 12f)

    /** 音階の中で m に一番近い音（MIDI番号） */
    fun nearestScaleNote(m: Float, root: Int, scale: Scale): Int {
        val base = m.roundToInt()
        return (base - 2..base + 2)
            .filter { Math.floorMod(it - root, 12) in scale.intervals }
            .minBy { abs(it - m) }
    }

    /** フレームごとのピッチ変更比率（1 = そのまま）を求める */
    fun ratios(f0: FloatArray, p: TuneParams): FloatArray {
        val shift = FloatArray(f0.size)
        var i = 0
        while (i < f0.size) {
            if (f0[i] <= 0) { i++; continue }
            var j = i
            while (j < f0.size && f0[j] > 0) j++
            // 有声区間 [i, j)
            var prevTarget = Int.MIN_VALUE
            for (k in i until j) {
                val m = hzToMidi(f0[k])
                // ヒステリシス: 今の目標から大きく外れない限り目標を変えない（ビブラートで揺れないように）
                val target = if (prevTarget != Int.MIN_VALUE && abs(m - prevTarget) < 0.65f &&
                    Math.floorMod(prevTarget - p.keyRoot, 12) in p.scale.intervals
                ) prevTarget else nearestScaleNote(m, p.keyRoot, p.scale)
                prevTarget = target
                shift[k] = target - m
            }
            smooth(shift, i, j, p.speedMs)
            i = j
        }
        return FloatArray(f0.size) { if (f0[it] > 0) 2f.pow(p.strength * shift[it] / 12f) else 1f }
    }

    /** 往復の一次ローパス（位相ずれなし）。速い揺れ（ビブラート）は通さず、ずれの平均だけを補正する */
    private fun smooth(x: FloatArray, from: Int, to: Int, tauMs: Float) {
        if (tauMs <= 1f || to - from < 2) return
        val a = exp(-(HOP * 1000f / SAMPLE_RATE) / tauMs)
        for (k in from + 1 until to) x[k] = a * x[k - 1] + (1 - a) * x[k]
        for (k in to - 2 downTo from) x[k] = a * x[k + 1] + (1 - a) * x[k]
    }
}

/**
 * TD-PSOLA による音程変更。声の周期ごとに切り出した波形を、間隔を変えて並べ直す。
 * 声色（フォルマント）が保たれ、長さも変わらない。
 * input はインターリーブのステレオ16bit。出力はブロックごとに sink へ渡す。
 */
object Psola {
    private const val UNVOICED_PERIOD = 220
    private const val BLOCK = 1 shl 16
    private const val MAX_PERIOD = 1024

    fun process(
        input: ShortArray,
        f0: FloatArray,
        ratio: FloatArray,
        sink: (l: FloatArray, r: FloatArray, count: Int) -> Unit,
        onProgress: (Float) -> Unit = {},
    ) {
        val frames = input.size / 2
        // 分析マーク（位置と周期）
        val posList = ArrayList<Double>()
        val perList = ArrayList<Double>()
        var t = 0.0
        while (t < frames) {
            val fr = (t / HOP).toInt().coerceAtMost(f0.size - 1)
            val per = (if (f0[fr] > 0) SAMPLE_RATE / f0[fr].toDouble() else UNVOICED_PERIOD.toDouble())
                .coerceIn(16.0, MAX_PERIOD - 1.0)
            posList += t; perList += per
            t += per
        }
        val mPos = posList.toDoubleArray()
        val mPer = perList.toDoubleArray()

        val cap = BLOCK + 2 * MAX_PERIOD + 4
        val accL = FloatArray(cap)
        val accR = FloatArray(cap)
        val wsum = FloatArray(cap)
        var base = 0          // acc[0] に対応する出力サンプル位置
        var written = 0
        val window = HashMap<Int, FloatArray>()

        fun flush(upTo: Int) {
            val n = minOf(upTo, frames) - base
            if (n <= 0) return
            for (k in 0 until n) {
                val w = wsum[k]
                if (w > 0.3f) { accL[k] /= w; accR[k] /= w }
            }
            sink(accL, accR, n)
            written += n
            System.arraycopy(accL, n, accL, 0, cap - n); accL.fill(0f, cap - n, cap)
            System.arraycopy(accR, n, accR, 0, cap - n); accR.fill(0f, cap - n, cap)
            System.arraycopy(wsum, n, wsum, 0, cap - n); wsum.fill(0f, cap - n, cap)
            base += n
        }

        var ts = 0.0
        var mi = 0
        var lastReport = 0
        while (ts < frames) {
            val tsi = ts.roundToInt()
            // ts に一番近い分析マーク
            while (mi + 1 < mPos.size && abs(mPos[mi + 1] - ts) <= abs(mPos[mi] - ts)) mi++
            // 分析マークとの端数のずれも含めて、ts の位置に対応する元の波形を取る
            val ta = mPos[mi].roundToInt() + (tsi - ts.roundToInt())
            val perExact = mPer[mi]
            val per = perExact.roundToInt()
            val fr = (tsi / HOP).coerceAtMost(ratio.size - 1)
            val voiced = f0[fr] > 0
            val r = if (voiced) ratio[fr] else 1f
            val win = window.getOrPut(per) { FloatArray(2 * per + 1) { (0.5 - 0.5 * cos(2 * PI * it / (2 * per))).toFloat() } }

            if (tsi + per - base >= cap) flush(tsi - MAX_PERIOD)
            for (k in -per..per) {
                val o = tsi + k - base
                val src = ta + k
                if (o < 0 || o >= cap || src < 0 || src >= frames) continue
                val w = win[k + per]
                accL[o] += input[2 * src] / 32768f * w
                accR[o] += input[2 * src + 1] / 32768f * w
                wsum[o] += w
            }
            ts += perExact / r
            if (tsi - lastReport > SAMPLE_RATE * 5) { lastReport = tsi; onProgress(tsi.toFloat() / frames) }
        }
        flush(frames)
        // 末尾が足りなければ無音で埋めて長さを合わせる
        while (written < frames) {
            val n = minOf(BLOCK, frames - written)
            sink(FloatArray(n), FloatArray(n), n)
            written += n
        }
        onProgress(1f)
    }
}

class FloatArrayBuilder {
    private var a = FloatArray(1 shl 16)
    private var n = 0
    fun add(x: Float) { if (n == a.size) a = a.copyOf(a.size * 2); a[n++] = x }
    fun toArray() = a.copyOf(n)
}

class IntArrayBuilder {
    private var a = IntArray(1 shl 12)
    private var n = 0
    fun add(x: Int) { if (n == a.size) a = a.copyOf(a.size * 2); a[n++] = x }
    fun toArray() = a.copyOf(n)
}

/** いま出している音が、どの音から何セントずれているか・キーに入っているか */
data class NoteCheck(
    val midi: Float,          // 実際の音程（MIDI番号、小数あり）
    val nearest: Int,         // 一番近い音（半音単位）
    val cents: Float,         // nearest からのずれ（-50〜+50）
    val inKey: Boolean,       // nearest がキーの音か
    val nearestInKey: Int,    // キーの音で一番近い音
) {
    companion object {
        fun of(hz: Float, keyRoot: Int, scale: Scale): NoteCheck {
            val m = PitchCorrector.hzToMidi(hz)
            val n = m.roundToInt()
            return NoteCheck(
                midi = m, nearest = n, cents = (m - n) * 100f,
                inKey = Math.floorMod(n - keyRoot, 12) in scale.intervals,
                nearestInKey = PitchCorrector.nearestScaleNote(m, keyRoot, scale),
            )
        }

        private val NAMES = arrayOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")
        fun name(midi: Int) = NAMES[Math.floorMod(midi, 12)] + (Math.floorDiv(midi, 12) - 1)
    }
}
