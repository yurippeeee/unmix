package app.unmix.video

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import app.unmix.separation.SeparationWorker
import app.unmix.separation.Stem
import app.unmix.tune.LiveRecorder
import app.unmix.tune.ReverbParams
import app.unmix.tune.ReverbPreset
import app.unmix.tune.Scale
import app.unmix.tune.TuneEngine
import app.unmix.tune.TuneParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class VideoUiState(
    val hasVideo: Boolean = false,
    val videoName: String? = null,
    val cameraOpen: Boolean = false,
    val recording: Boolean = false,
    val liveHz: Float = 0f,            // 撮影中の音程（0 = 無声）
    val busy: String? = null,
    val progress: Int = 0,
    val prepared: Boolean = false,     // 分離・解析済み
    val params: TuneParams = TuneParams(0, Scale.MAJOR, 0.7f, 120f),
    val reverb: ReverbParams = ReverbParams(ReverbPreset.LIVE, mix = 0.3f),
    val vocalGainDb: Float = 0f,
    val exported: File? = null,
    val message: String? = null,
)

class VideoViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx get() = getApplication<Application>()
    private val dir = File(app.filesDir, "video").apply { mkdirs() }
    val rawVideo = File(dir, "raw.mp4")
    private val outVideo = File(dir, "out.mp4")
    private val nameFile = File(dir, "name.txt")
    private val engine = TuneEngine(app, "video_tune")
    private val workManager = WorkManager.getInstance(app)
    private var f0: FloatArray? = null

    private val _state = MutableStateFlow(VideoUiState())
    val state: StateFlow<VideoUiState> = _state

    init {
        if (rawVideo.exists()) {
            f0 = engine.loadF0()?.takeIf { engine.accompWav.exists() }
            _state.update {
                it.copy(
                    hasVideo = true, videoName = nameFile.takeIf { f -> f.exists() }?.readText(),
                    prepared = f0 != null, exported = outVideo.takeIf { f -> f.exists() },
                )
            }
            // 前の版で解析した結果は使わず、今の検出方法で解析し直す
            if (f0 == null && engine.accompWav.exists() && engine.needsReanalysis) {
                engine.invalidateAnalysis()
                _state.update { it.copy(busy = "音程を解析し直し中", progress = 0) }
                viewModelScope.launch {
                    val r = withContext(Dispatchers.Default) {
                        runCatching { engine.analyze { p -> _state.update { s -> s.copy(progress = (p * 100).toInt()) } } }
                    }
                    r.onSuccess { f0 = it }
                    _state.update { it.copy(busy = null, prepared = r.isSuccess) }
                }
            }
        }
    }

    // ---- 撮影 ----

    fun openCamera(open: Boolean) = _state.update { it.copy(cameraOpen = open) }

    /** 撮影用の一時ファイル */
    val recordingFile get() = File(dir, "recording.mp4")

    fun onRecordingStarted() {
        _state.update { it.copy(recording = true) }
        startPitchOverlay()
    }

    fun onRecordingFinished(ok: Boolean, error: String?) {
        stopPitchOverlay()
        _state.update { it.copy(recording = false) }
        if (ok && recordingFile.exists() && recordingFile.length() > 0) {
            val name = "弾き語り " + java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.JAPAN).format(java.util.Date())
            setVideo(name) { recordingFile.renameTo(rawVideo) || run { recordingFile.copyTo(rawVideo, true); recordingFile.delete() } }
            _state.update { it.copy(cameraOpen = false) }
            // 撮影したそのままの動画を「ムービー/Unmix」に自動保存
            viewModelScope.launch {
                val saved = withContext(Dispatchers.IO) {
                    app.unmix.audio.MediaSaver.saveVideo(ctx, rawVideo, app.unmix.audio.MediaSaver.safeName(name) + ".mp4")
                }
                if (saved != null) showMessage("撮影した動画を保存しました（$saved）")
            }
        } else {
            showMessage("撮影に失敗しました" + (error?.let { ": $it" } ?: ""))
        }
    }

    fun onVideoPicked(uri: Uri) {
        val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "動画"
        _state.update { it.copy(busy = "動画を読み込み中", progress = 0) }
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = File(dir, "picked.tmp")
                    ctx.contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { i.copyTo(it, 1 shl 20) } }
                    require(VideoExport.hasVideoTrack(tmp)) { "映像が入っていないファイルです" }
                    tmp
                }
            }
            _state.update { it.copy(busy = null) }
            ok.onSuccess { tmp -> setVideo(name) { tmp.renameTo(rawVideo) } }
                .onFailure { e -> showMessage("読み込めませんでした: ${e.message}") }
        }
    }

    private fun setVideo(name: String, move: () -> Unit) {
        f0 = null
        outVideo.delete()
        rawVideo.delete()
        move()
        nameFile.writeText(name)
        _state.update { it.copy(hasVideo = rawVideo.exists(), videoName = name, prepared = false, exported = null) }
    }

    // 撮影中の音程表示（マイクを録画と共有。取れない機種では表示されないだけ）
    private var overlay: LiveRecorder? = null

    private fun startPitchOverlay() {
        val r = LiveRecorder(null) { hz, _ -> _state.update { it.copy(liveHz = hz) } }
        runCatching { r.start() }.onSuccess { overlay = r }
    }

    private fun stopPitchOverlay() {
        overlay?.stop()
        overlay = null
        _state.update { it.copy(liveHz = 0f) }
    }

    // ---- 分離して準備 ----

    fun prepare() {
        if (!rawVideo.exists()) return
        val req = OneTimeWorkRequestBuilder<SeparationWorker>()
            .setInputData(
                workDataOf(
                    SeparationWorker.KEY_URI to Uri.fromFile(rawVideo).toString(),
                    SeparationWorker.KEY_NAME to (_state.value.videoName ?: "動画"),
                    SeparationWorker.KEY_OUT_DIR to SEPARATION_DIR,
                )
            ).build()
        workManager.enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.REPLACE, req)
        _state.update { it.copy(busy = "声とギターを分離中", progress = 0, prepared = false, exported = null) }
        viewModelScope.launch {
            var handled = false
            workManager.getWorkInfoByIdFlow(req.id).collect { info ->
                if (info == null || handled) return@collect
                when (info.state) {
                    WorkInfo.State.RUNNING -> _state.update {
                        it.copy(
                            busy = "声とギターを分離中（${info.progress.getString(SeparationWorker.KEY_PHASE) ?: "分離中"}）",
                            progress = info.progress.getInt(SeparationWorker.KEY_PROGRESS, 0),
                        )
                    }
                    WorkInfo.State.SUCCEEDED -> { handled = true; loadSeparated() }
                    WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> {
                        handled = true
                        val err = info.outputData.getString(SeparationWorker.KEY_ERROR)
                        _state.update { it.copy(busy = null, message = "分離できませんでした" + (err?.let { e -> ": $e" } ?: "")) }
                    }
                    else -> {}
                }
            }
        }
    }

    private fun loadSeparated() {
        val sep = File(ctx.filesDir, SEPARATION_DIR)
        val others = Stem.entries.filter { it != Stem.VOCALS }.map { File(sep, it.fileName) }.filter { it.exists() }
        _state.update { it.copy(busy = "音程を解析中", progress = 0) }
        viewModelScope.launch {
            val r = withContext(Dispatchers.Default) {
                runCatching {
                    engine.useSeparated(File(sep, Stem.VOCALS.fileName), others, _state.value.videoName ?: "動画")
                    engine.analyze { p -> _state.update { s -> s.copy(progress = (p * 100).toInt()) } }
                }
            }
            r.onSuccess { f -> f0 = f }
            _state.update {
                it.copy(busy = null, prepared = r.isSuccess, message = r.exceptionOrNull()?.let { e -> "解析に失敗しました: ${e.message}" })
            }
        }
    }

    // ---- 設定・書き出し ----

    fun setParams(p: TuneParams) = _state.update { it.copy(params = p) }
    fun setReverb(r: ReverbParams) = _state.update { it.copy(reverb = r) }
    fun setVocalGain(db: Float) = _state.update { it.copy(vocalGainDb = db) }

    fun export() {
        val f = f0 ?: return
        val s = _state.value
        _state.update { it.copy(busy = "声を補正中", progress = 0, exported = null) }
        viewModelScope.launch {
            val r = withContext(Dispatchers.Default) {
                runCatching {
                    engine.render(f, s.params, s.reverb) { p -> prog("声を補正中", p * 60) }
                    prog("ギターと合わせています", 60f)
                    val mix = File(dir, "mix.wav")
                    engine.renderMix(mix, Math.pow(10.0, s.vocalGainDb / 20.0).toFloat())
                    val tmp = File(dir, "out.tmp.mp4")
                    VideoExport.export(rawVideo, mix, VideoExport.audioStartUs(rawVideo), tmp) { p -> prog("動画を書き出し中", 65 + p * 35) }
                    mix.delete()
                    outVideo.delete()
                    tmp.renameTo(outVideo)
                }
            }
            _state.update {
                it.copy(
                    busy = null, exported = outVideo.takeIf { r.isSuccess && outVideo.exists() },
                    message = r.exceptionOrNull()?.let { e -> "書き出しに失敗しました: ${e.message}" } ?: "書き出しました。下で確認・保存できます",
                )
            }
        }
    }

    private fun prog(label: String, p: Float) = _state.update { it.copy(busy = label, progress = p.toInt().coerceIn(0, 100)) }

    /** ギャラリー（Movies/Unmix）に保存（Android 10 以上） */
    fun saveToGallery() {
        val src = _state.value.exported ?: return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, suggestedName())
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Unmix")
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    }
                    val resolver = ctx.contentResolver
                    val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
                    resolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out) } }
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }.isSuccess
            }
            showMessage(if (ok) "ギャラリー（Movies/Unmix）に保存しました" else "ギャラリーに保存できませんでした")
        }
    }

    fun saveTo(uri: Uri) {
        val src = _state.value.exported ?: return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out) } } }.isSuccess
            }
            showMessage(if (ok) "保存しました" else "保存に失敗しました")
        }
    }

    /** 元の動画（加工前）を保存 */
    fun saveOriginalTo(uri: Uri) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openOutputStream(uri)!!.use { out -> rawVideo.inputStream().use { it.copyTo(out) } } }.isSuccess
            }
            showMessage(if (ok) "元の動画を保存しました" else "保存に失敗しました")
        }
    }

    fun suggestedOriginalName(): String =
        app.unmix.audio.MediaSaver.safeName((_state.value.videoName ?: "video").substringBeforeLast('.')) + ".mp4"

    fun suggestedName(): String {
        val base = (_state.value.videoName ?: "unmix").substringBeforeLast('.').replace(Regex("[\\\\/:*?\"<>| ]"), "_")
        return "${base}_unmix.mp4"
    }

    fun showMessage(msg: String) = _state.update { it.copy(message = msg) }
    fun clearMessage() = _state.update { it.copy(message = null) }

    override fun onCleared() = stopPitchOverlay()

    companion object {
        private const val SEPARATION_DIR = "video_result"
        private const val UNIQUE = "separation_video"
    }
}
