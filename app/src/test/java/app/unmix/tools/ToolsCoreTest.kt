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

    /** クリックがサンプル単位で正確な間隔で並び、小節の頭にアクセントが付く */
    @Test
    fun metronomeTiming() {
        val m = MetronomeEngine(44100)
        m.settings = MetronomeSettings(bpm = 120f, beatsPerBar = 3, subdivision = 2)
        val buf = FloatArray(1000)
        repeat(300) { m.render(buf, buf.size) }   // 約6.8秒（ブロックの区切りに関係なく正確か）
        val clicks = m.history.reversed()
        val gaps = clicks.zipWithNext { a, b -> b.frame - a.frame }.distinct()
        println("clicks=${clicks.size} gaps=$gaps")
        assertTrue(gaps.all { it == 11025L })             // 120BPM の8分 = 0.25秒
        assertEquals(listOf(0 to 0, 0 to 1, 1 to 0, 1 to 1, 2 to 0, 2 to 1, 0 to 0), clicks.take(7).map { it.beat to it.sub })
        // 拍頭の音（アクセント）は刻みより大きい
        val m2 = MetronomeEngine(44100)
        m2.settings = MetronomeSettings(bpm = 60f, beatsPerBar = 4, subdivision = 2)
        val big = FloatArray(44100 * 2)
        m2.render(big, big.size)
        val head = (0 until 1000).maxOf { abs(big[it]) }
        val subClick = (22050 until 23050).maxOf { abs(big[it]) }
        val beat2 = (44100 until 45100).maxOf { abs(big[it]) }
        assertTrue(head > beat2 && beat2 > subClick)
        // テンポを変えると次のクリックから反映
        m.settings = m.settings.copy(bpm = 60f, subdivision = 1)
        val before = m.history.first().frame
        repeat(100) { m.render(buf, buf.size) }
        val after = m.history.reversed().filter { it.frame > before }.map { it.frame }
        assertEquals(11025L, after[0] - before)          // 変更前に予約済みの1回
        assertEquals(44100L, after[1] - after[0])
    }
}
