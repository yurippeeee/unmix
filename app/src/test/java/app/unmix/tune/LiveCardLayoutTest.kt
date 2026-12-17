package app.unmix.tune

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 音程チェックの表示が切り替わっても、グラフの位置が動かないこと */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h1600dp-xxhdpi")
class LiveCardLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun shot(tag: String, name: String) {
        val bounds = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val root = compose.activity.window.decorView
        val full = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(android.graphics.Canvas(full))
        val bmp = Bitmap.createBitmap(full, bounds.left.toInt(), bounds.top.toInt(),
            bounds.width.toInt().coerceAtMost(full.width), bounds.height.toInt().coerceAtMost(full.height - bounds.top.toInt()))
        val dir = File("build/screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun graphDoesNotMoveWhenStatusChanges() {
        val params = TuneParams(0, Scale.MAJOR, 0.8f, 120f)   // C メジャー
        val history = PitchHistory().apply {
            for (k in 0 until 1500) add(if (k % 120 < 90) PitchCorrector.midiToHz(64f + (k / 300) % 5) else 0f)
        }
        var hz by mutableStateOf(0f)
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.width(400.dp).testTag("card")) {
                    LiveCardContent(
                        LiveUi(false, true, 15_000, hz, 1), params, 15, 0, history,
                        {}, {}, {}, {}, {}, {},
                    )
                }
            }
        }
        val states = listOf(
            "none" to 0f,
            "inkey" to PitchCorrector.midiToHz(64.1f),        // E ぴったり
            "outkey" to PitchCorrector.midiToHz(66f),         // F♯ キー外
            "sharp" to PitchCorrector.midiToHz(67.3f),        // G 高め
        )
        var firstTop = Float.NaN
        for ((name, f) in states) {
            hz = f
            compose.waitForIdle()
            val top = compose.onNodeWithTag("liveGraph").fetchSemanticsNode().boundsInRoot.top
            println("$name graph top = $top")
            if (firstTop.isNaN()) firstTop = top else assertEquals("graph moved in state $name", firstTop, top, 0.01f)
            shot("card", "livecard_$name")
        }
    }
}
