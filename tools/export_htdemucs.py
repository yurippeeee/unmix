"""
Demucs (htdemucs_6s) を ONNX に変換する。

HTDemucs は内部で STFT / iSTFT（複素数演算）を使うが、ONNX ではうまく扱えない。
そこで STFT / iSTFT をモデルの外に出し、残りのニューラルネット部分だけを書き出す。
STFT / iSTFT はアプリ側（Kotlin, HtDemucsDsp.kt）で計算する。

  入力  mix  [1, 2, L]            ステレオ波形（L = 学習時セグメント長）
        spec [1, 4, 2048, T]      mix の STFT（L実,L虚,R実,R虚）
  出力  spec_out [1, S, 4, 2048, T]  各パートのスペクトログラム（iSTFT前）
        wave_out [1, S, 2, L]        各パートの時間領域ブランチ出力
  最終出力 = wave_out + iSTFT(spec_out)

重みは fp16 で保存し、読み込み時に fp32 に戻して計算する（ファイルサイズ半減、
Android の CPU でも確実に動くようにするため）。

使い方:
  python export_htdemucs.py --out OUTDIR [--model htdemucs_6s] [--verify]
  python export_htdemucs.py --out OUTDIR --random   # 重みDLなしの動作確認用
"""
import argparse
import json
import math
import os

import numpy as np
import torch
import torch.nn.functional as F
from einops import rearrange


class Core(torch.nn.Module):
    """HTDemucs.forward から STFT/iSTFT を除いた部分（demucs 4.0.1 準拠）。"""

    def __init__(self, m):
        super().__init__()
        self.m = m

    def forward(self, mix, mag):
        m = self.m
        x = mag
        B, C, Fq, T = x.shape
        mean = x.mean(dim=(1, 2, 3), keepdim=True)
        std = x.std(dim=(1, 2, 3), keepdim=True)
        x = (x - mean) / (1e-5 + std)

        xt = mix
        meant = xt.mean(dim=(1, 2), keepdim=True)
        stdt = xt.std(dim=(1, 2), keepdim=True)
        xt = (xt - meant) / (1e-5 + stdt)

        saved, saved_t, lengths, lengths_t = [], [], [], []
        for idx, encode in enumerate(m.encoder):
            lengths.append(x.shape[-1])
            inject = None
            if idx < len(m.tencoder):
                lengths_t.append(xt.shape[-1])
                tenc = m.tencoder[idx]
                xt = tenc(xt)
                if not tenc.empty:
                    saved_t.append(xt)
                else:
                    inject = xt
            x = encode(x, inject)
            if idx == 0 and m.freq_emb is not None:
                frs = torch.arange(x.shape[-2], device=x.device)
                emb = m.freq_emb(frs).t()[None, :, :, None].expand_as(x)
                x = x + m.freq_emb_scale * emb
            saved.append(x)

        if m.crosstransformer:
            if m.bottom_channels:
                b, c, f, t = x.shape
                x = rearrange(x, "b c f t-> b c (f t)")
                x = m.channel_upsampler(x)
                x = rearrange(x, "b c (f t)-> b c f t", f=f)
                xt = m.channel_upsampler_t(xt)
            x, xt = m.crosstransformer(x, xt)
            if m.bottom_channels:
                x = rearrange(x, "b c f t-> b c (f t)")
                x = m.channel_downsampler(x)
                x = rearrange(x, "b c (f t)-> b c f t", f=f)
                xt = m.channel_downsampler_t(xt)

        for idx, decode in enumerate(m.decoder):
            skip = saved.pop(-1)
            x, pre = decode(x, skip, lengths.pop(-1))
            offset = m.depth - len(m.tdecoder)
            if idx >= offset:
                tdec = m.tdecoder[idx - offset]
                length_t = lengths_t.pop(-1)
                if tdec.empty:
                    pre = pre[:, :, 0]
                    xt, _ = tdec(pre, None, length_t)
                else:
                    skip = saved_t.pop(-1)
                    xt, _ = tdec(xt, skip, length_t)

        S = len(m.sources)
        x = x.view(B, S, -1, Fq, T)
        x = x * std[:, None] + mean[:, None]
        xt = xt.view(B, S, -1, mix.shape[-1])
        xt = xt * stdt[:, None] + meant[:, None]
        return x, xt


def load_model(name, random):
    if random:
        from demucs.htdemucs import HTDemucs
        from fractions import Fraction
        m = HTDemucs(sources=["drums", "bass", "other", "vocals", "guitar", "piano"], segment=Fraction(39, 5))
        m.eval()
        return m
    from demucs.pretrained import get_model
    from demucs.apply import BagOfModels
    model = get_model(name)
    if isinstance(model, BagOfModels):
        assert len(model.models) == 1, "複数モデルのバッグは未対応"
        model = model.models[0]
    model.eval()
    return model


# ---- アプリ側 (Kotlin) と同じ手順の STFT / iSTFT（numpy, 検証用） ----

def reflect_pad(x, left, right):
    return np.pad(x, ((0, 0), (left, right)), mode="reflect")


def dsp_stft(mix, nfft, hop):
    L = mix.shape[-1]
    le = math.ceil(L / hop)
    pad = hop // 2 * 3
    p = reflect_pad(mix, pad, pad + le * hop - L)
    p = reflect_pad(p, nfft // 2, nfft // 2)
    win = np.hanning(nfft + 1)[:-1]  # periodic hann
    out = np.zeros((4, nfft // 2, le), np.float32)
    for t in range(le):
        seg = p[:, (t + 2) * hop:(t + 2) * hop + nfft] * win
        z = np.fft.rfft(seg, axis=-1)[:, : nfft // 2] / math.sqrt(nfft)
        for c in range(2):
            out[2 * c, :, t] = z[c].real
            out[2 * c + 1, :, t] = z[c].imag
    return out


def dsp_istft(spec, nfft, hop, L):
    """spec: [4, F, le] -> [2, L]"""
    le = spec.shape[-1]
    pad = hop // 2 * 3
    frames = le + 4
    win = np.hanning(nfft + 1)[:-1]
    total = nfft + hop * (frames - 1)
    ola = np.zeros((2, total))
    env = np.zeros(total)
    for tf in range(frames):
        env[tf * hop: tf * hop + nfft] += win ** 2
        t = tf - 2
        if t < 0 or t >= le:
            continue
        for c in range(2):
            z = np.zeros(nfft // 2 + 1, complex)
            z[: nfft // 2] = spec[2 * c, :, t] + 1j * spec[2 * c + 1, :, t]
            z[0] = z[0].real
            y = np.fft.irfft(z, nfft) * math.sqrt(nfft)
            ola[c, tf * hop: tf * hop + nfft] += y * win
    s = nfft // 2 + pad
    return (ola[:, s: s + L] / env[s: s + L]).astype(np.float32)


def fp16_weights(path):
    import onnx
    from onnx import TensorProto, helper, numpy_helper
    model = onnx.load(path)
    g = model.graph
    casts = []
    for init in list(g.initializer):
        if init.data_type != TensorProto.FLOAT:
            continue
        arr = numpy_helper.to_array(init)
        if arr.size < 16:
            continue
        new = numpy_helper.from_array(arr.astype(np.float16), init.name + "__fp16")
        g.initializer.remove(init)
        g.initializer.append(new)
        casts.append(helper.make_node("Cast", [new.name], [init.name], to=TensorProto.FLOAT,
                                      name=init.name + "__cast"))
    for n in reversed(casts):
        g.node.insert(0, n)
    onnx.save(model, path)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="htdemucs_6s")
    ap.add_argument("--out", required=True)
    ap.add_argument("--random", action="store_true")
    ap.add_argument("--verify", action="store_true")
    ap.add_argument("--fp32", action="store_true")
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)
    torch.manual_seed(0)
    # eval時の MultiheadAttention 高速パスは ONNX 非対応なので無効化
    torch.backends.mha.set_fastpath_enabled(False)

    m = load_model(args.model, args.random)
    L = int(m.segment * m.samplerate)
    nfft, hop = m.nfft, m.hop_length
    le = math.ceil(L / hop)
    print(f"sources={m.sources} samplerate={m.samplerate} segment={L} nfft={nfft} hop={hop} frames={le}")

    core = Core(m).eval()
    mix = torch.randn(1, 2, L) * 0.1
    spec = torch.from_numpy(dsp_stft(mix[0].numpy(), nfft, hop))[None]

    # STFT が本家と一致するか確認
    z = m._spec(mix)
    ref_mag = m._magnitude(z)
    print("stft max err:", (ref_mag - spec).abs().max().item())

    name = f"{args.model}.onnx"
    path = os.path.join(args.out, name)
    with torch.no_grad():
        torch.onnx.export(core, (mix, spec), path, opset_version=17,
                          input_names=["mix", "spec"], output_names=["spec_out", "wave_out"],
                          do_constant_folding=True, dynamo=False)
    with open(os.path.join(args.out, f"{args.model}.json"), "w") as f:
        json.dump({"sources": list(m.sources), "segment": L, "nfft": nfft, "hop": hop,
                   "samplerate": m.samplerate, "name": args.model}, f)

    def run_pipeline():
        import onnxruntime as ort
        sess = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
        spec_out, wave_out = sess.run(None, {"mix": mix.numpy(), "spec": spec.numpy()})
        S = len(m.sources)
        out = np.stack([wave_out[0, s] + dsp_istft(spec_out[0, s], nfft, hop, L) for s in range(S)])
        return out, spec_out, wave_out

    if args.verify:
        with torch.no_grad():
            ref = m(mix)[0].numpy()  # [S, 2, L]
        out, spec_out, wave_out = run_pipeline()
        err = np.abs(out - ref).max()
        print(f"fp32 pipeline max err: {err:.2e} (ref peak {np.abs(ref).max():.3f})")
        if not err < 1e-3 * max(1.0, np.abs(ref).max()):
            raise SystemExit("verification failed")
        for k, v in {"mix": mix.numpy()[0], "spec": spec.numpy()[0], "spec_out": spec_out[0],
                     "wave_out": wave_out[0], "ref": ref}.items():
            np.save(os.path.join(args.out, f"verify_{k}.npy"), v)

    if not args.fp32:
        fp16_weights(path)
        if args.verify:
            out16, _, _ = run_pipeline()
            snr = 10 * np.log10((ref ** 2).sum() / ((out16 - ref) ** 2).sum())
            print(f"fp16-weights SNR vs fp32: {snr:.1f} dB")
    print(f"onnx size: {os.path.getsize(path) / 1e6:.1f} MB")


if __name__ == "__main__":
    main()
