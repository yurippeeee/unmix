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
import androidx.compose.material3.TextButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.nativeCanvas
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
    val pickSeparate = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::separateFile) }
    val saveMix = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { it?.let(vm::saveMix) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { it?.let(vm::saveTo) }
    val saveOriginal = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { it?.let(vm::saveOriginal) }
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
            if (s.lastRecordingAvailable) {
                OutlinedButton(onClick = { saveOriginal.launch(vm.suggestedOriginalName()) }, enabled = !busy) {
                    Text("最後の録音をそのまま保存（WAV）")
                }
            }
            Text("弾き語り：声とギターを分離 → 声だけ補正 → ギターと合わせて保存", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { pickSeparate.launch(AUDIO_TYPES) }, enabled = !busy && s.live == null) {
                    Text("弾き語りファイルを分離")
                }
                if (s.lastRecordingAvailable) {
                    OutlinedButton(onClick = vm::separateLastRecording, enabled = !busy && s.live == null) {
                        Text("最後の録音を分離")
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { withMic(true) }, enabled = !busy && s.live == null) { Text("● 録音する") }
                OutlinedButton(onClick = { withMic(false) }, enabled = !busy && s.live == null) { Text("音程チェックだけ") }
            }
        }
    }

    s.live?.let { LiveCard(it, s.params, s.graphWindowSec, s.graphSpan, vm) }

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

            ReverbControls(s.reverb, vm::setReverb)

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
            s.outputInfo?.let { Text("出力: $it（グラフは実際に聞こえている位置に合わせて表示）", style = MaterialTheme.typography.bodySmall) }
            WindowChips(s.graphWindowSec, vm::setGraphWindow)
            SpanChips(s.graphSpan, vm::setGraphSpan)
            PitchGraph(f0, s.ratios, s.positionMs, s.params, s.graphWindowSec, s.graphSpan, Modifier.fillMaxWidth().height(320.dp).clipToBounds())
            Text(
                "灰色: 元の音程　色つき: 補正後（今の設定のプレビュー）　横線: 音階の音",
                style = MaterialTheme.typography.bodySmall,
            )
            if (s.hasAccomp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("伴奏（ギター）と合わせて聴く", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = s.withAccomp, onCheckedChange = vm::setWithAccomp)
                }
                Text(
                    "ボーカルの音量: ${if (s.vocalGainDb >= 0) "+" else ""}${"%.1f".format(s.vocalGainDb)}dB",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Slider(value = s.vocalGainDb, onValueChange = vm::setVocalGain, valueRange = -12f..6f)
                Button(onClick = { saveMix.launch(vm.suggestedMixName()) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text("ギターと合わせて保存（WAV）")
                }
            }
            if (s.hasTuned) {
                OutlinedButton(onClick = { save.launch(vm.suggestedName()) }, modifier = Modifier.fillMaxWidth()) {
                    Text("ボーカルだけ保存（WAV）")
                }
            }
        }
    }
}

@Composable
internal fun KeySelector(params: TuneParams, onChange: (TuneParams) -> Unit) {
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

@Composable
internal fun ReverbControls(reverb: ReverbParams, onChange: (ReverbParams) -> Unit) {
    Text("リバーブ", style = MaterialTheme.typography.titleSmall)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (pr in ReverbPreset.entries) {
            FilterChip(selected = reverb.preset == pr, onClick = { onChange(reverb.copy(preset = pr)) }, label = { Text(pr.label) })
        }
    }
    if (reverb.preset != ReverbPreset.NONE) {
        Text("量: ${(reverb.mix * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium)
        Slider(value = reverb.mix, onValueChange = { onChange(reverb.copy(mix = it)) })
        Text("長さ", style = MaterialTheme.typography.bodyMedium)
        Slider(value = reverb.length, onValueChange = { onChange(reverb.copy(length = it)) })
        Row {
            Text("短い", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            Text("長い", style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** 録音中・音程チェック中の表示 */
@Composable
private fun LiveCard(live: LiveUi, params: TuneParams, windowSec: Int, span: Int, vm: TuneViewModel) {
    LiveCardContent(
        live, params, windowSec, span, vm.liveHistory,
        onStop = vm::stopLive, onClose = vm::closeLive, onRestart = { vm.startLive(false) },
        onParams = vm::setParams, onWindow = vm::setGraphWindow, onSpan = vm::setGraphSpan,
    )
}

/**
 * 音程チェックの中身。表示が切り替わってもグラフの位置が動かないよう、上の表示エリアは高さ固定・1行。
 * 音名が出るキーの選択は、普段はしまっておく。
 */
@Composable
internal fun LiveCardContent(
    live: LiveUi, params: TuneParams, windowSec: Int, span: Int, history: PitchHistory,
    onStop: () -> Unit, onClose: () -> Unit, onRestart: () -> Unit,
    onParams: (TuneParams) -> Unit, onWindow: (Int) -> Unit, onSpan: (Int) -> Unit,
) {
    val good = Color(0xFF2E7D32)
    val warn = Color(0xFFF9A825)
    val bad = MaterialTheme.colorScheme.error
    var showKey by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        live.recording -> "● 録音中 ${formatSec(live.elapsedMs)}"
                        live.active -> "音程チェック中 ${formatSec(live.elapsedMs)}"
                        else -> "チェック結果（${formatSec(live.elapsedMs)}）"
                    },
                    Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1,
                    color = if (live.recording) bad else MaterialTheme.colorScheme.onSurface,
                )
                TextButton(onClick = { showKey = !showKey }) { Text(if (showKey) "キー ▲" else "キー ▼") }
                if (live.active) {
                    Button(onClick = onStop) { Text(if (live.recording) "■ 停止" else "終了") }
                } else {
                    TextButton(onClick = onClose) { Text("閉じる") }
                }
            }
            if (showKey) KeySelector(params, onParams)

            // 判定の表示（高さ固定・1行。中身が変わってもグラフが動かない）
            val check = if (live.active && live.hz > 0) NoteCheck.of(live.hz, params.keyRoot, params.scale) else null
            val color = when {
                check == null -> MaterialTheme.colorScheme.onSurfaceVariant
                !check.inKey -> bad
                kotlin.math.abs(check.cents) <= 15 -> good
                else -> warn
            }
            val c = check?.cents?.toInt() ?: 0
            Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    when {
                        check == null -> "−"
                        !check.inKey -> "キー外"
                        kotlin.math.abs(c) <= 15 -> "ぴったり"
                        c > 0 -> "高め"
                        else -> "低め"
                    },
                    fontSize = 30.sp, fontWeight = FontWeight.Bold, color = color, maxLines = 1,
                )
                Text(
                    if (check == null || !check.inKey) "" else "${if (c >= 0) "+" else ""}${c}セント",
                    style = MaterialTheme.typography.bodyLarge, maxLines = 1,
                )
            }
            CentsMeter(check?.cents, check?.inKey ?: true, Modifier.fillMaxWidth().height(28.dp))
            WindowChips(windowSec, onWindow)
            SpanChips(span, onSpan)
            LiveGraph(history, live.version, live.active, windowSec, span, params, Modifier.fillMaxWidth().height(360.dp).testTag("liveGraph"))
            Text("緑の横線がキーの音（赤い太線が主音）。範囲外の音は上下の端に▲▼。左右にドラッグで前の部分を見られます", style = MaterialTheme.typography.bodySmall)
            if (!live.active) {
                OutlinedButton(onClick = onRestart) { Text("もう一度チェックする") }
            }
        }
    }
}

private val WINDOWS = listOf(5 to "5秒", 15 to "15秒", 30 to "30秒", 60 to "60秒", 0 to "全部")

private val SPANS = listOf(0 to "自動", 12 to "1オクターブ", 18 to "1.5オクターブ", 24 to "2オクターブ")

@Composable
private fun SpanChips(selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("縦の範囲", style = MaterialTheme.typography.bodySmall)
        for ((sp, label) in SPANS) FilterChip(selected = selected == sp, onClick = { onSelect(sp) }, label = { Text(label) })
    }
}

@Composable
private fun WindowChips(selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("表示幅", style = MaterialTheme.typography.bodySmall)
        for ((sec, label) in WINDOWS) FilterChip(selected = selected == sec, onClick = { onSelect(sec) }, label = { Text(label) })
    }
}

@Composable
internal fun CentsMeter(cents: Float?, inKey: Boolean, modifier: Modifier) {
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

/**
 * 音程の時間の流れ。表示幅（秒）ぶんを横いっぱいに描く。長い幅でも重くならないよう、横1列ごとにまとめて描く。
 * ドラッグで過去にさかのぼれる（チェック中は「最新に戻る」で追従に戻る）。
 */
@Composable
internal fun LiveGraph(history: PitchHistory, version: Int, active: Boolean, windowSec: Int, span: Int, p: TuneParams, modifier: Modifier) {
    var back by remember { mutableStateOf(0f) }   // 右端が最新から何フレーム前か
    val rangeHolder = remember(span, windowSec) { floatArrayOf(Float.NaN, Float.NaN) }
    val count = history.count
    val windowFrames = if (windowSec == 0) maxOf(count, 500) else windowSec * 100
    val maxBack = (count - windowFrames).coerceAtLeast(0).toFloat()
    val shownBack = back.coerceAtMost(maxBack)
    Column {
        Box(modifier.clipToBounds().pointerInput(windowFrames) {
            detectHorizontalDragGestures { change, drag ->
                change.consume()
                back = (back + drag / size.width * windowFrames).coerceIn(0f, (history.count - windowFrames).coerceAtLeast(0).toFloat())
            }
        }) {
            Canvas(Modifier.matchParentSize()) {
                if (version < 0) return@Canvas
                // 記録が表示幅より短いうちは左から詰めて表示する
                val end = maxOf(count - shownBack.toInt(), windowFrames)
                val start = end - windowFrames
                drawPitchTimeline(
                    { i -> if (i in 0 until count) history.data[i] else 0f }, null, start, end, p,
                    gridColor, scaleColor, curveColor, Color.Transparent, textColor, headAt = null, vSpan = span,
                    rangeHolder = rangeHolder,
                )
            }
        }
        if (shownBack > 0f) {
            TextButton(onClick = { back = 0f }) { Text(if (active) "▶ 最新に戻る" else "▶ 最後に戻る") }
        }
    }
}

private val gridColor = Color(0x22888888)
private val scaleColor = Color(0xCC4CAF50)
private val curveColor = Color(0xFF3F51B5)
private val textColor = Color(0xFF888888)

/**
 * [start, end) フレーム（10ms 単位）の音程を描く。hz(i) が 0 なら無声。
 * tuned があれば補正後の線も描く。headAt があればその位置に縦線。
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawPitchTimeline(
    hz: (Int) -> Float, tuned: ((Int) -> Float)?, start: Int, end: Int, p: TuneParams,
    grid: Color, scaleLine: Color, curve: Color, tunedColor: Color, label: Color, headAt: Int?, vSpan: Int = 0,
    tonicLine: Color = Color(0xFFE53935),
    rangeHolder: FloatArray? = null,   // 前回の縦の範囲（ガクガク防止。描くたびに更新）
) {
    val w = size.width
    val h = size.height - 14.dp.toPx()   // 下は時間の目盛り
    val frames = (end - start).coerceAtLeast(1)   // 横の範囲（フレーム数）
    // 横1列（約2px）ごと。縦の範囲（vSpan 半音）と列の値は共通の計算（PitchGraphLayout）で決める
    val prev = rangeHolder?.let { if (it[0].isNaN()) null else it[0] to it[1] }
    val layout = PitchGraphLayout.compute(hz, tuned, start, end, (w / 2f).toInt().coerceAtLeast(10), vSpan, headAt, prev)
    rangeHolder?.let { it[0] = layout.lo; it[1] = layout.hi }
    val cols = layout.cols
    val orig = layout.orig
    val tunedCols = layout.tuned
    val lo = layout.lo
    val hi = layout.hi
    fun y(m: Float) = h * (1f - (m - lo) / (hi - lo))
    for (m in ceil(lo).toInt()..floor(hi).toInt()) {
        val inScale = Math.floorMod(m - p.keyRoot, 12) in p.scale.intervals
        val isTonic = Math.floorMod(m - p.keyRoot, 12) == 0
        drawLine(
            when { isTonic -> tonicLine.copy(alpha = 0.6f); inScale -> scaleLine; else -> grid },
            Offset(0f, y(m.toFloat())), Offset(w, y(m.toFloat())),
            when { isTonic -> 2.dp.toPx(); inScale -> 1.5.dp.toPx(); else -> 0.5.dp.toPx() },
        )
    }
    // 時間の目盛り
    val seconds = frames / 100f
    val step = listOf(1, 2, 5, 10, 15, 30, 60, 120, 300, 600).first { seconds / it <= 8 }
    val paint = android.graphics.Paint().apply {
        isAntiAlias = true; textSize = 10.dp.toPx(); textAlign = android.graphics.Paint.Align.CENTER
        color = android.graphics.Color.argb((label.alpha * 255).toInt(), (label.red * 255).toInt(), (label.green * 255).toInt(), (label.blue * 255).toInt())
    }
    var t = (maxOf(0, start) / 100 / step) * step
    while (t * 100 < end) {
        val x = w * (t * 100 - start) / frames
        if (x >= 0) {
            drawLine(grid, Offset(x, 0f), Offset(x, h), 0.5.dp.toPx())
            val text = "%d:%02d".format(t / 60, t % 60)
            val half = paint.measureText(text) / 2
            drawContext.canvas.nativeCanvas.drawText(text, x.coerceIn(half, w - half), size.height - 2.dp.toPx(), paint)
        }
        t += step
    }
    fun line(v: FloatArray, color: Color, width: Float) {
        val path = Path()
        var prev = Float.NaN
        var marked = 0   // 範囲外の印を出した向き（同じ区間で何度も出さない）
        for (c in v.indices) {
            val m = v[c]
            val x = w * (c + 0.5f) / cols
            if (m.isNaN()) { prev = Float.NaN; marked = 0; continue }
            if (m < lo || m > hi) {
                // 範囲外は線にせず、端に小さな印だけ
                val dir = if (m > hi) 1 else -1
                if (marked != dir) {
                    val tip = if (dir > 0) 1.dp.toPx() else h - 1.dp.toPx()
                    val base = if (dir > 0) 8.dp.toPx() else h - 8.dp.toPx()
                    val tri = Path().apply { moveTo(x, tip); lineTo(x - 5.dp.toPx(), base); lineTo(x + 5.dp.toPx(), base); close() }
                    drawPath(tri, color)
                    marked = dir
                }
                prev = Float.NaN
                continue
            }
            marked = 0
            if (!prev.isNaN() && kotlin.math.abs(m - prev) <= PitchGraphRange.MAX_JUMP) path.lineTo(x, y(m)) else path.moveTo(x, y(m))
            prev = m
        }
        drawPath(path, color, style = Stroke(width, cap = androidx.compose.ui.graphics.StrokeCap.Round))
    }
    line(orig, curve, if (tunedCols != null) 2.dp.toPx() else 2.5.dp.toPx())
    if (tunedCols != null) line(tunedCols, tunedColor, 2.5.dp.toPx())
    headAt?.let {
        val x = w * (it - start) / frames
        drawLine(Color(0xFFE53935), Offset(x, 0f), Offset(x, h), 1.dp.toPx())
    }
}

private fun formatSec(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

/** 再生位置まわりの音程グラフ（表示幅は選べる。全部なら曲全体） */
@Composable
internal fun PitchGraph(f0: FloatArray, ratios: FloatArray?, positionMs: Long, p: TuneParams, windowSec: Int, span: Int, modifier: Modifier) {
    val orig = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    val tuned = MaterialTheme.colorScheme.primary
    val rangeHolder = remember(span, windowSec) { floatArrayOf(Float.NaN, Float.NaN) }
    Canvas(modifier) {
        val center = (positionMs / 10).toInt()
        val (start, end) = if (windowSec == 0) 0 to f0.size else {
            val half = windowSec * 50
            (center - half) to (center + half)
        }
        drawPitchTimeline(
            { i -> if (i in f0.indices) f0[i] else 0f },
            ratios?.let { r -> { i: Int -> if (i in f0.indices && f0[i] > 0) f0[i] * r[i] else 0f } },
            start, end, p, gridColor, scaleColor, orig, tuned, textColor, headAt = center, vSpan = span, rangeHolder = rangeHolder,
        )
    }
}
