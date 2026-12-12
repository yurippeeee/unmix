package app.unmix.tune

import kotlin.math.exp

/**
 * @param lowCutHz / highCutHz 響きにだけかける帯域制限（0 は無効）
 * @param duck 歌っている間に響きを下げる量（0〜1）。切れ目で響きが広がる
 * @param early 初期反射（会場の広さ感）の量
 */
enum class ReverbPreset(
    val label: String, val size: Float, val damp: Float, val preDelayMs: Float,
    val lowCutHz: Float = 180f, val highCutHz: Float = 0f, val duck: Float = 0f, val early: Float = 0f,
) {
    NONE("なし", 0f, 0f, 0f),
    LIVE("ライブ", 0.84f, 0.45f, 70f, lowCutHz = 280f, highCutHz = 6500f, duck = 0.6f, early = 0.35f),
    ROOM("ルーム", 0.45f, 0.5f, 10f),
    HALL("ホール", 0.78f, 0.35f, 30f),
    BIG_HALL("大ホール", 0.9f, 0.3f, 45f),
    PLATE("プレート", 0.7f, 0.12f, 5f),
}

/**
 * @param mix リバーブの量 0〜1
 * @param length 残響の長さ 0〜1（プリセットの値を基準に調整）
 */
data class ReverbParams(
    val preset: ReverbPreset = ReverbPreset.NONE,
    val mix: Float = 0.25f,
    val length: Float = 0.5f,
) {
    val enabled get() = preset != ReverbPreset.NONE && mix > 0f
}

/**
 * Freeverb 方式（Schroeder/Moorer 型）のステレオリバーブ。
 * 8本のコムフィルタ（減衰つきの反射）＋ 4本のオールパス（拡散）を左右で少しずらして並べる。
 * ボーカル向けに、プリディレイと低域カット（こもり防止）を入れている。
 */
class Reverb(
    params: ReverbParams,
    sampleRate: Int = SAMPLE_RATE,
    private val duck: Float = params.preset.duck,
) {
    private val enabled = params.enabled
    private val wet = params.mix * 3f * 0.5f
    private val feedback: Float
    private val damp = params.preset.damp
    private val combL: List<Comb>
    private val combR: List<Comb>
    private val apL: List<AllPass>
    private val apR: List<AllPass>
    private val pre = FloatArray(maxOf(1, (params.preset.preDelayMs * sampleRate / 1000).toInt()))
    private var preIdx = 0
    private val hpA = exp(-2.0 * Math.PI * params.preset.lowCutHz / sampleRate).toFloat()
    private var hpX = 0f
    private var hpY = 0f
    private val lpA = if (params.preset.highCutHz > 0) exp(-2.0 * Math.PI * params.preset.highCutHz / sampleRate).toFloat() else 0f
    private var lpY = 0f
    // ダッキング用の音量検出（速く下げて、ゆっくり戻す）
    private val envAtk = exp(-1.0 / (0.01 * sampleRate)).toFloat()
    private val envRel = exp(-1.0 / (0.3 * sampleRate)).toFloat()
    private var env = 0f
    // 初期反射（左右交互の数本のタップ）
    private val earlyGain = params.preset.early
    private val erTapsMs = floatArrayOf(13f, 21f, 29f, 37f, 47f, 59f)
    private val erGains = floatArrayOf(0.9f, 0.75f, 0.6f, 0.5f, 0.4f, 0.3f)
    private val erTaps = IntArray(erTapsMs.size) { (erTapsMs[it] * sampleRate / 1000).toInt() }
    private val erBuf = FloatArray(if (earlyGain > 0) erTaps.max() + 1 else 1)
    private var erIdx = 0

    init {
        // 長さスライダー: 0.5 でプリセットどおり、0〜1 で ±0.15
        val size = (params.preset.size + (params.length - 0.5f) * 0.3f).coerceIn(0f, 0.98f)
        feedback = size * 0.28f + 0.7f
        val scale = sampleRate / 44100f
        fun len(n: Int) = maxOf(1, (n * scale).toInt())
        combL = COMB.map { Comb(len(it)) }
        combR = COMB.map { Comb(len(it + SPREAD)) }
        apL = ALLPASS.map { AllPass(len(it)) }
        apR = ALLPASS.map { AllPass(len(it + SPREAD)) }
    }

    /** l, r の先頭 count サンプルにリバーブを足す（その場で書き換える） */
    fun process(l: FloatArray, r: FloatArray, count: Int) {
        if (!enabled) return
        for (i in 0 until count) {
            val dryL = l[i]
            val dryR = r[i]
            // プリディレイ
            val x = (dryL + dryR) * GAIN
            val delayed = pre[preIdx]
            pre[preIdx] = x
            preIdx = (preIdx + 1) % pre.size
            // 低域カット（一次ハイパス）・高域カット（一次ローパス）
            hpY = hpA * (hpY + delayed - hpX)
            hpX = delayed
            lpY = if (lpA > 0f) lpA * lpY + (1 - lpA) * hpY else hpY
            val input = lpY

            var outL = 0f
            var outR = 0f
            for (c in combL) outL += c.process(input, feedback, damp)
            for (c in combR) outR += c.process(input, feedback, damp)
            for (a in apL) outL = a.process(outL)
            for (a in apR) outR = a.process(outR)

            // 初期反射（プリディレイ前の音から作る）
            if (earlyGain > 0f) {
                erBuf[erIdx] = x
                for (k in erTaps.indices) {
                    val v = erBuf[Math.floorMod(erIdx - erTaps[k], erBuf.size)] * erGains[k] * earlyGain * 8f
                    if (k % 2 == 0) outL += v else outR += v
                }
                erIdx = (erIdx + 1) % erBuf.size
            }

            // ダッキング: 声が大きいほど響きを下げる
            var g = 1f
            if (duck > 0f) {
                val a = kotlin.math.abs(dryL + dryR) * 0.5f
                env = if (a > env) envAtk * env + (1 - envAtk) * a else envRel * env + (1 - envRel) * a
                g = 1f - duck * (env / 0.15f).coerceIn(0f, 1f)
            }
            l[i] = dryL + outL * wet * g
            r[i] = dryR + outR * wet * g
        }
    }

    private class Comb(size: Int) {
        private val buf = FloatArray(size)
        private var idx = 0
        private var store = 0f
        fun process(x: Float, feedback: Float, damp: Float): Float {
            val out = buf[idx]
            store = out * (1 - damp) + store * damp
            buf[idx] = x + store * feedback
            idx = if (idx + 1 == buf.size) 0 else idx + 1
            return out
        }
    }

    private class AllPass(size: Int) {
        private val buf = FloatArray(size)
        private var idx = 0
        fun process(x: Float): Float {
            val b = buf[idx]
            buf[idx] = x + b * 0.5f
            idx = if (idx + 1 == buf.size) 0 else idx + 1
            return b - x
        }
    }

    companion object {
        private const val GAIN = 0.015f
        private const val SPREAD = 23
        private val COMB = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617)
        private val ALLPASS = intArrayOf(556, 441, 341, 225)
    }
}
