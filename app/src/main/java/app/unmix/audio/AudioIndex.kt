package app.unmix.audio

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.roundToLong

/** ランダムアクセス可能なバイト列（実ファイルとテスト用メモリ配列を共通に扱う） */
interface RandomBytes {
    val size: Long
    /** pos から最大 len バイトを dst[off..] に読み、実際に読んだバイト数を返す（EOF なら 0） */
    fun readAt(pos: Long, dst: ByteArray, off: Int = 0, len: Int = dst.size - off): Int
}

class ByteArrayRandomBytes(private val data: ByteArray) : RandomBytes {
    override val size: Long get() = data.size.toLong()
    override fun readAt(pos: Long, dst: ByteArray, off: Int, len: Int): Int {
        if (pos < 0 || pos >= data.size || len <= 0) return 0
        val n = minOf(len, (data.size - pos).toInt())
        System.arraycopy(data, pos.toInt(), dst, off, n)
        return n
    }
}

class FileChannelRandomBytes(private val ch: FileChannel, override val size: Long) : RandomBytes {
    override fun readAt(pos: Long, dst: ByteArray, off: Int, len: Int): Int {
        if (pos < 0 || pos >= size || len <= 0) return 0
        val buf = ByteBuffer.wrap(dst, off, minOf(len.toLong(), size - pos).toInt())
        var total = 0
        var p = pos
        while (buf.hasRemaining()) {
            val r = ch.read(buf, p)
            if (r <= 0) break
            total += r
            p += r
        }
        return total
    }
}

/** 64KB 先読みバッファ付きの高速シーケンシャル／シーク読み込み器 */
private class BufferedRandomReader(private val src: RandomBytes, bufSize: Int = 65536) {
    private val buf = ByteArray(bufSize)
    private var bufPos = -1L
    private var bufLen = 0
    val size: Long get() = src.size

    private fun ensure(pos: Long, need: Int): Boolean {
        if (pos < 0 || pos + need > src.size) return false
        if (bufPos >= 0 && pos >= bufPos && pos + need <= bufPos + bufLen) return true
        val toRead = minOf(buf.size.toLong(), src.size - pos).toInt()
        val r = src.readAt(pos, buf, 0, toRead)
        bufPos = pos
        bufLen = r
        return r >= need
    }

    fun byteAt(pos: Long): Int {
        if (!ensure(pos, 1)) return -1
        return buf[(pos - bufPos).toInt()].toInt() and 0xFF
    }

    fun readBytes(pos: Long, dst: ByteArray, len: Int = dst.size): Int {
        if (pos < 0 || pos >= src.size || len <= 0) return 0
        val avail = minOf(len.toLong(), src.size - pos).toInt()
        if (avail <= buf.size && ensure(pos, avail)) {
            System.arraycopy(buf, (pos - bufPos).toInt(), dst, 0, avail)
            return avail
        }
        return src.readAt(pos, dst, 0, avail)
    }
}

// =====================================================================
// 1. WAV パーサ（PCM 16/24/32bit int・32bit float に対応、誤差 0 サンプル）
// =====================================================================

data class WavInfo(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val isFloat: Boolean,
    val blockAlign: Int,
    val dataOffset: Long,
    val dataSize: Long,
) {
    val totalFrames: Long get() = if (blockAlign > 0) dataSize / blockAlign else 0L

    /** startFrame から最大 maxFrames フレームを読み、16bit インターリーブ PCM に変換して返す */
    fun readPcm16(src: RandomBytes, startFrame: Long, maxFrames: Int, out: ShortArray, rawScratch: ByteArray): Int {
        if (startFrame < 0 || startFrame >= totalFrames || maxFrames <= 0) return 0
        val want = minOf(maxFrames.toLong(), totalFrames - startFrame).toInt()
        val bytesPerFrame = blockAlign
        val capped = minOf(want, rawScratch.size / bytesPerFrame, out.size / channels)
        if (capped <= 0) return 0
        val bytesRead = src.readAt(dataOffset + startFrame * bytesPerFrame, rawScratch, 0, capped * bytesPerFrame)
        val frames = bytesRead / bytesPerFrame
        val sampleBytes = bitsPerSample / 8
        when {
            !isFloat && bitsPerSample == 16 -> {
                var o = 0
                for (f in 0 until frames) {
                    val base = f * bytesPerFrame
                    for (c in 0 until channels) {
                        val p = base + c * 2
                        val lo = rawScratch[p].toInt() and 0xFF
                        val hi = rawScratch[p + 1].toInt()
                        out[o++] = ((hi shl 8) or lo).toShort()
                    }
                }
            }
            !isFloat && bitsPerSample == 24 -> {
                var o = 0
                for (f in 0 until frames) {
                    val base = f * bytesPerFrame
                    for (c in 0 until channels) {
                        val p = base + c * 3
                        val mid = rawScratch[p + 1].toInt() and 0xFF
                        val hi = rawScratch[p + 2].toInt()
                        out[o++] = ((hi shl 8) or mid).toShort()
                    }
                }
            }
            !isFloat && bitsPerSample == 32 -> {
                var o = 0
                for (f in 0 until frames) {
                    val base = f * bytesPerFrame
                    for (c in 0 until channels) {
                        val p = base + c * 4
                        val mid = rawScratch[p + 2].toInt() and 0xFF
                        val hi = rawScratch[p + 3].toInt()
                        out[o++] = ((hi shl 8) or mid).toShort()
                    }
                }
            }
            isFloat && bitsPerSample == 32 -> {
                val bb = ByteBuffer.wrap(rawScratch, 0, frames * bytesPerFrame).order(ByteOrder.LITTLE_ENDIAN)
                var o = 0
                for (f in 0 until frames) {
                    val base = f * bytesPerFrame
                    for (c in 0 until channels) {
                        val v = bb.getFloat(base + c * sampleBytes).coerceIn(-1f, 1f)
                        out[o++] = (v * 32767f).toInt().toShort()
                    }
                }
            }
            else -> return 0
        }
        return frames
    }
}

object WavParser {
    private fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun le32u(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or
            ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or
            ((b[o + 3].toLong() and 0xFF) shl 24)

    private fun tagEq(b: ByteArray, o: Int, s: String): Boolean =
        b[o] == s[0].code.toByte() && b[o + 1] == s[1].code.toByte() &&
            b[o + 2] == s[2].code.toByte() && b[o + 3] == s[3].code.toByte()

    fun parse(src: RandomBytes): WavInfo? {
        if (src.size < 44) return null
        val head = ByteArray(12)
        if (src.readAt(0, head, 0, 12) < 12) return null
        if (!tagEq(head, 0, "RIFF") || !tagEq(head, 8, "WAVE")) return null

        var pos = 12L
        val chHead = ByteArray(8)
        var foundFmt = false
        var sampleRate = 0
        var channels = 0
        var bits = 0
        var isFloat = false
        var blockAlign = 0

        while (pos + 8 <= src.size) {
            if (src.readAt(pos, chHead, 0, 8) < 8) break
            val chunkSize = le32u(chHead, 4)
            val bodyPos = pos + 8
            if (tagEq(chHead, 0, "fmt ") && chunkSize >= 16) {
                val fmtLen = minOf(chunkSize, 40L).toInt()
                val fmt = ByteArray(fmtLen)
                if (src.readAt(bodyPos, fmt, 0, fmtLen) < 16) return null
                var formatTag = le16(fmt, 0)
                channels = le16(fmt, 2)
                sampleRate = le32u(fmt, 4).toInt()
                blockAlign = le16(fmt, 12)
                bits = le16(fmt, 14)
                if (formatTag == 0xFFFE && fmtLen >= 40) {
                    // WAVE_FORMAT_EXTENSIBLE: SubFormat の先頭 2 バイトで PCM(1) / IEEE_FLOAT(3) を判定
                    formatTag = le16(fmt, 24)
                }
                isFloat = when (formatTag) {
                    1 -> false
                    3 -> true
                    else -> return null
                }
                val supported = if (isFloat) bits == 32 else (bits == 16 || bits == 24 || bits == 32)
                if (!supported || channels !in 1..8 || sampleRate !in 4000..384000 || blockAlign < channels * (bits / 8)) {
                    return null
                }
                foundFmt = true
            } else if (tagEq(chHead, 0, "data") && foundFmt) {
                val actualSize = minOf(chunkSize, src.size - bodyPos)
                if (actualSize <= 0) return null
                return WavInfo(sampleRate, channels, bits, isFloat, blockAlign, bodyPos, actualSize)
            }
            val next = bodyPos + chunkSize + (chunkSize and 1L)
            if (next <= pos) break
            pos = next
        }
        return null
    }
}

// =====================================================================
// 2. MP3 全フレームインデクサ（VBR/CBR/Xing有無に関係なく厳密シーク）
// =====================================================================

class Mp3Index(
    val sampleRate: Int,
    val channels: Int,
    val samplesPerFrame: Int,
    val frameCount: Int,
    private val frameSizes: ShortArray,
    private val checkpointOffsets: LongArray,
    private val checkpointFrameIdx: IntArray,
) {
    val totalSamples: Long get() = frameCount.toLong() * samplesPerFrame

    fun startSample(frameIdx: Int): Long = frameIdx.toLong() * samplesPerFrame

    fun frameAtSample(sample: Long): Int {
        if (frameCount <= 0) return 0
        return (sample / samplesPerFrame).coerceIn(0L, (frameCount - 1).toLong()).toInt()
    }

    fun frameSize(frameIdx: Int): Int = frameSizes[frameIdx].toInt() and 0xFFFF

    fun frameOffset(frameIdx: Int): Long {
        // 同じ連続領域内（チェックポイントから差分を加算）。
        // ゴミ飛ばし等で非連続になったフレームはチェックポイントに必ず記録されている。
        var lo = 0
        var hi = checkpointFrameIdx.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (checkpointFrameIdx[mid] <= frameIdx) lo = mid else hi = mid - 1
        }
        var off = checkpointOffsets[lo]
        for (i in checkpointFrameIdx[lo] until frameIdx) {
            off += frameSizes[i].toInt() and 0xFFFF
        }
        return off
    }
}

object Mp3Scanner {
    data class FrameHeader(
        val version: Int,       // 3=MPEG1, 2=MPEG2, 0=MPEG2.5
        val layer: Int,         // 1=L3, 2=L2, 3=L1
        val sampleRate: Int,
        val channels: Int,
        val samplesPerFrame: Int,
        val frameSize: Int,
        val channelMode: Int,
    )

    private val BITRATES_V1_L1 = intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448, 0)
    private val BITRATES_V1_L2 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 0)
    private val BITRATES_V1_L3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
    private val BITRATES_V2_L1 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256, 0)
    private val BITRATES_V2_L23 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)

    private val SR_V1 = intArrayOf(44100, 48000, 32000)
    private val SR_V2 = intArrayOf(22050, 24000, 16000)
    private val SR_V25 = intArrayOf(11025, 12000, 8000)

    fun parseHeader(b0: Int, b1: Int, b2: Int, b3: Int): FrameHeader? {
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null
        val ver = (b1 ushr 3) and 0x03
        if (ver == 1) return null
        val layer = (b1 ushr 1) and 0x03
        if (layer == 0) return null
        val brIdx = (b2 ushr 4) and 0x0F
        if (brIdx == 0 || brIdx == 15) return null
        val srIdx = (b2 ushr 2) and 0x03
        if (srIdx == 3) return null
        val pad = (b2 ushr 1) and 0x01
        val mode = (b3 ushr 6) and 0x03

        val sr = when (ver) {
            3 -> SR_V1[srIdx]
            2 -> SR_V2[srIdx]
            else -> SR_V25[srIdx]
        }
        val kbps = when {
            ver == 3 && layer == 3 -> BITRATES_V1_L1[brIdx]
            ver == 3 && layer == 2 -> BITRATES_V1_L2[brIdx]
            ver == 3 && layer == 1 -> BITRATES_V1_L3[brIdx]
            layer == 3 -> BITRATES_V2_L1[brIdx]
            else -> BITRATES_V2_L23[brIdx]
        }
        if (kbps <= 0) return null
        val bitrate = kbps * 1000
        val samples = when {
            layer == 3 -> 384
            layer == 2 -> 1152
            ver == 3 -> 1152
            else -> 576
        }
        val size = when {
            layer == 3 -> (12 * bitrate / sr + pad) * 4
            ver != 3 && layer == 1 -> 72 * bitrate / sr + pad
            else -> 144 * bitrate / sr + pad
        }
        if (size < 4 || size > 4096) return null
        val ch = if (mode == 3) 1 else 2
        return FrameHeader(ver, layer, sr, ch, samples, size, mode)
    }

    private fun readHeaderAt(r: BufferedRandomReader, pos: Long): FrameHeader? {
        if (pos + 4 > r.size) return null
        val b0 = r.byteAt(pos); if (b0 != 0xFF) return null
        val b1 = r.byteAt(pos + 1); if ((b1 and 0xE0) != 0xE0) return null
        val b2 = r.byteAt(pos + 2)
        val b3 = r.byteAt(pos + 3)
        return parseHeader(b0, b1, b2, b3)
    }

    private fun skipId3v2(r: BufferedRandomReader, start: Long): Long {
        var pos = start
        val hdr = ByteArray(10)
        while (pos + 10 <= r.size && r.readBytes(pos, hdr, 10) == 10) {
            if (hdr[0] != 'I'.code.toByte() || hdr[1] != 'D'.code.toByte() || hdr[2] != '3'.code.toByte()) break
            if ((hdr[3].toInt() and 0xFF) == 0xFF || (hdr[4].toInt() and 0xFF) == 0xFF) break
            val flags = hdr[5].toInt() and 0xFF
            val s0 = hdr[6].toInt() and 0x7F
            val s1 = hdr[7].toInt() and 0x7F
            val s2 = hdr[8].toInt() and 0x7F
            val s3 = hdr[9].toInt() and 0x7F
            val tagSize = (s0 shl 21) or (s1 shl 14) or (s2 shl 7) or s3
            val footer = if ((flags and 0x10) != 0) 10 else 0
            pos += 10L + tagSize + footer
        }
        return pos
    }

    private fun isXingOrVbriFrame(r: BufferedRandomReader, pos: Long, h: FrameHeader): Boolean {
        val xingOff = when {
            h.version == 3 && h.channelMode != 3 -> 36
            h.version == 3 && h.channelMode == 3 -> 21
            h.channelMode != 3 -> 21
            else -> 13
        }
        val tag = ByteArray(4)
        if (xingOff + 4 <= h.frameSize && r.readBytes(pos + xingOff, tag, 4) == 4) {
            if ((tag[0] == 'X'.code.toByte() && tag[1] == 'i'.code.toByte() && tag[2] == 'n'.code.toByte() && tag[3] == 'g'.code.toByte()) ||
                (tag[0] == 'I'.code.toByte() && tag[1] == 'n'.code.toByte() && tag[2] == 'f'.code.toByte() && tag[3] == 'o'.code.toByte())
            ) return true
        }
        if (36 + 4 <= h.frameSize && r.readBytes(pos + 36, tag, 4) == 4) {
            if (tag[0] == 'V'.code.toByte() && tag[1] == 'B'.code.toByte() && tag[2] == 'R'.code.toByte() && tag[3] == 'I'.code.toByte()) {
                return true
            }
        }
        return false
    }

    private fun compatible(a: FrameHeader, b: FrameHeader): Boolean =
        a.version == b.version && a.layer == b.layer && a.sampleRate == b.sampleRate

    /**
     * MP3 ファイルを走査して全フレームのインデックスを作る。
     * MP3 でない（または有効な連続フレームが見つからない）ときは null を返す。
     */
    fun scan(src: RandomBytes): Mp3Index? {
        if (src.size < 128) return null
        val r = BufferedRandomReader(src)
        // MP4/WAV/FLAC/OGG 等の明らかな別形式を即座に弾く
        val magic = ByteArray(4)
        if (r.readBytes(0, magic, 4) == 4) {
            val s = String(magic, Charsets.ISO_8859_1)
            if (s == "RIFF" || s == "fLaC" || s == "OggS" || s == "\u001AE\u00DF\u00A3") return null
        }
        if (r.size >= 8 && r.readBytes(4, magic, 4) == 4) {
            val s = String(magic, Charsets.ISO_8859_1)
            if (s == "ftyp" || s == "moov" || s == "mdat") return null
        }

        val startPos = skipId3v2(r, 0L)
        val searchEnd = minOf(r.size - 4, startPos + 131072L)
        var firstPos = -1L
        var ref: FrameHeader? = null
        var p = startPos
        while (p <= searchEnd) {
            val h1 = readHeaderAt(r, p)
            if (h1 != null) {
                val p2 = p + h1.frameSize
                val h2 = readHeaderAt(r, p2)
                if (h2 != null && compatible(h1, h2)) {
                    val p3 = p2 + h2.frameSize
                    val h3 = readHeaderAt(r, p3)
                    if (h3 != null && compatible(h1, h3)) {
                        firstPos = p
                        ref = h1
                        break
                    }
                }
            }
            p++
        }
        val firstHdr = ref ?: return null

        // 先頭フレームが Xing / Info / VBRI メタデータフレームならスキップする
        var pos = firstPos
        var channels = firstHdr.channels
        if (isXingOrVbriFrame(r, pos, firstHdr)) {
            pos += firstHdr.frameSize
            val nextH = readHeaderAt(r, pos)
            if (nextH != null && compatible(firstHdr, nextH)) channels = nextH.channels
        }

        var sizes = ShortArray(4096)
        var cpOffsets = LongArray(128)
        var cpFrames = IntArray(128)
        var count = 0
        var cpCount = 0
        var expectedNextPos = -1L

        fun recordCheckpoint(frameIdx: Int, offset: Long) {
            if (cpCount == cpOffsets.size) {
                cpOffsets = cpOffsets.copyOf(cpOffsets.size * 2)
                cpFrames = cpFrames.copyOf(cpFrames.size * 2)
            }
            cpOffsets[cpCount] = offset
            cpFrames[cpCount] = frameIdx
            cpCount++
        }

        val tagPeek = ByteArray(8)
        while (pos + 4 <= r.size) {
            val h = readHeaderAt(r, pos)
            if (h != null && compatible(firstHdr, h) && pos + h.frameSize <= r.size) {
                if (count == 0 || (count and 63) == 0 || pos != expectedNextPos) {
                    recordCheckpoint(count, pos)
                }
                if (count == sizes.size) sizes = sizes.copyOf(sizes.size * 2)
                sizes[count++] = h.frameSize.toShort()
                if (h.channels > channels) channels = h.channels
                pos += h.frameSize
                expectedNextPos = pos
                continue
            }
            // 末尾タグ（ID3v1 / APEv2）なら正常終了
            val peeked = r.readBytes(pos, tagPeek, 8)
            if (peeked >= 3 && tagPeek[0] == 'T'.code.toByte() && tagPeek[1] == 'A'.code.toByte() && tagPeek[2] == 'G'.code.toByte()) {
                break
            }
            if (peeked >= 8 && String(tagPeek, 0, 8, Charsets.ISO_8859_1) == "APETAGEX") {
                break
            }
            // 途中の ID3v2 タグがあればスキップ
            if (peeked >= 3 && tagPeek[0] == 'I'.code.toByte() && tagPeek[1] == 'D'.code.toByte() && tagPeek[2] == '3'.code.toByte()) {
                val afterId3 = skipId3v2(r, pos)
                if (afterId3 > pos) { pos = afterId3; continue }
            }
            // 破損バイトの読み飛ばし（最大 16KB 先まで 2 連続フレームで再同期）
            val resyncEnd = minOf(r.size - 4, pos + 16384L)
            var found = -1L
            var q = pos + 1
            while (q <= resyncEnd) {
                val ha = readHeaderAt(r, q)
                if (ha != null && compatible(firstHdr, ha) && q + ha.frameSize <= r.size) {
                    val hb = readHeaderAt(r, q + ha.frameSize)
                    if (hb != null && compatible(firstHdr, hb)) {
                        found = q
                        break
                    }
                }
                q++
            }
            if (found < 0) break
            pos = found
        }

        if (count < 2) return null
        return Mp3Index(
            sampleRate = firstHdr.sampleRate,
            channels = channels,
            samplesPerFrame = firstHdr.samplesPerFrame,
            frameCount = count,
            frameSizes = sizes.copyOf(count),
            checkpointOffsets = cpOffsets.copyOf(cpCount),
            checkpointFrameIdx = cpFrames.copyOf(cpCount),
        )
    }
}

// =====================================================================
// 3. ADTS AAC 全フレームインデクサ（生の .aac ファイル用）
// =====================================================================

class AdtsIndex(
    val sampleRate: Int,
    val channels: Int,
    val profile: Int,
    val srIndex: Int,
    val channelConfig: Int,
    val frameCount: Int,
    val totalSamples: Long,
    private val frameSizes: ShortArray,
    private val checkpointOffsets: LongArray,
    private val checkpointSamples: LongArray,
    private val checkpointFrameIdx: IntArray,
    private val frameSampleBlocks: ByteArray, // 各フレームの raw_data_blocks + 1 (通常は 1 = 1024サンプル)
) {
    /** MediaCodec 用の AudioSpecificConfig (2バイト csd-0) */
    fun csd0(): ByteArray {
        val objType = profile + 1
        val v = ((objType and 0x1F) shl 11) or ((srIndex and 0x0F) shl 7) or ((channelConfig and 0x0F) shl 3)
        return byteArrayOf(((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
    }

    fun frameSize(frameIdx: Int): Int = frameSizes[frameIdx].toInt() and 0xFFFF

    fun startSample(frameIdx: Int): Long {
        var lo = 0
        var hi = checkpointFrameIdx.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (checkpointFrameIdx[mid] <= frameIdx) lo = mid else hi = mid - 1
        }
        var s = checkpointSamples[lo]
        for (i in checkpointFrameIdx[lo] until frameIdx) {
            s += (frameSampleBlocks[i].toInt() and 0xFF) * 1024L
        }
        return s
    }

    fun frameOffset(frameIdx: Int): Long {
        var lo = 0
        var hi = checkpointFrameIdx.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (checkpointFrameIdx[mid] <= frameIdx) lo = mid else hi = mid - 1
        }
        var off = checkpointOffsets[lo]
        for (i in checkpointFrameIdx[lo] until frameIdx) {
            off += frameSizes[i].toInt() and 0xFFFF
        }
        return off
    }

    fun frameAtSample(sample: Long): Int {
        if (frameCount <= 0) return 0
        var lo = 0
        var hi = checkpointSamples.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (checkpointSamples[mid] <= sample) lo = mid else hi = mid - 1
        }
        var s = checkpointSamples[lo]
        var idx = checkpointFrameIdx[lo]
        while (idx + 1 < frameCount) {
            val nextS = s + (frameSampleBlocks[idx].toInt() and 0xFF) * 1024L
            if (nextS > sample) break
            s = nextS
            idx++
        }
        return idx
    }
}

object AdtsScanner {
    private val ADTS_SR = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    data class AdtsHeader(
        val profile: Int,
        val srIndex: Int,
        val sampleRate: Int,
        val channelConfig: Int,
        val channels: Int,
        val frameSize: Int,
        val blocks: Int,
    )

    private fun parseHeaderAt(r: BufferedRandomReader, pos: Long): AdtsHeader? {
        if (pos + 7 > r.size) return null
        val b0 = r.byteAt(pos); if (b0 != 0xFF) return null
        val b1 = r.byteAt(pos + 1); if ((b1 and 0xF6) != 0xF0) return null
        val noCrc = (b1 and 0x01) == 1
        val b2 = r.byteAt(pos + 2)
        val b3 = r.byteAt(pos + 3)
        val b4 = r.byteAt(pos + 4)
        val b5 = r.byteAt(pos + 5)
        val b6 = r.byteAt(pos + 6)
        val profile = (b2 ushr 6) and 0x03
        val srIdx = (b2 ushr 2) and 0x0F
        if (srIdx >= ADTS_SR.size) return null
        val chCfg = ((b2 and 0x01) shl 2) or ((b3 ushr 6) and 0x03)
        if (chCfg !in 1..7) return null
        val ch = if (chCfg == 7) 8 else chCfg
        val frameLen = ((b3 and 0x03) shl 11) or (b4 shl 3) or ((b5 ushr 5) and 0x07)
        val minLen = if (noCrc) 7 else 9
        if (frameLen < minLen || frameLen > 8192 || pos + frameLen > r.size) return null
        val blocks = (b6 and 0x03) + 1
        return AdtsHeader(profile, srIdx, ADTS_SR[srIdx], chCfg, ch, frameLen, blocks)
    }

    private fun skipId3v2(r: BufferedRandomReader, start: Long): Long {
        var pos = start
        val hdr = ByteArray(10)
        while (pos + 10 <= r.size && r.readBytes(pos, hdr, 10) == 10) {
            if (hdr[0] != 'I'.code.toByte() || hdr[1] != 'D'.code.toByte() || hdr[2] != '3'.code.toByte()) break
            val flags = hdr[5].toInt() and 0xFF
            val tagSize = ((hdr[6].toInt() and 0x7F) shl 21) or ((hdr[7].toInt() and 0x7F) shl 14) or
                ((hdr[8].toInt() and 0x7F) shl 7) or (hdr[9].toInt() and 0x7F)
            pos += 10L + tagSize + (if ((flags and 0x10) != 0) 10 else 0)
        }
        return pos
    }

    fun scan(src: RandomBytes): AdtsIndex? {
        if (src.size < 64) return null
        val r = BufferedRandomReader(src)
        val startPos = skipId3v2(r, 0L)
        val h1 = parseHeaderAt(r, startPos) ?: return null
        val h2 = parseHeaderAt(r, startPos + h1.frameSize) ?: return null
        if (h1.srIndex != h2.srIndex || h1.channelConfig != h2.channelConfig) return null
        val h3 = parseHeaderAt(r, startPos + h1.frameSize + h2.frameSize) ?: return null
        if (h1.srIndex != h3.srIndex || h1.channelConfig != h3.channelConfig) return null

        var sizes = ShortArray(4096)
        var blocks = ByteArray(4096)
        var cpOffsets = LongArray(128)
        var cpSamples = LongArray(128)
        var cpFrames = IntArray(128)
        var count = 0
        var cpCount = 0
        var pos = startPos
        var sampleAcc = 0L

        while (pos + 7 <= r.size) {
            val h = parseHeaderAt(r, pos) ?: break
            if (h.srIndex != h1.srIndex || h.channelConfig != h1.channelConfig) break
            if (count == 0 || (count and 63) == 0) {
                if (cpCount == cpOffsets.size) {
                    cpOffsets = cpOffsets.copyOf(cpOffsets.size * 2)
                    cpSamples = cpSamples.copyOf(cpSamples.size * 2)
                    cpFrames = cpFrames.copyOf(cpFrames.size * 2)
                }
                cpOffsets[cpCount] = pos
                cpSamples[cpCount] = sampleAcc
                cpFrames[cpCount] = count
                cpCount++
            }
            if (count == sizes.size) {
                sizes = sizes.copyOf(sizes.size * 2)
                blocks = blocks.copyOf(blocks.size * 2)
            }
            sizes[count] = h.frameSize.toShort()
            blocks[count] = h.blocks.toByte()
            count++
            sampleAcc += h.blocks * 1024L
            pos += h.frameSize
        }

        if (count < 3) return null
        return AdtsIndex(
            sampleRate = h1.sampleRate,
            channels = h1.channels,
            profile = h1.profile,
            srIndex = h1.srIndex,
            channelConfig = h1.channelConfig,
            frameCount = count,
            totalSamples = sampleAcc,
            frameSizes = sizes.copyOf(count),
            checkpointOffsets = cpOffsets.copyOf(cpCount),
            checkpointSamples = cpSamples.copyOf(cpCount),
            checkpointFrameIdx = cpFrames.copyOf(cpCount),
            frameSampleBlocks = blocks.copyOf(count),
        )
    }
}

// =====================================================================
// 4. PTS タイムライン（M4A/FLAC/OGG/動画等の PTS ↔ 実サンプル位置の対応表）
// =====================================================================

/**
 * 先頭から順にデコードしたときの (デコーダ PTS µs, 実際の累積出力サンプル位置) の対応表。
 * 開始 PTS が 0 でないファイルや edit list・エンコーダ遅延があるファイルでも、
 * 再生シーク位置と波形・書き出しのサンプル座標を厳密に一致させる。
 */
class PtsTimeline {
    private var pts = LongArray(256)
    private var samples = LongArray(256)
    private var n = 0

    @Synchronized
    fun size(): Int = n

    @Synchronized
    fun record(ptsUs: Long, decodedSample: Long, minIntervalUs: Long = 250_000L) {
        if (ptsUs < 0 || decodedSample < 0) return
        if (n > 0) {
            // 単調増加のみ記録（不正・重複 PTS を無視）
            if (ptsUs <= pts[n - 1] || decodedSample <= samples[n - 1]) return
            if (n > 1 && ptsUs - pts[n - 1] < minIntervalUs) return
        }
        if (n == pts.size) {
            pts = pts.copyOf(pts.size * 2)
            samples = samples.copyOf(samples.size * 2)
        }
        pts[n] = ptsUs
        samples[n] = decodedSample
        n++
    }

    /** 目標の累積出力サンプル位置に対応する MediaExtractor PTS (µs) */
    @Synchronized
    fun ptsUsForSample(targetSample: Long, sampleRate: Int): Long {
        if (n == 0) return (targetSample * 1_000_000.0 / sampleRate).roundToLong().coerceAtLeast(0L)
        if (targetSample <= samples[0]) {
            val deltaUs = ((targetSample - samples[0]) * 1_000_000.0 / sampleRate).roundToLong()
            return (pts[0] + deltaUs).coerceAtLeast(0L)
        }
        if (targetSample >= samples[n - 1]) {
            val deltaUs = ((targetSample - samples[n - 1]) * 1_000_000.0 / sampleRate).roundToLong()
            return (pts[n - 1] + deltaUs).coerceAtLeast(0L)
        }
        var lo = 0
        var hi = n - 1
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (samples[mid] <= targetSample) lo = mid else hi = mid
        }
        val ds = samples[hi] - samples[lo]
        if (ds <= 0) return pts[lo]
        val frac = (targetSample - samples[lo]).toDouble() / ds
        return (pts[lo] + (pts[hi] - pts[lo]) * frac).roundToLong()
    }

    /** デコーダ出力 PTS (µs) に対応する累積出力サンプル位置 */
    @Synchronized
    fun sampleForPtsUs(ptsUs: Long, sampleRate: Int): Long {
        if (n == 0) return (ptsUs * sampleRate / 1_000_000.0).roundToLong().coerceAtLeast(0L)
        if (ptsUs <= pts[0]) {
            val deltaS = ((ptsUs - pts[0]) * sampleRate / 1_000_000.0).roundToLong()
            return (samples[0] + deltaS).coerceAtLeast(0L)
        }
        if (ptsUs >= pts[n - 1]) {
            val deltaS = ((ptsUs - pts[n - 1]) * sampleRate / 1_000_000.0).roundToLong()
            return (samples[n - 1] + deltaS).coerceAtLeast(0L)
        }
        var lo = 0
        var hi = n - 1
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (pts[mid] <= ptsUs) lo = mid else hi = mid
        }
        val dt = pts[hi] - pts[lo]
        if (dt <= 0) return samples[lo]
        val frac = (ptsUs - pts[lo]).toDouble() / dt
        return (samples[lo] + (samples[hi] - samples[lo]) * frac).roundToLong()
    }

    @Synchronized
    fun writeTo(o: DataOutputStream) {
        o.writeInt(n)
        for (i in 0 until n) {
            o.writeLong(pts[i])
            o.writeLong(samples[i])
        }
    }

    companion object {
        fun readFrom(i: DataInputStream): PtsTimeline = PtsTimeline().apply {
            val count = i.readInt().coerceAtLeast(0)
            pts = LongArray(maxOf(count, 16))
            samples = LongArray(maxOf(count, 16))
            n = count
            for (k in 0 until count) {
                pts[k] = i.readLong()
                samples[k] = i.readLong()
            }
        }
    }
}
