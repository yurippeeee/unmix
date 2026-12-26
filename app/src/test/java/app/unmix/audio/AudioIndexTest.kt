package app.unmix.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class AudioIndexTest {

    // ---- WAV テスト ----

    @Test
    fun wavParserHandles16BitWithExtraChunksAndRandomSeek() {
        val sr = 48000
        val ch = 2
        val frames = 1000
        val pcm = ShortArray(frames * ch) { idx -> ((idx * 37) % 30000 - 15000).toShort() }
        val junkPayload = byteArrayOf(1, 2, 3, 4, 5) // 奇数長 → 1バイトパディングが付く
        val dataBytes = frames * ch * 2
        val out = ByteArrayOutputStream()
        fun le32(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        fun le16(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()

        out.write("RIFF".toByteArray())
        out.write(le32(4 + (8 + 6) + (8 + 16) + (8 + dataBytes)))
        out.write("WAVE".toByteArray())
        // JUNK チャンク（奇数長 + パディング）
        out.write("JUNK".toByteArray()); out.write(le32(junkPayload.size)); out.write(junkPayload); out.write(0)
        // fmt チャンク
        out.write("fmt ".toByteArray()); out.write(le32(16))
        out.write(le16(1)); out.write(le16(ch)); out.write(le32(sr))
        out.write(le32(sr * ch * 2)); out.write(le16(ch * 2)); out.write(le16(16))
        // data チャンク
        out.write("data".toByteArray()); out.write(le32(dataBytes))
        val bb = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in pcm) bb.putShort(s)
        out.write(bb.array())

        val rb = ByteArrayRandomBytes(out.toByteArray())
        val info = WavParser.parse(rb)
        assertNotNull(info)
        info!!
        assertEquals(sr, info.sampleRate)
        assertEquals(ch, info.channels)
        assertEquals(frames.toLong(), info.totalFrames)

        // 途中フレーム（777番目）からランダム読み込みして 1サンプルもズレないことを確認
        val readBuf = ShortArray(200 * ch)
        val scratch = ByteArray(200 * info.blockAlign)
        val n = info.readPcm16(rb, 777, 200, readBuf, scratch)
        assertEquals(200, n)
        for (i in 0 until 200 * ch) {
            assertEquals(pcm[777 * ch + i], readBuf[i])
        }
    }

    @Test
    fun wavParserHandles24BitAnd32BitFloat() {
        fun buildWav(formatTag: Int, bits: Int, channels: Int, sampleRate: Int, payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            fun le32(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
            fun le16(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
            val blockAlign = channels * (bits / 8)
            out.write("RIFF".toByteArray()); out.write(le32(36 + payload.size)); out.write("WAVE".toByteArray())
            out.write("fmt ".toByteArray()); out.write(le32(16))
            out.write(le16(formatTag)); out.write(le16(channels)); out.write(le32(sampleRate))
            out.write(le32(sampleRate * blockAlign)); out.write(le16(blockAlign)); out.write(le16(bits))
            out.write("data".toByteArray()); out.write(le32(payload.size)); out.write(payload)
            return out.toByteArray()
        }

        // 24bit モノラル: +0.5 (0x400000) と -0.5 (0xC00000)
        val p24 = byteArrayOf(0x00, 0x00, 0x40, 0x00, 0x00, 0xC0.toByte())
        val rb24 = ByteArrayRandomBytes(buildWav(1, 24, 1, 44100, p24))
        val info24 = WavParser.parse(rb24)!!
        val out24 = ShortArray(2)
        assertEquals(2, info24.readPcm16(rb24, 0, 2, out24, ByteArray(16)))
        assertEquals(16384.toShort(), out24[0])
        assertEquals((-16384).toShort(), out24[1])

        // 32bit IEEE Float ステレオ: [0.5f, -1.0f]
        val pf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.5f).putFloat(-1.0f).array()
        val rbF = ByteArrayRandomBytes(buildWav(3, 32, 2, 48000, pf))
        val infoF = WavParser.parse(rbF)!!
        val outF = ShortArray(2)
        assertEquals(1, infoF.readPcm16(rbF, 0, 1, outF, ByteArray(16)))
        assertTrue(abs(outF[0] - 16383) <= 1)
        assertEquals((-32767).toShort(), outF[1])
    }

    // ---- MP3 全フレームインデクサテスト ----

    private fun makeMp3Frame(brIdx: Int, srIdx: Int, pad: Int, ver: Int = 3, layer: Int = 1, mode: Int = 0, payloadTag: Pair<Int, String>? = null): ByteArray {
        val b0 = 0xFF
        val b1 = 0xE0 or ((ver and 3) shl 3) or ((layer and 3) shl 1) or 1 // no CRC
        val b2 = ((brIdx and 0xF) shl 4) or ((srIdx and 3) shl 2) or ((pad and 1) shl 1)
        val b3 = (mode and 3) shl 6
        val hdr = Mp3Scanner.parseHeader(b0, b1, b2, b3)!!
        val frame = ByteArray(hdr.frameSize)
        frame[0] = b0.toByte(); frame[1] = b1.toByte(); frame[2] = b2.toByte(); frame[3] = b3.toByte()
        if (payloadTag != null) {
            val (off, tag) = payloadTag
            for (i in tag.indices) frame[off + i] = tag[i].code.toByte()
        }
        return frame
    }

    @Test
    fun mp3ScannerIndexesVbrWithId3XingMidGarbageAndId3v1ExactToByte() {
        val out = ByteArrayOutputStream()
        // 1. 先頭 ID3v2 タグ（サイズ 100 バイト、synchsafe）
        out.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 100))
        out.write(ByteArray(100) { 0x55 })

        // 2. 先頭 Xing メタデータフレーム（スキップされるべき）
        out.write(makeMp3Frame(brIdx = 9, srIdx = 0, pad = 0, payloadTag = 36 to "Xing"))

        // 3. VBR 音声フレーム 500 個（途中にゴミ 73 バイトを挟む）
        val expectedOffsets = LongArray(500)
        val expectedSizes = IntArray(500)
        val vbrBrIndices = intArrayOf(1, 3, 5, 9, 11, 14, 7, 10, 13, 4) // 32kbps..320kbps
        for (k in 0 until 500) {
            if (k == 211) {
                // 途中破損ゴミ（非同期バイト）
                out.write(ByteArray(73) { 0x42 })
            }
            expectedOffsets[k] = out.size().toLong()
            val frame = makeMp3Frame(brIdx = vbrBrIndices[k % vbrBrIndices.size], srIdx = 0, pad = k % 2)
            expectedSizes[k] = frame.size
            out.write(frame)
        }

        // 4. 末尾 ID3v1 タグ（128バイト、音声フレームに含まれないべき）
        out.write("TAG".toByteArray())
        out.write(ByteArray(125))

        val idx = Mp3Scanner.scan(ByteArrayRandomBytes(out.toByteArray()))
        assertNotNull(idx)
        idx!!
        assertEquals(44100, idx.sampleRate)
        assertEquals(2, idx.channels)
        assertEquals(1152, idx.samplesPerFrame)
        assertEquals(500, idx.frameCount)
        assertEquals(500L * 1152L, idx.totalSamples)

        // 全 500 フレームのバイト位置・サイズ・開始サンプルが 1 バイトの誤差もなく一致すること
        for (k in 0 until 500) {
            assertEquals("offset mismatch at frame $k", expectedOffsets[k], idx.frameOffset(k))
            assertEquals("size mismatch at frame $k", expectedSizes[k], idx.frameSize(k))
            assertEquals("sample mismatch at frame $k", k * 1152L, idx.startSample(k))
            assertEquals(k, idx.frameAtSample(k * 1152L + 500))
        }
    }

    @Test
    fun mp3ScannerHandlesMpeg2AndRejectsNonMp3() {
        // MPEG2 Layer III, 22050Hz, mono (576 samples/frame)
        val out = ByteArrayOutputStream()
        for (k in 0 until 20) {
            out.write(makeMp3Frame(brIdx = 8, srIdx = 0, pad = k % 2, ver = 2, layer = 1, mode = 3))
        }
        val idx = Mp3Scanner.scan(ByteArrayRandomBytes(out.toByteArray()))!!
        assertEquals(22050, idx.sampleRate)
        assertEquals(1, idx.channels)
        assertEquals(576, idx.samplesPerFrame)
        assertEquals(20, idx.frameCount)

        // MP4 (ftyp) や WAV (RIFF) は誤認しない
        assertNull(Mp3Scanner.scan(ByteArrayRandomBytes(ByteArray(512).also {
            "ftyp".toByteArray().copyInto(it, 4)
        })))
        assertNull(Mp3Scanner.scan(ByteArrayRandomBytes(ByteArray(512).also {
            "RIFF".toByteArray().copyInto(it, 0)
        })))
    }

    // ---- ADTS AAC テスト ----

    private fun makeAdtsFrame(payloadLen: Int, profile: Int = 1, srIdx: Int = 4, chCfg: Int = 2): ByteArray {
        val frameLen = 7 + payloadLen
        val frame = ByteArray(frameLen)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xF1.toByte() // MPEG-4, layer 0, no CRC
        frame[2] = (((profile and 3) shl 6) or ((srIdx and 0xF) shl 2) or ((chCfg ushr 2) and 1)).toByte()
        frame[3] = (((chCfg and 3) shl 6) or ((frameLen ushr 11) and 3)).toByte()
        frame[4] = ((frameLen ushr 3) and 0xFF).toByte()
        frame[5] = (((frameLen and 7) shl 5) or 0x1F).toByte()
        frame[6] = 0xFC.toByte() // 1 raw data block (1024 samples)
        return frame
    }

    @Test
    fun adtsScannerIndexesVariableFramesAndBuildsCsd0() {
        val out = ByteArrayOutputStream()
        val offsets = LongArray(100)
        val sizes = IntArray(100)
        for (k in 0 until 100) {
            offsets[k] = out.size().toLong()
            val frame = makeAdtsFrame(payloadLen = 100 + (k * 17) % 300)
            sizes[k] = frame.size
            out.write(frame)
        }
        val idx = AdtsScanner.scan(ByteArrayRandomBytes(out.toByteArray()))!!
        assertEquals(44100, idx.sampleRate)
        assertEquals(2, idx.channels)
        assertEquals(100, idx.frameCount)
        assertEquals(100L * 1024L, idx.totalSamples)
        assertArrayEquals(byteArrayOf(0x12, 0x10), idx.csd0())
        for (k in 0 until 100) {
            assertEquals(offsets[k], idx.frameOffset(k))
            assertEquals(sizes[k], idx.frameSize(k))
            assertEquals(k * 1024L, idx.startSample(k))
            assertEquals(k, idx.frameAtSample(k * 1024L + 333))
        }
    }

    // ---- PtsTimeline テスト ----

    @Test
    fun ptsTimelineMapsNonZeroStartAndRoundTripsSerialization() {
        val sr = 48000
        val tl = PtsTimeline()
        val basePts = 1_500_000L // 開始 PTS が 1.5 秒のファイル（動画音声や edit list 付き M4A 等）
        for (sec in 0..60) {
            // 1秒ごとにわずかに非線形なオフセットを入れてテスト
            val sample = sec.toLong() * sr
            val ptsUs = basePts + sec * 1_000_000L + sec * 500L
            tl.record(ptsUs, sample)
        }
        // 補間の往復精度を確認（30.5秒の位置）
        val target = 30L * sr + sr / 2
        val pts = tl.ptsUsForSample(target, sr)
        val back = tl.sampleForPtsUs(pts, sr)
        assertTrue("round-trip error too large: ${abs(back - target)}", abs(back - target) <= 2)

        // 先頭（サンプル 0 → 1.5秒の PTS）
        assertEquals(basePts, tl.ptsUsForSample(0L, sr))
        assertEquals(0L, tl.sampleForPtsUs(basePts, sr))

        // シリアライズ往復
        val bytes = ByteArrayOutputStream().also { baos ->
            DataOutputStream(baos).use { tl.writeTo(it) }
        }.toByteArray()
        val restored = DataInputStream(ByteArrayInputStream(bytes)).use { PtsTimeline.readFrom(it) }
        assertEquals(tl.size(), restored.size())
        assertEquals(pts, restored.ptsUsForSample(target, sr))
        assertEquals(back, restored.sampleForPtsUs(pts, sr))
    }
}
