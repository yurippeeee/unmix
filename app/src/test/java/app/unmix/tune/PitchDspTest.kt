package app.unmix.tune

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class PitchDspTest {
    /** 倍音を含む「歌声っぽい」合成音: A4 +30セント（ビブラート±40セント）→ 無音 → C5 -40セント */
    private fun synth(): Pair<ShortArray, FloatArray> {
        val sr = SAMPLE_RATE
        val parts = listOf(Triple(69.3, 2.0, 0.4), Triple(0.0, 0.3, 0.0), Triple(71.6, 1.5, 0.0))
        val total = parts.sumOf { (it.second * sr).toInt() }
        val out = ShortArray(total * 2)
        val truthMidi = FloatArray(total / HOP + 1)
        var pos = 0
        var phase = 0.0
        for ((midi, sec, vib) in parts) {
            val n = (sec * sr).toInt()
            for (i in 0 until n) {
                val t = i.toDouble() / sr
                var v = 0.0
                if (midi > 0) {
                    val m = midi + vib * sin(2 * PI * 5.5 * t)
                    val f = 440.0 * 2.0.pow((m - 69) / 12)
                    phase += 2 * PI * f / sr
                    for (h in 1..10) v += sin(h * phase) / h * (if (h in 2..4) 1.5 else 1.0)
                    if ((pos + i) % HOP == 0) truthMidi[(pos + i) / HOP] = m.toFloat()
                }
                val s = (v * 0.15 * 32767).toInt().coerceIn(-32768, 32767).toShort()
                out[2 * (pos + i)] = s; out[2 * (pos + i) + 1] = s
            }
            pos += n
        }
        return out to truthMidi
    }

    private fun detect(stereo: ShortArray): FloatArray {
        val ds = PitchDetector.Downsampler()
        for (i in 0 until stereo.size / 2) ds.push((stereo[2 * i] + stereo[2 * i + 1]) / 65536f)
        return PitchDetector.detect(ds.result(), (stereo.size / 2).toLong())
    }

    private fun stats(f0: FloatArray, from: Int, to: Int): Pair<Float, Float> {
        val m = (from until to).filter { f0[it] > 0 }.map { PitchCorrector.hzToMidi(f0[it]) }
        val mean = m.average().toFloat()
        val sd = sqrt(m.map { (it - mean) * (it - mean) }.average()).toFloat()
        return mean to sd
    }

    @Test
    fun detectsPitch() {
        val (audio, truth) = synth()
        val f0 = detect(audio)
        var err = 0f; var sum = 0f; var n = 0
        for (i in f0.indices) if (f0[i] > 0 && truth[i] > 0 && i > 10) {
            val e = abs(PitchCorrector.hzToMidi(f0[i]) - truth[i])
            err = maxOf(err, e); sum += e; n++
        }
        println("detect: frames=$n maxErr=$err meanErr=${sum / n} (semitones)")
        assertTrue(n > 300)
        assertTrue("max err $err", err < 0.2f)
        assertTrue("mean err", sum / n < 0.05f)
        // 無音部分は無声
        assertTrue((205..225).all { f0[it] == 0f })
    }

    private fun tune(audio: ShortArray, f0: FloatArray, p: TuneParams): ShortArray {
        val ratio = PitchCorrector.ratios(f0, p)
        val out = ShortArray(audio.size)
        var w = 0
        Psola.process(audio, f0, ratio, { l, r, c ->
            for (k in 0 until c) {
                out[2 * (w + k)] = (l[k] * 32767).toInt().coerceIn(-32768, 32767).toShort()
                out[2 * (w + k) + 1] = (r[k] * 32767).toInt().coerceIn(-32768, 32767).toShort()
            }
            w += c
        })
        assertEquals(audio.size / 2, w)
        return out
    }

    @Test
    fun naturalCorrectionKeepsVibrato() {
        val (audio, _) = synth()
        val f0 = detect(audio)
        val out = tune(audio, f0, TuneParams(0, Scale.MAJOR, 1f, 120f))
        val g = detect(out)
        val (m1, sd1) = stats(f0, 30, 180)
        val (m2, sd2) = stats(g, 30, 180)
        val (n1, _) = stats(f0, 250, 360)
        val (n2, _) = stats(g, 250, 360)
        println("natural: A4 $m1±$sd1 -> $m2±$sd2, C5 $n1 -> $n2")
        assertEquals(69f, m2, 0.08f)
        assertEquals(72f, n2, 0.08f)
        assertTrue("vibrato kept", sd2 > sd1 * 0.6f)
    }

    @Test
    fun hardCorrectionFlattens() {
        val (audio, _) = synth()
        val f0 = detect(audio)
        val out = tune(audio, f0, TuneParams(0, Scale.MAJOR, 1f, 0f))
        val g = detect(out)
        val (_, sd1) = stats(f0, 30, 180)
        val (m2, sd2) = stats(g, 30, 180)
        println("hard: sd $sd1 -> $sd2, mean $m2")
        assertEquals(69f, m2, 0.08f)
        assertTrue("flattened", sd2 < sd1 * 0.45f)
    }

    @Test
    fun zeroStrengthIsTransparent() {
        val (audio, _) = synth()
        val f0 = detect(audio)
        val out = tune(audio, f0, TuneParams(0, Scale.MAJOR, 0f, 50f))
        var err = 0.0; var ref = 0.0
        for (i in audio.indices) { err += (out[i] - audio[i]).toDouble().pow(2); ref += audio[i].toDouble().pow(2) }
        val snr = 10 * kotlin.math.log10(ref / err)
        println("transparent SNR=$snr dB")
        assertTrue(snr > 20)
    }
}
