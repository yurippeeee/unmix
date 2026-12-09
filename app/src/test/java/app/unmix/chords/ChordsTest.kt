package app.unmix.chords

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

class ChordsTest {
    private fun pcs(vararg names: String) = names.map { NOTE_NAMES.indexOf(it) }.toSet()

    @Test
    fun namesChordsFromNotes() {
        fun n(bass: String, vararg notes: String) = ChordNamer.name(pcs(*notes), NOTE_NAMES.indexOf(bass))?.name
        assertEquals("C", n("C", "C", "E", "G"))
        assertEquals("C/E", n("E", "C", "E", "G"))
        assertEquals("Cadd9", n("C", "C", "D", "E", "G"))
        assertEquals("C6", n("C", "C", "E", "G", "A"))
        assertEquals("Am7", n("A", "A", "C", "E", "G"))
        assertEquals("Bm7b5", n("B", "B", "D", "F", "A"))
        assertEquals("G5", n("G", "G", "D"))
        assertEquals("E7(#9)", n("E", "E", "Ab", "B", "D", "G"))
        assertEquals("C7", n("C", "C", "E", "Bb")) // 5度省略
    }

    @Test
    fun findsPlayableVoicingForEveryBasicChord() {
        for (chord in ChordAnalyzer.CHORDS) {
            val v = GuitarVoicings.forNotes(chord.pitchClasses, chord.root)
            assertNotNull(chord.name, v)
            val p = v!!.pitchClasses()
            assertEquals("${chord.name}: ${v.frets.toList()} bass", chord.root, p.first())
            assertEquals("${chord.name}: ${v.frets.toList()} notes", chord.pitchClasses, p.toSet())
        }
    }

    @Test
    fun findsVoicingForExtendedAndSlashChords() {
        val cases = listOf(
            pcs("C", "D", "E", "G") to NOTE_NAMES.indexOf("C"),   // Cadd9
            pcs("C", "E", "G") to NOTE_NAMES.indexOf("E"),        // C/E
            pcs("B", "D", "F", "A") to NOTE_NAMES.indexOf("B"),   // Bm7b5
            pcs("F", "A", "C", "E", "G") to NOTE_NAMES.indexOf("F"), // Fmaj9
            pcs("C", "C#", "D") to NOTE_NAMES.indexOf("C"),       // クラスタ
        )
        for ((notes, bass) in cases) {
            val v = GuitarVoicings.forNotes(notes, bass)
            assertNotNull(v)
            val p = v!!.pitchClasses()
            println("${notes.map { NOTE_NAMES[it] }} / ${NOTE_NAMES[bass]} -> ${v.frets.toList()}")
            assertEquals(bass, p.first())
            assertTrue(notes.containsAll(p))
            assertTrue("too many missing", notes.count { it !in p } <= 1)
        }
    }

    private fun synth(chords: List<List<Int>>, sec: Int): FloatArray {
        val sr = ChordAnalyzer.SAMPLE_RATE
        val signal = FloatArray(chords.size * sec * sr)
        for ((idx, midis) in chords.withIndex()) {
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
        return signal
    }

    /** 倍音つきの和音を合成して、構成音とコード名が当たるか確認 */
    @Test
    fun detectsSynthesizedProgression() {
        // C, Am, F, G7, Cadd9, C/E
        val guitar = listOf(
            listOf(60, 64, 67), listOf(57, 60, 64), listOf(53, 57, 60, 65), listOf(55, 59, 62, 65),
            listOf(60, 62, 64, 67), listOf(60, 64, 67),
        )
        val bass = listOf(36, 45, 41, 43, 36, 40).map { listOf(it) }
        val sec = 3
        val (chroma, rms) = ChordAnalyzer.chromaOf(synth(guitar, sec))
        val (bassChroma, _) = ChordAnalyzer.chromaOf(synth(bass, sec), bass = true)
        val segs = ChordAnalyzer.decode(chroma, bassChroma, rms)
        println(segs.joinToString { "${it.displayName}${it.notes.map { n -> NOTE_NAMES[n] }}@${it.startMs}-${it.endMs}" })
        assertEquals(listOf("C", "Am", "F", "G7", "Cadd9", "C/E"), segs.filter { !it.isSilent }.map { it.displayName })
    }
}
