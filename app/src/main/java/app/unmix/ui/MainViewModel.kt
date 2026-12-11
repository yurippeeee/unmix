package app.unmix.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import app.unmix.audio.AudioDecoder
import app.unmix.audio.StemPlayer
import app.unmix.chords.ChordStore
import app.unmix.separation.SeparationWorker
import app.unmix.separation.Stem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed interface JobState {
    data object Idle : JobState
    data class Running(val percent: Int, val phase: String) : JobState
    data class Failed(val message: String) : JobState
}

data class ResultState(
    val sourceName: String,
    val modelDescription: String,
    val stems: List<Stem>,
    val muted: Set<Stem> = emptySet(),
    val isPlaying: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val chords: List<app.unmix.chords.ChordSegment>? = null, // null = 解析中
)

data class UiState(
    val selectedUri: Uri? = null,
    val selectedName: String? = null,
    val job: JobState = JobState.Idle,
    val result: ResultState? = null,
    val message: String? = null,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx get() = getApplication<Application>()
    private val workManager = WorkManager.getInstance(app)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    private var player: StemPlayer? = null
    private var tickerJob: Job? = null
    private var lastSeenWorkId: java.util.UUID? = null

    init {
        loadResult()
        viewModelScope.launch {
            workManager.getWorkInfosForUniqueWorkFlow(SeparationWorker.UNIQUE_NAME).collect { infos ->
                val info = infos.lastOrNull() ?: return@collect
                when (info.state) {
                    WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED ->
                        _state.update { it.copy(job = JobState.Running(0, "待機中")) }
                    WorkInfo.State.RUNNING -> {
                        val p = info.progress.getInt(SeparationWorker.KEY_PROGRESS, 0)
                        val phase = info.progress.getString(SeparationWorker.KEY_PHASE) ?: "処理中"
                        _state.update { it.copy(job = JobState.Running(p, phase)) }
                    }
                    WorkInfo.State.SUCCEEDED -> {
                        _state.update { it.copy(job = JobState.Idle) }
                        if (lastSeenWorkId != info.id) {
                            lastSeenWorkId = info.id
                            loadResult()
                        }
                    }
                    WorkInfo.State.FAILED -> {
                        val err = info.outputData.getString(SeparationWorker.KEY_ERROR)
                        _state.update { it.copy(job = if (err != null) JobState.Failed(err) else JobState.Idle) }
                    }
                    WorkInfo.State.CANCELLED -> _state.update { it.copy(job = JobState.Idle) }
                }
            }
        }
    }

    fun onFilePicked(uri: Uri) {
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: uri.lastPathSegment ?: "audio"
        _state.update { it.copy(selectedUri = uri, selectedName = name, job = JobState.Idle) }
    }

    fun startSeparation() {
        val s = _state.value
        val uri = s.selectedUri ?: return
        releasePlayer()
        _state.update { it.copy(result = null, job = JobState.Running(0, "待機中")) }
        val request = OneTimeWorkRequestBuilder<SeparationWorker>()
            .setInputData(workDataOf(SeparationWorker.KEY_URI to uri.toString(), SeparationWorker.KEY_NAME to s.selectedName))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        workManager.enqueueUniqueWork(SeparationWorker.UNIQUE_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    fun cancelSeparation() {
        workManager.cancelUniqueWork(SeparationWorker.UNIQUE_NAME)
    }

    private fun loadResult() {
        releasePlayer()
        val dir = SeparationWorker.resultDir(ctx)
        val stems = Stem.entries.filter { File(dir, it.fileName).exists() }
        if (stems.isEmpty()) {
            _state.update { it.copy(result = null) }
            return
        }
        val p = runCatching { StemPlayer(stems.map { File(dir, it.fileName) }) }.getOrNull() ?: return
        p.onEnded = { _state.update { s -> s.copy(result = s.result?.copy(isPlaying = false, positionMs = 0)) } }
        player = p
        _state.update {
            it.copy(
                result = ResultState(
                    sourceName = File(dir, SeparationWorker.SOURCE_NAME_FILE).takeIf { f -> f.exists() }?.readText() ?: "",
                    modelDescription = File(dir, SeparationWorker.MODEL_DESC_FILE).takeIf { f -> f.exists() }?.readText() ?: "",
                    stems = stems,
                    durationMs = p.totalFrames * 1000 / AudioDecoder.TARGET_RATE,
                    chords = ChordStore.load(dir),
                )
            )
        }
        // 古い結果などでコード解析が無ければ、ここで解析する
        if (_state.value.result?.chords == null) {
            viewModelScope.launch {
                val segs = withContext(Dispatchers.Default) {
                    runCatching { ChordStore.analyzeAndSave(dir) }.getOrDefault(emptyList())
                }
                _state.update { it.copy(result = it.result?.copy(chords = segs)) }
            }
        }
    }

    fun togglePlay() {
        val p = player ?: return
        if (p.isPlaying) {
            p.pause()
            tickerJob?.cancel()
        } else {
            p.play()
            tickerJob = viewModelScope.launch {
                while (isActive && p.isPlaying) {
                    updatePosition()
                    delay(200)
                }
                updatePosition()
            }
        }
        updatePosition()
    }

    fun pause() {
        player?.takeIf { it.isPlaying }?.let { togglePlay() }
    }

    fun seekTo(ms: Long) {
        player?.seekTo(ms * AudioDecoder.TARGET_RATE / 1000)
        updatePosition()
    }

    fun toggleMute(stem: Stem) {
        val r = _state.value.result ?: return
        val muted = if (stem in r.muted) r.muted - stem else r.muted + stem
        player?.setMuted(r.stems.indexOf(stem), stem in muted)
        _state.update { it.copy(result = r.copy(muted = muted)) }
    }

    private fun updatePosition() {
        val p = player ?: return
        _state.update {
            it.copy(result = it.result?.copy(isPlaying = p.isPlaying, positionMs = p.positionFrames * 1000 / AudioDecoder.TARGET_RATE))
        }
    }

    fun saveStem(stem: Stem, dest: Uri) = viewModelScope.launch {
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                ctx.contentResolver.openOutputStream(dest)!!.use { out ->
                    File(SeparationWorker.resultDir(ctx), stem.fileName).inputStream().use { it.copyTo(out) }
                }
            }.isSuccess
        }
        toast(if (ok) "${stem.label}を保存しました" else "保存に失敗しました")
    }

    fun saveAll(tree: Uri) = viewModelScope.launch {
        val r = _state.value.result ?: return@launch
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                for (stem in r.stems) {
                    val doc = DocumentsContract.createDocument(ctx.contentResolver, parent, "audio/wav", suggestedFileName(stem))!!
                    ctx.contentResolver.openOutputStream(doc)!!.use { out ->
                        File(SeparationWorker.resultDir(ctx), stem.fileName).inputStream().use { it.copyTo(out) }
                    }
                }
            }.isSuccess
        }
        toast(if (ok) "${r.stems.size}パートを保存しました" else "保存に失敗しました")
    }

    fun suggestedFileName(stem: Stem): String {
        val base = _state.value.result?.sourceName?.substringBeforeLast('.')?.ifBlank { null } ?: "unmix"
        return "${base}_${stem.id}.wav"
    }

    fun clearMessage() = _state.update { it.copy(message = null) }
    private fun toast(msg: String) = _state.update { it.copy(message = msg) }

    private fun releasePlayer() {
        tickerJob?.cancel()
        player?.release()
        player = null
    }

    override fun onCleared() {
        releasePlayer()
    }
}
