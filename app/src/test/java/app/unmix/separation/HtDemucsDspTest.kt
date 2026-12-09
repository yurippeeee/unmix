package app.unmix.separation

import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

/** tools/make_dsp_testdata.py（本家 demucs の _spec / _ispec）の出力と一致するか確認する。 */
class HtDemucsDspTest {
    private fun load(name: String): FloatArray {
        val bytes = javaClass.classLoader!!.getResourceAsStream(name)!!.readBytes()
        val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(fb.remaining()).also { fb.get(it) }
    }

    private val length = 10000

    @Test
    fun stftMatchesDemucs() {
        val x = load("dsp_x.f32")
        val ref = load("dsp_spec.f32")
        val dsp = HtDemucsDsp(length)
        val spec = FloatArray(4 * dsp.bins * dsp.frames)
        for (c in 0..1) dsp.stft(x.copyOfRange(c * length, (c + 1) * length), spec, c)
        val err = spec.indices.maxOf { abs(spec[it] - ref[it]) }
        val peak = ref.maxOf { abs(it) }
        println("stft err=$err peak=$peak")
        assertTrue("stft err=$err", err < 1e-4f * peak)
    }

    @Test
    fun istftMatchesDemucs() {
        val y = FloatBuffer.wrap(load("dsp_y.f32"))
        val ref = load("dsp_wave.f32")
        val dsp = HtDemucsDsp(length)
        val plane = dsp.bins * dsp.frames
        var err = 0f
        var peak = 0f
        for (c in 0..1) {
            val out = FloatArray(length)
            dsp.istftAdd(out, y, (2 * c) * plane, (2 * c + 1) * plane)
            for (j in 0 until length) {
                err = maxOf(err, abs(out[j] - ref[c * length + j]))
                peak = maxOf(peak, abs(ref[c * length + j]))
            }
        }
        println("istft err=$err peak=$peak")
        assertTrue("istft err=$err", err < 1e-4f * peak)
    }
}
