package app.unmix.tune

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class ReverbTest {
    private fun impulseTail(p: ReverbParams, seconds: Float = 4f): FloatArray {
        val n = (seconds * SAMPLE_RATE).toInt()
        val l = FloatArray(n); val r = FloatArray(n)
        l[0] = 1f; r[0] = 1f
        Reverb(p).process(l, r, n)
        l[0] -= 1f // 原音を除いて残響だけにする
        return l
    }

    private fun rms(x: FloatArray, fromSec: Float, toSec: Float): Float {
        val a = (fromSec * SAMPLE_RATE).toInt(); val b = (toSec * SAMPLE_RATE).toInt()
        var s = 0.0
        for (i in a until b) s += x[i] * x[i]
        return sqrt(s / (b - a)).toFloat()
    }

    @Test
    fun noneIsTransparent() {
        val l = FloatArray(1000) { (it % 37) / 37f - 0.5f }
        val r = l.copyOf()
        val l0 = l.copyOf()
        Reverb(ReverbParams(ReverbPreset.NONE)).process(l, r, l.size)
        assertArrayEquals(l0, l, 0f)
        Reverb(ReverbParams(ReverbPreset.HALL, mix = 0f)).process(l, r, l.size)
        assertArrayEquals(l0, l, 0f)
    }

    @Test
    fun tailDecaysAndLongerIsLonger() {
        for (preset in ReverbPreset.entries.filter { it != ReverbPreset.NONE }) {
            val t = impulseTail(ReverbParams(preset, mix = 1f))
            val early = rms(t, 0.05f, 0.3f)
            val late = rms(t, 2.5f, 3f)
            println("$preset early=$early late=$late")
            assertTrue("$preset has tail", early > 1e-4f)
            assertTrue("$preset decays", late < early * 0.3f)
            assertTrue(t.all { it.isFinite() })
        }
        val short = impulseTail(ReverbParams(ReverbPreset.HALL, mix = 1f, length = 0f))
        val long = impulseTail(ReverbParams(ReverbPreset.HALL, mix = 1f, length = 1f))
        val rs = rms(short, 1f, 1.5f) / rms(short, 0.05f, 0.3f)
        val rl = rms(long, 1f, 1.5f) / rms(long, 0.05f, 0.3f)
        println("decay ratio short=$rs long=$rl")
        assertTrue(rl > rs * 1.5f)
    }

    @Test
    fun preDelayDelaysTail() {
        val t = impulseTail(ReverbParams(ReverbPreset.BIG_HALL, mix = 1f), 1f)
        val first = t.indexOfFirst { abs(it) > 1e-7f }
        assertTrue("first reflection at $first", first >= 45 * SAMPLE_RATE / 1000)
    }

    @Test
    fun stableOnLoudNoise() {
        val n = 10 * SAMPLE_RATE
        val rnd = java.util.Random(1)
        val l = FloatArray(n) { (rnd.nextFloat() * 2 - 1) * 0.9f }
        val r = FloatArray(n) { (rnd.nextFloat() * 2 - 1) * 0.9f }
        Reverb(ReverbParams(ReverbPreset.BIG_HALL, mix = 1f, length = 1f)).process(l, r, n)
        val peak = l.maxOf { abs(it) }
        println("peak=$peak")
        assertTrue(l.all { it.isFinite() } && peak < 4f)
    }

    /** ライブ: 歌っている間は響きが下がり、止めた後の余韻はダッキングなしと同程度に残る */
    @Test
    fun liveDucksWhileSinging() {
        fun wet(duck: Float): FloatArray {
            val n = 3 * SAMPLE_RATE
            val l = FloatArray(n) { i -> if (i < SAMPLE_RATE) (kotlin.math.sin(2 * Math.PI * 330 * i / SAMPLE_RATE) * 0.3).toFloat() else 0f }
            val dry = l.copyOf()
            val r = l.copyOf()
            Reverb(ReverbParams(ReverbPreset.LIVE, mix = 1f), duck = duck).process(l, r, n)
            return FloatArray(n) { l[it] - dry[it] }
        }
        val ducked = wet(ReverbPreset.LIVE.duck)
        val plain = wet(0f)
        val during = rms(ducked, 0.5f, 1f) / rms(plain, 0.5f, 1f)
        val after = rms(ducked, 1.6f, 2f) / rms(plain, 1.6f, 2f)
        println("live duck: during=$during after=$after")
        assertTrue("ducked while singing", during < 0.6f)
        assertTrue("tail blooms after", after > 0.7f)
    }
}
