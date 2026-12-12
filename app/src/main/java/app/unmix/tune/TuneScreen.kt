package app.unmix.tune

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import android.Manifest
import android.content.pm.PackageManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.unmix.chords.NOTE_NAMES
import kotlin.math.ceil
import kotlin.math.floor

private val AUDIO_TYPES = arrayOf("audio/*")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TuneContent(vm: TuneViewModel, snackbar: SnackbarHostState) {
    val s by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.refreshVocals() }
    LaunchedEffect(s.message) {
        s.message?.let { snackbar.showSnackbar(it); vm.clearMessage() }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::useFile) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { it?.let(vm::saveTo) }
    val busy = s.busy != null
    val ctx = LocalContext.current
    var pendingRecord by remember { mutableStateOf<Boolean?>(null) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val rec = pendingRecord
        pendingRecord = null
        if (granted && rec != null) vm.startLive(rec) else if (!granted) vm.showMessage("マイクの許可が必要です")
    }
    val withMic: (Boolean) -> Unit = { record ->
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            vm.startLive(record)
        } else {
            pendingRecord = record
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // 1. 歌声
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("1. 歌声を選ぶ", style = MaterialTheme.typography.titleMedium)
            Text(s.sourceName ?: "未選択（伴奏なしの歌声がおすすめ）", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { pick.launch(AUDIO_TYPES) }, enabled = !busy) { Text("ファイルを選ぶ") }
                OutlinedButton(onClick = vm::useSeparatedVocals, enabled = !busy && s.vocalsAvailable) {
                    Text("分離したボーカル")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { withMic(true) }, enabled = !busy && s.live == null) { Text("● 録音する") }
                OutlinedButton(onClick = { withMic(false) }, enabled = !busy && s.live == null) { Text("音程チェックだけ") }
            }
        }
    }

    s.live?.let { LiveCard(it, s.params, vm) }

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

    val f0 = s.f0 ?: return

    // 2. キーと補正
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("2. 補正とエフェクトの設定", style = MaterialTheme.typography.titleMedium)
            KeySelector(s.params) { vm.setParams(it) }
            Text("補正の強さ: ${(s.params.strength * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium)
            Slider(value = s.params.strength, onValueChange = { vm.setParams(s.params.copy(strength = it)) })

            Text(
                "補正の速さ: " + if (s.params.speedMs < 5f) "瞬時（ケロケロ）" else "${s.params.speedMs.toInt()}ms",
                style = MaterialTheme.typography.bodyMedium,
            )
            Slider(
                value = s.params.speedMs / 250f,
                onValueChange = { vm.setParams(s.params.copy(speedMs = it * 250f)) },
            )
            Row {
                Text("ケロケロ", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                Text("自然", style = MaterialTheme.typography.bodySmall)
            }

            // リバーブ
            Text("リバーブ", style = MaterialTheme.typography.titleSmall)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (pr in ReverbPreset.entries) {
                    FilterChip(
                        selected = s.reverb.preset == pr,
                        onClick = { vm.setReverb(s.reverb.copy(preset = pr)) },
                        label = { Text(pr.label) },
                    )
                }
            }
            if (s.reverb.preset != ReverbPreset.NONE) {
                Text("量: ${(s.reverb.mix * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium)
                Slider(value = s.reverb.mix, onValueChange = { vm.setReverb(s.reverb.copy(mix = it)) })
                Text("長さ", style = MaterialTheme.typography.bodyMedium)
                Slider(value = s.reverb.length, onValueChange = { vm.setReverb(s.reverb.copy(length = it)) })
                Row {
                    Text("短い", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Text("長い", style = MaterialTheme.typography.bodySmall)
                }
            }

            val changed = s.hasTuned && (s.tunedParams != s.params || s.tunedReverb != s.reverb)
            Button(onClick = vm::render, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(if (changed) "この設定でかけ直す" else "補正・エフェクトをかける")
            }
        }
    }

    // 3. 聴き比べ
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("3. 聴き比べ", style = MaterialTheme.typography.titleMedium)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = !s.listenTuned || !s.hasTuned, onClick = { vm.setListenTuned(false) },
                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                ) { Text("補正前") }
                SegmentedButton(
                    selected = s.listenTuned && s.hasTuned, onClick = { vm.setListenTuned(true) },
                    enabled = s.hasTuned, shape = SegmentedButtonDefaults.itemShape(1, 2),
                ) { Text("補正後") }
            }
            var dragging by remember { mutableStateOf<Float?>(null) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledIconButton(onClick = vm::togglePlay, enabled = !busy) {
                    if (s.isPlaying) Text("❚❚") else Icon(Icons.Filled.PlayArrow, contentDescription = "再生")
                }
                Spacer(Modifier.width(8.dp))
                Slider(
                    value = dragging ?: if (s.durationMs > 0) s.positionMs.toFloat() / s.durationMs else 0f,
                    onValueChange = { dragging = it },
                    onValueChangeFinished = { dragging?.let { vm.seekTo((it * s.durationMs).toLong()) }; dragging = null },
                    modifier = Modifier.weight(1f),
                )
            }
            PitchGraph(f0, s.ratios, s.positionMs, s.params, Modifier.fillMaxWidth().height(220.dp))
            Text(
                "灰色: 元の音程　色つき: 補正後（今の設定のプレビュー）　横線: 音階の音",
                style = MaterialTheme.typography.bodySmall,
            )
            if (s.hasTuned) {
                OutlinedButton(onClick = { save.launch(vm.suggestedName()) }, modifier = Modifier.fillMaxWidth()) {
                    Text("補正後を保存（WAV）")
                }
            }
        }
    }
}

@Composable
private fun KeySelector(params: TuneParams, onChange: (TuneParams) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("キー")
        var open by remember { mutableStateOf(false) }
        Box {
            OutlinedButton(onClick = { open = true }) { Text(NOTE_NAMES[params.keyRoot]) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                NOTE_NAMES.forEachIndexed { i, n ->
                    DropdownMenuItem(text = { Text(n) }, onClick = { onChange(params.copy(keyRoot = i)); open = false })
                }
            }
        }
        for (sc in Scale.entries) {
            FilterChip(selected = params.scale == sc, onClick = { onChange(params.copy(scale = sc)) }, label = { Text(sc.label) })
        }
    }
}

/** 録音中・音程チェック中の表示 */
@Composable
private fun LiveCard(live: LiveUi, params: TuneParams, vm: TuneViewModel) {
    val good = Color(0xFF2E7D32)
    val warn = Color(0xFFF9A825)
    val bad = MaterialTheme.colorScheme.error
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (live.recording) "● 録音中 ${formatSec(live.elapsedMs)}" else "音程チェック中",
                    Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    color = if (live.recording) bad else MaterialTheme.colorScheme.onSurface,
                )
                Button(onClick = vm::stopLive) { Text(if (live.recording) "■ 停止" else "終了") }
            }
            KeySelector(params) { vm.setParams(it) }

            val check = if (live.hz > 0) NoteCheck.of(live.hz, params.keyRoot, params.scale) else null
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    check?.let { NoteCheck.name(it.nearest) } ?: "−",
                    fontSize = 48.sp, fontWeight = FontWeight.Bold,
                    color = when {
                        check == null -> MaterialTheme.colorScheme.onSurfaceVariant
                        !check.inKey -> bad
                        kotlin.math.abs(check.cents) <= 15 -> good
                        else -> warn
                    },
                )
                Column {
                    if (check != null) {
                        val c = check.cents.toInt()
                        Text(
                            when {
                                kotlin.math.abs(c) <= 15 -> "ぴったり（${if (c >= 0) "+" else ""}${c}セント）"
                                c > 0 -> "高め +${c}セント"
                                else -> "低め ${c}セント"
                            },
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            if (check.inKey) "キーの音 ✓"
                            else "キー外の音（近いキーの音: ${NoteCheck.name(check.nearestInKey)}）",
                            color = if (check.inKey) good else bad,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        Text("声を出すと表示されます", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            CentsMeter(check?.cents, check?.inKey ?: true, Modifier.fillMaxWidth().height(36.dp))
            LiveGraph(live.history, params, Modifier.fillMaxWidth().height(180.dp))
            Text("直近5秒の音程（右端が今）。横線はキーの音", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun CentsMeter(cents: Float?, inKey: Boolean, modifier: Modifier) {
    val line = MaterialTheme.colorScheme.outline
    val zone = Color(0x332E7D32)
    val needle = if (!inKey) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        fun x(c: Float) = w / 2 + c / 50f * (w / 2 - 8.dp.toPx())
        drawRect(zone, Offset(x(-15f), 0f), androidx.compose.ui.geometry.Size(x(15f) - x(-15f), h))
        drawLine(line, Offset(0f, h / 2), Offset(w, h / 2), 1.dp.toPx())
        for (c in listOf(-50, -25, 0, 25, 50)) drawLine(line, Offset(x(c.toFloat()), h * 0.25f), Offset(x(c.toFloat()), h * 0.75f), 1.dp.toPx())
        if (cents != null) drawLine(needle, Offset(x(cents.coerceIn(-50f, 50f)), 0f), Offset(x(cents.coerceIn(-50f, 50f)), h), 4.dp.toPx())
    }
}

@Composable
private fun LiveGraph(history: FloatArray, p: TuneParams, modifier: Modifier) {
    val grid = MaterialTheme.colorScheme.outlineVariant
    val scaleLine = MaterialTheme.colorScheme.outline
    val curve = MaterialTheme.colorScheme.primary
    val textColor = MaterialTheme.colorScheme.onSurface
    Canvas(modifier) {
        val voiced = history.filter { it > 0 }.map { PitchCorrector.hzToMidi(it) }
        val recent = history.takeLast(100).filter { it > 0 }.map { PitchCorrector.hzToMidi(it) }
        val mid = (recent.ifEmpty { voiced }).let { if (it.isEmpty()) 64f else (it.min() + it.max()) / 2 }
        val range = 12f
        val lo = mid - range / 2
        val hi = mid + range / 2
        fun y(m: Float) = size.height * (1f - (m - lo) / (hi - lo))
        val paint = android.graphics.Paint().apply {
            isAntiAlias = true
            textSize = 11.dp.toPx()
            color = android.graphics.Color.argb(
                (textColor.alpha * 255).toInt(), (textColor.red * 255).toInt(),
                (textColor.green * 255).toInt(), (textColor.blue * 255).toInt(),
            )
        }
        for (m in ceil(lo).toInt()..floor(hi).toInt()) {
            val inScale = Math.floorMod(m - p.keyRoot, 12) in p.scale.intervals
            drawLine(if (inScale) scaleLine else grid, Offset(0f, y(m.toFloat())), Offset(size.width, y(m.toFloat())),
                if (inScale) 1.2.dp.toPx() else 0.5.dp.toPx())
            if (inScale) drawContext.canvas.nativeCanvas.drawText(NoteCheck.name(m), 4.dp.toPx(), y(m.toFloat()) - 2.dp.toPx(), paint)
        }
        val path = Path()
        var drawing = false
        for (i in history.indices) {
            val v = history[i]
            if (v <= 0f) { drawing = false; continue }
            val px = size.width * i / (history.size - 1)
            val py = y(PitchCorrector.hzToMidi(v))
            if (drawing) path.lineTo(px, py) else path.moveTo(px, py)
            drawing = true
        }
        drawPath(path, curve, style = Stroke(2.5.dp.toPx()))
    }
}

private fun formatSec(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

/** 再生位置の前後3秒の音程グラフ */
@Composable
private fun PitchGraph(f0: FloatArray, ratios: FloatArray?, positionMs: Long, p: TuneParams, modifier: Modifier) {
    val grid = MaterialTheme.colorScheme.outlineVariant
    val scaleLine = MaterialTheme.colorScheme.outline
    val orig = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    val tuned = MaterialTheme.colorScheme.primary
    val head = MaterialTheme.colorScheme.error
    val textColor = MaterialTheme.colorScheme.onSurface
    Canvas(modifier) {
        val center = (positionMs / 10).toInt()
        val half = 300
        val from = (center - half).coerceAtLeast(0)
        val to = (center + half).coerceAtMost(f0.size - 1)
        val voiced = (from..to).filter { f0[it] > 0 }.map { PitchCorrector.hzToMidi(f0[it]) }
        val mid = if (voiced.isEmpty()) 64f else (voiced.min() + voiced.max()) / 2
        val range = maxOf(8f, if (voiced.isEmpty()) 0f else voiced.max() - voiced.min() + 2f)
        val lo = mid - range / 2
        val hi = mid + range / 2
        fun y(m: Float) = size.height * (1f - (m - lo) / (hi - lo))
        fun x(i: Int) = size.width * ((i - (center - half)).toFloat() / (2 * half))

        val paint = android.graphics.Paint().apply {
            isAntiAlias = true
            textSize = 11.dp.toPx()
            color = android.graphics.Color.argb(
                (textColor.alpha * 255).toInt(), (textColor.red * 255).toInt(),
                (textColor.green * 255).toInt(), (textColor.blue * 255).toInt(),
            )
        }
        for (m in ceil(lo).toInt()..floor(hi).toInt()) {
            val inScale = Math.floorMod(m - p.keyRoot, 12) in p.scale.intervals
            drawLine(if (inScale) scaleLine else grid, Offset(0f, y(m.toFloat())), Offset(size.width, y(m.toFloat())),
                if (inScale) 1.2.dp.toPx() else 0.5.dp.toPx())
            if (inScale) drawContext.canvas.nativeCanvas.drawText(
                NOTE_NAMES[Math.floorMod(m, 12)] + (m / 12 - 1), 4.dp.toPx(), y(m.toFloat()) - 2.dp.toPx(), paint,
            )
        }
        fun curve(value: (Int) -> Float?, color: androidx.compose.ui.graphics.Color, width: Float) {
            val path = Path()
            var drawing = false
            for (i in from..to) {
                val v = value(i)
                if (v == null) { drawing = false; continue }
                if (drawing) path.lineTo(x(i), y(v)) else path.moveTo(x(i), y(v))
                drawing = true
            }
            drawPath(path, color, style = Stroke(width))
        }
        curve({ i -> if (f0[i] > 0) PitchCorrector.hzToMidi(f0[i]) else null }, orig, 2.dp.toPx())
        if (ratios != null) curve({ i -> if (f0[i] > 0) PitchCorrector.hzToMidi(f0[i] * ratios[i]) else null }, tuned, 2.5.dp.toPx())
        drawLine(head, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 1.dp.toPx())
    }
}
