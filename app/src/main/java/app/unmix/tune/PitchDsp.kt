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

/**
 * 歌声の音程（基本周波数）を求める。
 * YIN の正規化差分関数から周期の候補を複数出し、前後のつながりが自然な候補を Viterbi で選ぶ（pYIN の考え方）。
 * 張り上げた声で起きやすいオクターブ・5度の誤検出を抑える。
 */
object PitchDetector {
    private const val DS = 4                       // 11025Hz に間引いて計算
    private const val DS_RATE = SAMPLE_RATE / DS
    private const val WINDOW = 512
    private const val MIN_LAG = DS_RATE / 1000     // 1000Hz
    private const val MAX_LAG = DS_RATE / 65       // 65Hz
    private const val MAX_CANDS = 8                // 実候補 + 1オクターブ上の仮候補
    private const val REAL_CANDS = 5
    private const val OCTAVE_UP_COST = 0.03f       // 仮候補（2倍の周波数）の追加コスト
    private const val CAND_MAX_D = 0.5f            // これより悪い周期候補は捨てる
    private const val JUMP_COST = 0.035f           // 1半音飛ぶごとのコスト
    private const val VOICING_COST = 0.15f         // 有声⇔無声の切り替えコスト
    private const val UNVOICED_COST = 0.3f         // 音量があるのに無声とみなすコスト

    /** 2kHz の4次バターワース・ローパス（間引きの前の折り返し防止） */
    private class AntiAlias {
        private val q = floatArrayOf(0.5412f, 1.3066f) // 4次バターワースの2段の Q
        private val coef: Array<FloatArray>
        private val z = Array(2) { FloatArray(2) }

        init {
            val w0 = 2 * PI * 2000.0 / SAMPLE_RATE
            coef = Array(2) { k ->
                val alpha = kotlin.math.sin(w0) / (2 * q[k])
                val c = cos(w0)
                val a0 = 1 + alpha
                floatArrayOf(
                    ((1 - c) / 2 / a0).toFloat(), ((1 - c) / a0).toFloat(), ((1 - c) / 2 / a0).toFloat(),
                    (-2 * c / a0).toFloat(), ((1 - alpha) / a0).toFloat(),
                )
            }
        }

        fun process(x: Float): Float {
            var v = x
            for (k in 0..1) {
                val c = coef[k]
                val y = c[0] * v + z[k][0]
                z[k][0] = c[1] * v - c[3] * y + z[k][1]
                z[k][1] = c[2] * v - c[4] * y
                v = y
            }
            return v
        }
    }

    /** 44.1kHz モノラル → 11025Hz。曲全体を持つとメモリを食うので段階的に作れるようにする */
    class Downsampler {
        private val out = FloatArrayBuilder()
        private val lp = AntiAlias()
        private var n = 0
        fun push(x: Float) {
            val y = lp.process(x)
            if (++n == DS) { out.add(y); n = 0 }
        }
        fun result(): FloatArray = out.toArray()
    }

    /**
     * ds[start ..< start + WINDOW + MAX_LAG] の周期候補を求める。
     * @return 候補数。hz[i] が周波数、cost[i] が正規化差分（小さいほど確か）
     */
    private val allHz = ThreadLocal.withInitial { FloatArray(48) }
    private val allCost = ThreadLocal.withInitial { FloatArray(48) }

    fun candidates(ds: FloatArray, start: Int, d: FloatArray, hz: FloatArray, cost: FloatArray): Int {
        val allHz = allHz.get()
        val allCost = allCost.get()
        for (tau in 1..MAX_LAG) {
            var s = 0f
            for (j in 0 until WINDOW) {
                val diff = ds[start + j] - ds[start + j + tau]
                s += diff * diff
            }
            d[tau] = s
        }
        var sum = 0f
        for (tau in 1..MAX_LAG) {
            sum += d[tau]
            d[tau] = if (sum > 0) d[tau] * tau / sum else 1f
        }
        // 極小点をすべて集める
        var m = 0
        for (t in MIN_LAG until MAX_LAG) {
            val v = d[t]
            if (v >= CAND_MAX_D || v > d[t - 1] || v > d[t + 1] || m >= allHz.size) continue
            val a = d[t - 1]; val c = d[t + 1]
            val den = a - 2 * v + c
            val shift = if (abs(den) > 1e-9f) (0.5f * (a - c) / den).coerceIn(-0.5f, 0.5f) else 0f
            allHz[m] = DS_RATE / (t + shift)
            allCost[m] = (v - 0.25f * (a - c) * shift).coerceAtLeast(0f)
            m++
        }
        // きれいな周期音では周期の整数倍すべてに極小が出るので、短い周期（高い音）を少し優先して残す
        val bias = { k: Int -> 0.03f * (ln(allHz[0] / allHz[k]) / ln(2f)) }
        val order = (0 until m).sortedBy { allCost[it] + bias(it) }
        var count = 0
        for (k in order) {
            if (count >= REAL_CANDS) break
            hz[count] = allHz[k]; cost[count] = allCost[k] + bias(k); count++
        }
        // 長い周期（低い候補）は、その約数の周期にも良い候補があれば少し不利にする（オクターブ下の誤り防止）
        for (i in 0 until count) for (k in 0 until count) {
            if (i == k) continue
            val ratio = hz[k] / hz[i]
            if ((abs(ratio - 2f) < 0.06f || abs(ratio - 3f) < 0.09f) && cost[k] < 0.25f) cost[i] += 0.05f
        }
        val real = count
        // 1オクターブ上の仮候補。張り上げた声では声帯の振動が1回おきに揺れて「半分の高さ」の周期しか
        // 見えない瞬間がある（周期倍化）。仮候補を置いておくと、前後のつながりで元の高さのまま追える
        for (i in 0 until real) {
            val f2 = 2 * hz[i]
            if (f2 > 1000f || count >= MAX_CANDS) continue
            if ((0 until count).any { semis(hz[it], f2) < 0.5f }) continue
            hz[count] = f2; cost[count] = cost[i] + OCTAVE_UP_COST; count++
        }
        return count
    }

    private fun semis(a: Float, b: Float) = abs(12f * (ln(a / b) / ln(2f)))

    /** @return フレームごとの基本周波数（Hz）。0 は無声（息・子音・無音） */
    fun detect(ds: FloatArray, totalFrames: Long, onProgress: (Float) -> Unit = {}): FloatArray {
        val nFrames = (totalFrames / HOP + 1).toInt()
        val candHz = Array(nFrames) { FloatArray(MAX_CANDS) }
        val candCost = Array(nFrames) { FloatArray(MAX_CANDS) }
        val candN = IntArray(nFrames)
        val rms = FloatArray(nFrames)
        val d = FloatArray(MAX_LAG + 2)
        val span = WINDOW + MAX_LAG
        for (i in 0 until nFrames) {
            val center = (i.toLong() * HOP / DS).toInt()
            val start = center - span / 2
            if (start < 0 || start + span > ds.size) continue
            var e = 0f
            for (j in 0 until WINDOW) e += ds[start + span / 2 - WINDOW / 2 + j].let { it * it }
            rms[i] = sqrt(e / WINDOW)
            candN[i] = candidates(ds, start, d, candHz[i], candCost[i])
            if (i % 500 == 0) onProgress(i.toFloat() / nFrames * 0.9f)
        }
        // 小さすぎる音は無声
        val loud = rms.filter { it > 0 }.sorted()
        val gate = if (loud.isEmpty()) 0f else loud[(loud.size * 0.95).toInt().coerceAtMost(loud.size - 1)] * 0.03f

        // Viterbi（状態 = 候補 0..n-1、無声 = MAX_CANDS）
        val U = MAX_CANDS
        var prev = FloatArray(MAX_CANDS + 1) { Float.MAX_VALUE }
        val back = Array(nFrames) { IntArray(MAX_CANDS + 1) }
        for (i in 0 until nFrames) {
            val quiet = rms[i] < gate
            val cur = FloatArray(MAX_CANDS + 1) { Float.MAX_VALUE }
            for (s in 0..U) {
                if (s < U && s >= candN[i]) continue
                val em = if (s == U) (if (quiet) 0f else UNVOICED_COST) else candCost[i][s] + if (quiet) 1f else 0f
                if (i == 0) { cur[s] = em; continue }
                var best = Float.MAX_VALUE
                var arg = U
                for (p in 0..U) {
                    if (prev[p] == Float.MAX_VALUE) continue
                    val tr = when {
                        s == U && p == U -> 0f
                        s == U || p == U -> VOICING_COST
                        else -> JUMP_COST * semis(candHz[i][s], candHz[i - 1][p])
                    }
                    val v = prev[p] + tr
                    if (v < best) { best = v; arg = p }
                }
                cur[s] = best + em
                back[i][s] = arg
            }
            prev = cur
        }
        val f0 = FloatArray(nFrames)
        var s = (0..U).minBy { prev[it] }
        for (i in nFrames - 1 downTo 0) {
            f0[i] = if (s == U) 0f else candHz[i][s]
            s = back[i][s]
        }
        onProgress(1f)
        return cleanup(f0)
    }

    /**
     * マイク入力用のリアルタイム版。44.1kHz のサンプルを少しずつ入れると、
     * 10ms ごとに音程（Hz、無声なら 0）と音量を返す。直前の音程から飛ぶ候補は選びにくくする。
     */
    class Live(private val gate: Float = 0.01f) {
        private val span = WINDOW + MAX_LAG
        private val ring = FloatArray(span)
        private val lin = FloatArray(span)
        private val d = FloatArray(MAX_LAG + 2)
        private val lp = AntiAlias()
        private val hz = FloatArray(MAX_CANDS)
        private val cost = FloatArray(MAX_CANDS)
        private var n = 0
        private var sinceHop = 0
        private var filled = 0
        private var w = 0
        private var prevHz = 0f
        private var disagree = 0
        private val recent = FloatArray(3)
        private var ri = 0

        /** @param onFrame (hz, rms) が 10ms ごとに呼ばれる */
        fun push(x: Float, onFrame: (Float, Float) -> Unit) {
            val y = lp.process(x)
            if (++n < DS) return
            n = 0
            ring[w] = y
            w = (w + 1) % span
            if (filled < span) filled++
            sinceHop += DS
            if (sinceHop < HOP || filled < span) return
            sinceHop -= HOP
            for (i in 0 until span) lin[i] = ring[(w + i) % span]
            var e = 0f
            for (i in span - WINDOW until span) e += lin[i] * lin[i]
            val rms = sqrt(e / WINDOW)
            var out = 0f
            if (rms >= gate) {
                val c = candidates(lin, 0, d, hz, cost)
                var best = -1
                var bestV = UNVOICED_COST + if (prevHz > 0) VOICING_COST else 0f
                for (k in 0 until c) {
                    val v = cost[k] + if (prevHz > 0) JUMP_COST * semis(hz[k], prevHz) else VOICING_COST
                    if (v < bestV) { bestV = v; best = k }
                }
                if (best >= 0) out = hz[best]
                // つながり優先で誤った高さに張り付かないよう、一番確かな候補と食い違う状態が続いたら乗り換える
                var top = -1
                for (k in 0 until c) if (top < 0 || cost[k] < cost[top]) top = k
                if (top >= 0 && out > 0 && semis(hz[top], out) > 1f && cost[top] + 0.05f < cost[best]) {
                    if (++disagree >= 5) { out = hz[top]; disagree = 0 }
                } else disagree = 0
            }
            prevHz = out
            // 直近3つの中央値でちらつきを抑える
            recent[ri] = out; ri = (ri + 1) % 3
            val voiced = recent.filter { it > 0 }.sorted()
            onFrame(if (out == 0f || voiced.isEmpty()) out else voiced[voiced.size / 2], rms)
        }
    }

    /** 短い途切れ・ちらつきを取り除く */
    private fun cleanup(f0: FloatArray): FloatArray {
        val out = f0.copyOf()
        for (i in f0.indices) {
            if (f0[i] <= 0) continue
            val w = (maxOf(0, i - 2)..minOf(f0.size - 1, i + 2)).map { f0[it] }.filter { it > 0 }.sorted()
            out[i] = w[w.size / 2]
        }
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
