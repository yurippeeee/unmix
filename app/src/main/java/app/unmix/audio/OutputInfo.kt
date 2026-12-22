package app.unmix.audio

import android.media.AudioDeviceInfo
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build

/** 出力先（Bluetooth・スピーカーなど）と、書き込んでから耳に届くまでの遅れ */
object OutputInfo {
    /** @param written これまでにトラックへ書き込んだフレーム数 */
    fun latencyMs(track: AudioTrack, written: Long, ts: AudioTimestamp, rate: Int): Int? {
        val ok = runCatching { track.getTimestamp(ts) }.getOrDefault(false)
        if (!ok || ts.nanoTime <= 0) return null
        val presented = ts.framePosition + (System.nanoTime() - ts.nanoTime) * rate / 1_000_000_000L
        return ((written - presented) * 1000 / rate).toInt().coerceAtLeast(0)
    }

    fun routeLabel(track: AudioTrack): String {
        val type = runCatching { track.routedDevice?.type }.getOrNull() ?: return "不明"
        return when {
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
            Build.VERSION.SDK_INT >= 31 && (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER) -> "Bluetooth"
            type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "スピーカー"
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_USB_HEADSET -> "有線イヤホン"
            else -> "その他"
        }
    }

    fun describe(track: AudioTrack, written: Long, ts: AudioTimestamp, rate: Int): String {
        val ms = latencyMs(track, written, ts, rate)
        return routeLabel(track) + (if (ms != null) "・遅れ約${ms}ms" else "")
    }
}
