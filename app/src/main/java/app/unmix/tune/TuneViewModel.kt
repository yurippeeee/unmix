package app.unmix.tune

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.unmix.audio.StemPlayer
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

/** 音程の記録（10ms ごと、最大30分）。録音スレッドが書き、画面が読む */
class PitchHistory(capacity: Int = 180_000) {
    val data = FloatArray(capacity)
    @Volatile var count = 0
        private set

    fun add(hz: Float) {
        if (count < data.size) { data[count] = hz; count++ }
    }
}

/** 録音・音程チェックの状態。active = マイクを使っている最中（false は止めた後の見返し） */
class LiveUi(val recording: Boolean, val active: Boolean, val elapsedMs: Long, val hz: Float, val version: Int)

data class TuneUiState(
    val sourceName: String? = null,
    val vocalsAvailable: Boolean = false,
    val busy: String? = null,          // 処理中の内容（null なら待機）
    val progress: Int = 0,
    val f0: FloatArray? = null,
    val params: TuneParams = TuneParams(0, Scale.MAJOR, 0.8f, 120f),
    val ratios: FloatArray? = null,    // 現在の設定でのプレビュー
    val hasTuned: Boolean = false,
    val tunedParams: TuneParams? = null,
    val reverb: ReverbParams = ReverbParams(),
    val tunedReverb: ReverbParams? = null,
    val listenTuned: Boolean = true,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val message: String? = null,
    val live: LiveUi? = null,
    val graphWindowSec: Int = 15,          // 音程グラフに表示する幅（0 = 全部）
    val graphSpan: Int = 0,                // 縦に表示する範囲（半音数、0 = 自動）
    val hasAccomp: Boolean = false,       // 伴奏（ギターなど）がある＝弾き語りを分離したもの
    val withAccomp: Boolean = true,       // 伴奏と合わせて聴く
    val vocalGainDb: Float = 0f,
    val lastRecordingAvailable: Boolean = false,
    val outputInfo: String? = null,
)

class TuneViewModel(app: Application) : AndroidViewModel(app) {
    private val engine = TuneEngine(app)
    private val _state = MutableStateFlow(TuneUiState())
    val state: StateFlow<TuneUiState> = _state

    private var player: StemPlayer? = null
    private var ticker: Job? = null

    init {
        val f0 = engine.loadF0()
        if (f0 != null) {
            _state.update {
                it.copy(sourceName = engine.sourceName, f0 = f0, hasTuned = engine.tunedWav.exists(), hasAccomp = engine.accompWav.exists())
            }
            updatePreview()
            rebuildPlayer()
        } else if (engine.needsReanalysis) {
            // 前の版で解析した結果は使わず、今の検出方法で解析し直す（補正後のファイルも作り直してもらう）
            engine.invalidateAnalysis()
            loadSource { }
            showMessage("アプリの更新で音程の検出が変わったので、解析し直しました。もう一度「補正・エフェクトをかける」を押してください")
        }
        refreshVocals()
        _state.update { it.copy(lastRecordingAvailable = engine.lastRecording.exists()) }
    }

    fun refreshVocals() {
        val v = File(SeparationWorker.resultDir(getApplication()), Stem.VOCALS.fileName).exists()
        _state.update { it.copy(vocalsAvailable = v) }
    }

    fun useSeparatedVocals() {
        val ctx = getApplication<Application>()
        val dir = SeparationWorker.resultDir(ctx)
        val src = File(dir, SeparationWorker.SOURCE_NAME_FILE).takeIf { it.exists() }?.readText() ?: "曲"
        val others = Stem.entries.filter { it != Stem.VOCALS }.map { File(dir, it.fileName) }.filter { it.exists() }
        loadSource { engine.useSeparated(File(dir, Stem.VOCALS.fileName), others, "$src（分離したボーカル）") }
    }

    // ---- 弾き語りを分離してから補正 ----

    private val workManager = androidx.work.WorkManager.getInstance(app)

    fun separateFile(uri: Uri) {
        val ctx = getApplication<Application>()
        runCatching { ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "弾き語り"
        separate(uri, name)
    }

    fun separateLastRecording() {
        if (!engine.lastRecording.exists()) return
        val input = File(engine.dir, "separation_input.wav")
        engine.lastRecording.copyTo(input, overwrite = true)
        separate(Uri.fromFile(input), engine.lastRecordingName ?: "録音")
    }

    private fun separate(uri: Uri, name: String) {
        pause()
        val req = androidx.work.OneTimeWorkRequestBuilder<SeparationWorker>()
            .setInputData(androidx.work.workDataOf(SeparationWorker.KEY_URI to uri.toString(), SeparationWorker.KEY_NAME to name))
            .build()
        workManager.enqueueUniqueWork(SeparationWorker.UNIQUE_NAME, androidx.work.ExistingWorkPolicy.REPLACE, req)
        _state.update { it.copy(busy = "声とギターを分離中", progress = 0) }
        viewModelScope.launch {
            var handled = false
            workManager.getWorkInfoByIdFlow(req.id).collect { info ->
                if (info == null || handled) return@collect
                if (info.state.isFinished) handled = true
                when (info.state) {
                    androidx.work.WorkInfo.State.RUNNING -> {
                        val phase = info.progress.getString(SeparationWorker.KEY_PHASE) ?: "分離中"
                        _state.update { it.copy(busy = "声とギターを分離中（$phase）", progress = info.progress.getInt(SeparationWorker.KEY_PROGRESS, 0)) }
                    }
                    androidx.work.WorkInfo.State.SUCCEEDED -> {
                        refreshVocals()
                        useSeparatedVocals()
                    }
                    androidx.work.WorkInfo.State.FAILED, androidx.work.WorkInfo.State.CANCELLED -> {
                        val err = info.outputData.getString(SeparationWorker.KEY_ERROR)
                        _state.update { it.copy(busy = null, message = "分離できませんでした" + (err?.let { e -> ": $e" } ?: "")) }
                    }
                    else -> {}
                }
            }
        }
    }

    fun useFile(uri: Uri) {
        val ctx = getApplication<Application>()
        val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "audio"
        loadSource { engine.useUri(uri, name) { p -> progress("読み込み中", p * 100) } }
    }

    private fun loadSource(prepare: () -> Unit) {
        releasePlayer()
        _state.update { it.copy(busy = "読み込み中", progress = 0, f0 = null, ratios = null, hasTuned = false, tunedParams = null, hasAccomp = false) }
        viewModelScope.launch {
            val ok = withContext(Dispatchers.Default) {
                runCatching {
                    prepare()
                    engine.analyze { p -> progress("音程を解析中", p * 100) }
                }
            }
            ok.onSuccess { f0 ->
                _state.update { it.copy(busy = null, sourceName = engine.sourceName, f0 = f0, hasAccomp = engine.accompWav.exists()) }
                updatePreview()
                rebuildPlayer()
            }.onFailure { e ->
                _state.update { it.copy(busy = null, message = "読み込みに失敗しました: ${e.message}") }
            }
        }
    }

    fun setParams(p: TuneParams) {
        _state.update { it.copy(params = p) }
        updatePreview()
    }

    private fun updatePreview() {
        val s = _state.value
        val f0 = s.f0 ?: return
        _state.update { it.copy(ratios = PitchCorrector.ratios(f0, s.params)) }
    }

    // ---- 録音・リアルタイム音程チェック ----

    private var recorder: LiveRecorder? = null
    private val recFile get() = File(getApplication<Application>().cacheDir, "recording.wav")

    /** いまの（または直前の）音程チェックの記録 */
    var liveHistory = PitchHistory()
        private set

    fun startLive(record: Boolean) {
        if (recorder != null) return
        pause()
        val history = PitchHistory()
        liveHistory = history
        var last = 0f
        var version = 0
        val r = LiveRecorder(if (record) recFile else null) { hz, _ ->
            history.add(hz)
            last = hz
            if (history.count % 3 == 0) {
                version++
                _state.update { it.copy(live = LiveUi(record, true, history.count * 10L, last, version)) }
            }
        }
        runCatching { r.start() }.onSuccess {
            recorder = r
            _state.update { it.copy(live = LiveUi(record, true, 0, 0f, 0)) }
        }.onFailure { e -> showMessage(e.message ?: "マイクを開けませんでした") }
    }

    fun closeLive() = _state.update { it.copy(live = null) }

    fun setGraphWindow(sec: Int) = _state.update { it.copy(graphWindowSec = sec) }
    fun setGraphSpan(span: Int) = _state.update { it.copy(graphSpan = span) }

    fun stopLive() {
        val r = recorder ?: return
        recorder = null
        val wasRecording = _state.value.live?.recording == true
        val frames = r.stop()
        // 音程チェックだけのときは、止めた後もグラフを見返せるように残す
        _state.update {
            it.copy(live = if (wasRecording) null else it.live?.let { l -> LiveUi(false, false, l.elapsedMs, 0f, l.version + 1) })
        }
        if (wasRecording) {
            if (frames < SAMPLE_RATE / 2) { showMessage("録音が短すぎます"); return }
            val name = "録音 " + java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.JAPAN).format(java.util.Date())
            runCatching { engine.keepRecording(recFile, name) }
            _state.update { it.copy(lastRecordingAvailable = true) }
            // 録音したそのままの音声を「ミュージック/Unmix」に自動保存
            val ctx = getApplication<Application>()
            val fileName = app.unmix.audio.MediaSaver.safeName(name) + ".wav"
            viewModelScope.launch {
                val saved = withContext(Dispatchers.IO) { app.unmix.audio.MediaSaver.saveAudio(ctx, engine.lastRecording, fileName) }
                if (saved != null) showMessage("録音を保存しました（$saved）")
            }
            loadSource { engine.useWav(recFile, name) }
        }
    }

    fun showMessage(msg: String) = _state.update { it.copy(message = msg) }

    fun setReverb(r: ReverbParams) = _state.update { it.copy(reverb = r) }

    fun render() {
        val s = _state.value
        val f0 = s.f0 ?: return
        releasePlayer()
        _state.update { it.copy(busy = "補正中", progress = 0) }
        viewModelScope.launch {
            val r = withContext(Dispatchers.Default) {
                runCatching { engine.render(f0, s.params, s.reverb) { p -> progress("補正中", p * 100) } }
            }
            _state.update {
                it.copy(
                    busy = null, hasTuned = r.isSuccess, tunedParams = if (r.isSuccess) s.params else null,
                    tunedReverb = if (r.isSuccess) s.reverb else null,
                    listenTuned = true, message = r.exceptionOrNull()?.let { e -> "補正に失敗しました: ${e.message}" },
                )
            }
            rebuildPlayer()
        }
    }

    private fun progress(label: String, p: Float) {
        _state.update { it.copy(busy = label, progress = p.toInt().coerceIn(0, 100)) }
    }

    // ---- 再生（補正前 / 補正後を切り替え） ----

    private var tunedIdx = -1
    private var accompIdx = -1

    private fun rebuildPlayer() {
        releasePlayer()
        if (!engine.sourceWav.exists()) return
        val files = mutableListOf(engine.sourceWav)
        tunedIdx = if (_state.value.hasTuned && engine.tunedWav.exists()) { files += engine.tunedWav; files.size - 1 } else -1
        accompIdx = if (engine.accompWav.exists()) { files += engine.accompWav; files.size - 1 } else -1
        val p = runCatching { StemPlayer(files) }.getOrNull() ?: return
        p.onEnded = { _state.update { s -> s.copy(isPlaying = false, positionMs = 0) } }
        player = p
        applyAb()
        _state.update { it.copy(durationMs = p.totalFrames * 1000 / SAMPLE_RATE, positionMs = 0, isPlaying = false) }
    }

    private fun applyAb() {
        val p = player ?: return
        val s = _state.value
        val tuned = s.listenTuned && tunedIdx >= 0
        val g = Math.pow(10.0, s.vocalGainDb / 20.0).toFloat()
        val accompOn = accompIdx >= 0 && s.withAccomp
        p.setMuted(0, tuned)
        p.setGain(0, if (accompOn) g else 1f)
        if (tunedIdx >= 0) { p.setMuted(tunedIdx, !tuned); p.setGain(tunedIdx, if (accompOn) g else 1f) }
        if (accompIdx >= 0) p.setMuted(accompIdx, !s.withAccomp)
    }

    fun setWithAccomp(on: Boolean) {
        _state.update { it.copy(withAccomp = on) }
        applyAb()
    }

    fun setVocalGain(db: Float) {
        _state.update { it.copy(vocalGainDb = db) }
        applyAb()
    }

    fun saveMix(uri: Uri) = viewModelScope.launch {
        _state.update { it.copy(busy = "ミックスを書き出し中", progress = 0) }
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                val tmp = File(getApplication<Application>().cacheDir, "mix.wav")
                engine.renderMix(tmp, Math.pow(10.0, _state.value.vocalGainDb / 20.0).toFloat())
                getApplication<Application>().contentResolver.openOutputStream(uri)!!.use { out ->
                    tmp.inputStream().use { it.copyTo(out) }
                }
                tmp.delete()
            }.isSuccess
        }
        _state.update { it.copy(busy = null, message = if (ok) "ミックスを保存しました" else "保存に失敗しました") }
    }

    fun suggestedMixName(): String =
        (_state.value.sourceName?.substringBeforeLast('.')?.substringBefore('（') ?: "song") + "_mix.wav"

    fun setListenTuned(tuned: Boolean) {
        _state.update { it.copy(listenTuned = tuned) }
        applyAb()
    }

    fun togglePlay() {
        val p = player ?: return
        if (p.isPlaying) {
            p.pause(); ticker?.cancel()
        } else {
            p.play()
            ticker = viewModelScope.launch {
                while (isActive && p.isPlaying) { updatePos(); delay(50) }
                updatePos()
            }
        }
        updatePos()
    }

    fun pause() {
        player?.takeIf { it.isPlaying }?.let { togglePlay() }
    }

    fun seekTo(ms: Long) {
        player?.seekTo(ms * SAMPLE_RATE / 1000)
        updatePos()
    }

    private fun updatePos() {
        val p = player ?: return
        _state.update { it.copy(isPlaying = p.isPlaying, positionMs = p.positionFrames * 1000 / SAMPLE_RATE, outputInfo = p.outputInfo ?: it.outputInfo) }
    }

    fun saveTo(uri: Uri) = viewModelScope.launch {
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                getApplication<Application>().contentResolver.openOutputStream(uri)!!.use { out ->
                    engine.tunedWav.inputStream().use { it.copyTo(out) }
                }
            }.isSuccess
        }
        _state.update { it.copy(message = if (ok) "保存しました" else "保存に失敗しました") }
    }

    /** 録音したそのままの音声を保存 */
    fun saveOriginal(uri: Uri) = viewModelScope.launch {
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                getApplication<Application>().contentResolver.openOutputStream(uri)!!.use { out ->
                    engine.lastRecording.inputStream().use { it.copyTo(out) }
                }
            }.isSuccess
        }
        _state.update { it.copy(message = if (ok) "録音を保存しました" else "保存に失敗しました") }
    }

    fun suggestedOriginalName(): String =
        app.unmix.audio.MediaSaver.safeName(engine.lastRecordingName ?: "録音") + ".wav"

    fun suggestedName(): String =
        (_state.value.sourceName?.substringBeforeLast('.')?.substringBefore('（') ?: "voice") + "_tuned.wav"

    fun clearMessage() = _state.update { it.copy(message = null) }

    private fun releasePlayer() {
        ticker?.cancel()
        player?.release()
        player = null
        _state.update { it.copy(isPlaying = false) }
    }

    override fun onCleared() {
        recorder?.stop()
        releasePlayer()
    }
}
