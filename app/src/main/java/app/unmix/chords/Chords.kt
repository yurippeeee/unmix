package app.unmix.chords

val NOTE_NAMES = arrayOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")

/** 区間の境界を決めるための基本コード（Viterbi 用）。prior はシンプルなコードを優先する補正。 */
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
    val pitchClasses: Set<Int> get() = quality.intervals.map { (root + it) % 12 }.toSet()
}

/** 構成音から付けたコード名。bass がルートと違えば分数コード（C/E など）。 */
data class ChordLabel(val root: Int, val suffix: String, val bass: Int) {
    val name: String get() = NOTE_NAMES[root] + suffix + if (bass != root) "/" + NOTE_NAMES[bass] else ""
}

/**
 * 1区間の解析結果。notes は実際に鳴っている音名（先頭がいちばん低い音＝ベース）。
 * notes が空なら無音（N.C.）。label が null なら名前の付かない和音。
 */
data class ChordSegment(val startMs: Long, val endMs: Long, val notes: List<Int>, val label: ChordLabel?) {
    val isSilent get() = notes.isEmpty()
    val displayName get() = when {
        isSilent -> "N.C."
        label != null -> label.name
        else -> "?"
    }
}

/** 構成音の組み合わせからコード名を付ける */
object ChordNamer {
    /** 和音の種類（ルートからの音程の集合）。前にあるものほど優先。 */
    private val TYPES: List<Pair<String, Set<Int>>> = listOf(
        "" to setOf(0, 4, 7),
        "m" to setOf(0, 3, 7),
        "5" to setOf(0, 7),
        "7" to setOf(0, 4, 7, 10),
        "m7" to setOf(0, 3, 7, 10),
        "maj7" to setOf(0, 4, 7, 11),
        "sus4" to setOf(0, 5, 7),
        "sus2" to setOf(0, 2, 7),
        "6" to setOf(0, 4, 7, 9),
        "m6" to setOf(0, 3, 7, 9),
        "add9" to setOf(0, 2, 4, 7),
        "madd9" to setOf(0, 2, 3, 7),
        "7sus4" to setOf(0, 5, 7, 10),
        "dim" to setOf(0, 3, 6),
        "m7b5" to setOf(0, 3, 6, 10),
        "dim7" to setOf(0, 3, 6, 9),
        "aug" to setOf(0, 4, 8),
        "mM7" to setOf(0, 3, 7, 11),
        "9" to setOf(0, 2, 4, 7, 10),
        "m9" to setOf(0, 2, 3, 7, 10),
        "maj9" to setOf(0, 2, 4, 7, 11),
        "7(b9)" to setOf(0, 1, 4, 7, 10),
        "7(#9)" to setOf(0, 3, 4, 7, 10),
        "add11" to setOf(0, 4, 5, 7),
        "m11" to setOf(0, 2, 3, 5, 7, 10),
        "13" to setOf(0, 4, 7, 9, 10),
    )

    fun name(pcs: Set<Int>, bass: Int): ChordLabel? {
        if (pcs.isEmpty()) return null
        var best: ChordLabel? = null
        var bestScore = Int.MIN_VALUE
        for (root in pcs) {
            val rel = pcs.map { (it - root + 12) % 12 }.toSet()
            for ((i, t) in TYPES.withIndex()) {
                val (suffix, iv) = t
                val score = when {
                    rel == iv -> 100
                    // 5度の省略（3和音以外）
                    iv.size >= 4 && 7 in iv && 7 !in rel && rel == iv - 7 -> 60
                    else -> continue
                } + (if (root == bass) 30 else 0) - i
                if (score > bestScore) {
                    bestScore = score
                    best = ChordLabel(root, suffix, bass)
                }
            }
        }
        return best
    }
}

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

    fun pitchClasses(): List<Int> = (0 until 6).filter { frets[it] >= 0 }.map { (GuitarVoicings.TUNING[it] + frets[it]) % 12 }
}

object GuitarVoicings {
    /** 開放弦の音（6弦→1弦）: E A D G B E */
    val TUNING = intArrayOf(4, 9, 2, 7, 11, 4)

    // よく使う形（そのまま一致すれば優先して使う）
    private val COMMON: List<IntArray> = listOf(
        intArrayOf(-1, 3, 2, 0, 1, 0), intArrayOf(-1, -1, 0, 2, 3, 2), intArrayOf(0, 2, 2, 1, 0, 0),
        intArrayOf(3, 2, 0, 0, 0, 3), intArrayOf(-1, 0, 2, 2, 2, 0), intArrayOf(-1, 0, 2, 2, 1, 0),
        intArrayOf(-1, -1, 0, 2, 3, 1), intArrayOf(0, 2, 2, 0, 0, 0), intArrayOf(-1, 3, 2, 3, 1, 0),
        intArrayOf(-1, -1, 0, 2, 1, 2), intArrayOf(0, 2, 0, 1, 0, 0), intArrayOf(3, 2, 0, 0, 0, 1),
        intArrayOf(-1, 0, 2, 0, 2, 0), intArrayOf(-1, 2, 1, 2, 0, 2), intArrayOf(-1, 3, 2, 0, 0, 0),
        intArrayOf(-1, -1, 0, 2, 2, 2), intArrayOf(0, 2, 1, 1, 0, 0), intArrayOf(-1, -1, 3, 2, 1, 0),
        intArrayOf(3, 2, 0, 0, 0, 2), intArrayOf(-1, 0, 2, 1, 2, 0), intArrayOf(-1, 0, 2, 0, 1, 0),
        intArrayOf(-1, -1, 0, 2, 1, 1), intArrayOf(0, 2, 0, 0, 0, 0), intArrayOf(-1, 0, 2, 2, 3, 0),
        intArrayOf(-1, -1, 0, 2, 3, 3), intArrayOf(0, 2, 2, 2, 0, 0), intArrayOf(-1, 0, 2, 2, 0, 0),
        intArrayOf(-1, -1, 0, 2, 3, 0), intArrayOf(-1, 3, 2, 0, 3, 0), intArrayOf(-1, 3, 2, 0, 3, 3),
        intArrayOf(3, 0, 0, 0, 0, 3), intArrayOf(0, 2, 2, 0, 0, 2), intArrayOf(-1, 0, 2, 2, 0, 2),
    )

    /**
     * 構成音から押さえ方を探す。
     * @param pcs 鳴らしたい音名（すべて含めるのが目標。5音以上なら一部省略することがある）
     * @param bass いちばん低い弦で鳴らす音
     */
    fun forNotes(pcs: Set<Int>, bass: Int): Voicing? {
        if (pcs.isEmpty()) return null
        val all = pcs + bass
        COMMON.firstOrNull { shape ->
            val v = Voicing(shape, null)
            val p = v.pitchClasses()
            p.toSet() == all && p.first() == bass
        }?.let { return Voicing(it, null) }

        var best: IntArray? = null
        var bestScore = Double.NEGATIVE_INFINITY
        val cur = IntArray(6)
        for (start in 1..12) {
            val window = start..(start + 3)
            fun options(s: Int): List<Int> = buildList {
                add(-1)
                if (TUNING[s] % 12 in all) add(0)
                for (f in window) if ((TUNING[s] + f) % 12 in all) add(f)
            }
            val opts = Array(6) { options(it) }
            fun dfs(s: Int) {
                if (s == 6) {
                    val sc = score(cur, all, bass)
                    if (sc > bestScore) { bestScore = sc; best = cur.copyOf() }
                    return
                }
                for (o in opts[s]) { cur[s] = o; dfs(s + 1) }
            }
            dfs(0)
        }
        val b = best ?: return null
        if (bestScore == Double.NEGATIVE_INFINITY) return null
        val pressed = b.filter { it > 0 }
        val minF = pressed.minOrNull()
        val barre = if (minF != null && pressed.count { it == minF } >= 2 && b.indexOfFirst { it == minF }.let { first ->
                (first until 6).all { b[it] >= minF }
            }) minF else null
        return Voicing(b, barre)
    }

    private fun score(f: IntArray, all: Set<Int>, bass: Int): Double {
        val sounding = (0 until 6).filter { f[it] >= 0 }
        if (sounding.size < minOf(3, all.size)) return Double.NEGATIVE_INFINITY
        val first = sounding.first()
        // ミュートは低音側のみ（途中のミュートは1本まで）
        val innerMutes = (first until 6).count { f[it] < 0 }
        if (innerMutes > 1) return Double.NEGATIVE_INFINITY
        if ((TUNING[first] + f[first]) % 12 != bass) return Double.NEGATIVE_INFINITY
        // 指の本数（最低フレットはセーハ可とみなす）
        val pressed = sounding.filter { f[it] > 0 }
        val minF = pressed.minOfOrNull { f[it] } ?: 0
        val fingers = if (pressed.count { f[it] == minF } >= 2 && (first until 6).all { f[it] >= minF })
            1 + pressed.count { f[it] > minF } else pressed.size
        if (fingers > 4) return Double.NEGATIVE_INFINITY
        val span = if (pressed.isEmpty()) 0 else pressed.maxOf { f[it] } - minF
        if (span > 3) return Double.NEGATIVE_INFINITY

        val got = sounding.map { (TUNING[it] + f[it]) % 12 }.toSet()
        val missing = all.count { it !in got }
        return -missing * 10.0 + sounding.size * 1.5 - innerMutes * 2 - minF * 0.3 -
            span * 0.5 + sounding.count { f[it] == 0 } * 0.3
    }
}
