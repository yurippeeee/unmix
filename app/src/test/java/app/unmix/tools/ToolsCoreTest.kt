package app.unmix.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class ToolsCoreTest {
    @Test
    fun tunerNote() {
        val a = TunerNote.of(440f)
        assertEquals("A", a.name); assertEquals(4, a.octave); assertEquals(0f, a.cents, 0.01f)
        val e = TunerNote.of(82.41f)
        assertEquals("E", e.name); assertEquals(2, e.octave); assertTrue(abs(e.cents) < 1f)
        val sharp = TunerNote.of(445f)
        assertEquals("A", sharp.name); assertEquals(19.6f, sharp.cents, 0.5f)
        // 基準 442Hz
        assertEquals(0f, TunerNote.of(442f, 442f).cents, 0.01f)
        assertEquals(329.63f, TunerNote.hz(64), 0.05f)
    }

    @Test
    fun spectrumPeak() {
        val sa = SpectrumAnalyzer()
        val x = FloatArray(4096) { (0.5 * sin(2 * PI * 1000 * it / 44100)).toFloat() }
        val out = FloatArray(sa.bins)
        sa.analyze(x, 0, out)
        val peakBin = out.indices.maxBy { out[it] }
        val hz = sa.binHz(peakBin + 0.5f)
        println("peak bin $peakBin = ${hz}Hz level ${out[peakBin]}dB, far ${out[10]}dB")
        assertTrue(abs(hz - 1000f) / 1000f < 0.03f)
        assertTrue(out[peakBin] in -12f..0f)   // 振幅0.5 ≒ -6dB
        assertTrue(out[10] < out[peakBin] - 40)
        assertEquals(1000f, sa.peakHz(x, 0), 2f)
    }

    @Test
    fun tapTempo() {
        val t = TapTempo()
        assertNull(t.tap(0))
        var bpm: Float? = null
        for (i in 1..8) bpm = t.tap(i * 500L + if (i == 4) 40 else 0)   // 120BPM、1回だけずれた
        assertEquals(120f, bpm!!, 3f)
        // 2秒以上あくとリセット
        assertNull(t.tap(10_000))
        assertEquals(1, t.count)
    }
}
