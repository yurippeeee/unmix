package app.unmix.tune

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sign

/** 張り上げた声で起きやすいオクターブ誤りの確認 */
class BeltingPitchTest {
    private fun detect(x: FloatArray): FloatArray {
        val ds = PitchDetector.Downsampler()
        for (v in x) ds.push(v)
        return PitchDetector.detect(ds.result(), x.size.toLong())
    }

    /** 720Hz の高い声。途中 0.5〜0.7 秒だけ振動が1回おきに揺れて、周期が倍（360Hz 相当）に見える */
    @Test
    fun periodDoublingStaysOnTheSungNote() {
        val sr = SAMPLE_RATE
        val x = FloatArray(sr * 3 / 2) { i ->
            val t = i.toDouble() / sr
            var v = 0.0
            for (h in 1..6) v += sin(2 * PI * 720 * h * t) / h
            if (t in 0.5..0.7) v *= 1 + 0.6 * sign(sin(2 * PI * 360 * t))
            (v * 0.2).toFloat()
        }
        val f0 = detect(x)
        val voiced = (10 until f0.size - 10).filter { f0[it] > 0 }
        val off = voiced.count { abs(PitchCorrector.hzToMidi(f0[it]) - PitchCorrector.hzToMidi(720f)) > 1f }
        println("period doubling: voiced=${voiced.size} off=$off  around=" +
            (45..75).joinToString(" ") { if (f0[it] > 0) "%.0f".format(f0[it]) else "-" })
        assertTrue(voiced.size > 120)
        assertTrue("off-note frames $off", off <= 3)
    }

    /** 2倍音がとても強い（基音が弱い）低めの声でも、1オクターブ上に間違えない */
    @Test
    fun strongSecondHarmonicLowVoice() {
        val sr = SAMPLE_RATE
        val amps = doubleArrayOf(0.25, 1.0, 0.5, 0.35, 0.2, 0.1)
        val x = FloatArray(sr) { i ->
            val t = i.toDouble() / sr
            var v = 0.0
            for (h in amps.indices) v += amps[h] * sin(2 * PI * 220 * (h + 1) * t)
            (v * 0.2).toFloat()
        }
        val f0 = detect(x)
        val voiced = (10 until f0.size - 10).filter { f0[it] > 0 }
        val off = voiced.count { abs(PitchCorrector.hzToMidi(f0[it]) - 57f) > 0.5f }
        println("strong H2: voiced=${voiced.size} off=$off sample=${f0[50]}")
        assertTrue(voiced.size > 70)
        assertTrue("off-note frames $off", off == 0)
    }
}
