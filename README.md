# Unmix

端末内だけで音源分離する Android アプリ（Kotlin + Jetpack Compose）。

- 音声ファイル（mp3 / wav / m4a）を選んで、ボーカル／ドラム／ベース／ギター／ピアノ／その他に分離
- パートごとに再生・ミュート・保存（WAV）
- 処理はバックグラウンド（通知に進捗%表示）。曲を区切って処理し、クロスフェードで結合

## APK の入手

GitHub の **Actions** タブ → 最新の「Build debug APK」→ **Artifacts** の `unmix-debug-apk` をダウンロード（zip 内の apk をインストール）。

debug 署名鍵はリポジトリに固定（`app/debug.keystore`）なので、新しい APK を上書きインストールできます。

## 状態

- [x] UI・デコード・分割処理・再生・保存・Actions ビルド
- [ ] Demucs (htdemucs_6s) の ONNX 変換と組み込み（現在はデモモード：「その他」に原曲を出力）
