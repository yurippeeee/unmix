package app.unmix.tune

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PitchGraphRangeTest {
    /** mid2C〜hiC（60〜72）あたりを歌っていて、たまに1オクターブ上の誤検出が混ざる */
    private val singing = List(500) { 60f + (it % 13) } + List(10) { 84f }

    @Test
    fun autoCoversSingingButIgnoresStrayOutliers() {
        val (lo, hi) = PitchGraphRange.compute(singing, 0)
        println("auto: $lo..$hi")
        assertTrue("at least 1 octave + margin", hi - lo >= 14f)
        assertTrue("not too wide", hi - lo <= 30f)
        assertTrue("covers the sung range", lo <= 60f && hi >= 72f)
    }

    @Test
    fun fixedSpanFollowsCurrentNote() {
        // 1オクターブ固定で、今は範囲の中心から離れた高い音（74）を歌っている
        val (lo, hi) = PitchGraphRange.compute(singing, 12, focus = 74f)
        println("fixed 12 focus 74: $lo..$hi")
        assertEquals(12f, hi - lo, 0.001f)
        assertTrue("current note visible", 74f in lo..hi)
        val (lo2, hi2) = PitchGraphRange.compute(singing, 12, focus = 55f)
        assertTrue("low current note visible", 55f in lo2..hi2)
    }

    @Test
    fun emptyAndNarrow() {
        val (lo, hi) = PitchGraphRange.compute(emptyList(), 0)
        assertTrue(hi - lo >= 14f)
        val (l2, h2) = PitchGraphRange.compute(List(100) { 65f }, 0, focus = 65f)
        assertTrue(h2 - l2 >= 14f && 65f in l2..h2)
    }

    /** 一瞬だけ1オクターブ飛ぶ誤検出は列のまとめで消える */
    @Test
    fun columnsRemoveMomentarySpikes() {
        val a4 = 440f
        val hz = FloatArray(300) { if (it in 150..151) a4 * 2 else a4 }   // 20ms だけ1オクターブ上
        val cols = PitchGraphRange.columns({ hz[it] }, 0, 300, 100)
        assertTrue(cols.all { kotlin.math.abs(it - 69f) < 0.01f })
    }

    /** スクショの不具合の再現: 15秒表示・1.5オクターブで、縦がちょうど18半音になること */
    @Test
    fun layoutUsesVerticalSpanNotTimeSpan() {
        val hz = FloatArray(3000) { if (it % 200 < 150) 440f else 0f }
        for ((vSpan, expect) in listOf(12 to 12f, 18 to 18f, 24 to 24f)) {
            val l = PitchGraphLayout.compute({ i -> if (i in hz.indices) hz[i] else 0f }, null, 1500, 3000, 380, vSpan, null)
            println("vSpan $vSpan -> ${l.lo}..${l.hi}")
            assertEquals(expect, l.hi - l.lo, 0.001f)
            assertTrue(69f in l.lo..l.hi)
        }
        val auto = PitchGraphLayout.compute({ i -> if (i in hz.indices) hz[i] else 0f }, null, 0, 6000, 380, 0, 2000)
        assertTrue(auto.hi - auto.lo in 14f..30f)
    }

    /** 自動のとき、少しだけ歌った高い音（全体の5%程度）も切れない */
    @Test
    fun autoKeepsShortHighNotes() {
        val notes = List(950) { 60f + (it % 8) } + List(50) { 75f }
        val (lo, hi) = PitchGraphRange.compute(notes, 0)
        println("auto with high notes: $lo..$hi")
        assertTrue(lo <= 60f && hi >= 75f)
    }

    /** チェック中に表示幅がずれていっても、縦の範囲はほとんど変わらない（ガクガクしない） */
    @Test
    fun rangeStaysStableWhileWindowSlides() {
        val rnd = java.util.Random(5)
        val hz = FloatArray(6000)
        var i = 0
        while (i < hz.size) {
            val m = 60f + rnd.nextInt(10)
            repeat(40 + rnd.nextInt(60)) { if (i < hz.size) hz[i++] = PitchCorrector.midiToHz(m + 0.3f * kotlin.math.sin(i * 0.35f)) }
            repeat(15) { if (i < hz.size) hz[i++] = 0f }
        }
        for (span in listOf(0, 18)) {
            var prev: Pair<Float, Float>? = null
            var changes = 0
            var changesUnstable = 0
            var prevRaw: Pair<Float, Float>? = null
            for (end in 1500..6000 step 3) {   // 30ms ごとに描き直す想定
                val l = PitchGraphLayout.compute({ k -> hz.getOrElse(k) { 0f } }, null, end - 1500, end, 380, span, null, prev)
                if (prev != null && (l.lo != prev.first || l.hi != prev.second)) changes++
                prev = l.lo to l.hi
                val raw = PitchGraphLayout.compute({ k -> hz.getOrElse(k) { 0f } }, null, end - 1500, end, 380, span, null, null)
                if (prevRaw != null && (raw.lo != prevRaw.first || raw.hi != prevRaw.second)) changesUnstable++
                prevRaw = raw.lo to raw.hi
            }
            println("span $span: range changes $changes (without stabilizing $changesUnstable) over 1500 redraws")
            assertTrue("span $span changes $changes", changes <= 5)
        }
    }
}
