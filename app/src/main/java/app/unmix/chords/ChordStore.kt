package app.unmix.chords

import app.unmix.separation.Stem
import java.io.File

/** 分離結果フォルダのコード解析結果（chords.json）を読み書きする */
object ChordStore {
    private const val FILE = "chords.json"

    fun load(dir: File): List<ChordSegment>? =
        File(dir, FILE).takeIf { it.exists() }?.let { runCatching { ChordAnalyzer.fromJson(it.readText()) }.getOrNull() }

    fun analyzeAndSave(dir: File, onProgress: (Float) -> Unit = {}): List<ChordSegment> {
        val main = File(dir, Stem.GUITAR.fileName).takeIf { it.exists() } ?: File(dir, Stem.OTHER.fileName)
        val bass = File(dir, Stem.BASS.fileName).takeIf { it.exists() }
        val segs = ChordAnalyzer.analyze(main, bass, onProgress)
        File(dir, FILE).writeText(ChordAnalyzer.toJson(segs, main.nameWithoutExtension))
        return segs
    }
}
