"""HtDemucsDsp のユニットテスト用参照データを、本家 demucs の _spec / _ispec から作る。"""
import sys
import numpy as np
import torch
from demucs.htdemucs import HTDemucs

out = sys.argv[1]
L = 10000
torch.manual_seed(0)
m = HTDemucs(sources=["a"])
x = torch.randn(1, 2, L) * 0.3
spec = m._magnitude(m._spec(x))[0]                  # [4, 2048, T]
y = torch.randn(1, 1, 4, spec.shape[1], spec.shape[2])  # 任意のスペクトログラム
wave = m._ispec(m._mask(None, y), L)[0, 0]          # [2, L]
for name, a in {"x": x[0], "spec": spec, "y": y[0, 0], "wave": wave}.items():
    a.numpy().astype("<f4").tofile(f"{out}/dsp_{name}.f32")
print(spec.shape)
