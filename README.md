# Unmix

端末内だけで音源分離する Android アプリ（Kotlin + Jetpack Compose）。

- 音声ファイル（mp3 / wav / m4a）を選んで、ボーカル／ドラム／ベース／ギター／ピアノ／その他に分離
- パートごとに再生・ミュート・保存（WAV）
- 歌声のピッチ補正（キー指定、補正の強さ・速さ、リバーブ、補正前後の聴き比べと音程グラフ）
- 弾き語りモード：声とギターを分離 → 声だけ補正・リバーブ → ギターと合わせて保存
- 録音と、リアルタイム音程チェック（ぴったり・高め・低め、セントのずれ、キー内外、直近5秒のグラフ）
- ギターのコードを推定し、再生に合わせてコード名・押さえ方の図・構成音を表示
- 処理はバックグラウンド（通知に進捗%表示）。曲を区切って処理し、クロスフェードで結合

## APK の入手

GitHub の **Actions** タブ → 最新の「Build debug APK」→ **Artifacts** の `unmix-debug-apk` をダウンロード（zip 内の apk をインストール）。

debug 署名鍵はリポジトリに固定（`app/debug.keystore`）なので、新しい APK を上書きインストールできます。

## 仕組み

- 分離モデル: Demucs `htdemucs_6s` を ONNX に変換（`tools/export_htdemucs.py`、Actions 上で実行・キャッシュ）
  - STFT / iSTFT はモデルの外に出し、アプリ側（`HtDemucsDsp.kt`）で計算
  - 重みは fp16 で保存（約60MB、fp32 比 SNR 約78dB）し、APK に同梱
- 推論: ONNX Runtime Android（CPU）。7.8秒ずつ 25% 重ねて処理し、クロスフェードで結合
- コード推定: ギター（なければ「その他」）のクロマ＋ベースのルート音でテンプレート照合し、Viterbi で平滑化（`ChordAnalyzer.kt`、モデル不要）
- ピッチ補正: YIN で音程検出 → 音階の近い音へ（往復ローパスでビブラートを保持）→ TD-PSOLA で声色を保って音程変更（`tune/PitchDsp.kt`）
