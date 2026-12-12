package app.unmix.tune

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

class LivePitchTest {
    private fun tone(midi: Double, sec: Double, amp: Double = 0.2): FloatArray {
        val f = 440.0 * 2.0.pow((midi - 69) / 12)
        return FloatArray((sec * SAMPLE_RATE).toInt()) { i ->
            val ph = 2 * PI * f * i / SAMPLE_RATE
            var v = 0.0
            for (h in 1..8) v += sin(h * ph) / h
            (v * amp).toFloat()
        }
    }

    @Test
    fun liveTrackerFollowsPitch() {
        val live = PitchDetector.Live()
        val out = mutableListOf<Float>()
        val signal = tone(69.3, 1.0) + FloatArray(SAMPLE_RATE / 2) + tone(62.0, 1.0)
        for (x in signal) live.push(x) { hz, _ -> out += hz }
        println("frames=${out.size} a=" + out.subList(10, 95).joinToString(" ") { "%.0f".format(it) } + " d=" + out.subList(165, 245).joinToString(" ") { "%.0f".format(it) })
        assertTrue(kotlin.math.abs(signal.size / HOP - out.size) <= 6)
        val a = out.subList(10, 95).map { PitchCorrector.hzToMidi(it) }
        assertTrue(a.all { kotlin.math.abs(it - 69.3f) < 0.1f })
        assertTrue(out.subList(115, 145).all { it == 0f }) // 無音
        val d = out.subList(165, 245).map { PitchCorrector.hzToMidi(it) }
        assertTrue(d.all { kotlin.math.abs(it - 62f) < 0.1f })
    }

    @Test
    fun keyCheck() {
        val hz = { m: Float -> PitchCorrector.midiToHz(m) }
        val a = NoteCheck.of(hz(69.2f), 0, Scale.MAJOR)   // A4 +20セント, Cメジャー
        assertEquals(69, a.nearest); assertEquals(20f, a.cents, 0.5f); assertTrue(a.inKey)
        assertEquals("A4", NoteCheck.name(a.nearest))
        val fs = NoteCheck.of(hz(66.1f), 0, Scale.MAJOR)  // F#4 はCメジャー外
        assertFalse(fs.inKey)
        assertEquals("F#4", NoteCheck.name(fs.nearest))
        assertTrue(fs.nearestInKey == 65 || fs.nearestInKey == 67)
        assertTrue(NoteCheck.of(hz(66f), 7, Scale.MAJOR).inKey) // Gメジャーなら F# はキー内
        assertEquals("C-1", NoteCheck.name(0))
    }
}
