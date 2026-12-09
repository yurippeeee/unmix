package app.unmix.chords

import app.unmix.separation.Fft
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 分離後の音からコード進行を推定する（機械学習モデルなし）。
 * 1. クロマ（12音名ごとの強さ）を 0.1 秒ごとに計算
 * 2. 各コードのテンプレートとの類似度を計算（ベースの音はルート判定の補助に使う）
 * 3. Viterbi で「頻繁にコードが変わらない」ように平滑化
 */
object ChordAnalyzer {
    const val SAMPLE_RATE = 44100
    private const val N = 16384
    private const val HOP = 4410 // 0.1秒
    private const val SWITCH_PENALTY = 3.0f
    private const val EMISSION_SCALE = 12f
    private const val BASS_WEIGHT = 0.15f
    private const val MIN_SEGMENT_MS = 400L

    val CHORDS: List<Chord> = Quality.entries.flatMap { q -> (0 until 12).map { Chord(it, q) } }

    /** 和音用のクロマ計算器 */
    class Chromagram(minHz: Double, maxHz: Double) {
        private val fft = Fft(N)
        private val window = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / N)).toFloat() }
        private val buf = FloatArray(N)
        private val re = FloatArray(N)
        private val im = FloatArray(N)
        private val kMin = (minHz * N / SAMPLE_RATE).toInt().coerceAtLeast(1)
        private val kMax = (maxHz * N / SAMPLE_RATE).toInt().coerceAtMost(N / 2 - 1)
        private val pcOf = IntArray(kMax + 1) { k ->
            if (k < kMin) -1 else {
                val f = k.toDouble() * SAMPLE_RATE / N
                Math.floorMod((69 + 12 * log2(f / 440.0)).roundToInt(), 12)
            }
        }

        /** hop 個の新しいサンプルを追加し、12次元クロマとフレームの RMS を返す */
        fun push(samples: FloatArray, count: Int): Pair<FloatArray, Float> {
            System.arraycopy(buf, count, buf, 0, N - count)
            System.arraycopy(samples, 0, buf, N - count, count)
            var energy = 0.0
            for (i in 0 until N) {
                re[i] = buf[i] * window[i]
                im[i] = 0f
            }
            for (i in N - HOP until N) energy += buf[i] * buf[i]
            fft.transform(re, im, inverse = false)
            val chroma = FloatArray(12)
            for (k in kMin..kMax) {
                val mag = sqrt(re[k] * re[k] + im[k] * im[k])
                chroma[pcOf[k]] += mag
            }
            return chroma to sqrt(energy / HOP).toFloat()
        }
    }

    /** モノラル波形からクロマ列を作る（テスト用） */
    fun chromaOf(signal: FloatArray, bass: Boolean = false): Pair<List<FloatArray>, List<Float>> {
        val cg = if (bass) Chromagram(35.0, 300.0) else Chromagram(75.0, 2000.0)
        val block = FloatArray(HOP)
        val frames = mutableListOf<FloatArray>()
        val rms = mutableListOf<Float>()
        var i = 0
        while (i < signal.size) {
            val n = minOf(HOP, signal.size - i)
            block.fill(0f)
            System.arraycopy(signal, i, block, 0, n)
            val (c, e) = cg.push(block, HOP)
            frames += c; rms += e
            i += HOP
        }
        return frames to rms
    }

    /**
     * @param main ギターなど和音を弾くパートの WAV（WavWriter 形式の16bitステレオ）
     * @param bass ベースの WAV（なければ null）
     */
    fun analyze(main: File, bass: File?, onProgress: (Float) -> Unit = {}): List<ChordSegment> {
        val readers = listOfNotNull(WavMonoReader(main), bass?.let { WavMonoReader(it) })
        try {
            val mainChroma = Chromagram(75.0, 2000.0)
            val bassChroma = Chromagram(35.0, 300.0)
            val block = FloatArray(HOP)
            val bassBlock = FloatArray(HOP)
            val frames = mutableListOf<FloatArray>()
            val bassFrames = mutableListOf<FloatArray>()
            val rms = mutableListOf<Float>()
            val total = readers[0].frames
            while (true) {
                val n = readers[0].read(block)
                if (n <= 0) break
                if (n < HOP) block.fill(0f, n, HOP)
                val (c, e) = mainChroma.push(block, HOP)
                frames += c
                rms += e
                if (readers.size > 1) {
                    val nb = readers[1].read(bassBlock)
                    if (nb < HOP) bassBlock.fill(0f, maxOf(nb, 0), HOP)
                    bassFrames += bassChroma.push(bassBlock, HOP).first
                }
                if (frames.size % 50 == 0) onProgress((frames.size.toFloat() * HOP / maxOf(total, 1L)).coerceAtMost(1f))
            }
            val segments = decode(frames, bassFrames.takeIf { it.isNotEmpty() }, rms)
            onProgress(1f)
            return segments
        } finally {
            readers.forEach { it.close() }
        }
    }

    /** フレームごとのクロマからコード区間を求める（JVM 単体テスト用に公開） */
    fun decode(chroma: List<FloatArray>, bass: List<FloatArray>?, rms: List<Float>): List<ChordSegment> {
        val t = chroma.size
        if (t == 0) return emptyList()
        val smoothed = smooth(chroma, 2).map(::normalize)
        val bassN = bass?.let { smooth(it, 2).map(::normalize) }
        val peak = rms.sorted()[(rms.size * 0.95).toInt().coerceAtMost(rms.size - 1)]
        val quietThr = peak * 0.05f

        val templates = CHORDS.map { ch ->
            val v = FloatArray(12)
            for (i in ch.quality.intervals) v[(ch.root + i) % 12] = 1f
            normalize(v)
        }
        val s = CHORDS.size + 1 // 最後はノーコード
        var score = FloatArray(s)
        val back = Array(t) { IntArray(s) }
        val em = FloatArray(s)
        for (f in 0 until t) {
            val quiet = rms[f] < quietThr
            for (c in CHORDS.indices) {
                val ch = CHORDS[c]
                var v = dot(smoothed[f], templates[c]) + ch.quality.prior
                if (bassN != null) v += BASS_WEIGHT * bassN[f][ch.root]
                em[c] = if (quiet) -1f else v * EMISSION_SCALE
            }
            em[s - 1] = if (quiet) 1f * EMISSION_SCALE else 0.55f * EMISSION_SCALE
            if (f == 0) {
                for (c in 0 until s) score[c] = em[c]
                continue
            }
            var bestPrev = 0
            for (c in 1 until s) if (score[c] > score[bestPrev]) bestPrev = c
            val next = FloatArray(s)
            for (c in 0 until s) {
                val stay = score[c]
                val sw = score[bestPrev] - SWITCH_PENALTY
                if (stay >= sw) {
                    next[c] = stay + em[c]; back[f][c] = c
                } else {
                    next[c] = sw + em[c]; back[f][c] = bestPrev
                }
            }
            score = next
        }
        // バックトラック
        val path = IntArray(t)
        path[t - 1] = score.indices.maxBy { score[it] }
        for (f in t - 1 downTo 1) path[f - 1] = back[f][path[f]]

        // 同じ状態が続く区間にまとめ、短すぎる区間は前に吸収する
        val runs = mutableListOf<IntArray>() // [startFrame, endFrame, state]
        var start = 0
        for (f in 1..t) {
            if (f == t || path[f] != path[start]) {
                val last = runs.lastOrNull()
                val shortRun = frameMs(f) - frameMs(start) < MIN_SEGMENT_MS
                if (last != null && (last[2] == path[start] || shortRun)) last[1] = f
                else runs += intArrayOf(start, f, path[start])
                start = f
            }
        }
        // 構成音・ベース音が変わったところでも区間を分ける
        val out = mutableListOf<ChordSegment>()
        for ((a, b, state) in runs) {
            val chord = if (state == s - 1) null else CHORDS[state]
            if (chord == null) {
                out += ChordSegment(frameMs(a), frameMs(b), emptyList(), null)
                continue
            }
            val sig = IntArray(b - a) { i ->
                val (notes, bass) = notesOf(smoothed, bassN, a + i, a + i + 1, chord)
                notes.fold(0) { acc, n -> acc or (1 shl n) } or (bass shl 12)
            }
            // 多数決フィルタでちらつきを抑える
            val filtered = IntArray(sig.size) { i ->
                (maxOf(0, i - 3)..minOf(sig.size - 1, i + 3)).map { sig[it] }
                    .groupingBy { it }.eachCount().maxBy { it.value }.key
            }
            val subs = mutableListOf<IntArray>()
            var st = 0
            for (i in 1..filtered.size) {
                if (i == filtered.size || filtered[i] != filtered[st]) {
                    val last = subs.lastOrNull()
                    if (last != null && frameMs(a + i) - frameMs(a + st) < MIN_SEGMENT_MS) last[1] = a + i
                    else subs += intArrayOf(a + st, a + i)
                    st = i
                }
            }
            for ((sa, sb) in subs) {
                val (notes, bass) = notesOf(smoothed, bassN, sa, sb, chord)
                val seg = ChordSegment(frameMs(sa), frameMs(sb), notes, ChordNamer.name(notes.toSet(), bass))
                val last = out.lastOrNull()
                if (last != null && last.notes == seg.notes) out[out.size - 1] = last.copy(endMs = seg.endMs)
                else out += seg
            }
        }
        return out
    }

    /** フレーム区間 [a, b) で鳴っている音名（ベースが先頭）とベース音 */
    private fun notesOf(
        chroma: List<FloatArray>, bassN: List<FloatArray>?, a: Int, b: Int, chord: Chord,
    ): Pair<List<Int>, Int> {
        val m = FloatArray(12)
        for (f in a until b) for (k in 0 until 12) m[k] += chroma[f][k]
        val mx = m.max()
        val tones = chord.pitchClasses
        val picked = (0 until 12)
            .filter { m[it] >= 0.55f * mx || (it in tones && m[it] >= 0.3f * mx) }
            .sortedByDescending { m[it] }
            .take(5)
        var bassPc = chord.root
        if (bassN != null) {
            val bm = FloatArray(12)
            for (f in a until b) for (k in 0 until 12) bm[k] += bassN[f][k]
            val bi = bm.indices.maxBy { bm[it] }
            if (bm[bi] / (b - a) > 0.3f) bassPc = bi
        }
        return (picked + bassPc).distinct().sortedBy { (it - bassPc + 12) % 12 } to bassPc
    }

    private fun frameMs(f: Int): Long = maxOf(0L, (f.toLong() * HOP + HOP - N / 2) * 1000 / SAMPLE_RATE)

    private fun smooth(x: List<FloatArray>, r: Int): List<FloatArray> = x.indices.map { i ->
        val v = FloatArray(12)
        for (j in maxOf(0, i - r)..minOf(x.size - 1, i + r)) for (k in 0 until 12) v[k] += x[j][k]
        v
    }

    private fun normalize(v: FloatArray): FloatArray {
        var n = 0f
        for (x in v) n += x * x
        n = sqrt(n)
        return if (n < 1e-9f) FloatArray(12) else FloatArray(12) { v[it] / n }
    }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in 0 until 12) s += a[i] * b[i]
        return s
    }

    // ---- 保存・読み込み ----

    fun toJson(segs: List<ChordSegment>, source: String): String {
        val arr = JSONArray()
        for (seg in segs) {
            val o = JSONObject().put("s", seg.startMs).put("e", seg.endMs).put("n", JSONArray(seg.notes))
            seg.label?.let { o.put("r", it.root).put("x", it.suffix).put("b", it.bass) }
            arr.put(o)
        }
        return JSONObject().put("v", FORMAT_VERSION).put("source", source).put("chords", arr).toString()
    }

    fun fromJson(text: String): List<ChordSegment> {
        val root = JSONObject(text)
        require(root.optInt("v") == FORMAT_VERSION) { "old format" }
        val arr = root.getJSONArray("chords")
        return List(arr.length()) {
            val o = arr.getJSONObject(it)
            val n = o.getJSONArray("n")
            val label = if (o.has("r")) ChordLabel(o.getInt("r"), o.getString("x"), o.getInt("b")) else null
            ChordSegment(o.getLong("s"), o.getLong("e"), List(n.length()) { i -> n.getInt(i) }, label)
        }
    }

    private const val FORMAT_VERSION = 2
}

/** WavWriter 形式（44バイトヘッダ・16bitステレオ）の WAV をモノラルで順に読む */
class WavMonoReader(file: File) : AutoCloseable {
    private val raf = RandomAccessFile(file, "r")
    val frames: Long = (raf.length() - 44) / 4
    private var pos = 0L

    fun read(out: FloatArray): Int {
        val n = minOf(out.size.toLong(), frames - pos).toInt()
        if (n <= 0) return 0
        val bb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
        raf.channel.read(bb, 44 + pos * 4)
        bb.flip()
        val sb = bb.asShortBuffer()
        for (i in 0 until n) out[i] = (sb.get(2 * i) + sb.get(2 * i + 1)) / 65536f
        pos += n
        return n
    }

    override fun close() = raf.close()
}
