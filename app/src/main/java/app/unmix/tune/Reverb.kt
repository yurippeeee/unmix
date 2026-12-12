package app.unmix.tune

import kotlin.math.exp

enum class ReverbPreset(val label: String, val size: Float, val damp: Float, val preDelayMs: Float) {
    NONE("なし", 0f, 0f, 0f),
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
class Reverb(params: ReverbParams, sampleRate: Int = SAMPLE_RATE) {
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
    private val hpA = exp(-2.0 * Math.PI * 180.0 / sampleRate).toFloat() // 約180Hz 以下をカット
    private var hpX = 0f
    private var hpY = 0f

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
            // 低域カット（一次ハイパス）
            hpY = hpA * (hpY + delayed - hpX)
            hpX = delayed
            val input = hpY

            var outL = 0f
            var outR = 0f
            for (c in combL) outL += c.process(input, feedback, damp)
            for (c in combR) outR += c.process(input, feedback, damp)
            for (a in apL) outL = a.process(outL)
            for (a in apR) outR = a.process(outR)
            l[i] = dryL + outL * wet
            r[i] = dryR + outR * wet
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
