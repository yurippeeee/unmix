package app.unmix.tools

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** スケール（主音からの半音数） */
enum class MusicScale(val label: String, val intervals: IntArray) {
    MAJOR("メジャー", intArrayOf(0, 2, 4, 5, 7, 9, 11)),
    MINOR("マイナー", intArrayOf(0, 2, 3, 5, 7, 8, 10)),
    HARMONIC_MINOR("ハーモニックマイナー", intArrayOf(0, 2, 3, 5, 7, 8, 11)),
    MELODIC_MINOR("メロディックマイナー", intArrayOf(0, 2, 3, 5, 7, 9, 11)),
    MAJOR_PENTA("メジャーペンタ", intArrayOf(0, 2, 4, 7, 9)),
    MINOR_PENTA("マイナーペンタ", intArrayOf(0, 3, 5, 7, 10)),
    BLUES("ブルース", intArrayOf(0, 3, 5, 6, 7, 10)),
    DORIAN("ドリアン", intArrayOf(0, 2, 3, 5, 7, 9, 10)),
    MIXOLYDIAN("ミクソリディアン", intArrayOf(0, 2, 4, 5, 7, 9, 10)),
    CHROMATIC("全音（クロマチック）", IntArray(12) { it });

    /** マイナー系か（♭表記の判定に使う） */
    val minorLike get() = 3 in intervals && 4 !in intervals
}

enum class LabelMode(val label: String) { NOTE("音名"), DEGREE("ディグリー"), BOTH("両方") }

object Theory {
    private val SHARPS = arrayOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")
    private val FLATS = arrayOf("C", "D♭", "D", "E♭", "E", "F", "G♭", "G", "A♭", "A", "B♭", "B")
    /** 主音からの半音数 → ディグリー名 */
    private val DEGREES = arrayOf("1", "♭2", "2", "♭3", "3", "4", "♭5", "5", "♭6", "6", "♭7", "7")

    /** キーの主音（選択肢の表示用） */
    val ROOT_NAMES = arrayOf("C", "C♯/D♭", "D", "D♯/E♭", "E", "F", "F♯/G♭", "G", "G♯/A♭", "A", "A♯/B♭", "B")

    /** そのキーで ♭ を使うか（F, B♭, E♭, A♭, D♭ メジャーと、その平行調のマイナー） */
    fun usesFlats(root: Int, scale: MusicScale): Boolean {
        val majorRoot = if (scale.minorLike) (root + 3) % 12 else root
        return majorRoot in setOf(5, 10, 3, 8, 1)
    }

    fun noteName(pc: Int, root: Int, scale: MusicScale): String =
        (if (usesFlats(root, scale)) FLATS else SHARPS)[Math.floorMod(pc, 12)]

    fun degreeName(pc: Int, root: Int): String = DEGREES[Math.floorMod(pc - root, 12)]

    fun inScale(pc: Int, root: Int, scale: MusicScale) = Math.floorMod(pc - root, 12) in scale.intervals

    fun label(pc: Int, root: Int, scale: MusicScale, mode: LabelMode): String = when (mode) {
        LabelMode.NOTE -> noteName(pc, root, scale)
        LabelMode.DEGREE -> degreeName(pc, root)
        LabelMode.BOTH -> noteName(pc, root, scale) + "\n" + degreeName(pc, root)
    }

    /** ギター標準チューニングの開放弦（1弦→6弦の MIDI） */
    val GUITAR_OPEN = intArrayOf(64, 59, 55, 50, 45, 40)

    fun fretMidi(string: Int, fret: Int, tuning: IntArray = GUITAR_OPEN) = tuning[string] + fret

    /** 開放弦の音名（チューニング表示用。下げたチューニングは ♭ で書く） */
    fun openName(midi: Int, preferFlats: Boolean): String =
        (if (preferFlats) FLATS else SHARPS)[Math.floorMod(midi, 12)]
}

/** ギターのチューニング（1弦→6弦の MIDI） */
enum class GuitarTuning(val label: String, val midis: IntArray) {
    STANDARD("標準", intArrayOf(64, 59, 55, 50, 45, 40)),
    HALF_DOWN("半音下げ", intArrayOf(63, 58, 54, 49, 44, 39)),
    WHOLE_DOWN("全音下げ", intArrayOf(62, 57, 53, 48, 43, 38)),
    DROP_D("ドロップD", intArrayOf(64, 59, 55, 50, 45, 38)),
    HALF_DOWN_DROP("半音下げドロップD♭", intArrayOf(63, 58, 54, 49, 44, 37)),
    DADGAD("DADGAD", intArrayOf(62, 57, 55, 50, 45, 38)),
    OPEN_G("オープンG", intArrayOf(62, 59, 55, 50, 43, 38)),
    OPEN_D("オープンD", intArrayOf(62, 57, 54, 50, 45, 38));

    companion object {
        fun match(t: IntArray): GuitarTuning? = entries.firstOrNull { it.midis.contentEquals(t) }
    }
}

/**
 * タップした音を鳴らす簡単なシンセ（和音もOK）。
 * ピアノはやわらかい減衰音、ギターはカープラス・ストロング（弦をはじいた音）。
 */
class NoteSynth(private val sampleRate: Int = 44100) {
    enum class Kind { PIANO, GUITAR }

    private abstract class Voice { var done = false; abstract fun next(): Float }

    /**
     * ピアノっぽい減衰音。各倍音を「回転させるだけ」で作り、sin/exp を毎サンプル計算しない（軽い）。
     */
    private inner class PianoVoice(midi: Int) : Voice() {
        private val f = 440.0 * 2.0.pow((midi - 69) / 12.0)
        private val nh = 5
        private val amps = floatArrayOf(1f, 0.5f, 0.25f, 0.12f, 0.06f)
        private val cosW = FloatArray(nh) { kotlin.math.cos(2 * PI * f * (it + 1) / sampleRate).toFloat() }
        private val sinW = FloatArray(nh) { sin(2 * PI * f * (it + 1) / sampleRate).toFloat() }
        private val x = FloatArray(nh) { 1f }      // 回転するベクトル（cos 成分）
        private val y = FloatArray(nh)            // （sin 成分）
        private val hDecay = FloatArray(nh) { exp(-(it + 1) * 0.8 / sampleRate).toFloat() }
        private val hAmp = amps.copyOf()
        private val decay = 1.2 + 2.0 * (1 - (midi - 36).coerceIn(0, 60) / 60.0) // 低い音ほど長く
        private val envDecay = exp(-2.5 / decay / sampleRate).toFloat()
        private var env = 1f
        private var t = 0

        override fun next(): Float {
            var v = 0f
            for (h in 0 until nh) {
                val nx = x[h] * cosW[h] - y[h] * sinW[h]
                val ny = x[h] * sinW[h] + y[h] * cosW[h]
                x[h] = nx; y[h] = ny
                v += hAmp[h] * ny
                hAmp[h] *= hDecay[h]
            }
            if (t and 1023 == 0) for (h in 0 until nh) {   // 丸め誤差で大きさがずれないよう、ときどき長さを1に戻す
                val r = sqrt(x[h] * x[h] + y[h] * y[h]); x[h] /= r; y[h] /= r
            }
            val attack = if (t < 200) t / 200f else 1f
            env *= envDecay
            t++
            if (t > 200 && env < 0.0005f) done = true
            return v * env * attack * 0.25f
        }
    }

    private inner class GuitarVoice(midi: Int) : Voice() {
        private val f = 440.0 * 2.0.pow((midi - 69) / 12.0)
        private val buf = FloatArray(maxOf(2, (sampleRate / f).toInt()))
        private var i = 0
        private var t = 0
        private val rnd = java.util.Random(midi.toLong())
        init { for (k in buf.indices) buf[k] = rnd.nextFloat() * 2 - 1 }
        override fun next(): Float {
            val j = (i + 1) % buf.size
            val out = buf[i]
            buf[i] = 0.996f * 0.5f * (buf[i] + buf[j])
            i = j
            t++
            if (t > sampleRate * 4) done = true
            return out * 0.3f
        }
    }

    private val voices = ArrayList<Voice>()

    fun trigger(midi: Int, kind: Kind) = synchronized(voices) {
        voices += if (kind == Kind.PIANO) PianoVoice(midi) else GuitarVoice(midi)
        while (voices.size > 12) voices.removeAt(0)
    }

    fun render(out: FloatArray, n: Int) = synchronized(voices) {
        for (k in 0 until n) {
            var v = 0f
            for (voice in voices) v += voice.next()
            out[k] = v.coerceIn(-1f, 1f)
        }
        voices.removeAll { it.done }
    }

    val active get() = synchronized(voices) { voices.size }
}
