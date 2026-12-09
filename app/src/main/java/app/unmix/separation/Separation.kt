package app.unmix.separation

import app.unmix.audio.RawStereoReader
import app.unmix.audio.WavWriter
import java.io.Closeable
import java.io.File

/** 分離パート。id は htdemucs_6s の出力名に合わせる。 */
enum class Stem(val id: String, val label: String) {
    VOCALS("vocals", "ボーカル"),
    DRUMS("drums", "ドラム"),
    BASS("bass", "ベース"),
    GUITAR("guitar", "ギター"),
    PIANO("piano", "ピアノ"),
    OTHER("other", "その他");

    val fileName get() = "$id.wav"
}

/** 固定長セグメントを1つずつ分離するモデル。 */
interface StemModel : Closeable {
    /** 1回に処理するフレーム数（44.1kHz） */
    val segmentFrames: Int
    /** 出力の並び順 */
    val stems: List<Stem>
    /** 表示用の説明 */
    val description: String

    /**
     * @param left/right 長さ segmentFrames の入力
     * @return [stem][channel(0=L,1=R)][segmentFrames]
     */
    fun separate(left: FloatArray, right: FloatArray): Array<Array<FloatArray>>
}

/**
 * 音声を区切ってモデルに通し、重なり部分をクロスフェードしながら結合する。
 * 入力・出力ともファイル経由なので、曲の長さに関わらずメモリ使用量は一定。
 */
object ChunkedSeparator {
    fun run(
        input: File,
        model: StemModel,
        outDir: File,
        overlapRatio: Float = 0.25f,
        isCancelled: () -> Boolean,
        onProgress: (Float) -> Unit,
    ) {
        val seg = model.segmentFrames
        val overlap = (seg * overlapRatio).toInt()
        val hop = seg - overlap
        val stems = model.stems
        val l = FloatArray(seg)
        val r = FloatArray(seg)
        val tail = Array(stems.size) { Array(2) { FloatArray(overlap) } }
        var hasTail = false

        RawStereoReader(input).use { reader ->
            val total = reader.frames
            val writers = stems.map { WavWriter(File(outDir, it.fileName)) }
            try {
                var start = 0L
                while (start < total) {
                    if (isCancelled()) throw InterruptedException("cancelled")
                    reader.read(start, l, r)
                    val out = model.separate(l, r)
                    val isLast = start + seg >= total

                    for (s in stems.indices) {
                        for (ch in 0..1) {
                            val o = out[s][ch]
                            if (hasTail) {
                                val t = tail[s][ch]
                                for (k in 0 until overlap) {
                                    val w = (k + 0.5f) / overlap
                                    o[k] = t[k] * (1f - w) + o[k] * w
                                }
                            }
                            if (!isLast) System.arraycopy(o, hop, tail[s][ch], 0, overlap)
                        }
                        val count = if (isLast) (total - start).toInt() else hop
                        writers[s].write(out[s][0], out[s][1], count)
                    }
                    hasTail = true
                    onProgress((if (isLast) total else start + hop).toFloat() / total)
                    if (isLast) break
                    start += hop
                }
            } finally {
                writers.forEach { it.close() }
            }
        }
    }
}

/**
 * モデル未組込み時のデモ用。「その他」に原曲をそのまま出し、他は無音。
 * UI・処理フローの確認用で、次のステップで ONNX モデルに置き換える。
 */
class PassthroughModel : StemModel {
    override val segmentFrames = 343_980 // htdemucs と同じ 7.8 秒
    override val stems = listOf(Stem.DRUMS, Stem.BASS, Stem.OTHER, Stem.VOCALS, Stem.GUITAR, Stem.PIANO)
    override val description = "デモモード（モデル未組込み）：「その他」に原曲をそのまま出力します"

    override fun separate(left: FloatArray, right: FloatArray): Array<Array<FloatArray>> =
        Array(stems.size) { s ->
            if (stems[s] == Stem.OTHER) arrayOf(left.copyOf(), right.copyOf())
            else arrayOf(FloatArray(segmentFrames), FloatArray(segmentFrames))
        }

    override fun close() {}
}

object ModelProvider {
    /** モデルが同梱されていれば ONNX 版、なければデモ版 */
    fun create(context: android.content.Context): StemModel =
        if (OnnxDemucsModel.isBundled(context)) OnnxDemucsModel.load(context) else PassthroughModel()
}
