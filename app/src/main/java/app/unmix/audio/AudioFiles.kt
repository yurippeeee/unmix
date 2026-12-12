package app.unmix.audio

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** float32 ステレオ・インターリーブの生データを書き出す。 */
class RawStereoWriter(file: File) : Closeable {
    private val out = BufferedOutputStream(FileOutputStream(file), 1 shl 16)
    private val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
    var frames = 0L
        private set

    private var block = ByteBuffer.allocate(8 * 8192).order(ByteOrder.LITTLE_ENDIAN)

    fun write(l: Float, r: Float) {
        buf.clear()
        buf.putFloat(l).putFloat(r)
        out.write(buf.array(), 0, 8)
        frames++
    }

    /** まとめて書く（速い） */
    fun write(l: FloatArray, r: FloatArray, n: Int) {
        if (block.capacity() < n * 8) block = ByteBuffer.allocate(n * 8).order(ByteOrder.LITTLE_ENDIAN)
        block.clear()
        val fb = block.asFloatBuffer()
        for (i in 0 until n) { fb.put(l[i]); fb.put(r[i]) }
        out.write(block.array(), 0, n * 8)
        frames += n
    }

    override fun close() = out.close()
}

/** RawStereoWriter で書いたファイルから任意区間を読み出す。範囲外は0埋め。 */
class RawStereoReader(file: File) : Closeable {
    private val raf = RandomAccessFile(file, "r")
    val frames: Long = raf.length() / 8

    fun read(start: Long, l: FloatArray, r: FloatArray) {
        val n = l.size
        l.fill(0f); r.fill(0f)
        if (start >= frames) return
        val count = minOf(n.toLong(), frames - start).toInt()
        val bb = ByteBuffer.allocate(count * 8).order(ByteOrder.LITTLE_ENDIAN)
        raf.channel.read(bb, start * 8)
        bb.flip()
        val fb = bb.asFloatBuffer()
        for (i in 0 until count) {
            l[i] = fb.get(i * 2)
            r[i] = fb.get(i * 2 + 1)
        }
    }

    override fun close() = raf.close()
}

/** 16bit ステレオ WAV を書き出す（ヘッダは close 時に確定）。 */
class WavWriter(private val file: File, private val sampleRate: Int = AudioDecoder.TARGET_RATE) : Closeable {
    private val out = BufferedOutputStream(FileOutputStream(file), 1 shl 16)
    private var dataBytes = 0L

    init {
        out.write(ByteArray(HEADER_SIZE))
    }

    fun write(l: FloatArray, r: FloatArray, count: Int) {
        val bb = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            bb.putShort(toPcm16(l[i]))
            bb.putShort(toPcm16(r[i]))
        }
        out.write(bb.array())
        dataBytes += count * 4
    }

    override fun close() {
        out.close()
        RandomAccessFile(file, "rw").use { raf ->
            val h = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt((36 + dataBytes).toInt())
            h.put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2)
            h.putInt(sampleRate).putInt(sampleRate * 4).putShort(4).putShort(16)
            h.put("data".toByteArray()).putInt(dataBytes.toInt())
            raf.seek(0)
            raf.write(h.array())
        }
    }

    private fun toPcm16(v: Float): Short = (v.coerceIn(-1f, 1f) * 32767f).toInt().toShort()

    companion object {
        const val HEADER_SIZE = 44
    }
}
