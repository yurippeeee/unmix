package app.unmix.split

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.unmix.audio.AudioDecoder
import app.unmix.audio.AudioSource
import app.unmix.audio.PtsTimeline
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
    val markers: List<Long> = emptyList(),   // 区切り位置（44.1kHz 換算フレーム、昇順）
    val overview: FloatArray = FloatArray(0),
    val zoom: FloatArray = FloatArray(0),    // 再生位置の前後3秒
    val waveProgress: Int = 100,             // 波形の作成状況（裏で作る）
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
        zoom: FloatArray = this.zoom, waveProgress: Int = this.waveProgress, snapToQuiet: Boolean = this.snapToQuiet,
        fade: Boolean = this.fade, baseName: String = this.baseName, playingSegment: Int = this.playingSegment,
        busy: String? = this.busy, progress: Int = this.progress, message: String? = this.message,
    ) = SplitUiState(name, totalFrames, positionFrames, isPlaying, markers, overview, zoom, waveProgress, snapToQuiet,
        fade, baseName, playingSegment, busy, progress, message)

    val segments get() = SplitCore.segments(markers, totalFrames)
}

class SplitViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx get() = getApplication<Application>()
    private val dir = File(app.filesDir, "split").apply { mkdirs() }
    private val uriFile = File(dir, "uri.txt")
    private val nameFile = File(dir, "name.txt")
    private val markersFile = File(dir, "markers.txt")
    private val envFile = File(dir, "envelope.bin")

    private val _state = MutableStateFlow(SplitUiState())
    val state: StateFlow<SplitUiState> = _state

    private var uri: Uri? = null
    private var source: AudioSource? = null
    private var player: UriPlayer? = null
    private var envelope = Envelope()
    @Volatile private var timeline = PtsTimeline()
    private var openJob: Job? = null
    private var waveJob: Job? = null
    private var ticker: Job? = null
    private var stopAt = Long.MAX_VALUE

    init {
        // 以前の版が作った変換ファイル（長い曲だと数GB）を消す
        File(dir, "source.wav").delete(); File(dir, "source.tmp").delete()
        // 前回のファイルを開き直す
        val saved = uriFile.takeIf { it.exists() }?.readText()?.let(Uri::parse)
        if (saved != null) open(saved, nameFile.takeIf { it.exists() }?.readText() ?: "音声", restore = true)
    }

    fun pick(u: Uri) {
        runCatching { ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val name = ctx.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "音声"
        uriFile.writeText(u.toString())
        nameFile.writeText(name)
        markersFile.delete()
        envFile.delete()
        open(u, name, restore = false)
    }

    private fun open(u: Uri, name: String, restore: Boolean) {
        release()
        _state.update {
            it.copy(
                name = name, totalFrames = 0, positionFrames = 0, isPlaying = false,
                playingSegment = -1, overview = FloatArray(0), zoom = FloatArray(0),
                busy = if (restore) null else "読み込み中", progress = 0,
            )
        }
        openJob = viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val src = AudioSource.open(ctx, u)
                    val cached = if (envFile.exists()) Envelope.loadCache(envFile) else null
                    val tl = cached?.timeline ?: PtsTimeline()
                    if (cached != null && cached.totalFrames44 > 0) {
                        src.totalSamples = src.fromFrames44(cached.totalFrames44)
                    }
                    val p = UriPlayer(ctx, u, src) { timeline }
                    Triple(src, p, cached to tl)
                }
            }
            if (!isActive) {
                loaded.getOrNull()?.second?.release()
                return@launch
            }
            val (src, p, cachePair) = loaded.getOrElse { e ->
                _state.update { s ->
                    s.copy(busy = null, message = if (restore) null else "開けませんでした: ${e.message}")
                }
                return@launch
            }
            val (cached, tl) = cachePair
            uri = u
            source = src
            timeline = tl
            p.onEnded = { _state.update { s -> s.copy(isPlaying = false, playingSegment = -1) } }
            player = p
            val markers = if (restore) {
                markersFile.takeIf { it.exists() }?.readLines()?.mapNotNull { it.toLongOrNull() }?.sorted().orEmpty()
            } else emptyList()
            val total = cached?.totalFrames44?.takeIf { it > 0 } ?: p.totalFrames
            _state.update {
                it.copy(
                    name = name, totalFrames = total, positionFrames = 0, markers = markers,
                    baseName = name.substringBeforeLast('.'), overview = FloatArray(0), zoom = FloatArray(0),
                    busy = null, progress = 0,
                )
            }
            // 波形: 保存済みならすぐ使う。無ければ裏で作る（その間も再生・区切りはできる）
            if (cached != null) {
                envelope = cached.envelope
                _state.update { it.copy(waveProgress = 100) }
                refreshWave()
            } else {
                buildWave(u, src)
            }
        }
    }

    private fun buildWave(u: Uri, src: AudioSource) {
        val env = Envelope()
        val tl = PtsTimeline()
        envelope = env
        timeline = tl
        _state.update { it.copy(waveProgress = 0) }
        waveJob = viewModelScope.launch(Dispatchers.Default) {
            var lastUi = 0L
            val r = runCatching {
                AudioDecoder.decodePcm(ctx, u, { !isActive }, { p ->
                    val now = System.currentTimeMillis()
                    if (now - lastUi > 400) {
                        lastUi = now
                        _state.update { it.copy(waveProgress = (p * 100).toInt().coerceAtMost(99)) }
                        refreshWave()
                    }
                }, timeline = tl, source = src) { pcm, frames, ch, sr -> env.push(pcm, frames, ch, sr) }
            }
            if (r.isSuccess) {
                env.finish()
                val info = r.getOrThrow()
                val exact44 = if (info.decodedSamples > 0 && info.sampleRate > 0) {
                    info.decodedSamples * SplitCore.RATE / info.sampleRate
                } else {
                    env.readyFrames
                }
                if (info.decodedSamples > 0) src.totalSamples = info.decodedSamples
                runCatching { env.save(envFile, exact44, tl) }
                // 実デコード長で確定（VBR 等でメタデータの長さが不正確なファイルでも波形と完全に一致）
                _state.update {
                    val total = if (exact44 > 0) exact44 else it.totalFrames
                    it.copy(waveProgress = 100, totalFrames = total)
                }
                refreshWave()
            }
        }
    }

    private fun refreshWave() {
        val s = _state.value
        val ov = envelope.overview(s.totalFrames, 600)
        val half = 3L * SplitCore.RATE
        val z = envelope.window(s.positionFrames - half, s.positionFrames + half, 300)
        _state.update { it.copy(overview = ov, zoom = z) }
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
                val pos = p.positionFrames
                if (pos >= stopAt) { p.pause(); break }
                updatePositionAndZoom(pos)
                delay(33)
            }
            val pos = p.positionFrames
            val half = 3L * SplitCore.RATE
            val z = envelope.window(pos - half, pos + half, 300)
            _state.update { it.copy(isPlaying = false, playingSegment = -1, positionFrames = pos, zoom = z) }
        }
    }

    fun pause() {
        player?.pause()
        ticker?.cancel()
        val pos = player?.positionFrames ?: _state.value.positionFrames
        val half = 3L * SplitCore.RATE
        val z = envelope.window(pos - half, pos + half, 300)
        _state.update { it.copy(isPlaying = false, playingSegment = -1, positionFrames = pos, zoom = z) }
    }

    fun seekTo(frame: Long) {
        val p = player ?: return
        val clamped = frame.coerceIn(0L, _state.value.totalFrames)
        p.seekTo(clamped)
        updatePositionAndZoom(clamped)
    }

    fun seekBy(seconds: Float) = seekTo(_state.value.positionFrames + (seconds * SplitCore.RATE).toLong())

    /** 区間 i だけを再生 */
    fun playSegment(i: Int) {
        val seg = _state.value.segments.getOrNull(i) ?: return
        player?.pause()
        player?.seekTo(seg.first)
        updatePositionAndZoom(seg.first)
        stopAt = seg.last + 1
        startPlayback(i)
    }

    private fun updatePositionAndZoom(pos: Long) {
        val half = 3L * SplitCore.RATE
        val z = envelope.window(pos - half, pos + half, 300)
        _state.update { it.copy(positionFrames = pos, zoom = z) }
    }

    // ---- 区切り ----

    fun addMarkerHere() {
        val s = _state.value
        var pos = player?.positionFrames ?: s.positionFrames
        if (s.snapToQuiet) pos = envelope.quietestNear(pos, SplitCore.RATE / 4L)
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

    // ---- 書き出し（元のサンプリング周波数のまま、1回のデコードで全区間を書く） ----

    fun exportTo(tree: Uri) {
        val srcUri = uri ?: return
        val src = source
        val s = _state.value
        val count = s.segments.size
        val base = s.baseName.ifBlank { "split" }.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        pause()
        _state.update { it.copy(busy = "書き出し中", progress = 0) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    val resolver = ctx.contentResolver
                    val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                    val digits = maxOf(2, count.toString().length)
                    val tmp = File(ctx.cacheDir, "segment.wav")
                    var raf: RandomAccessFile? = null
                    var frames = 0L
                    var rate = 44100
                    var channels = 2
                    var bytes = ByteArray(0)
                    var written = 0
                    val splitter = SegmentSplitter(s.markers, if (s.fade) 5 else 0, object : SegmentSplitter.Sink {
                        override fun begin(index: Int, sampleRate: Int, channels_: Int) {
                            rate = sampleRate; channels = channels_; frames = 0
                            tmp.delete()
                            raf = RandomAccessFile(tmp, "rw").also { it.write(ByteArray(44)) }
                        }
                        override fun write(index: Int, pcm: ShortArray, n: Int) {
                            val len = n * channels * 2
                            if (bytes.size < len) bytes = ByteArray(len)
                            java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, 0, n * channels)
                            raf!!.write(bytes, 0, len)
                            frames += n
                        }
                        override fun end(index: Int) {
                            raf!!.seek(0)
                            raf!!.write(SplitCore.wavHeader(frames, rate, channels))
                            raf!!.close()
                            val name = "%s_%0${digits}d.wav".format(base, index + 1)
                            val doc = DocumentsContract.createDocument(resolver, parent, "audio/wav", name)!!
                            resolver.openOutputStream(doc)!!.use { out -> tmp.inputStream().use { it.copyTo(out, 1 shl 20) } }
                            tmp.delete()
                            written++
                        }
                    })
                    AudioDecoder.decodePcm(ctx, srcUri, { false }, { p -> _state.update { st -> st.copy(progress = (p * 100).toInt()) } }, source = src) { pcm, n, ch, sr ->
                        splitter.push(pcm, n, ch, sr)
                    }
                    splitter.finish()
                    written
                }
            }
            _state.update {
                it.copy(busy = null, message = result.fold({ n -> "${n}個のファイルに書き出しました" }, { e -> "書き出しに失敗しました: ${e.message}" }))
            }
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    private fun release() {
        openJob?.cancel(); openJob = null
        waveJob?.cancel(); waveJob = null
        ticker?.cancel(); ticker = null
        player?.release(); player = null
        source = null
    }

    override fun onCleared() = release()
}
