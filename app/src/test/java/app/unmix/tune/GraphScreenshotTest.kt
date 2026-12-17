package app.unmix.tune

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * アプリの本物の音程グラフ部品を描画して PNG にする（Actions の artifact「screenshots」に出る）。
 * 見た目を目で確認するためのもの。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-xxhdpi")
class GraphScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** 30秒分の歌っぽい音程（Bメジャーの音を 0.3〜1秒ずつ、ビブラート・しゃくり・息継ぎ・たまに誤検出） */
    private fun singing(): FloatArray {
        val notes = intArrayOf(59, 61, 63, 64, 66, 68, 70, 71, 73)
        val rnd = java.util.Random(7)
        val out = FloatArray(3000)
        var i = 0
        var idx = 4
        while (i < out.size) {
            idx = (idx + rnd.nextInt(5) - 2).coerceIn(0, notes.size - 1)
            val len = 30 + rnd.nextInt(70)
            val target = notes[idx] + (rnd.nextFloat() - 0.5f) * 0.6f
            for (k in 0 until len) {
                if (i >= out.size) break
                val scoop = if (k < 8) (8 - k) * -0.15f else 0f
                val vib = if (k > 30) 0.3f * sin(2 * PI * 5.5 * k / 100).toFloat() else 0f
                out[i++] = PitchCorrector.midiToHz(target + scoop + vib)
            }
            repeat(10 + rnd.nextInt(20)) { if (i < out.size) out[i++] = 0f }   // 息継ぎ
        }
        for (k in listOf(400, 1200, 2100)) out[k] = out[k - 1] * 2              // 一瞬の誤検出
        return out
    }

    private fun shot(name: String) {
        // 画面全体を Bitmap に描いて、対象の部品の範囲を切り出す
        val bounds = compose.onNodeWithTag("shot").fetchSemanticsNode().boundsInRoot
        val root = compose.activity.window.decorView
        val full = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(android.graphics.Canvas(full))
        val bmp = Bitmap.createBitmap(
            full, bounds.left.toInt().coerceAtLeast(0), bounds.top.toInt().coerceAtLeast(0),
            bounds.width.toInt().coerceAtMost(full.width), bounds.height.toInt().coerceAtMost(full.height),
        )
        val dir = File("build/screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun liveGraph() {
        val hz = singing()
        val params = TuneParams(11, Scale.MAJOR, 0.8f, 120f)
        val history = PitchHistory().apply { hz.forEach { add(it) } }
        var setting by mutableStateOf(15 to 0)
        compose.setContent {
            val (window, span) = setting
            MaterialTheme(colorScheme = darkColorScheme()) {
                Column(Modifier.testTag("shot").background(MaterialTheme.colorScheme.surface).padding(8.dp)) {
                    Text("音程チェック 表示幅=${if (window == 0) "全部" else "${window}秒"} 縦=${if (span == 0) "自動" else "${span}半音"}",
                        color = MaterialTheme.colorScheme.onSurface)
                    LiveGraph(history, 1, true, window, span, params, Modifier.width(380.dp).height(360.dp))
                }
            }
        }
        for ((window, span) in listOf(15 to 0, 15 to 18, 15 to 12, 60 to 0, 0 to 24)) {
            setting = window to span
            compose.waitForIdle()
            shot("live_w${window}_s$span")
        }
    }

    @Test
    fun pitchGraph() {
        val hz = singing()
        val params = TuneParams(11, Scale.MAJOR, 0.8f, 120f)
        val ratios = PitchCorrector.ratios(hz, params)
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Column(Modifier.testTag("shot").background(MaterialTheme.colorScheme.surface).padding(8.dp)) {
                    Text("聴き比べ 表示幅15秒 縦=自動 再生位置12秒", color = MaterialTheme.colorScheme.onSurface)
                    PitchGraph(hz, ratios, 12_000, params, 15, 0, Modifier.width(380.dp).height(320.dp).clipToBounds())
                }
            }
        }
        compose.waitForIdle()
        shot("pitch_w15_auto")
    }
}
