package app.unmix.tune

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.pow

/** 張り上げた声で起きやすいオクターブ誤りの確認 */
class BeltingPitchTest {
    private fun detect(x: FloatArray): FloatArray {
        val ds = PitchDetector.Downsampler()
        for (v in x) ds.push(v)
        return PitchDetector.detect(ds.result(), x.size.toLong())
    }

    private fun harmonicTone(f0: Double, ampsDb: DoubleArray, sec: Double = 1.5) = FloatArray((SAMPLE_RATE * sec).toInt()) { i ->
        val t = i.toDouble() / SAMPLE_RATE
        var v = 0.0
        for (h in ampsDb.indices) v += 10.0.pow(ampsDb[h] / 20) * sin(2 * PI * f0 * (h + 1) * t + h)
        (v * 0.15).toFloat()
    }

    private fun offFrames(f0: FloatArray, expectHz: Float): Pair<Int, Int> {
        val voiced = (10 until f0.size - 10).filter { f0[it] > 0 }
        return voiced.size to voiced.count { abs(PitchCorrector.hzToMidi(f0[it]) - PitchCorrector.hzToMidi(expectHz)) > 0.5f }
    }

    /**
     * 男性の張り上げ（F4 = 349Hz）。喉の響きが2倍音に重なり、2倍音が基音より 19dB 強い
     * （送ってもらった録音の張り上げ部分と同じバランス）。1オクターブ上に間違えない
     */
    @Test
    fun maleBeltWithDominantSecondHarmonic() {
        val f0 = detect(harmonicTone(349.2, doubleArrayOf(-19.0, 0.0, -27.0, -8.0, -20.0, -15.0)))
        val (n, off) = offFrames(f0, 349.2f)
        println("male belt: voiced=$n off=$off sample=${f0[60]}")
        assertTrue(n > 120)
        assertTrue("off-note frames $off", off <= 2)
    }

    /** 半分の高さの成分が無い高い声（女性の高音など 720Hz）は、そのまま高い音として取る */
    @Test
    fun highVoiceWithoutSubharmonics() {
        val f0 = detect(harmonicTone(720.0, doubleArrayOf(0.0, -6.0, -12.0, -18.0)))
        val (n, off) = offFrames(f0, 720f)
        println("high voice: voiced=$n off=$off sample=${f0[60]}")
        assertTrue(n > 120)
        assertTrue("off-note frames $off", off <= 2)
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

    /** 歌い出しで1オクターブ上にずれた短い区間は直し、前後から自然につながる高音はそのまま */
    @Test
    fun fixesIsolatedOctaveRuns() {
        val hz = { m: Float -> PitchCorrector.midiToHz(m) }
        val f0 = FloatArray(700)
        for (k in 0 until 200) f0[k] = hz(65f)            // F4
        for (k in 215 until 275) f0[k] = hz(77f)          // 無音後に F5（誤り: 本当は F4）
        for (k in 290 until 450) f0[k] = hz(63f)          // Eb4
        for (k in 450 until 520) f0[k] = hz(63f + (k - 450) * 0.13f) // Eb4 → C5 にずり上げ（本物）
        for (k in 520 until 600) f0[k] = hz(72f)          // C5（本物の最高音）
        val out = PitchDetector.fixOctaveRuns(f0)
        assertTrue("isolated F5 fixed", abs(PitchCorrector.hzToMidi(out[240]) - 65f) < 0.01f)
        assertTrue("real C5 kept", abs(PitchCorrector.hzToMidi(out[560]) - 72f) < 0.01f)
        assertTrue("F4 kept", abs(PitchCorrector.hzToMidi(out[100]) - 65f) < 0.01f)
    }
}
