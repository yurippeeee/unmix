package app.unmix.audio

/**
 * 「スピーカーに送った量（トラック上のフレーム）」と「ファイル上の位置」の対応表。
 * 実際に鳴っているトラック上の位置がわかれば、いま耳に届いているファイル上の位置がわかる。
 * シークで飛んでも、その時点からの対応を記録するので正しく引ける。
 */
class PlaybackClock(private val capacity: Int = 128) {
    private val track = LongArray(capacity)
    private val file = LongArray(capacity)
    private var n = 0

    @Synchronized
    fun reset() { n = 0 }

    /** トラック上 trackFrame から、ファイル上 filePos のデータを書いた */
    @Synchronized
    fun mark(trackFrame: Long, filePos: Long) {
        if (n > 0) {
            // 続きなら記録不要
            val expected = file[n - 1] + (trackFrame - track[n - 1])
            if (expected == filePos) return
        }
        if (n == capacity) {
            System.arraycopy(track, 1, track, 0, capacity - 1)
            System.arraycopy(file, 1, file, 0, capacity - 1)
            n--
        }
        track[n] = trackFrame; file[n] = filePos; n++
    }

    /** トラック上 playedFrame の時点で鳴っているファイル上の位置（記録が無ければ null） */
    @Synchronized
    fun fileAt(playedFrame: Long): Long? {
        if (n == 0) return null
        var i = n - 1
        while (i > 0 && track[i] > playedFrame) i--
        return file[i] + maxOf(0L, playedFrame - track[i])
    }
}
