package app.unmix.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackClockTest {
    @Test
    fun mapsHeardPositionThroughSeeks() {
        val c = PlaybackClock()
        assertNull(c.fileAt(0))
        // 再生開始: トラック 1000 から、ファイル 44100（1秒目）を書き始めた
        c.mark(1000, 44100)
        for (k in 1..10) c.mark(1000L + k * 1024, 44100L + k * 1024)   // 続きは記録が増えない
        // 送ったのは 1万フレーム先までだが、実際に鳴っているのはトラック 3000 → ファイル 46100
        assertEquals(46100L, c.fileAt(3000))
        // トラック 12264 の時点で、ファイル 441000（10秒目）へシーク
        c.mark(12264, 441000)
        assertEquals(44100L + 11000, c.fileAt(12000))        // シーク前のデータがまだ鳴っている
        assertEquals(441000L + 500, c.fileAt(12764))         // シーク後
    }
}
