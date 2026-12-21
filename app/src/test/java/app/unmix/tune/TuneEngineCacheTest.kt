package app.unmix.tune

import app.unmix.audio.WavWriter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.DataOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/** 前の版で保存した音程の解析結果を使い回さないこと（再起動後に変な音になる不具合の再発防止） */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TuneEngineCacheTest {
    @Test
    fun oldAnalysisIsNotReused() {
        val ctx = RuntimeEnvironment.getApplication()
        val engine = TuneEngine(ctx, "cache_test")
        // 2秒の歌声っぽい音
        WavWriter(engine.sourceWav).use { w ->
            val n = SAMPLE_RATE * 2
            val l = FloatArray(n) { i -> (0.3 * sin(2 * PI * 220 * i / SAMPLE_RATE)).toFloat() }
            w.write(l, l, n)
        }
        // 前の版の形式（先頭がいきなり要素数）で、間違った解析結果を保存した状態を作る
        val f0File = File(engine.dir, "f0.bin")
        DataOutputStream(f0File.outputStream()).use { o -> o.writeInt(200); repeat(200) { o.writeFloat(440f) } }
        engine.tunedWav.writeBytes(ByteArray(100))

        assertNull("old cache must not be used", engine.loadF0())
        assertTrue(engine.needsReanalysis)
        engine.invalidateAnalysis()
        assertFalse("stale tuned file removed", engine.tunedWav.exists())

        val f0 = engine.analyze { }
        val loaded = engine.loadF0()
        assertNotNull(loaded)
        assertTrue(loaded!!.contentEquals(f0))
        assertFalse(engine.needsReanalysis)
    }
}
