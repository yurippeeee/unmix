package app.unmix.split

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SplitCoreTest {
    /** 0〜1秒: 音、1〜1.2秒: 無音、1.2〜2秒: 音 のテスト用 WAV */
    private fun testWav(): Pair<File, Long> {
        val total = 2L * SplitCore.RATE
        val f = File.createTempFile("split", ".wav")
        f.outputStream().use { o ->
            o.write(SplitCore.wavHeader(total))
            val bb = ByteBuffer.allocate((total * 4).toInt()).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until total) {
                val t = i.toDouble() / SplitCore.RATE
                val v = if (t in 1.0..1.2) 0.0 else 0.5 * sin(2 * PI * 440 * t)
                val s = (v * 32767).toInt().toShort()
                bb.putShort(s); bb.putShort(s)
            }
            o.write(bb.array())
        }
        return f to total
    }

    @Test
    fun segmentsFromMarkers() {
        val segs = SplitCore.segments(listOf(300L, 100L, 100L, 0L, 1000L, 5000L), 1000L)
        assertEquals(listOf(0L until 100L, 100L until 300L, 300L until 1000L), segs)
        assertEquals(listOf(0L until 1000L), SplitCore.segments(emptyList(), 1000L))
    }

    @Test
    fun writesSegmentsThatAddUpWithFades() {
        val (f, total) = testWav()
        RandomAccessFile(f, "r").use { raf ->
            val segs = SplitCore.segments(listOf(30000L, 60000L), total)
            var sum = 0L
            for (s in segs) {
                val out = ByteArrayOutputStream()
                SplitCore.writeSegment(raf, s.first, s.last + 1, out, 220)
                val bytes = out.toByteArray()
                assertEquals(44 + (s.last + 1 - s.first) * 4, bytes.size.toLong())
                val sb = ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                // 両端はフェードで0付近
                assertTrue(abs(sb.get(0).toInt()) < 50)
                assertTrue(abs(sb.get(sb.limit() - 2).toInt()) < 200)
                // 中身は元と同じ
                val mid = (s.last + 1 - s.first) / 2
                val orig = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                raf.channel.read(orig, 44 + (s.first + mid) * 4)
                assertEquals(orig.getShort(0), sb.get((2 * mid).toInt()))
                sum += s.last + 1 - s.first
            }
            assertEquals(total, sum)
        }
        f.delete()
    }

    @Test
    fun snapsToQuietPart() {
        val (f, total) = testWav()
        RandomAccessFile(f, "r").use { raf ->
            val snapped = SplitCore.quietestNear(raf, total, (0.95 * SplitCore.RATE).toLong(), (0.25 * SplitCore.RATE).toLong())
            val t = snapped.toDouble() / SplitCore.RATE
            println("snapped to $t s")
            assertTrue(t in 1.0..1.2)
            val ov = SplitCore.overview(raf, total, 100)
            assertTrue(ov[20] > 0.4f && ov[55] < 0.01f)
        }
        f.delete()
    }
}
