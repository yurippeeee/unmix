package app.unmix.separation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer

/**
 * ONNX Runtime で htdemucs_6s を動かす。STFT / iSTFT は HtDemucsDsp で計算する。
 * モデルは APK の assets に同梱し、初回に filesDir へ展開して読み込む。
 */
class OnnxDemucsModel private constructor(
    private val session: OrtSession,
    meta: JSONObject,
) : StemModel {
    private val env = OrtEnvironment.getEnvironment()
    private val sources: List<String> = meta.getJSONArray("sources").let { a -> List(a.length()) { a.getString(it) } }
    override val segmentFrames: Int = meta.getInt("segment")
    override val stems: List<Stem> = sources.map { id -> Stem.entries.first { it.id == id } }
    override val description = "モデル: ${meta.optString("name", "htdemucs")}（端末内で処理）"

    private val dsp = HtDemucsDsp(segmentFrames, meta.getInt("nfft"), meta.getInt("hop"))
    private val specIn = FloatArray(4 * dsp.bins * dsp.frames)
    private val mixIn = FloatArray(2 * segmentFrames)

    override fun separate(left: FloatArray, right: FloatArray): Array<Array<FloatArray>> {
        val n = segmentFrames
        dsp.stft(left, specIn, 0)
        dsp.stft(right, specIn, 1)
        System.arraycopy(left, 0, mixIn, 0, n)
        System.arraycopy(right, 0, mixIn, n, n)

        val mixT = OnnxTensor.createTensor(env, FloatBuffer.wrap(mixIn), longArrayOf(1, 2, n.toLong()))
        val specT = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(specIn), longArrayOf(1, 4, dsp.bins.toLong(), dsp.frames.toLong())
        )
        try {
            session.run(mapOf("mix" to mixT, "spec" to specT)).use { res ->
                val specOut = (res.get("spec_out").get() as OnnxTensor).floatBuffer // [1,S,4,F,T]
                val waveOut = (res.get("wave_out").get() as OnnxTensor).floatBuffer // [1,S,2,L]
                val plane = dsp.bins * dsp.frames
                return Array(stems.size) { s ->
                    Array(2) { c ->
                        val out = FloatArray(n)
                        waveOut.position((s * 2 + c) * n)
                        waveOut.get(out, 0, n)
                        dsp.istftAdd(out, specOut, (s * 4 + 2 * c) * plane, (s * 4 + 2 * c + 1) * plane)
                        out
                    }
                }
            }
        } finally {
            mixT.close()
            specT.close()
        }
    }

    override fun close() = session.close()

    companion object {
        const val ASSET_NAME = "htdemucs_6s"

        fun isBundled(context: Context): Boolean =
            context.assets.list("")?.contains("$ASSET_NAME.onnx") == true

        fun load(context: Context): OnnxDemucsModel {
            val meta = JSONObject(context.assets.open("$ASSET_NAME.json").bufferedReader().readText())
            val file = File(context.filesDir, "$ASSET_NAME.onnx")
            val expected = context.assets.openFd("$ASSET_NAME.onnx").use { it.length }
            if (!file.exists() || file.length() != expected) {
                val tmp = File(context.filesDir, "$ASSET_NAME.onnx.tmp")
                context.assets.open("$ASSET_NAME.onnx").use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 20) } }
                tmp.renameTo(file)
            }
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
                setMemoryPatternOptimization(true)
            }
            return OnnxDemucsModel(env.createSession(file.absolutePath, opts), meta)
        }
    }
}
