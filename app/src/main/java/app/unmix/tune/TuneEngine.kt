package app.unmix.tune

import android.content.Context
import android.net.Uri
import app.unmix.audio.AudioDecoder
import app.unmix.audio.RawStereoReader
import app.unmix.audio.WavWriter
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** ピッチ補正のファイル操作（filesDir/tune に置く） */
class TuneEngine(context: Context, dirName: String = "tune") {
    private val ctx = context.applicationContext
    val dir = File(ctx.filesDir, dirName).apply { mkdirs() }
    val sourceWav = File(dir, "source.wav")
    val tunedWav = File(dir, "tuned.wav")
    /** 伴奏（分離結果のボーカル以外を足したもの）。弾き語りのギターなど */
    val accompWav = File(dir, "accomp.wav")
    /** 最後に録音したもの（弾き語りとして分離し直せるように残す） */
    val lastRecording = File(dir, "last_recording.wav")
    private val f0File = File(dir, "f0.bin")
    private val nameFile = File(dir, "name.txt")

    val sourceName: String? get() = nameFile.takeIf { it.exists() }?.readText()
    private val lastRecordingNameFile = File(dir, "last_recording.txt")
    val lastRecordingName: String? get() = lastRecordingNameFile.takeIf { it.exists() }?.readText()

    fun keepRecording(wav: File, name: String) {
        wav.copyTo(lastRecording, overwrite = true)
        lastRecordingNameFile.writeText(name)
    }

    /** 分離結果のボーカル（WAV）を補正元にする */
    fun useWav(wav: File, name: String) {
        clear()
        wav.copyTo(sourceWav, overwrite = true)
        nameFile.writeText(name)
    }

    /** 端末の音声ファイルを補正元にする */
    fun useUri(uri: Uri, name: String, onProgress: (Float) -> Unit) {
        clear()
        val raw = File(ctx.cacheDir, "tune_input.f32")
        try {
            AudioDecoder.decodeToRawFile(ctx, uri, raw, { false }, onProgress)
            RawStereoReader(raw).use { reader ->
                WavWriter(sourceWav).use { w ->
                    val n = 1 shl 16
                    val l = FloatArray(n)
                    val r = FloatArray(n)
                    var pos = 0L
                    while (pos < reader.frames) {
                        reader.read(pos, l, r)
                        w.write(l, r, minOf(n.toLong(), reader.frames - pos).toInt())
                        pos += n
                    }
                }
            }
            nameFile.writeText(name)
        } finally {
            raw.delete()
        }
    }

    /** 分離結果のボーカルを補正元にし、それ以外のパートを足して伴奏を作る */
    fun useSeparated(vocals: File, others: List<File>, name: String) {
        clear()
        vocals.copyTo(sourceWav, overwrite = true)
        if (others.isNotEmpty()) mixWavs(others.map { it to 1f }, accompWav, clip = false)
        nameFile.writeText(name)
    }

    /** ボーカル（補正後があればそれ）と伴奏を合わせて out に書き出す */
    fun renderMix(out: File, vocalGain: Float) {
        val vocal = if (tunedWav.exists()) tunedWav else sourceWav
        mixWavs(listOf(vocal to vocalGain, accompWav to 1f), out, clip = true)
    }

    /** WavWriter 形式の WAV を音量をかけて足し合わせる（長さは一番短いものに合わせる） */
    private fun mixWavs(inputs: List<Pair<File, Float>>, out: File, clip: Boolean) {
        val rafs = inputs.map { RandomAccessFile(it.first, "r") }
        try {
            val frames = rafs.minOf { (it.length() - WavWriter.HEADER_SIZE) / 4 }
            val n = 1 shl 15
            val bb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
            val l = FloatArray(n)
            val r = FloatArray(n)
            WavWriter(out).use { w ->
                var pos = 0L
                while (pos < frames) {
                    val c = minOf(n.toLong(), frames - pos).toInt()
                    l.fill(0f, 0, c); r.fill(0f, 0, c)
                    for ((k, raf) in rafs.withIndex()) {
                        val g = inputs[k].second / 32768f
                        bb.clear(); bb.limit(c * 4)
                        raf.channel.read(bb, WavWriter.HEADER_SIZE + pos * 4)
                        bb.flip()
                        val sb = bb.asShortBuffer()
                        for (i in 0 until c) { l[i] += sb.get(2 * i) * g; r[i] += sb.get(2 * i + 1) * g }
                    }
                    if (clip) for (i in 0 until c) { l[i] = softClip(l[i]); r[i] = softClip(r[i]) }
                    w.write(l, r, c)
                    pos += c
                }
            }
        } finally {
            rafs.forEach { it.close() }
        }
    }

    private fun clear() {
        listOf(sourceWav, tunedWav, accompWav, f0File, nameFile).forEach { it.delete() }
    }

    /** 音程を解析（結果はキャッシュ） */
    fun analyze(onProgress: (Float) -> Unit): FloatArray {
        loadF0()?.let { return it }
        val ds = PitchDetector.Downsampler()
        val frames = readSamples { buf, n -> for (i in 0 until n) ds.push((buf[2 * i] + buf[2 * i + 1]) / 65536f) }
        val f0 = PitchDetector.detect(ds.result(), frames, onProgress)
        DataOutputStream(f0File.outputStream().buffered()).use { o ->
            o.writeInt(f0.size); f0.forEach { o.writeFloat(it) }
        }
        return f0
    }

    fun loadF0(): FloatArray? = f0File.takeIf { it.exists() && sourceWav.exists() }?.let { f ->
        DataInputStream(f.inputStream().buffered()).use { i -> FloatArray(i.readInt()) { i.readFloat() } }
    }

    /** 補正して tuned.wav を作る */
    fun render(f0: FloatArray, params: TuneParams, reverbParams: ReverbParams, onProgress: (Float) -> Unit) {
        val frames = ((sourceWav.length() - WavWriter.HEADER_SIZE) / 4).toInt()
        val input = ShortArray(frames * 2)
        var k = 0
        readSamples { buf, n -> System.arraycopy(buf, 0, input, k, n * 2); k += n * 2 }
        val ratio = PitchCorrector.ratios(f0, params)
        val tmp = File(dir, "tuned.tmp")
        val reverb = Reverb(reverbParams)
        WavWriter(tmp).use { w ->
            Psola.process(input, f0, ratio, { l, r, c ->
                reverb.process(l, r, c)
                if (reverbParams.enabled) for (i in 0 until c) { l[i] = softClip(l[i]); r[i] = softClip(r[i]) }
                w.write(l, r, c)
            }, onProgress)
        }
        tmp.renameTo(tunedWav)
    }

    /** 0.9 を超えた分だけやわらかく丸める（リバーブで音が割れないように） */
    private fun softClip(x: Float): Float {
        val a = kotlin.math.abs(x)
        if (a <= 0.9f) return x
        return kotlin.math.sign(x) * (0.9f + 0.1f * kotlin.math.tanh((a - 0.9f) / 0.1f))
    }

    /** source.wav を先頭から順に読む。@return 総フレーム数 */
    private fun readSamples(block: (ShortArray, Int) -> Unit): Long {
        RandomAccessFile(sourceWav, "r").use { raf ->
            val frames = (raf.length() - WavWriter.HEADER_SIZE) / 4
            val n = 1 shl 16
            val bb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
            val buf = ShortArray(n * 2)
            var pos = 0L
            while (pos < frames) {
                val c = minOf(n.toLong(), frames - pos).toInt()
                bb.clear(); bb.limit(c * 4)
                raf.channel.read(bb, WavWriter.HEADER_SIZE + pos * 4)
                bb.flip()
                bb.asShortBuffer().get(buf, 0, c * 2)
                block(buf, c)
                pos += c
            }
            return frames
        }
    }
}
