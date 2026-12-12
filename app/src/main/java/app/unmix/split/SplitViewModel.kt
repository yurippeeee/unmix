package app.unmix.split

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.unmix.audio.AudioDecoder
import app.unmix.audio.StemPlayer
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
import java.io.RandomAccessFile

class SplitUiState(
    val name: String? = null,
    val totalFrames: Long = 0,
    val positionFrames: Long = 0,
    val isPlaying: Boolean = false,
    val markers: List<Long> = emptyList(),   // 区切り位置（フレーム、昇順）
    val overview: FloatArray = FloatArray(0),
    val zoom: FloatArray = FloatArray(0),    // 再生位置の前後3秒
    val snapToQuiet: Boolean = false,
    val fade: Boolean = true,
    val baseName: String = "",
    val playingSegment: Int = -1,
    val busy: String? = null,
    val progress: Int = 0,
    val message: String? = null,
) {
    fun copy(
        name: String? = this.name, totalFrames: Long = this.totalFrames, positionFrames: Long = this.positionFrames,
        isPlaying: Boolean = this.isPlaying, markers: List<Long> = this.markers, overview: FloatArray = this.overview,
        zoom: FloatArray = this.zoom, snapToQuiet: Boolean = this.snapToQuiet, fade: Boolean = this.fade,
        baseName: String = this.baseName, playingSegment: Int = this.playingSegment, busy: String? = this.busy,
        progress: Int = this.progress, message: String? = this.message,
    ) = SplitUiState(name, totalFrames, positionFrames, isPlaying, markers, overview, zoom, snapToQuiet, fade,
        baseName, playingSegment, busy, progress, message)

    val segments get() = SplitCore.segments(markers, totalFrames)
}

class SplitViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx get() = getApplication<Application>()
    private val dir = File(app.filesDir, "split").apply { mkdirs() }
    private val wav = File(dir, "source.wav")
    private val nameFile = File(dir, "name.txt")
    private val markersFile = File(dir, "markers.txt")

    private val _state = MutableStateFlow(SplitUiState())
    val state: StateFlow<SplitUiState> = _state

    private var player: StemPlayer? = null
    private var raf: RandomAccessFile? = null
    private var ticker: Job? = null
    private var stopAt = Long.MAX_VALUE

    init {
        if (wav.exists()) viewModelScope.launch { open(nameFile.takeIf { it.exists() }?.readText() ?: "音声") }
    }

    fun pick(uri: Uri) {
        val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "音声"
        release()
        _state.update { SplitUiState(busy = "読み込み中", snapToQuiet = it.snapToQuiet, fade = it.fade) }
        viewModelScope.launch {
            val ok = withContext(Dispatchers.Default) {
                runCatching {
                    val tmp = File(dir, "source.tmp")
                    AudioDecoder.decodeToWav(ctx, uri, tmp) { p -> _state.update { s -> s.copy(progress = (p * 100).toInt()) } }
                    wav.delete(); tmp.renameTo(wav)
                    nameFile.writeText(name)
                    markersFile.delete()
                }
            }
            ok.onSuccess { open(name) }
                .onFailure { e -> _state.update { it.copy(busy = null, message = "読み込めませんでした: ${e.message}") } }
        }
    }

    private suspend fun open(name: String) {
        release()
        val r = RandomAccessFile(wav, "r")
        val total = (r.length() - SplitCore.HEADER) / 4
        val ov = withContext(Dispatchers.IO) { SplitCore.overview(r, total, 600) }
        raf = r
        player = StemPlayer(listOf(wav)).also { p ->
            p.onEnded = { _state.update { s -> s.copy(isPlaying = false, playingSegment = -1) } }
        }
        val saved = markersFile.takeIf { it.exists() }?.readLines()?.mapNotNull { it.toLongOrNull() }?.sorted() ?: emptyList()
        _state.update {
            it.copy(
                name = name, totalFrames = total, positionFrames = 0, overview = ov, markers = saved,
                baseName = name.substringBeforeLast('.'), busy = null,
            )
        }
        refreshZoom()
    }

    // ---- 再生 ----

    fun togglePlay() {
        val p = player ?: return
        if (p.isPlaying) pause() else { stopAt = Long.MAX_VALUE; startPlayback(-1) }
    }

    private fun startPlayback(segment: Int) {
        val p = player ?: return
        p.play()
        _state.update { it.copy(isPlaying = true, playingSegment = segment) }
        ticker?.cancel()
        ticker = viewModelScope.launch {
            while (isActive && p.isPlaying) {
                if (p.positionFrames >= stopAt) { p.pause(); break }
                tick()
                delay(50)
            }
            _state.update { it.copy(isPlaying = false, playingSegment = -1) }
            tick()
        }
    }

    fun pause() {
        player?.pause()
        ticker?.cancel()
        _state.update { it.copy(isPlaying = false, playingSegment = -1) }
        tick()
    }

    fun seekTo(frame: Long) {
        player?.seekTo(frame)
        tick()
    }

    fun seekBy(seconds: Float) = seekTo(_state.value.positionFrames + (seconds * SplitCore.RATE).toLong())

    /** 区間 i だけを再生 */
    fun playSegment(i: Int) {
        val seg = _state.value.segments.getOrNull(i) ?: return
        player?.pause()
        player?.seekTo(seg.first)
        stopAt = seg.last + 1
        startPlayback(i)
    }

    private var lastZoomAt = 0L

    private fun tick() {
        val p = player ?: return
        _state.update { it.copy(positionFrames = p.positionFrames) }
        val now = System.currentTimeMillis()
        if (now - lastZoomAt > 90) { lastZoomAt = now; refreshZoom() }
    }

    private fun refreshZoom() {
        val r = raf ?: return
        val s = _state.value
        val half = 3L * SplitCore.RATE
        val z = runCatching { SplitCore.window(r, s.totalFrames, s.positionFrames - half, s.positionFrames + half, 300) }.getOrNull() ?: return
        _state.update { it.copy(zoom = z) }
    }

    // ---- 区切り ----

    fun addMarkerHere() {
        val s = _state.value
        var pos = player?.positionFrames ?: s.positionFrames
        if (s.snapToQuiet) raf?.let { pos = SplitCore.quietestNear(it, s.totalFrames, pos, SplitCore.RATE / 4L) }
        if (pos <= 0 || pos >= s.totalFrames) return
        if (s.markers.any { kotlin.math.abs(it - pos) < SplitCore.RATE / 20 }) {
            _state.update { it.copy(message = "近くに区切りがあります") }
            return
        }
        setMarkers(s.markers + pos)
    }

    fun nudge(index: Int, seconds: Float) {
        val s = _state.value
        val m = s.markers.toMutableList()
        if (index !in m.indices) return
        m[index] = (m[index] + (seconds * SplitCore.RATE).toLong()).coerceIn(1, s.totalFrames - 1)
        setMarkers(m)
        seekTo(m[index])
    }

    fun removeMarker(index: Int) = setMarkers(_state.value.markers.filterIndexed { i, _ -> i != index })
    fun clearMarkers() = setMarkers(emptyList())

    private fun setMarkers(m: List<Long>) {
        val sorted = m.distinct().sorted()
        markersFile.writeText(sorted.joinToString("\n"))
        _state.update { it.copy(markers = sorted) }
    }

    fun setSnap(on: Boolean) = _state.update { it.copy(snapToQuiet = on) }
    fun setFade(on: Boolean) = _state.update { it.copy(fade = on) }
    fun setBaseName(n: String) = _state.update { it.copy(baseName = n) }

    // ---- 書き出し ----

    fun exportTo(tree: Uri) {
        val s = _state.value
        val r = raf ?: return
        val segs = s.segments
        val base = s.baseName.ifBlank { "split" }.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        pause()
        _state.update { it.copy(busy = "書き出し中", progress = 0) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val resolver = ctx.contentResolver
                    val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                    val digits = maxOf(2, segs.size.toString().length)
                    segs.forEachIndexed { i, seg ->
                        val name = "%s_%0${digits}d.wav".format(base, i + 1)
                        val doc = DocumentsContract.createDocument(resolver, parent, "audio/wav", name)!!
                        resolver.openOutputStream(doc)!!.buffered().use { out ->
                            SplitCore.writeSegment(r, seg.first, seg.last + 1, out, if (s.fade) 220 else 0)
                        }
                        _state.update { st -> st.copy(progress = (i + 1) * 100 / segs.size) }
                    }
                    segs.size
                }
            }
            _state.update {
                it.copy(busy = null, message = result.fold({ n -> "${n}個のファイルに書き出しました" }, { e -> "書き出しに失敗しました: ${e.message}" }))
            }
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    private fun release() {
        ticker?.cancel()
        player?.release(); player = null
        raf?.close(); raf = null
    }

    override fun onCleared() = release()
}
