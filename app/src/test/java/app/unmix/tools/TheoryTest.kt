package app.unmix.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TheoryTest {
    private fun scaleNames(root: Int, s: MusicScale) = s.intervals.map { Theory.noteName(root + it, root, s) }

    @Test
    fun scalesAndSpelling() {
        assertEquals(listOf("C", "D", "E", "F", "G", "A", "B"), scaleNames(0, MusicScale.MAJOR))
        assertEquals(listOf("F", "G", "A", "B♭", "C", "D", "E"), scaleNames(5, MusicScale.MAJOR))
        assertEquals(listOf("E", "F♯", "G♯", "A", "B", "C♯", "D♯"), scaleNames(4, MusicScale.MAJOR))
        assertEquals(listOf("D", "E", "F", "G", "A", "B♭", "C"), scaleNames(2, MusicScale.MINOR)) // Dm は♭系
        assertEquals(listOf("A", "C", "D", "E", "G"), scaleNames(9, MusicScale.MINOR_PENTA))
        assertEquals(listOf("1", "2", "♭3", "4", "5", "♭6", "♭7"), MusicScale.MINOR.intervals.map { Theory.degreeName(9 + it, 9) })
        assertTrue(Theory.inScale(6, 7, MusicScale.MAJOR))   // F♯ は G メジャー
        assertFalse(Theory.inScale(6, 0, MusicScale.MAJOR))
        assertEquals("B♭\n4", Theory.label(10, 5, MusicScale.MAJOR, LabelMode.BOTH))
    }

    @Test
    fun fretboard() {
        assertEquals(40, Theory.fretMidi(5, 0))   // 6弦開放 E2
        assertEquals(45, Theory.fretMidi(5, 5))   // 6弦5フレット = 5弦開放 A2
        assertEquals(Theory.fretMidi(1, 0), Theory.fretMidi(2, 4)) // 3弦4フレット = 2弦開放 B
        assertEquals(76, Theory.fretMidi(0, 12))  // 1弦12フレット E5
    }

    /** 実機と同じく 256 サンプルずつ作っても、音がちゃんと続いてから消える */
    @Test
    fun synthMakesSoundAndStops() {
        val s = NoteSynth()
        val buf = FloatArray(256)
        for (kind in NoteSynth.Kind.entries) {
            s.trigger(60, kind)
            var loudAfterHalfSec = 0f
            for (block in 0 until 44100 * 8 / 256) {
                s.render(buf, buf.size)
                val t = block * 256 / 44100f
                if (t in 0.5f..0.6f) loudAfterHalfSec = maxOf(loudAfterHalfSec, buf.maxOf { abs(it) })
            }
            println("$kind level at 0.5s = $loudAfterHalfSec")
            assertTrue("$kind still sounding at 0.5s", loudAfterHalfSec > 0.02f)
            assertEquals("$kind finished", 0, s.active)
        }
    }

    @Test
    fun tunings() {
        val half = GuitarTuning.HALF_DOWN.midis
        assertEquals(39, Theory.fretMidi(5, 0, half))            // 6弦開放 E♭2
        assertEquals("E♭", Theory.openName(half[5], true))
        assertEquals(38, Theory.fretMidi(5, 0, GuitarTuning.DROP_D.midis))
        assertEquals(GuitarTuning.HALF_DOWN, GuitarTuning.match(intArrayOf(63, 58, 54, 49, 44, 39)))
    }
}
