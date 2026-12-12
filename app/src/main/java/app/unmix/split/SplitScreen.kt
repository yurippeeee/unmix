package app.unmix.split

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun SplitContent(vm: SplitViewModel, snackbar: SnackbarHostState) {
    val s by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(s.message) { s.message?.let { snackbar.showSnackbar(it); vm.clearMessage() } }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::pick) }
    val exportDir = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::exportTo) }
    val busy = s.busy != null

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("1. 音声ファイルを選ぶ", style = MaterialTheme.typography.titleMedium)
            Text(s.name ?: "未選択（mp3 / wav / m4a など）", style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { pick.launch(arrayOf("audio/*")) }, enabled = !busy) { Text("ファイルを選ぶ") }
        }
    }

    if (busy) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row {
                    Text("${s.busy}…", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text("${s.progress}%", style = MaterialTheme.typography.titleMedium)
                }
                LinearProgressIndicator(progress = { s.progress / 100f }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
    if (s.totalFrames <= 0) return

    // 2. 聴きながら区切る
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("2. 聴きながら区切る", style = MaterialTheme.typography.titleMedium)
            if (s.waveProgress < 100) {
                Text("波形を作成中 ${s.waveProgress}%（再生・区切りはもうできます）", style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(progress = { s.waveProgress / 100f }, modifier = Modifier.fillMaxWidth())
            }
            Text("全体（タップでその位置へ）", style = MaterialTheme.typography.bodySmall)
            OverviewWave(s, Modifier.fillMaxWidth().height(64.dp).clipToBounds(), vm::seekTo)
            Text("拡大（前後3秒・左右にドラッグで微調整）", style = MaterialTheme.typography.bodySmall)
            ZoomWave(s, Modifier.fillMaxWidth().height(96.dp).clipToBounds(), vm::seekTo)
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledIconButton(onClick = vm::togglePlay) {
                    if (s.isPlaying) Text("❚❚") else Icon(Icons.Filled.PlayArrow, contentDescription = "再生")
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    "${fmt(s.positionFrames)} / ${fmt(s.totalFrames)}",
                    fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((label, sec) in listOf("−5秒" to -5f, "−1秒" to -1f, "−0.1" to -0.1f, "+0.1" to 0.1f, "+1秒" to 1f, "+5秒" to 5f)) {
                    TextButton(onClick = { vm.seekBy(sec) }, modifier = Modifier.weight(1f)) { Text(label, maxLines = 1) }
                }
            }
            Button(onClick = vm::addMarkerHere, modifier = Modifier.fillMaxWidth()) { Text("✂ ここで分割") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("近くの音が小さいところに合わせる", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(checked = s.snapToQuiet, onCheckedChange = vm::setSnap)
            }
        }
    }

    // 3. 区切りと区間
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("3. 区切り ${s.markers.size}か所 → ${s.segments.size}個", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (s.markers.isNotEmpty()) TextButton(onClick = vm::clearMarkers) { Text("全部消す") }
            }
            if (s.markers.isEmpty()) Text("まだ区切りがありません", style = MaterialTheme.typography.bodyMedium)
            s.markers.forEachIndexed { i, m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { vm.seekTo(m) }) { Text("✂ ${fmt(m)}", fontFamily = FontFamily.Monospace) }
                    Spacer(Modifier.weight(1f))
                    for ((label, sec) in listOf("−0.1" to -0.1f, "−.01" to -0.01f, "+.01" to 0.01f, "+0.1" to 0.1f)) {
                        TextButton(onClick = { vm.nudge(i, sec) }) { Text(label, maxLines = 1) }
                    }
                    TextButton(onClick = { vm.removeMarker(i) }) { Text("削除", color = MaterialTheme.colorScheme.error) }
                }
            }
            HorizontalDivider()
            s.segments.forEachIndexed { i, seg ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "%2d. %s〜%s（%.1f秒）".format(i + 1, fmt(seg.first), fmt(seg.last + 1), (seg.last + 1 - seg.first).toFloat() / SplitCore.RATE),
                        Modifier.weight(1f), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = { if (s.playingSegment == i) vm.pause() else vm.playSegment(i) }) {
                        Text(if (s.playingSegment == i) "停止" else "▶ 再生")
                    }
                }
            }
        }
    }

    // 4. 書き出し
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("4. 書き出し", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = s.baseName, onValueChange = vm::setBaseName, singleLine = true,
                label = { Text("ファイル名（後ろに _01, _02… が付きます）") }, modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("つなぎ目を5msフェード（プツッ音を防ぐ）", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(checked = s.fade, onCheckedChange = vm::setFade)
            }
            Button(onClick = { exportDir.launch(null) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text("フォルダを選んで${s.segments.size}個のWAVに書き出す")
            }
            Text("元のファイルの音質（サンプリング周波数）のまま書き出します。長いファイルは書き出しに時間がかかります", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun fmt(frames: Long): String {
    val ms = frames * 1000 / SplitCore.RATE
    return "%d:%02d.%03d".format(ms / 60000, ms / 1000 % 60, ms % 1000)
}

@Composable
private fun OverviewWave(s: SplitUiState, modifier: Modifier, onSeek: (Long) -> Unit) {
    val wave = MaterialTheme.colorScheme.primary
    val shade = MaterialTheme.colorScheme.secondaryContainer
    val marker = MaterialTheme.colorScheme.error
    val head = MaterialTheme.colorScheme.onSurface
    Canvas(modifier.pointerInput(s.totalFrames) {
        detectTapGestures { o -> onSeek((o.x / size.width * s.totalFrames).toLong()) }
    }) {
        val w = size.width; val h = size.height
        fun x(f: Long) = w * f / s.totalFrames
        // 区間を交互に塗る
        s.segments.forEachIndexed { i, seg ->
            if (i % 2 == 1) drawRect(shade, Offset(x(seg.first), 0f), Size(x(seg.last + 1) - x(seg.first), h))
        }
        val n = s.overview.size
        for (i in 0 until n) {
            val px = w * i / n
            val a = s.overview[i] * h / 2
            drawLine(wave, Offset(px, h / 2 - a), Offset(px, h / 2 + a), maxOf(1f, w / n))
        }
        for (m in s.markers) drawLine(marker, Offset(x(m), 0f), Offset(x(m), h), 2.dp.toPx())
        drawLine(head, Offset(x(s.positionFrames), 0f), Offset(x(s.positionFrames), h), 1.5.dp.toPx())
    }
}

@Composable
private fun ZoomWave(s: SplitUiState, modifier: Modifier, onSeek: (Long) -> Unit) {
    val wave = MaterialTheme.colorScheme.primary
    val marker = MaterialTheme.colorScheme.error
    val head = MaterialTheme.colorScheme.onSurface
    val half = 3L * SplitCore.RATE
    val current by rememberUpdatedState(s)
    Canvas(modifier.pointerInput(Unit) {
        detectHorizontalDragGestures { change, drag ->
            change.consume()
            // 右にドラッグで戻る（波形を手で動かす感覚）
            onSeek((current.positionFrames - drag / size.width * 2 * half).toLong())
        }
    }) {
        val w = size.width; val h = size.height
        val from = s.positionFrames - half
        fun x(f: Long) = w * (f - from) / (2 * half)
        val n = s.zoom.size
        for (i in 0 until n) {
            val px = w * i / n
            val a = s.zoom[i] * h / 2
            drawLine(wave, Offset(px, h / 2 - a), Offset(px, h / 2 + a), maxOf(1f, w / n))
        }
        for (m in s.markers) if (m in from..(from + 2 * half)) drawLine(marker, Offset(x(m), 0f), Offset(x(m), h), 2.dp.toPx())
        drawLine(head, Offset(w / 2, 0f), Offset(w / 2, h), 2.dp.toPx())
    }
}
