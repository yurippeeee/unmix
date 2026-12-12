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
            _state.update { it.copy(sourceName = engine.sourceName, f0 = f0, hasTuned = engine.tunedWav.exists()) }
            updatePreview()
            rebuildPlayer()
        }
        refreshVocals()
    }

    fun refreshVocals() {
        val v = File(SeparationWorker.resultDir(getApplication()), Stem.VOCALS.fileName).exists()
        _state.update { it.copy(vocalsAvailable = v) }
    }

    fun useSeparatedVocals() {
        val ctx = getApplication<Application>()
        val dir = SeparationWorker.resultDir(ctx)
        val src = File(dir, SeparationWorker.SOURCE_NAME_FILE).takeIf { it.exists() }?.readText() ?: "曲"
        loadSource { engine.useWav(File(dir, Stem.VOCALS.fileName), "$src（分離したボーカル）") }
    }

    fun useFile(uri: Uri) {
        val ctx = getApplication<Application>()
        val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "audio"
        loadSource { engine.useUri(uri, name) { p -> progress("読み込み中", p * 100) } }
    }

    private fun loadSource(prepare: () -> Unit) {
        releasePlayer()
        _state.update { it.copy(busy = "読み込み中", progress = 0, f0 = null, ratios = null, hasTuned = false, tunedParams = null) }
        viewModelScope.launch {
            val ok = withContext(Dispatchers.Default) {
                runCatching {
                    prepare()
                    engine.analyze { p -> progress("音程を解析中", p * 100) }
                }
            }
            ok.onSuccess { f0 ->
                _state.update { it.copy(busy = null, sourceName = engine.sourceName, f0 = f0) }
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

    private fun rebuildPlayer() {
        releasePlayer()
        if (!engine.sourceWav.exists()) return
        val files = listOf(engine.sourceWav) + listOfNotNull(engine.tunedWav.takeIf { _state.value.hasTuned && it.exists() })
        val p = runCatching { StemPlayer(files) }.getOrNull() ?: return
        p.onEnded = { _state.update { s -> s.copy(isPlaying = false, positionMs = 0) } }
        player = p
        applyAb()
        _state.update { it.copy(durationMs = p.totalFrames * 1000 / SAMPLE_RATE, positionMs = 0, isPlaying = false) }
    }

    private fun applyAb() {
        val p = player ?: return
        val tunedAvailable = _state.value.hasTuned
        val tuned = _state.value.listenTuned && tunedAvailable
        p.setMuted(0, tuned)
        if (tunedAvailable) p.setMuted(1, !tuned)
    }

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
        _state.update { it.copy(isPlaying = p.isPlaying, positionMs = p.positionFrames * 1000 / SAMPLE_RATE) }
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

    fun suggestedName(): String =
        (_state.value.sourceName?.substringBeforeLast('.')?.substringBefore('（') ?: "voice") + "_tuned.wav"

    fun clearMessage() = _state.update { it.copy(message = null) }

    private fun releasePlayer() {
        ticker?.cancel()
        player?.release()
        player = null
        _state.update { it.copy(isPlaying = false) }
    }

    override fun onCleared() = releasePlayer()
}
