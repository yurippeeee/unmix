package app.unmix.chords

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

class ChordsTest {
    @Test
    fun everyVoicingPlaysOnlyChordTonesWithRootInBass() {
        for (chord in ChordAnalyzer.CHORDS) {
            val v = GuitarVoicings.voicing(chord)
            val sounding = (0 until 6).filter { v.frets[it] >= 0 }
            val pcs = sounding.map { (GuitarVoicings.TUNING[it] + v.frets[it]) % 12 }
            assertTrue("${chord.name}: ${v.frets.toList()} has non-chord tones", chord.pitchClasses.containsAll(pcs))
            assertEquals("${chord.name}: bass note", chord.root, pcs.first())
            val third = (chord.root + chord.quality.intervals[1]) % 12
            assertTrue("${chord.name}: missing 3rd/sus", third in pcs)
            assertTrue("${chord.name}: fret range", sounding.all { v.frets[it] <= 15 })
        }
    }

    /** 倍音つきの和音を合成して、コード進行が当たるか確認 */
    @Test
    fun detectsSynthesizedProgression() {
        val sr = ChordAnalyzer.SAMPLE_RATE
        val prog = listOf(
            Chord(0, Quality.MAJ),   // C
            Chord(9, Quality.MIN),   // Am
            Chord(5, Quality.MAJ),   // F
            Chord(7, Quality.DOM7),  // G7
        )
        val sec = 3
        val signal = FloatArray(prog.size * sec * sr)
        for ((idx, ch) in prog.withIndex()) {
            // ルートは低め、構成音は 4 オクターブ目付近
            val midis = ch.quality.intervals.map { 60 + ch.root + it } + (48 + ch.root)
            for (i in 0 until sec * sr) {
                val t = i.toDouble() / sr
                var v = 0.0
                for (m in midis) {
                    val f = 440.0 * 2.0.pow((m - 69) / 12.0)
                    for (h in 1..4) v += sin(2 * PI * f * h * t) / (h * h)
                }
                signal[idx * sec * sr + i] = (v * 0.05).toFloat()
            }
        }
        val (chroma, rms) = ChordAnalyzer.chromaOf(signal)
        val segs = ChordAnalyzer.decode(chroma, null, rms)
        println(segs.joinToString { "${it.chord?.name ?: "N.C."}@${it.startMs}-${it.endMs}" })
        val names = segs.mapNotNull { it.chord?.name }
        assertEquals(listOf("C", "Am", "F", "G7"), names)
        // 境界が ±0.5 秒以内
        val boundaries = segs.filter { it.chord != null }.drop(1).map { it.startMs }
        for ((k, b) in boundaries.withIndex()) {
            assertTrue("boundary $b", kotlin.math.abs(b - (k + 1) * sec * 1000L) < 500)
        }
    }
}
