package app.unmix.tools

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ToolsContent(vm: ToolsViewModel, snackbar: SnackbarHostState) {
    val s by vm.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    LaunchedEffect(s.message) { s.message?.let { snackbar.showSnackbar(it); vm.clearMessage() } }
    DisposableEffect(Unit) { onDispose { vm.onLeave() } }
    LaunchedEffect(Unit) { vm.warmUp() }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) vm.startMic() else vm.showMessage("マイクの許可が必要です")
    }
    val startMic = {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) vm.startMic()
        else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (m in ToolMode.entries) FilterChip(selected = s.mode == m, onClick = { vm.setMode(m) }, label = { Text(m.label) })
    }
    when (s.mode) {
        ToolMode.TUNER -> TunerCard(s, vm, startMic)
        ToolMode.SPECTRUM -> SpectrumCards(s, vm, startMic)
        ToolMode.BPM -> BpmCard(s, vm)
        ToolMode.METRONOME -> MetronomeCard(s, vm)
        ToolMode.PIANO -> PianoCard(s, vm)
        ToolMode.FRET -> FretCard(s, vm)
    }
}

// ---------------- チューナー ----------------

@Composable
private fun TunerCard(s: ToolsUiState, vm: ToolsViewModel, startMic: () -> Unit) {
    val good = Color(0xFF2E7D32)
    val warn = Color(0xFFF9A825)
    val bad = MaterialTheme.colorScheme.error
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val note = if (s.tunerHz > 0) TunerNote.of(s.tunerHz, s.a4) else null
            val color = when {
                note == null -> MaterialTheme.colorScheme.onSurfaceVariant
                abs(note.cents) <= 5 -> good
                abs(note.cents) <= 15 -> warn
                else -> bad
            }
            Row(verticalAlignment = Alignment.Bottom) {
                Text(note?.name ?: "−", fontSize = 72.sp, fontWeight = FontWeight.Bold, color = color)
                Text(note?.octave?.toString() ?: "", fontSize = 28.sp, color = color, modifier = Modifier.padding(bottom = 14.dp))
            }
            Text(
                if (note == null) (if (s.micOn) "音を鳴らしてください" else "マイクを開始してください")
                else "%+.0f セント　%.1f Hz".format(note.cents, s.tunerHz),
                style = MaterialTheme.typography.titleMedium,
            )
            TunerMeter(note?.cents, color, Modifier.fillMaxWidth().height(70.dp))
            // ギターの開放弦
            val tuning = s.tuning
            val flats = tuningUsesFlats(tuning)
            val nearest = note?.let { n -> tuning.minBy { abs(it - n.midi) }.takeIf { abs(it - n.midi) <= 2 } }
            Text("ギター（" + (GuitarTuning.match(tuning.toIntArray())?.label ?: "カスタム") + "・指板で変更）", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (midi in tuning.reversed()) {
                    FilterChip(selected = nearest == midi, onClick = {}, label = { Text(Theory.openName(midi, flats), fontSize = 13.sp) })
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { vm.setA4(s.a4 - 1) }) { Text("−") }
                Text("基準 A4 = ${s.a4.toInt()} Hz")
                TextButton(onClick = { vm.setA4(s.a4 + 1) }) { Text("+") }
            }
            Button(onClick = { if (s.micOn) vm.stopMic() else startMic() }) { Text(if (s.micOn) "停止" else "マイク開始") }
            Text("対応範囲 約65Hz〜1000Hz（ギター・歌・管楽器など。ベースの低音弦は範囲外）", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun TunerMeter(cents: Float?, color: Color, modifier: Modifier) {
    val line = MaterialTheme.colorScheme.outline
    val zone = Color(0x332E7D32)
    Canvas(modifier) {
        val w = size.width; val h = size.height
        fun x(c: Float) = w / 2 + c / 50f * (w / 2 - 12.dp.toPx())
        drawRect(zone, Offset(x(-5f), 0f), Size(x(5f) - x(-5f), h))
        for (c in -50..50 step 10) {
            val long = c % 50 == 0 || c == 0
            drawLine(line, Offset(x(c.toFloat()), if (long) h * 0.1f else h * 0.3f), Offset(x(c.toFloat()), if (long) h * 0.9f else h * 0.7f), 1.dp.toPx())
        }
        if (cents != null) {
            val cx = x(cents.coerceIn(-50f, 50f))
            drawLine(color, Offset(cx, 0f), Offset(cx, h), 5.dp.toPx())
        }
    }
}

// ---------------- スペクトル ----------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SpectrumCards(s: ToolsUiState, vm: ToolsViewModel, startMic: () -> Unit) {
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::pickFile) }
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        SegmentedButton(selected = !s.specFromFile, onClick = { vm.setSpecFromFile(false) }, shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("マイク（リアルタイム）") }
        SegmentedButton(selected = s.specFromFile, onClick = { vm.setSpecFromFile(true) }, shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text("ファイル") }
    }
    if (!s.specFromFile) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (s.peakHz > 0 && s.micOn) "ピーク %.0f Hz".format(s.peakHz) else "スペクトル",
                        Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    )
                    Button(onClick = { if (s.micOn) vm.stopMic() else startMic() }) { Text(if (s.micOn) "停止" else "マイク開始") }
                }
                SpectrumGraph(s.spectrum, vm.analyzer, Modifier.fillMaxWidth().height(180.dp).clipToBounds())
                Text("スペクトログラム（右端が今・約7秒）", style = MaterialTheme.typography.bodySmall)
                LiveSpectrogram(vm, s.liveVersion, Modifier.fillMaxWidth().height(200.dp))
            }
        }
    } else {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(s.fileName ?: "ファイルを選んでください", style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = { pick.launch(arrayOf("audio/*", "video/*")) }) { Text("ファイルを選ぶ") }
                if (s.fileProgress in 0..99) {
                    Text("解析中 ${s.fileProgress}%（左から順に表示されます）", style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(progress = { s.fileProgress / 100f }, modifier = Modifier.fillMaxWidth())
                }
                if (s.fileProgress >= 0) {
                    Text("タップでその位置へ", style = MaterialTheme.typography.bodySmall)
                    FileSpectrogram(vm, s, Modifier.fillMaxWidth().height(220.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FilledIconButton(onClick = vm::togglePlay) {
                            if (s.isPlaying) Text("❚❚") else Icon(Icons.Filled.PlayArrow, contentDescription = "再生")
                        }
                        Spacer(Modifier.width(8.dp))
                        Text("${fmt(s.positionFrames)} / ${fmt(s.fileTotalFrames)}")
                    }
                    Text("再生位置のスペクトル", style = MaterialTheme.typography.bodySmall)
                    SpectrumGraph(vm.fileSpectrumAt(s.positionFrames), vm.analyzer, Modifier.fillMaxWidth().height(160.dp).clipToBounds())
                }
            }
        }
    }
}

private fun fmt(frames: Long): String {
    val sec = frames / ToolsViewModel.RATE
    return "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60)
}

private val FREQ_LABELS = listOf(50f to "50", 100f to "100", 200f to "200", 500f to "500", 1000f to "1k", 2000f to "2k", 5000f to "5k", 10000f to "10k")

@Composable
private fun SpectrumGraph(spec: FloatArray?, a: SpectrumAnalyzer, modifier: Modifier) {
    val grid = MaterialTheme.colorScheme.outlineVariant
    val curve = MaterialTheme.colorScheme.primary
    val text = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(modifier) {
        val w = size.width; val h = size.height
        val floor = -100f
        fun y(db: Float) = h * (db / floor).coerceIn(0f, 1f)
        val paint = android.graphics.Paint().apply {
            isAntiAlias = true; textSize = 10.dp.toPx()
            color = android.graphics.Color.argb(200, (text.red * 255).toInt(), (text.green * 255).toInt(), (text.blue * 255).toInt())
        }
        for (db in listOf(-20f, -40f, -60f, -80f)) {
            drawLine(grid, Offset(0f, y(db)), Offset(w, y(db)), 0.5.dp.toPx())
            drawContext.canvas.nativeCanvas.drawText("${db.toInt()}dB", 2.dp.toPx(), y(db) - 2.dp.toPx(), paint)
        }
        for ((hz, label) in FREQ_LABELS) {
            val x = w * a.hzToBin(hz) / a.bins
            drawLine(grid, Offset(x, 0f), Offset(x, h), 0.5.dp.toPx())
            drawContext.canvas.nativeCanvas.drawText(label, x + 2.dp.toPx(), h - 2.dp.toPx(), paint)
        }
        if (spec == null) return@Canvas
        val path = Path()
        for (b in spec.indices) {
            val x = w * (b + 0.5f) / spec.size
            if (b == 0) path.moveTo(x, y(spec[b])) else path.lineTo(x, y(spec[b]))
        }
        drawPath(path, curve, style = Stroke(1.5.dp.toPx()))
    }
}

@Composable
private fun LiveSpectrogram(vm: ToolsViewModel, version: Int, modifier: Modifier) {
    val img = vm.liveBitmap.asImageBitmap()
    Canvas(modifier.background(Color.Black).clipToBounds()) {
        if (version < 0) return@Canvas // version が変わるたびに描き直す
        val cols = ToolsViewModel.LIVE_COLS
        val start = vm.liveCol            // 一番古い列
        val w = size.width; val h = size.height
        val leftCols = cols - start      // start..cols-1 を左側に
        val wL = w * leftCols / cols
        drawImage(img, IntOffset(start, 0), IntSize(leftCols, img.height), IntOffset.Zero, IntSize(wL.toInt(), h.toInt()), filterQuality = FilterQuality.Low)
        if (start > 0) drawImage(img, IntOffset(0, 0), IntSize(start, img.height), IntOffset(wL.toInt(), 0), IntSize((w - wL).toInt(), h.toInt()), filterQuality = FilterQuality.Low)
    }
}

@Composable
private fun FileSpectrogram(vm: ToolsViewModel, s: ToolsUiState, modifier: Modifier) {
    val bmp = vm.fileBitmap ?: return
    val img = bmp.asImageBitmap()
    val head = Color.White
    val current by rememberUpdatedState(s)
    Canvas(modifier.background(Color.Black).clipToBounds().pointerInput(Unit) {
        detectTapGestures { o -> vm.seekFile((o.x / size.width * current.fileTotalFrames).toLong()) }
    }) {
        if (s.fileVersion < 0) return@Canvas
        drawImage(img, IntOffset.Zero, IntSize(img.width, img.height), IntOffset.Zero, IntSize(size.width.toInt(), size.height.toInt()), filterQuality = FilterQuality.Low)
        if (s.fileTotalFrames > 0) {
            val x = size.width * s.positionFrames / s.fileTotalFrames
            drawLine(head, Offset(x, 0f), Offset(x, size.height), 1.5.dp.toPx())
        }
    }
}

// ---------------- ピアノ・指板 ----------------

@Composable
private fun KeyScaleControls(s: ToolsUiState, vm: ToolsViewModel) {
    var rootOpen by remember { mutableStateOf(false) }
    var scaleOpen by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("キー")
        Box {
            OutlinedButton(onClick = { rootOpen = true }) { Text(Theory.ROOT_NAMES[s.keyRoot]) }
            androidx.compose.material3.DropdownMenu(expanded = rootOpen, onDismissRequest = { rootOpen = false }) {
                Theory.ROOT_NAMES.forEachIndexed { i, n ->
                    androidx.compose.material3.DropdownMenuItem(text = { Text(n) }, onClick = { vm.setKey(i); rootOpen = false })
                }
            }
        }
        Box {
            OutlinedButton(onClick = { scaleOpen = true }) { Text(s.scale.label) }
            androidx.compose.material3.DropdownMenu(expanded = scaleOpen, onDismissRequest = { scaleOpen = false }) {
                for (sc in MusicScale.entries) {
                    androidx.compose.material3.DropdownMenuItem(text = { Text(sc.label) }, onClick = { vm.setScale(sc); scaleOpen = false })
                }
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("表示")
        for (m in LabelMode.entries) FilterChip(selected = s.labelMode == m, onClick = { vm.setLabelMode(m) }, label = { Text(m.label) })
    }
    Text(
        "スケールの音: " + s.scale.intervals.joinToString(" ") { Theory.noteName(s.keyRoot + it, s.keyRoot, s.scale) + "(" + Theory.degreeName(s.keyRoot + it, s.keyRoot) + ")" },
        style = MaterialTheme.typography.bodySmall,
    )
}

private const val PIANO_LOW = 48   // C3
private const val PIANO_HIGH = 83  // B5

@Composable
private fun PianoCard(s: ToolsUiState, vm: ToolsViewModel) {
    val rootColor = MaterialTheme.colorScheme.error
    val scaleColor = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.outline
    val pressedColor = Color(0xFFFFD54F)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            KeyScaleControls(s, vm)
            Text("鍵盤をタップすると音が鳴ります（横にスクロール）。赤 = 主音、青 = スケールの音", style = MaterialTheme.typography.bodySmall)
            s.outputInfo?.let { Text("出力: $it", style = MaterialTheme.typography.bodySmall) }
            val whites = (PIANO_LOW..PIANO_HIGH).filter { Math.floorMod(it, 12) in intArrayOf(0, 2, 4, 5, 7, 9, 11) }
            val keyW = 44.dp
            val scroll = rememberScrollState()
            LaunchedEffect(Unit) { scroll.scrollTo(scroll.maxValue / 3) }
            Box(Modifier.fillMaxWidth().horizontalScroll(scroll)) {
                val current by rememberUpdatedState(s)
                Canvas(
                    Modifier.width(keyW * whites.size).height(200.dp).pointerInput(Unit) {
                        detectTapGestures { o ->
                            val ww = size.width.toFloat() / whites.size
                            val bh = size.height * 0.6f
                            // 黒鍵を先に判定
                            var hit = -1
                            if (o.y < bh) {
                                for ((i, w) in whites.withIndex()) {
                                    val black = w + 1
                                    if (black > PIANO_HIGH || Math.floorMod(black, 12) !in intArrayOf(1, 3, 6, 8, 10)) continue
                                    val cx = (i + 1) * ww
                                    if (abs(o.x - cx) < ww * 0.3f) { hit = black; break }
                                }
                            }
                            if (hit < 0) hit = whites[(o.x / ww).toInt().coerceIn(0, whites.size - 1)]
                            vm.playNote(hit, NoteSynth.Kind.PIANO)
                        }
                    }
                ) {
                    val ww = size.width / whites.size
                    val bh = size.height * 0.6f
                    val st = current
                    val paint = android.graphics.Paint().apply { isAntiAlias = true; textAlign = android.graphics.Paint.Align.CENTER; textSize = 11.dp.toPx() }
                    fun labelLines(midi: Int) = Theory.label(midi, st.keyRoot, st.scale, st.labelMode).split("\n")
                    // 白鍵
                    for ((i, w) in whites.withIndex()) {
                        val x = i * ww
                        val pc = Math.floorMod(w, 12)
                        val inScale = Theory.inScale(pc, st.keyRoot, st.scale)
                        val isRoot = pc == st.keyRoot
                        drawRect(if (w == st.lastPressed) pressedColor else Color.White, Offset(x, 0f), Size(ww, size.height))
                        drawRect(outline, Offset(x, 0f), Size(ww, size.height), style = Stroke(1.dp.toPx()))
                        if (inScale) {
                            drawCircle(if (isRoot) rootColor else scaleColor, ww * 0.32f, Offset(x + ww / 2, size.height - ww * 0.75f))
                            paint.color = android.graphics.Color.WHITE
                            val lines = labelLines(w)
                            lines.forEachIndexed { k, t ->
                                drawContext.canvas.nativeCanvas.drawText(t, x + ww / 2, size.height - ww * 0.75f + (k - (lines.size - 1) / 2f) * 12.dp.toPx() + 4.dp.toPx(), paint)
                            }
                        }
                        if (pc == 0) {
                            paint.color = android.graphics.Color.GRAY
                            drawContext.canvas.nativeCanvas.drawText("C${w / 12 - 1}", x + ww / 2, size.height - 4.dp.toPx(), paint)
                        }
                    }
                    // 黒鍵
                    for ((i, w) in whites.withIndex()) {
                        val black = w + 1
                        if (black > PIANO_HIGH || Math.floorMod(black, 12) !in intArrayOf(1, 3, 6, 8, 10)) continue
                        val cx = (i + 1) * ww
                        val pc = Math.floorMod(black, 12)
                        drawRect(if (black == st.lastPressed) pressedColor else Color(0xFF222222), Offset(cx - ww * 0.3f, 0f), Size(ww * 0.6f, bh))
                        if (Theory.inScale(pc, st.keyRoot, st.scale)) {
                            drawCircle(if (pc == st.keyRoot) rootColor else scaleColor, ww * 0.26f, Offset(cx, bh - ww * 0.45f))
                            paint.color = android.graphics.Color.WHITE
                            val lines = labelLines(black)
                            lines.forEachIndexed { k, t ->
                                drawContext.canvas.nativeCanvas.drawText(t, cx, bh - ww * 0.45f + (k - (lines.size - 1) / 2f) * 12.dp.toPx() + 4.dp.toPx(), paint)
                            }
                        }
                    }
                }
            }
            if (s.lastPressed >= 0) {
                Text(
                    "最後に押した音: ${Theory.noteName(s.lastPressed, s.keyRoot, s.scale)}${s.lastPressed / 12 - 1}" +
                        "（${Theory.degreeName(s.lastPressed, s.keyRoot)}${if (Theory.inScale(s.lastPressed, s.keyRoot, s.scale)) "" else "・スケール外"}）",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

private const val FRETS = 15

/** 下げたチューニングでは開放弦を ♭ で書く */
private fun tuningUsesFlats(t: List<Int>) = t.any { Math.floorMod(it, 12) in intArrayOf(1, 3, 8, 10) }

@Composable
private fun TuningControls(s: ToolsUiState, vm: ToolsViewModel) {
    var open by remember { mutableStateOf(false) }
    val flats = tuningUsesFlats(s.tuning)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("チューニング")
        Box {
            OutlinedButton(onClick = { open = true }) {
                Text(GuitarTuning.match(s.tuning.toIntArray())?.label ?: "カスタム")
            }
            androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (t in GuitarTuning.entries) {
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(t.label + "（" + t.midis.reversed().joinToString(" ") { Theory.openName(it, tuningUsesFlats(t.midis.toList())) } + "）") },
                        onClick = { vm.setTuning(t); open = false },
                    )
                }
            }
        }
    }
    // 1本ずつ半音で調整（6弦→1弦の順に並べる）
    for (rowStrings in listOf(listOf(5, 4, 3), listOf(2, 1, 0))) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            for (str in rowStrings) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { vm.shiftString(str, -1) }, contentPadding = androidx.compose.foundation.layout.PaddingValues(4.dp)) { Text("−") }
                    Text("${str + 1}弦 ${Theory.openName(s.tuning[str], flats)}", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { vm.shiftString(str, 1) }, contentPadding = androidx.compose.foundation.layout.PaddingValues(4.dp)) { Text("+") }
                }
            }
        }
    }
}

@Composable
private fun FretCard(s: ToolsUiState, vm: ToolsViewModel) {
    val rootColor = MaterialTheme.colorScheme.error
    val scaleColor = MaterialTheme.colorScheme.primary
    val wood = Color(0xFF5D4037)
    val fretColor = Color(0xFFBDBDBD)
    val stringColor = Color(0xFFE0E0E0)
    val pressedColor = Color(0xFFFFD54F)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            KeyScaleControls(s, vm)
            TuningControls(s, vm)
            Text("上が1弦、下が6弦。左端は開放弦。タップで音が鳴ります。赤 = 主音", style = MaterialTheme.typography.bodySmall)
            s.outputInfo?.let { Text("出力: $it", style = MaterialTheme.typography.bodySmall) }
            val fretW = 58.dp
            val nutW = 40.dp
            Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                val current by rememberUpdatedState(s)
                Canvas(
                    Modifier.width(nutW + fretW * FRETS).height(240.dp).pointerInput(Unit) {
                        detectTapGestures { o ->
                            val nut = nutW.toPx()
                            val fw = fretW.toPx()
                            val top = 24.dp.toPx()
                            val gap = (size.height - top - 8.dp.toPx()) / 5
                            val string = ((o.y - top) / gap + 0.5f).toInt().coerceIn(0, 5)
                            val fret = if (o.x < nut) 0 else ((o.x - nut) / fw).toInt() + 1
                            vm.playNote(Theory.fretMidi(string, fret.coerceIn(0, FRETS), current.tuning.toIntArray()), NoteSynth.Kind.GUITAR)
                        }
                    }
                ) {
                    val st = current
                    val nut = nutW.toPx()
                    val fw = fretW.toPx()
                    val top = 24.dp.toPx()
                    val bottom = size.height - 8.dp.toPx()
                    val gap = (bottom - top) / 5
                    val paint = android.graphics.Paint().apply { isAntiAlias = true; textAlign = android.graphics.Paint.Align.CENTER; textSize = 11.dp.toPx() }
                    val tuningArr = st.tuning.toIntArray()
                    drawRect(wood, Offset(nut, top - 8.dp.toPx()), Size(fw * FRETS, bottom - top + 16.dp.toPx()))
                    // ポジションマーク・フレット番号
                    for (f in listOf(3, 5, 7, 9, 15)) drawCircle(Color(0x66FFFFFF), 6.dp.toPx(), Offset(nut + (f - 0.5f) * fw, (top + bottom) / 2))
                    drawCircle(Color(0x66FFFFFF), 6.dp.toPx(), Offset(nut + 11.5f * fw, top + gap * 1.5f))
                    drawCircle(Color(0x66FFFFFF), 6.dp.toPx(), Offset(nut + 11.5f * fw, top + gap * 3.5f))
                    paint.color = android.graphics.Color.GRAY
                    for (f in 1..FRETS) drawContext.canvas.nativeCanvas.drawText("$f", nut + (f - 0.5f) * fw, 14.dp.toPx(), paint)
                    for (f in 0..FRETS) drawLine(fretColor, Offset(nut + f * fw, top - 8.dp.toPx()), Offset(nut + f * fw, bottom + 8.dp.toPx()), if (f == 0) 5.dp.toPx() else 2.dp.toPx())
                    for (str in 0 until 6) drawLine(stringColor, Offset(0f, top + str * gap), Offset(size.width, top + str * gap), (1 + str * 0.4f).dp.toPx())
                    // 開放弦の音名（丸が無い弦だけ薄く表示）
                    paint.color = android.graphics.Color.GRAY
                    val flatsOpen = tuningUsesFlats(st.tuning)
                    for (str in 0 until 6) {
                        if (!Theory.inScale(Math.floorMod(tuningArr[str], 12), st.keyRoot, st.scale))
                            drawContext.canvas.nativeCanvas.drawText(Theory.openName(tuningArr[str], flatsOpen), nut / 2, top + str * gap + 4.dp.toPx(), paint)
                    }
                    // 音の丸
                    for (str in 0 until 6) for (f in 0..FRETS) {
                        val midi = Theory.fretMidi(str, f, tuningArr)
                        val pc = Math.floorMod(midi, 12)
                        val pressed = midi == st.lastPressed
                        if (!Theory.inScale(pc, st.keyRoot, st.scale) && !pressed) continue
                        val cx = if (f == 0) nut / 2 else nut + (f - 0.5f) * fw
                        val cy = top + str * gap
                        val r = minOf(gap * 0.46f, 15.dp.toPx())
                        drawCircle(
                            when { pressed -> pressedColor; pc == st.keyRoot -> rootColor; else -> scaleColor },
                            r, Offset(cx, cy),
                        )
                        paint.color = if (pressed) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                        val lines = Theory.label(pc, st.keyRoot, st.scale, st.labelMode).split("\n")
                        paint.textSize = if (lines.size > 1) 9.dp.toPx() else 11.dp.toPx()
                        lines.forEachIndexed { k, t ->
                            drawContext.canvas.nativeCanvas.drawText(t, cx, cy + (k - (lines.size - 1) / 2f) * 10.dp.toPx() + 4.dp.toPx(), paint)
                        }
                    }
                }
            }
            if (s.lastPressed >= 0) {
                Text(
                    "最後に押した音: ${Theory.noteName(s.lastPressed, s.keyRoot, s.scale)}${s.lastPressed / 12 - 1}" +
                        "（${Theory.degreeName(s.lastPressed, s.keyRoot)}${if (Theory.inScale(s.lastPressed, s.keyRoot, s.scale)) "" else "・スケール外"}）",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

// ---------------- メトロノーム ----------------

@Composable
private fun MetronomeCard(s: ToolsUiState, vm: ToolsViewModel) {
    val m = s.metro
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // 拍の表示
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                for (b in 0 until m.beatsPerBar) {
                    val active = s.metroOn && s.metroBeat == b
                    val head = b == 0 && m.accent
                    Box(
                        Modifier.width(if (m.beatsPerBar > 8) 18.dp else 26.dp).height(if (m.beatsPerBar > 8) 18.dp else 26.dp)
                            .background(
                                when {
                                    active && head -> MaterialTheme.colorScheme.error
                                    active -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.surfaceVariant
                                },
                                RoundedCornerShape(50),
                            )
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { vm.setMetro(m.copy(bpm = m.bpm - 5)) }) { Text("−5") }
                TextButton(onClick = { vm.setMetro(m.copy(bpm = m.bpm - 1)) }) { Text("−1") }
                Text(m.bpm.toInt().toString(), fontSize = 56.sp, fontWeight = FontWeight.Bold)
                TextButton(onClick = { vm.setMetro(m.copy(bpm = m.bpm + 1)) }) { Text("+1") }
                TextButton(onClick = { vm.setMetro(m.copy(bpm = m.bpm + 5)) }) { Text("+5") }
            }
            Text("BPM", style = MaterialTheme.typography.bodySmall)
            androidx.compose.material3.Slider(
                value = m.bpm, onValueChange = { vm.setMetro(m.copy(bpm = Math.round(it).toFloat())) }, valueRange = 30f..300f,
            )
            s.bpm?.let { tapped ->
                TextButton(onClick = vm::useTappedBpm) { Text("BPMタブで測ったテンポ（%.0f）を使う".format(tapped)) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("拍子", Modifier.weight(1f))
                TextButton(onClick = { vm.setMetro(m.copy(beatsPerBar = m.beatsPerBar - 1)) }) { Text("−") }
                Text("${m.beatsPerBar}拍", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { vm.setMetro(m.copy(beatsPerBar = m.beatsPerBar + 1)) }) { Text("+") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("刻み")
                for ((sub, label) in listOf(1 to "4分", 2 to "8分", 3 to "3連", 4 to "16分")) {
                    FilterChip(selected = m.subdivision == sub, onClick = { vm.setMetro(m.copy(subdivision = sub)) }, label = { Text(label) })
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("1拍目にアクセント", Modifier.weight(1f))
                androidx.compose.material3.Switch(checked = m.accent, onCheckedChange = { vm.setMetro(m.copy(accent = it)) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("音量", Modifier.width(48.dp))
                androidx.compose.material3.Slider(value = m.volume, onValueChange = { vm.setMetro(m.copy(volume = it)) }, modifier = Modifier.weight(1f))
            }
            Button(onClick = vm::toggleMetronome, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Text(if (s.metroOn) "■ 停止" else "▶ スタート", fontSize = 20.sp)
            }
        }
    }
}

// ---------------- BPM ----------------

@Composable
private fun BpmCard(s: ToolsUiState, vm: ToolsViewModel) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(s.bpm?.let { "%.1f".format(it) } ?: "−", fontSize = 64.sp, fontWeight = FontWeight.Bold)
            Text(
                if (s.bpm == null) "リズムに合わせて下をタップ" else "BPM（${s.taps}回）　半分 %.1f ／ 倍 %.1f".format(s.bpm / 2, s.bpm * 2),
                style = MaterialTheme.typography.bodyMedium,
            )
            Box(
                Modifier.fillMaxWidth().height(220.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(24.dp))
                    .pointerInput(Unit) { detectTapGestures(onPress = { vm.tap() }) },
                contentAlignment = Alignment.Center,
            ) { Text("TAP", fontSize = 40.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer) }
            TextButton(onClick = vm::resetTaps) { Text("リセット") }
            Text("2秒以上あけるとリセットされます。直近12回の間隔から計算します", style = MaterialTheme.typography.bodySmall)
        }
    }
}
