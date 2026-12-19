package app.unmix.video

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.unmix.tune.CentsMeter
import app.unmix.tune.KeySelector
import app.unmix.tune.NoteCheck
import app.unmix.tune.ReverbControls
import app.unmix.tune.TuneParams

@Composable
fun VideoContent(vm: VideoViewModel, snackbar: SnackbarHostState) {
    val s by vm.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    LaunchedEffect(s.message) { s.message?.let { snackbar.showSnackbar(it); vm.clearMessage() } }

    val pickVideo = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::onVideoPicked) }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { it?.let(vm::saveTo) }
    val saveOriginal = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { it?.let(vm::saveOriginalTo) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res.values.all { it }) vm.openCamera(true) else vm.showMessage("カメラとマイクの許可が必要です")
    }
    val busy = s.busy != null

    // 1. 撮影
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("1. 弾き語りを撮影", style = MaterialTheme.typography.titleMedium)
            if (s.cameraOpen) {
                CameraRecorder(vm, s.recording, s.liveHz, s.params)
            } else {
                Text(s.videoName ?: "動画はまだありません", style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
                        if (need.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }) vm.openCamera(true)
                        else permissions.launch(need)
                    }, enabled = !busy) { Text("● 撮影する") }
                    OutlinedButton(onClick = { pickVideo.launch(arrayOf("video/*")) }, enabled = !busy) { Text("撮影済みの動画を選ぶ") }
                }
            }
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

    if (!s.hasVideo || s.cameraOpen) return

    OutlinedButton(onClick = { saveOriginal.launch(vm.suggestedOriginalName()) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
        Text("元の動画（加工前）をそのまま保存")
    }

    // 2. 分離
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("2. 声とギターを分離", style = MaterialTheme.typography.titleMedium)
            Text(
                if (s.prepared) "分離済み ✓（撮り直したり別の動画を選んだら、もう一度分離してね）"
                else "動画の音声から声とギターを分けます（数分かかります）",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = vm::prepare, enabled = !busy) { Text(if (s.prepared) "分離し直す" else "分離する") }
        }
    }

    if (!s.prepared) return

    // 3. 設定と書き出し
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("3. 声の補正と書き出し", style = MaterialTheme.typography.titleMedium)
            KeySelector(s.params, vm::setParams)
            Text("補正の強さ: ${(s.params.strength * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium)
            Slider(value = s.params.strength, onValueChange = { vm.setParams(s.params.copy(strength = it)) })
            Text(
                "補正の速さ: " + if (s.params.speedMs < 5f) "瞬時（ケロケロ）" else "${s.params.speedMs.toInt()}ms",
                style = MaterialTheme.typography.bodyMedium,
            )
            Slider(value = s.params.speedMs / 250f, onValueChange = { vm.setParams(s.params.copy(speedMs = it * 250f)) })
            Row {
                Text("ケロケロ", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                Text("自然", style = MaterialTheme.typography.bodySmall)
            }
            ReverbControls(s.reverb, vm::setReverb)
            Text(
                "ボーカルの音量: ${if (s.vocalGainDb >= 0) "+" else ""}${"%.1f".format(s.vocalGainDb)}dB",
                style = MaterialTheme.typography.bodyMedium,
            )
            Slider(value = s.vocalGainDb, onValueChange = vm::setVocalGain, valueRange = -12f..6f)
            Button(onClick = vm::export, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("加工して動画を書き出す") }
        }
    }

    // 4. 確認・保存
    val out = s.exported ?: return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("4. 確認・保存", style = MaterialTheme.typography.titleMedium)
            key(out.lastModified()) {
                AndroidView(
                    factory = { c ->
                        VideoView(c).apply {
                            setMediaController(MediaController(c).also { it.setAnchorView(this) })
                            setOnPreparedListener { mp -> mp.isLooping = false; seekTo(1) }
                            setVideoURI(Uri.fromFile(out))
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(320.dp),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    Button(onClick = vm::saveToGallery) { Text("ギャラリーに保存") }
                }
                OutlinedButton(onClick = { saveFile.launch(vm.suggestedName()) }) { Text("ファイルに保存") }
            }
        }
    }
}

/** カメラのプレビューと録画。撮影中は音程チェックを重ねて表示する */
@SuppressLint("MissingPermission")
@Composable
private fun CameraRecorder(vm: VideoViewModel, recording: Boolean, liveHz: Float, params: TuneParams) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current
    var front by remember { mutableStateOf(true) }
    val previewView = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FIT_CENTER } }
    val videoCapture = remember {
        VideoCapture.withOutput(
            Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)))
                .build()
        )
    }
    var activeRecording by remember { mutableStateOf<Recording?>(null) }

    DisposableEffect(front) {
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, selector, preview, videoCapture)
            }.onFailure { vm.showMessage("カメラを開けませんでした: ${it.message}") }
        }, ContextCompat.getMainExecutor(ctx))
        onDispose {
            runCatching { future.get().unbindAll() }
        }
    }
    DisposableEffect(recording) {
        view.keepScreenOn = recording
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(Unit) {
        onDispose { activeRecording?.stop() }
    }

    Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f).background(Color.Black)) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f))
        if (recording) PitchOverlay(liveHz, params, Modifier.align(Alignment.BottomCenter).padding(8.dp))
    }
    KeySelector(params, vm::setParams)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(
            onClick = {
                val r = activeRecording
                if (r != null) {
                    r.stop()
                    activeRecording = null
                } else {
                    vm.recordingFile.delete()
                    videoCapture.targetRotation = view.display?.rotation ?: android.view.Surface.ROTATION_0
                    activeRecording = videoCapture.output
                        .prepareRecording(ctx, FileOutputOptions.Builder(vm.recordingFile).build())
                        .withAudioEnabled()
                        .start(ContextCompat.getMainExecutor(ctx)) { e ->
                            when (e) {
                                is VideoRecordEvent.Start -> vm.onRecordingStarted()
                                is VideoRecordEvent.Finalize -> {
                                    activeRecording = null
                                    val ok = e.error == VideoRecordEvent.Finalize.ERROR_NONE
                                    vm.onRecordingFinished(ok, if (ok) null else e.cause?.message ?: "エラー ${e.error}")
                                }
                            }
                        }
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
        ) { Text(if (recording) "■ 停止" else "● 録画開始") }
        OutlinedButton(onClick = { front = !front }, enabled = !recording) { Text("カメラ切替") }
        OutlinedButton(onClick = { vm.openCamera(false) }, enabled = !recording) { Text("閉じる") }
    }
    Text("撮影中は画面の下に音程（ぴったり・高め・低め）が出ます。画面は録画には映りません", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun PitchOverlay(hz: Float, params: TuneParams, modifier: Modifier) {
    val check = if (hz > 0) NoteCheck.of(hz, params.keyRoot, params.scale) else null
    val c = check?.cents?.toInt() ?: 0
    val color = when {
        check == null -> Color.White.copy(alpha = 0.6f)
        !check.inKey -> Color(0xFFFF5252)
        kotlin.math.abs(c) <= 15 -> Color(0xFF69F0AE)
        else -> Color(0xFFFFD740)
    }
    Column(
        modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(12.dp)).padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            when {
                check == null -> "−"
                !check.inKey -> "キー外"
                kotlin.math.abs(c) <= 15 -> "ぴったり"
                c > 0 -> "高め"
                else -> "低め"
            },
            color = color, fontSize = 22.sp, fontWeight = FontWeight.Bold,
        )
        CentsMeter(check?.cents, check?.inKey ?: true, Modifier.fillMaxWidth().height(24.dp))
    }
}
