package app.unmix.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.unmix.chords.ChordSegment
import app.unmix.chords.GuitarVoicings
import app.unmix.chords.NOTE_NAMES

private val NOTE_NAMES_JA = mapOf(
    "C" to "ド", "C#" to "ド#", "D" to "レ", "Eb" to "ミb", "E" to "ミ", "F" to "ファ",
    "F#" to "ファ#", "G" to "ソ", "Ab" to "ラb", "A" to "ラ", "Bb" to "シb", "B" to "シ",
)

@Composable
fun ChordCard(chords: List<ChordSegment>?, positionMs: Long, onSeek: (Long) -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("3. ギターのコード（推定）", style = MaterialTheme.typography.titleMedium)
            if (chords == null) {
                Text("コード解析中…", style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                return@Column
            }
            val named = chords.filter { !it.isSilent }
            if (named.isEmpty()) {
                Text("コードを検出できませんでした", style = MaterialTheme.typography.bodyMedium)
                return@Column
            }
            val curIdx = chords.indexOfLast { it.startMs <= positionMs }.coerceAtLeast(0)
            val current = chords[curIdx]
            val next = chords.drop(curIdx + 1).firstOrNull { !it.isSilent && it.notes != current.notes }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (!current.isSilent) {
                    ChordDiagram(current.notes, current.label?.root ?: current.notes.first(), Modifier.size(120.dp, 150.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(current.displayName, fontSize = 36.sp, fontWeight = FontWeight.Bold)
                        val names = current.notes.map { NOTE_NAMES[it] }
                        Text("構成音: " + names.joinToString("・"), style = MaterialTheme.typography.bodyMedium)
                        Text(names.joinToString("・") { NOTE_NAMES_JA[it] ?: it }, style = MaterialTheme.typography.bodySmall)
                        if (current.label == null) {
                            Text("（コード名なし）", style = MaterialTheme.typography.bodySmall)
                        }
                        next?.let {
                            Text("次: ${it.displayName}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary)
                        }
                    }
                } else {
                    Text("N.C.（コードなし）", fontSize = 28.sp)
                }
            }

            // コード進行（タップでその位置へ）
            val scroll = rememberScrollState()
            Row(Modifier.horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (seg in named) {
                    val active = seg.startMs <= positionMs && positionMs < seg.endMs
                    AssistChip(
                        onClick = { onSeek(seg.startMs) },
                        label = { Text("${seg.displayName}  ${formatTime(seg.startMs)}") },
                        colors = if (active) AssistChipDefaults.assistChipColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer
                        ) else AssistChipDefaults.assistChipColors(),
                    )
                }
            }
            // 再生位置のコードが見えるように自動スクロール
            val activeIndex = named.indexOfLast { it.startMs <= positionMs }
            LaunchedEffect(activeIndex) {
                if (activeIndex >= 0 && scroll.maxValue > 0) {
                    val target = (scroll.maxValue.toFloat() * activeIndex / named.size).toInt()
                    scroll.animateScrollTo(target)
                }
            }
            Text(
                "※分離したギターの音から構成音を推定し、押さえ方は構成音から自動で探しています（一例）。赤丸はルート音。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** 押さえ方の図（縦: 弦 6→1 を左→右、横線: フレット） */
@Composable
fun ChordDiagram(notes: List<Int>, rootPc: Int, modifier: Modifier = Modifier) {
    val v = remember(notes) { GuitarVoicings.forNotes(notes.toSet(), notes.first()) } ?: return
    val fg = MaterialTheme.colorScheme.onSurface
    val accent = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val frets = 5
        val top = size.height * 0.16f
        val bottom = size.height * 0.96f
        val left = size.width * 0.2f
        val right = size.width * 0.92f
        val sw = (right - left) / 5
        val fh = (bottom - top) / frets
        val base = v.baseFret
        val stroke = 1.5.dp.toPx()

        // フレット線・弦
        for (i in 0..frets) {
            val y = top + i * fh
            drawLine(fg, Offset(left, y), Offset(right, y), if (i == 0 && base == 1) stroke * 3 else stroke)
        }
        for (s in 0 until 6) {
            val x = left + s * sw
            drawLine(fg, Offset(x, top), Offset(x, bottom), stroke)
        }
        val paint = android.graphics.Paint().apply {
            isAntiAlias = true
            textSize = sw * 0.75f
            color = android.graphics.Color.argb(
                (fg.alpha * 255).toInt(), (fg.red * 255).toInt(), (fg.green * 255).toInt(), (fg.blue * 255).toInt()
            )
            textAlign = android.graphics.Paint.Align.CENTER
        }
        if (base > 1) {
            paint.textAlign = android.graphics.Paint.Align.RIGHT
            drawContext.canvas.nativeCanvas.drawText("${base}fr", left - sw * 0.25f, top + fh * 0.7f, paint)
            paint.textAlign = android.graphics.Paint.Align.CENTER
        }
        // セーハ
        v.barre?.let { b ->
            val row = b - base
            if (row in 0 until frets) {
                val strings = (0 until 6).filter { v.frets[it] >= b }
                if (strings.size >= 2 && (strings.first()..strings.last()).all { v.frets[it] >= 0 }) {
                    val y = top + (row + 0.5f) * fh
                    drawRoundRect(
                        accent,
                        topLeft = Offset(left + strings.first() * sw - sw * 0.3f, y - sw * 0.3f),
                        size = Size((strings.last() - strings.first()) * sw + sw * 0.6f, sw * 0.6f),
                        cornerRadius = CornerRadius(sw * 0.3f),
                    )
                }
            }
        }
        // 押さえる位置・開放/ミュート
        for (s in 0 until 6) {
            val x = left + s * sw
            val f = v.frets[s]
            when {
                f < 0 -> drawContext.canvas.nativeCanvas.drawText("×", x, top - sw * 0.25f, paint)
                f == 0 -> drawCircle(fg, sw * 0.22f, Offset(x, top - sw * 0.5f), style = Stroke(stroke))
                else -> {
                    val row = f - base
                    if (row in 0 until frets) {
                        val pc = (GuitarVoicings.TUNING[s] + f) % 12
                        drawCircle(
                            if (pc == rootPc) Color(0xFFE53935) else accent,
                            sw * 0.32f, Offset(x, top + (row + 0.5f) * fh),
                        )
                    }
                }
            }
        }
    }
}

private fun formatTime(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

