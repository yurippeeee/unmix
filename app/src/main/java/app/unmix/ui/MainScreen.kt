package app.unmix.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.unmix.separation.Stem
import app.unmix.tune.TuneContent
import app.unmix.tune.TuneViewModel
import app.unmix.video.VideoContent
import app.unmix.video.VideoViewModel
import app.unmix.split.SplitContent
import app.unmix.split.SplitViewModel
import app.unmix.tools.ToolsContent
import app.unmix.tools.ToolsViewModel
import androidx.compose.material3.Tab
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    vm: MainViewModel, tuneVm: TuneViewModel, videoVm: VideoViewModel, splitVm: SplitViewModel, toolsVm: ToolsViewModel,
    requestNotificationPermission: () -> Unit,
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            vm.clearMessage()
        }
    }

    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::onFilePicked)
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(title = { Text("Unmix") })
                val select = { t: Int ->
                    tab = t
                    if (t != 0) vm.pause()
                    if (t != 1) tuneVm.pause()
                    if (t != 2) videoVm.openCamera(false)
                    if (t != 3) splitVm.pause()
                    if (t != 4) toolsVm.onLeave()
                }
                ScrollableTabRow(selectedTabIndex = tab, edgePadding = 8.dp) {
                    Tab(selected = tab == 0, onClick = { select(0) }, text = { Text("音源分離") })
                    Tab(selected = tab == 1, onClick = { select(1) }, text = { Text("ピッチ補正") })
                    Tab(selected = tab == 2, onClick = { select(2) }, text = { Text("動画") })
                    Tab(selected = tab == 3, onClick = { select(3) }, text = { Text("分割") })
                    Tab(selected = tab == 4, onClick = { select(4) }, text = { Text("ツール") })
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (tab == 1) {
                TuneContent(tuneVm, snackbar)
                return@Column
            }
            if (tab == 2) {
                VideoContent(videoVm, snackbar)
                return@Column
            }
            if (tab == 3) {
                SplitContent(splitVm, snackbar)
                return@Column
            }
            if (tab == 4) {
                ToolsContent(toolsVm, snackbar)
                return@Column
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("1. 音声ファイルを選択", style = MaterialTheme.typography.titleMedium)
                    Text(state.selectedName ?: "未選択（mp3 / wav / m4a）", style = MaterialTheme.typography.bodyMedium)
                    val running = state.job is JobState.Running
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { pickFile.launch(AUDIO_MIME_TYPES) }, enabled = !running) {
                            Text("ファイルを選ぶ")
                        }
                        Button(
                            onClick = {
                                requestNotificationPermission()
                                vm.startSeparation()
                            },
                            enabled = state.selectedUri != null && !running,
                        ) { Text("分離開始") }
                    }
                }
            }

            when (val job = state.job) {
                is JobState.Running -> ProgressCard(job, onCancel = vm::cancelSeparation)
                is JobState.Failed -> Card(Modifier.fillMaxWidth()) {
                    Text("エラー: ${job.message}", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                }
                JobState.Idle -> {}
            }

            state.result?.let { ResultCard(it, vm) }
        }
    }
}

@Composable
private fun ProgressCard(job: JobState.Running, onCancel: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${job.phase}…", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text("${job.percent}%", style = MaterialTheme.typography.headlineSmall)
            }
            LinearProgressIndicator(progress = { job.percent / 100f }, modifier = Modifier.fillMaxWidth())
            Text(
                "アプリを閉じても処理は続きます（通知に進捗が出ます）",
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = onCancel) { Text("キャンセル") }
        }
    }
}

@Composable
private fun ResultCard(r: ResultState, vm: MainViewModel) {
    var pendingStem by remember { mutableStateOf<Stem?>(null) }
    val saveOne = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        val stem = pendingStem
        if (uri != null && stem != null) vm.saveStem(stem, uri)
        pendingStem = null
    }
    val saveAll = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let(vm::saveAll)
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("2. 分離結果", style = MaterialTheme.typography.titleMedium)
            Text(r.sourceName, style = MaterialTheme.typography.bodyMedium)
            if (r.modelDescription.isNotBlank()) {
                Text(r.modelDescription, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            }

            // 再生コントロール
            var dragging by remember { mutableStateOf<Float?>(null) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledIconButton(onClick = vm::togglePlay) {
                    if (r.isPlaying) Text("❚❚") else Icon(Icons.Filled.PlayArrow, contentDescription = "再生")
                }
                Spacer(Modifier.width(8.dp))
                Slider(
                    value = dragging ?: if (r.durationMs > 0) r.positionMs.toFloat() / r.durationMs else 0f,
                    onValueChange = { dragging = it },
                    onValueChangeFinished = {
                        dragging?.let { vm.seekTo((it * r.durationMs).toLong()) }
                        dragging = null
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            Text("${formatMs(r.positionMs)} / ${formatMs(r.durationMs)}", style = MaterialTheme.typography.bodySmall)

            // パート一覧
            for (stem in r.stems) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stem.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Text(if (stem in r.muted) "ミュート" else "ON", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.width(4.dp))
                    Switch(checked = stem !in r.muted, onCheckedChange = { vm.toggleMute(stem) })
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = {
                        pendingStem = stem
                        saveOne.launch(vm.suggestedFileName(stem))
                    }) { Text("保存") }
                }
            }
            OutlinedButton(onClick = { saveAll.launch(null) }, modifier = Modifier.fillMaxWidth()) {
                Text("すべてフォルダに保存")
            }
        }
    }
    ChordCard(r.chords, r.positionMs, onSeek = vm::seekTo)
}

private fun formatMs(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

private val AUDIO_MIME_TYPES = arrayOf(
    "audio/mpeg", "audio/mp3", "audio/wav", "audio/x-wav", "audio/wave",
    "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/aac", "audio/*",
)
