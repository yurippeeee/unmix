package app.unmix.separation

import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * HTDemucs の STFT / iSTFT を、PyTorch 版（demucs 4.0.1 の _spec / _ispec）と
 * 同じ手順で再現する。ONNX モデルにはこの外側の処理を含めていない。
 * Android 依存なし（JVM 上でテスト可能）。
 */
class HtDemucsDsp(val length: Int, val nfft: Int = 4096, val hop: Int = 1024) {
    val bins = nfft / 2               // モデルが扱う周波数ビン数（最後の1本は捨てる）
    val frames = ceil(length.toDouble() / hop).toInt()
    private val pad = hop / 2 * 3
    private val window = FloatArray(nfft) { (0.5 - 0.5 * cos(2 * PI * it / nfft)).toFloat() }
    private val scale = (1.0 / sqrt(nfft.toDouble())).toFloat()
    private val fft = Fft(nfft)

    // iSTFT のオーバーラップ加算の正規化係数（出力区間分のみ）
    private val outStart = nfft / 2 + pad
    private val invEnv: FloatArray = run {
        val totalFrames = frames + 4
        val env = DoubleArray(nfft + hop * (totalFrames - 1))
        for (t in 0 until totalFrames) for (n in 0 until nfft) env[t * hop + n] += (window[n] * window[n]).toDouble()
        FloatArray(length) { j -> val e = env[outStart + j]; if (e > 1e-11) (1.0 / e).toFloat() else 0f }
    }

    private val re = FloatArray(nfft)
    private val im = FloatArray(nfft)

    /**
     * 1チャンネル分の STFT を spec に書き込む。
     * spec のレイアウトは [4][bins][frames]（L実, L虚, R実, R虚）。
     */
    fun stft(x: FloatArray, spec: FloatArray, channel: Int) {
        val p1 = reflectPad(x, pad, pad + frames * hop - length)
        val p = reflectPad(p1, nfft / 2, nfft / 2)
        val reBase = (2 * channel) * bins * frames
        val imBase = (2 * channel + 1) * bins * frames
        for (t in 0 until frames) {
            val start = (t + 2) * hop
            for (n in 0 until nfft) {
                re[n] = p[start + n] * window[n]
                im[n] = 0f
            }
            fft.transform(re, im, inverse = false)
            for (f in 0 until bins) {
                spec[reBase + f * frames + t] = re[f] * scale
                spec[imBase + f * frames + t] = im[f] * scale
            }
        }
    }

    private val ola = FloatArray(nfft + hop * (frames + 3))

    /**
     * モデル出力のスペクトログラム（1パート・1チャンネル分）を波形に戻し、out に加算する。
     * src[reBase + bin * frames + frame] が実部、imBase 側が虚部。
     */
    fun istftAdd(out: FloatArray, src: FloatBuffer, reBase: Int, imBase: Int) {
        ola.fill(0f)
        // 前後2フレームは0（_ispec の F.pad(z, (2, 2))）なので計算不要
        for (t in 0 until frames) {
            for (f in 0 until bins) {
                re[f] = src.get(reBase + f * frames + t)
                im[f] = if (f == 0) 0f else src.get(imBase + f * frames + t)
            }
            // ナイキスト（f = bins）は0。エルミート対称に展開する
            re[bins] = 0f; im[bins] = 0f
            for (f in 1 until bins) {
                re[nfft - f] = re[f]
                im[nfft - f] = -im[f]
            }
            fft.transform(re, im, inverse = true)
            val base = (t + 2) * hop
            // irfft の 1/N と normalized の sqrt(N) をまとめて掛ける
            val s = scale
            for (n in 0 until nfft) ola[base + n] += re[n] * s * window[n]
        }
        for (j in 0 until length) out[j] += ola[outStart + j] * invEnv[j]
    }

    companion object {
        /** torch の reflect パディング（端のサンプルは繰り返さない） */
        fun reflectPad(x: FloatArray, left: Int, right: Int): FloatArray {
            val n = x.size
            val out = FloatArray(n + left + right)
            for (i in out.indices) {
                var k = i - left
                // 長い信号前提（パッドは信号長未満）
                if (k < 0) k = -k
                if (k >= n) k = 2 * (n - 1) - k
                out[i] = x[k]
            }
            return out
        }
    }
}

/** 2の冪サイズの複素 FFT（radix-2, in-place）。inverse=true は 1/N 正規化なし。 */
class Fft(private val n: Int) {
    private val levels = Integer.numberOfTrailingZeros(n)
    private val cosT = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
    private val sinT = FloatArray(n / 2) { sin(2 * PI * it / n).toFloat() }
    private val rev = IntArray(n) { Integer.reverse(it) ushr (32 - levels) }

    init {
        require(n > 1 && n and (n - 1) == 0) { "n must be a power of 2" }
    }

    fun transform(re: FloatArray, im: FloatArray, inverse: Boolean) {
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        val sign = if (inverse) 1f else -1f
        var size = 2
        while (size <= n) {
            val half = size / 2
            val step = n / size
            var i = 0
            while (i < n) {
                var k = 0
                for (j in i until i + half) {
                    val c = cosT[k]
                    val s = sign * sinT[k]
                    val l = j + half
                    val tre = re[l] * c - im[l] * s
                    val tim = re[l] * s + im[l] * c
                    re[l] = re[j] - tre
                    im[l] = im[j] - tim
                    re[j] += tre
                    im[j] += tim
                    k += step
                }
                i += size
            }
            size *= 2
        }
    }
}
