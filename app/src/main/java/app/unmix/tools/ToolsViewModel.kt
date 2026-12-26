package app.unmix.tools

import android.annotation.SuppressLint
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.unmix.audio.AudioDecoder
import app.unmix.audio.AudioSource
import app.unmix.audio.PtsTimeline
import app.unmix.split.UriPlayer
import app.unmix.tune.PitchDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class ToolMode(val label: String) { TUNER("チューナー"), SPECTRUM("スペクトル"), BPM("BPM"), METRONOME("メトロノーム"), PIANO("ピアノ"), FRET("指板") }

data class ToolsUiState(
    val mode: ToolMode = ToolMode.TUNER,
    val micOn: Boolean = false,
    // チューナー
    val tunerHz: Float = 0f,
    val a4: Float = 440f,
    // スペクトル（マイク）
    val specFromFile: Boolean = false,
    val spectrum: FloatArray? = null,
    val peakHz: Float = 0f,
    val liveVersion: Int = 0,
    // スペクトル（ファイル）
    val fileName: String? = null,
    val fileProgress: Int = -1,       // -1: 未読み込み, 0〜99: 解析中, 100: 完了
    val fileVersion: Int = 0,
    val fileTotalFrames: Long = 0,
    val positionFrames: Long = 0,
    val isPlaying: Boolean = false,
    // BPM
    val bpm: Float? = null,
    val taps: Int = 0,
    val message: String? = null,
    // メトロノーム
    val metro: MetronomeSettings = MetronomeSettings(),
    val metroOn: Boolean = false,
    val metroBeat: Int = -1,
    val metroSub: Int = 0,
    // ピアノ・指板
    val keyRoot: Int = 0,
    val scale: MusicScale = MusicScale.MAJOR,
    val labelMode: LabelMode = LabelMode.NOTE,
    val lastPressed: Int = -1,       // 最後にタップした音（MIDI）
    val tuning: List<Int> = GuitarTuning.STANDARD.midis.toList(),   // 1弦→6弦
    val outputInfo: String? = null,   // 出力先と遅れ（ピアノ・指板）
)

class ToolsViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx get() = getApplication<Application>()
    private val _state = MutableStateFlow(ToolsUiState())
    val state: StateFlow<ToolsUiState> = _state

    val analyzer = SpectrumAnalyzer()

    // ---- マイク ----
    @Volatile private var running = false
    private var micThread: Thread? = null

    /** リアルタイムのスペクトログラム（右から左へ流れる）。列 liveCol が次に書く位置 */
    val liveBitmap: Bitmap = Bitmap.createBitmap(LIVE_COLS, analyzer.bins, Bitmap.Config.ARGB_8888)
    @Volatile var liveCol = 0
        private set

    fun setMode(m: ToolMode) {
        if (m != _state.value.mode) { stopMic(); stopMetronome(); stopSynth() }
        pausePlayer()
        _state.update { it.copy(mode = m) }
        warmUp()
    }

    /** ピアノ・指板を開いたら、すぐ鳴らせるよう音の出口を先に開けておく（Bluetooth の立ち上がり待ちを防ぐ） */
    fun warmUp() {
        if (_state.value.mode == ToolMode.PIANO || _state.value.mode == ToolMode.FRET) startSynth()
    }

    fun setSpecFromFile(file: Boolean) {
        stopMic(); pausePlayer()
        _state.update { it.copy(specFromFile = file) }
    }

    @SuppressLint("MissingPermission")
    fun startMic() {
        if (running) return
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = runCatching {
            AudioRecord(MediaRecorder.AudioSource.UNPROCESSED.takeIf { isUnprocessedSupported() } ?: MediaRecorder.AudioSource.MIC,
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 8192) * 2)
        }.getOrNull()
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            _state.update { it.copy(message = "マイクを開けませんでした") }
            return
        }
        running = true
        _state.update { it.copy(micOn = true, tunerHz = 0f) }
        rec.startRecording()
        micThread = Thread({
            val buf = ShortArray(1024)
            val ring = FloatArray(analyzer.n)
            var w = 0
            var sinceFft = 0
            val live = PitchDetector.Live(gate = 0.005f)
            val spec = FloatArray(analyzer.bins)
            val col = IntArray(analyzer.bins)
            var lastUi = 0L
            try {
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val mode = _state.value.mode
                    for (i in 0 until n) {
                        val x = buf[i] / 32768f
                        ring[w] = x; w = (w + 1) % ring.size
                        if (mode == ToolMode.TUNER) live.push(x) { hz, _ -> _state.update { s -> s.copy(tunerHz = hz) } }
                    }
                    if (mode == ToolMode.SPECTRUM) {
                        sinceFft += n
                        if (sinceFft >= 1024) {
                            sinceFft = 0
                            val lin = FloatArray(ring.size) { ring[(w + it) % ring.size] }
                            analyzer.analyze(lin, 0, spec)
                            val peak = analyzer.peakHz(lin, 0)
                            // スペクトログラムに1列追加（下が低音）
                            for (b in 0 until analyzer.bins) col[analyzer.bins - 1 - b] = spectrogramColor(spec[b])
                            liveBitmap.setPixels(col, 0, 1, liveCol, 0, 1, analyzer.bins)
                            liveCol = (liveCol + 1) % LIVE_COLS
                            val now = System.currentTimeMillis()
                            if (now - lastUi > 33) {
                                lastUi = now
                                _state.update { s -> s.copy(spectrum = spec.copyOf(), peakHz = peak, liveVersion = s.liveVersion + 1) }
                            }
                        }
                    }
                }
            } finally {
                rec.stop(); rec.release()
            }
        }, "ToolsMic").also { it.start() }
    }

    private fun isUnprocessedSupported(): Boolean {
        val am = ctx.getSystemService(android.media.AudioManager::class.java)
        return am.getProperty(android.media.AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
    }

    fun stopMic() {
        running = false
        micThread?.join()
        micThread = null
        _state.update { it.copy(micOn = false, tunerHz = 0f) }
    }

    fun setA4(hz: Float) = _state.update { it.copy(a4 = hz.coerceIn(415f, 466f)) }

    // ---- ファイルのスペクトログラム ----
    var fileBitmap: Bitmap? = null
        private set
    var fileSpectra: FloatArray = FloatArray(0)   // [列][ビン]
        private set
    var fileCols = 0
        private set
    private var player: UriPlayer? = null
    /** 再生シークと解析位置を揃えるタイムライン */
    @Volatile private var fileTimeline: PtsTimeline? = null
    private var fileJob: Job? = null
    private var ticker: Job? = null

    fun pickFile(uri: Uri) {
        runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "音声"
        fileJob?.cancel()
        player?.release(); player = null
        val durMs = runCatching {
            MediaMetadataRetriever().run {
                setDataSource(ctx, uri)
                val d = extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
                release(); d
            }
        }.getOrDefault(0L)
        if (durMs <= 0) { _state.update { it.copy(message = "長さがわからないファイルです") }; return }
        val tl = PtsTimeline()
        fileTimeline = tl
        val src = runCatching { AudioSource.open(ctx, uri) }.getOrNull()
        player = src?.let { s ->
            runCatching { UriPlayer(ctx, uri, s) { fileTimeline } }.getOrNull()?.also { p ->
                p.onEnded = { _state.update { st -> st.copy(isPlaying = false) } }
            }
        }
        val estDurMs = src?.totalFrames44?.takeIf { it > 0 }?.let { it * 1000 / RATE } ?: durMs
        // 1列あたりの時間: 短い曲は細かく（最大 50列/秒）、長い曲は全体を 1200列に
        val cols = minOf(1200, maxOf(50, (estDurMs / 20).toInt()))
        val bmp = Bitmap.createBitmap(cols, analyzer.bins, Bitmap.Config.ARGB_8888).apply { eraseColor(spectrogramColor(-120f)) }
        val spectra = FloatArray(cols * analyzer.bins) { -120f }
        fileBitmap = bmp; fileSpectra = spectra; fileCols = cols
        val total44 = src?.totalFrames44?.takeIf { it > 0 } ?: (durMs * RATE / 1000)
        _state.update {
            it.copy(fileName = name, fileProgress = 0, fileTotalFrames = total44, positionFrames = 0, isPlaying = false,
                fileVersion = it.fileVersion + 1)
        }
        fileJob = viewModelScope.launch(Dispatchers.Default) {
            val analyzer = SpectrumAnalyzer() // マイク側と同時に動いても干渉しないよう別インスタンス
            val n = analyzer.n
            val ring = FloatArray(n)
            val lin = FloatArray(n)
            val spec = FloatArray(analyzer.bins)
            val acc = FloatArray(analyzer.bins) { -120f }
            val colPix = IntArray(analyzer.bins)
            var w = 0
            var srcPos = 0L
            var curCol = -1
            var lastUi = 0L
            var rate = 0
            var samplesPerCol = 0.0
            var hopFft = 0L
            var nextFft = 0L
            fun flushCol(c: Int) {
                if (c < 0 || c >= cols) return
                for (b in 0 until analyzer.bins) {
                    spectra[c * analyzer.bins + b] = acc[b]
                    colPix[analyzer.bins - 1 - b] = spectrogramColor(acc[b])
                    acc[b] = -120f
                }
                bmp.setPixels(colPix, 0, 1, c, 0, 1, analyzer.bins)
            }
            val r = runCatching {
                AudioDecoder.decodePcm(ctx, uri, { !isActive }, { p ->
                    val now = System.currentTimeMillis()
                    if (now - lastUi > 300) {
                        lastUi = now
                        _state.update { it.copy(fileProgress = (p * 100).toInt().coerceAtMost(99), fileVersion = it.fileVersion + 1) }
                    }
                }, timeline = tl, source = src) { pcm, frames, ch, sr ->
                    if (rate != sr) {
                        rate = sr
                        samplesPerCol = estDurMs / 1000.0 * sr / cols
                        // 1列あたり最大8回 FFT（長い曲は間引いて速く）
                        hopFft = maxOf(n / 2L, (samplesPerCol / 8).toLong())
                    }
                    for (i in 0 until frames) {
                        var v = 0f
                        for (c in 0 until minOf(ch, 2)) v += pcm[i * ch + c]
                        ring[w] = v / (32768f * minOf(ch, 2)); w = (w + 1) % n
                        srcPos++
                        if (srcPos >= nextFft && srcPos >= n) {
                            nextFft = srcPos + hopFft
                            val c = ((srcPos - n / 2) / samplesPerCol).toInt()
                            if (c != curCol) { flushCol(curCol); curCol = c }
                            for (k in 0 until n) lin[k] = ring[(w + k) % n]
                            analyzer.analyze(lin, 0, spec)
                            for (b in 0 until analyzer.bins) if (spec[b] > acc[b]) acc[b] = spec[b]
                        }
                    }
                }
            }
            flushCol(curCol)
            _state.update {
                it.copy(fileProgress = if (r.isSuccess) 100 else -1, fileVersion = it.fileVersion + 1,
                    message = r.exceptionOrNull()?.let { e -> if (e is InterruptedException) null else "解析できませんでした: ${e.message}" })
            }
        }
    }

    fun togglePlay() {
        val p = player ?: return
        if (p.isPlaying) { pausePlayer(); return }
        p.play()
        _state.update { it.copy(isPlaying = true) }
        ticker?.cancel()
        ticker = viewModelScope.launch {
            while (isActive && p.isPlaying) {
                _state.update { it.copy(positionFrames = p.positionFrames) }
                delay(50)
            }
            _state.update { it.copy(isPlaying = false, positionFrames = p.positionFrames) }
        }
    }

    fun pausePlayer() {
        player?.pause()
        ticker?.cancel()
        _state.update { it.copy(isPlaying = false) }
    }

    fun seekFile(frames: Long) {
        player?.seekTo(frames)
        _state.update { it.copy(positionFrames = frames.coerceIn(0, it.fileTotalFrames)) }
    }

    /** 再生位置の列のスペクトル */
    fun fileSpectrumAt(frames: Long): FloatArray? {
        val total = _state.value.fileTotalFrames
        if (fileCols == 0 || total <= 0) return null
        val c = (frames * fileCols / total).toInt().coerceIn(0, fileCols - 1)
        return fileSpectra.copyOfRange(c * analyzer.bins, (c + 1) * analyzer.bins)
    }

    // ---- BPM ----
    private val tapper = TapTempo()

    fun tap() {
        val bpm = tapper.tap(System.currentTimeMillis())
        _state.update { it.copy(bpm = bpm ?: if (tapper.count <= 1) null else it.bpm, taps = tapper.count) }
    }

    fun resetTaps() {
        tapper.reset()
        _state.update { it.copy(bpm = null, taps = 0) }
    }

    // ---- メトロノーム ----
    private val metro = MetronomeEngine(RATE)
    @Volatile private var metroRunning = false
    private var metroThread: Thread? = null
    private var metroUi: Job? = null

    fun setMetro(m: MetronomeSettings) {
        val fixed = m.copy(bpm = m.bpm.coerceIn(30f, 300f), beatsPerBar = m.beatsPerBar.coerceIn(1, 12))
        metro.settings = fixed
        _state.update { it.copy(metro = fixed) }
    }

    fun useTappedBpm() {
        _state.value.bpm?.let { setMetro(_state.value.metro.copy(bpm = Math.round(it).toFloat())) }
    }

    fun toggleMetronome() = if (metroRunning) stopMetronome() else startMetronome()

    private fun startMetronome() {
        if (metroRunning) return
        metro.settings = _state.value.metro
        metro.reset()
        val minBuf = android.media.AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val track = android.media.AudioTrack.Builder()
            .setAudioAttributes(
                android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            )
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(android.media.AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minBuf, 2048 * 4))
            .setPerformanceMode(android.media.AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        metroRunning = true
        track.play()
        metroThread = Thread({
            val buf = FloatArray(512)
            try {
                while (metroRunning) {
                    metro.render(buf, buf.size)
                    track.write(buf, 0, buf.size, android.media.AudioTrack.WRITE_BLOCKING)
                }
            } finally {
                track.pause(); track.flush(); track.release()
            }
        }, "Metronome").also { it.start() }
        // 実際に鳴っている位置に合わせて、今の拍を表示する
        metroUi = viewModelScope.launch {
            while (isActive && metroRunning) {
                val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
                val c = metro.clickAt(head)
                _state.update { it.copy(metroBeat = c?.beat ?: -1, metroSub = c?.sub ?: 0) }
                delay(16)
            }
        }
        _state.update { it.copy(metroOn = true) }
    }

    fun stopMetronome() {
        metroRunning = false
        metroThread?.join(); metroThread = null
        metroUi?.cancel()
        _state.update { it.copy(metroOn = false, metroBeat = -1) }
    }

    // ---- ピアノ・指板 ----
    private val synth = NoteSynth(RATE)
    @Volatile private var synthRunning = false
    private var synthThread: Thread? = null

    fun setKey(root: Int) = _state.update { it.copy(keyRoot = Math.floorMod(root, 12)) }
    fun setScale(sc: MusicScale) = _state.update { it.copy(scale = sc) }
    fun setLabelMode(m: LabelMode) = _state.update { it.copy(labelMode = m) }

    fun setTuning(t: GuitarTuning) = _state.update { it.copy(tuning = t.midis.toList()) }

    /** string 弦（0 = 1弦）を semis 半音上げ下げ */
    fun shiftString(string: Int, semis: Int) = _state.update {
        val t = it.tuning.toMutableList()
        t[string] = (t[string] + semis).coerceIn(28, 76)
        it.copy(tuning = t)
    }

    fun playNote(midi: Int, kind: NoteSynth.Kind) {
        startSynth()
        synth.trigger(midi, kind)
        _state.update { it.copy(lastPressed = midi) }
    }

    private fun startSynth() {
        if (synthRunning) return
        val minBuf = android.media.AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        // ゲーム用の出口（音楽用より、ためてから鳴らす量が少ない）
        val track = android.media.AudioTrack.Builder()
            .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_GAME)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(android.media.AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minBuf, 512 * 4))
            .setPerformanceMode(android.media.AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        synthRunning = true
        track.play()
        synthThread = Thread({
            val buf = FloatArray(128)
            val ts = android.media.AudioTimestamp()
            var written = 0L
            var lastInfo = 0L
            try {
                while (synthRunning) {
                    synth.render(buf, buf.size)
                    val w = track.write(buf, 0, buf.size, android.media.AudioTrack.WRITE_BLOCKING)
                    if (w > 0) written += w
                    val now = System.currentTimeMillis()
                    if (now - lastInfo > 500) {
                        lastInfo = now
                        val info = app.unmix.audio.OutputInfo.describe(track, written, ts, RATE)
                        _state.update { it.copy(outputInfo = info) }
                    }
                }
            } finally {
                track.pause(); track.flush(); track.release()
            }
        }, "NoteSynth").also { it.start() }
    }

    fun stopSynth() {
        synthRunning = false
        synthThread?.join(); synthThread = null
    }

    fun showMessage(m: String) = _state.update { it.copy(message = m) }
    fun clearMessage() = _state.update { it.copy(message = null) }

    /** タブを離れたとき */
    fun onLeave() {
        stopMic(); pausePlayer(); stopMetronome(); stopSynth()
    }

    override fun onCleared() {
        stopMic()
        stopMetronome()
        stopSynth()
        fileJob?.cancel()
        player?.release()
    }

    companion object {
        const val RATE = 44100
        const val LIVE_COLS = 300   // 約7秒分
    }
}
