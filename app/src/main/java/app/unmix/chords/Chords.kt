package app.unmix.chords

val NOTE_NAMES = arrayOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")

/** 判定するコードの種類。prior は判定時の補正（シンプルなコードを優先する）。 */
enum class Quality(val suffix: String, val intervals: IntArray, val prior: Float) {
    MAJ("", intArrayOf(0, 4, 7), 0f),
    MIN("m", intArrayOf(0, 3, 7), 0f),
    DOM7("7", intArrayOf(0, 4, 7, 10), -0.02f),
    MAJ7("maj7", intArrayOf(0, 4, 7, 11), -0.03f),
    MIN7("m7", intArrayOf(0, 3, 7, 10), -0.02f),
    SUS4("sus4", intArrayOf(0, 5, 7), -0.04f),
    SUS2("sus2", intArrayOf(0, 2, 7), -0.05f),
    DIM("dim", intArrayOf(0, 3, 6), -0.05f),
    AUG("aug", intArrayOf(0, 4, 8), -0.06f),
}

data class Chord(val root: Int, val quality: Quality) {
    val name: String get() = NOTE_NAMES[root] + quality.suffix
    /** 構成音（ルートから順に） */
    val notes: List<String> get() = quality.intervals.map { NOTE_NAMES[(root + it) % 12] }
    val pitchClasses: Set<Int> get() = quality.intervals.map { (root + it) % 12 }.toSet()
}

/** chord == null はノーコード（無音など） */
data class ChordSegment(val startMs: Long, val endMs: Long, val chord: Chord?)

/**
 * ギターの押さえ方。frets は 6弦→1弦 の順、-1 はミュート、0 は開放。
 * barre はセーハするフレット（なければ null）。
 */
class Voicing(val frets: IntArray, val barre: Int?) {
    val baseFret: Int
        get() {
            val pressed = frets.filter { it > 0 }
            return if (pressed.isEmpty() || pressed.max() <= 4) 1 else pressed.min()
        }
}

object GuitarVoicings {
    /** 開放弦の音（6弦→1弦）: E A D G B E */
    val TUNING = intArrayOf(4, 9, 2, 7, 11, 4)

    private val OPEN: Map<String, IntArray> = mapOf(
        "C" to intArrayOf(-1, 3, 2, 0, 1, 0),
        "D" to intArrayOf(-1, -1, 0, 2, 3, 2),
        "E" to intArrayOf(0, 2, 2, 1, 0, 0),
        "G" to intArrayOf(3, 2, 0, 0, 0, 3),
        "A" to intArrayOf(-1, 0, 2, 2, 2, 0),
        "Am" to intArrayOf(-1, 0, 2, 2, 1, 0),
        "Dm" to intArrayOf(-1, -1, 0, 2, 3, 1),
        "Em" to intArrayOf(0, 2, 2, 0, 0, 0),
        "C7" to intArrayOf(-1, 3, 2, 3, 1, 0),
        "D7" to intArrayOf(-1, -1, 0, 2, 1, 2),
        "E7" to intArrayOf(0, 2, 0, 1, 0, 0),
        "G7" to intArrayOf(3, 2, 0, 0, 0, 1),
        "A7" to intArrayOf(-1, 0, 2, 0, 2, 0),
        "B7" to intArrayOf(-1, 2, 1, 2, 0, 2),
        "Cmaj7" to intArrayOf(-1, 3, 2, 0, 0, 0),
        "Dmaj7" to intArrayOf(-1, -1, 0, 2, 2, 2),
        "Emaj7" to intArrayOf(0, 2, 1, 1, 0, 0),
        "Fmaj7" to intArrayOf(-1, -1, 3, 2, 1, 0),
        "Gmaj7" to intArrayOf(3, 2, 0, 0, 0, 2),
        "Amaj7" to intArrayOf(-1, 0, 2, 1, 2, 0),
        "Am7" to intArrayOf(-1, 0, 2, 0, 1, 0),
        "Dm7" to intArrayOf(-1, -1, 0, 2, 1, 1),
        "Em7" to intArrayOf(0, 2, 0, 0, 0, 0),
        "Asus4" to intArrayOf(-1, 0, 2, 2, 3, 0),
        "Dsus4" to intArrayOf(-1, -1, 0, 2, 3, 3),
        "Esus4" to intArrayOf(0, 2, 2, 2, 0, 0),
        "Asus2" to intArrayOf(-1, 0, 2, 2, 0, 0),
        "Dsus2" to intArrayOf(-1, -1, 0, 2, 3, 0),
    )

    // セーハの形（フレットはセーハ位置からの相対値）
    private val E_SHAPE: Map<Quality, IntArray> = mapOf(
        Quality.MAJ to intArrayOf(0, 2, 2, 1, 0, 0),
        Quality.MIN to intArrayOf(0, 2, 2, 0, 0, 0),
        Quality.DOM7 to intArrayOf(0, 2, 0, 1, 0, 0),
        Quality.MAJ7 to intArrayOf(0, -1, 1, 1, 0, -1),
        Quality.MIN7 to intArrayOf(0, 2, 0, 0, 0, 0),
        Quality.SUS4 to intArrayOf(0, 2, 2, 2, 0, 0),
        Quality.DIM to intArrayOf(0, 1, 2, 0, -1, -1),
        Quality.AUG to intArrayOf(0, 3, 2, 1, 1, 0),
    )
    private val A_SHAPE: Map<Quality, IntArray> = mapOf(
        Quality.MAJ to intArrayOf(-1, 0, 2, 2, 2, 0),
        Quality.MIN to intArrayOf(-1, 0, 2, 2, 1, 0),
        Quality.DOM7 to intArrayOf(-1, 0, 2, 0, 2, 0),
        Quality.MAJ7 to intArrayOf(-1, 0, 2, 1, 2, 0),
        Quality.MIN7 to intArrayOf(-1, 0, 2, 0, 1, 0),
        Quality.SUS4 to intArrayOf(-1, 0, 2, 2, 3, 0),
        Quality.SUS2 to intArrayOf(-1, 0, 2, 2, 0, 0),
        Quality.DIM to intArrayOf(-1, 0, 1, 2, 1, -1),
        Quality.AUG to intArrayOf(-1, 0, 3, 2, 2, 1),
    )

    fun voicing(chord: Chord): Voicing {
        OPEN[chord.name]?.let { return Voicing(it, null) }
        val candidates = buildList {
            E_SHAPE[chord.quality]?.let { add(Pair((chord.root - 4 + 12) % 12, it)) }
            A_SHAPE[chord.quality]?.let { add(Pair((chord.root - 9 + 12) % 12, it)) }
        }
        val (fret, shape) = candidates.minBy { it.first }
        val frets = IntArray(6) { if (shape[it] < 0) -1 else shape[it] + fret }
        return Voicing(frets, if (fret > 0) fret else null)
    }
}
