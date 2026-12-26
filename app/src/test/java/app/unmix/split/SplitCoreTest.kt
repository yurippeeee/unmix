package app.unmix.split

import app.unmix.audio.PtsTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SplitCoreTest {
    /** 0〜1秒: 音、1〜1.2秒: 無音、1.2〜2秒: 音（48kHz ステレオ） */
    private fun pcm48(): ShortArray {
        val sr = 48000
        val total = 2 * sr
        return ShortArray(total * 2) { idx ->
            val t = (idx / 2).toDouble() / sr
            val v = if (t in 1.0..1.2) 0.0 else 0.5 * sin(2 * PI * 440 * t)
            (v * 32767).toInt().toShort()
        }
    }

    /** ブロックに分けて流す */
    private fun feed(pcm: ShortArray, block: Int, push: (ShortArray, Int) -> Unit) {
        var i = 0
        while (i < pcm.size / 2) {
            val n = minOf(block, pcm.size / 2 - i)
            push(pcm.copyOfRange(i * 2, (i + n) * 2), n)
            i += n
        }
    }

    @Test
    fun segmentsFromMarkers() {
        val segs = SplitCore.segments(listOf(300L, 100L, 100L, 0L, 1000L, 5000L), 1000L)
        assertEquals(listOf(0L until 100L, 100L until 300L, 300L until 1000L), segs)
        assertEquals(listOf(0L until 1000L), SplitCore.segments(emptyList(), 1000L))
    }

    @Test
    fun envelopeAndSnap() {
        val env = Envelope()
        feed(pcm48(), 1000) { b, n -> env.push(b, n, 2, 48000) }
        env.finish()
        assertTrue(abs(2L * SplitCore.RATE - env.readyFrames) <= 300)
        val ov = env.overview(2L * SplitCore.RATE, 100)
        assertTrue(ov[20] > 0.4f && ov[55] < 0.01f)
        val snapped = env.quietestNear((0.95 * SplitCore.RATE).toLong(), SplitCore.RATE / 4L).toDouble() / SplitCore.RATE
        println("snapped to $snapped s")
        assertTrue(snapped in 1.0..1.2)
    }

    @Test
    fun splitsInOnePassAtSourceRate() {
        val pcm = pcm48()
        val out = HashMap<Int, MutableList<Short>>()
        var rate = 0
        val markers = listOf((0.5 * SplitCore.RATE).toLong(), (1.1 * SplitCore.RATE).toLong())
        val sp = SegmentSplitter(markers, 5, object : SegmentSplitter.Sink {
            override fun begin(index: Int, sampleRate: Int, channels: Int) { out[index] = ArrayList(); rate = sampleRate }
            override fun write(index: Int, pcm: ShortArray, frames: Int) { for (k in 0 until frames * 2) out[index]!!.add(pcm[k]) }
            override fun end(index: Int) {}
        })
        feed(pcm, 777) { b, n -> sp.push(b, n, 2, 48000) }
        sp.finish()
        assertEquals(48000, rate)
        assertEquals(3, out.size)
        val lens = (0..2).map { out[it]!!.size / 2 }
        println("segment frames: $lens")
        assertEquals(listOf(24000, 28800, 43200), lens)
        assertEquals(pcm.size / 2, lens.sum())
        // 区切りの前後はフェード、中身は元のまま
        val s1 = out[1]!!
        assertTrue(abs(s1[0].toInt()) < 50)
        assertTrue(abs(out[0]!![out[0]!!.size - 2].toInt()) < 200)
        assertEquals(pcm[(24000 + 1000) * 2], s1[1000 * 2])
    }

    @Test
    fun envelopeCacheRoundTripAndRejectsLegacyFormat() {
        val tmp = File.createTempFile("env_cache", ".bin")
        try {
            val env = Envelope()
            feed(pcm48(), 1000) { b, n -> env.push(b, n, 2, 48000) }
            env.finish()
            val tl = PtsTimeline().apply {
                record(50_000L, 0L)
                record(1_050_000L, 48000L)
            }
            val total44 = 2L * SplitCore.RATE
            env.save(tmp, total44, tl)

            val loaded = Envelope.loadCache(tmp)
            assertNotNull(loaded)
            loaded!!
            assertEquals(total44, loaded.totalFrames44)
            assertEquals(env.peakCount, loaded.envelope.peakCount)
            assertEquals(50_000L, loaded.timeline.ptsUsForSample(0L, 48000))
            assertEquals(1_050_000L, loaded.timeline.ptsUsForSample(48000L, 48000))

            // 旧バージョン形式（マジックヘッダなし）は null を返して作り直す
            DataOutputStream(tmp.outputStream()).use { o ->
                o.writeInt(4); repeat(4) { o.writeFloat(0.1f) }
                o.writeInt(2); repeat(2) { o.writeFloat(0.1f) }
            }
            assertNull(Envelope.loadCache(tmp))
        } finally {
            tmp.delete()
        }
    }
}
