package app.unmix.split

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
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

    /** 飛び先が 2.3 秒ずれていても、音量の形から本当の位置を見つける */
    @Test
    fun seekAlignFindsTrueOffset() {
        val sr = 44100
        val rnd = java.util.Random(3)
        // 60秒分の「音楽っぽい」音量変化（0.05秒ごとに音量が変わる音）
        val step = sr / 20
        val levels = FloatArray(1200) { 0.02f + rnd.nextFloat() * 0.5f }
        val env = Envelope()
        val block = ShortArray(step * 2)
        for (k in levels.indices) {
            for (i in 0 until step) {
                val v = (levels[k] * sin(2 * PI * 330 * i / sr) * 32767).toInt().toShort()
                block[2 * i] = v; block[2 * i + 1] = v
            }
            env.push(block, step, 2, sr)
        }
        env.finish()
        // 本当は 30.0 秒の位置から 3 秒読んだが、プレーヤーは 27.7 秒だと思っている
        val trueBin = 3000
        val snippet = FloatArray(300) { env.rmsAt(trueBin + it) * 1.3f }   // 音量が少し違っても見つかる
        val off = SeekAlign.findOffset(snippet, env, claimedBin = 2770)
        println("offset bins = $off")
        assertEquals(230, off)
        // 無音では決めない
        assertEquals(null, SeekAlign.findOffset(FloatArray(300) { 0.0001f }, env, 2770))
    }
}
