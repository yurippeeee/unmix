package app.unmix.separation

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.unmix.audio.AudioDecoder
import app.unmix.chords.ChordStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** バックグラウンド（フォアグラウンドサービス）で分離を実行する。 */
class SeparationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private var lastPercent = -1

    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        val uri = Uri.parse(inputData.getString(KEY_URI) ?: return@withContext Result.failure())
        val name = inputData.getString(KEY_NAME) ?: "audio"
        val ctx = applicationContext
        runCatching { setForeground(foregroundInfo(0, "準備中")) }

        val workDir = File(ctx.cacheDir, "work").apply { deleteRecursively(); mkdirs() }
        val outName = inputData.getString(KEY_OUT_DIR) ?: DEFAULT_OUT_DIR
        val outDir = File(ctx.filesDir, outName)
        val tmpOut = File(ctx.filesDir, "${outName}_tmp").apply { deleteRecursively(); mkdirs() }
        try {
            val raw = File(workDir, "input.f32")
            // 0〜10%: デコード / 10〜100%: 分離
            AudioDecoder.decodeToRawFile(ctx, uri, raw, { isStopped }) { report(it * 10f, "デコード中") }
            report(10f, "モデル読み込み中")
            ModelProvider.create(ctx).use { model ->
                ChunkedSeparator.run(raw, model, tmpOut, isCancelled = { isStopped }) {
                    report(10f + it * 85f, "分離中")
                }
                File(tmpOut, SOURCE_NAME_FILE).writeText(name)
                File(tmpOut, MODEL_DESC_FILE).writeText(model.description)
            }
            // 95〜100%: コード解析
            runCatching {
                ChordStore.analyzeAndSave(tmpOut) { report(95f + it * 5f, "コード解析中") }
            }
            outDir.deleteRecursively()
            if (!tmpOut.renameTo(outDir)) error("結果の保存に失敗しました")
            Result.success()
        } catch (e: InterruptedException) {
            tmpOut.deleteRecursively()
            Result.failure()
        } catch (e: Throwable) {
            tmpOut.deleteRecursively()
            Result.failure(workDataOf(KEY_ERROR to (e.message ?: e.javaClass.simpleName)))
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun report(percent: Float, phase: String) {
        val p = percent.toInt().coerceIn(0, 100)
        if (p == lastPercent) return
        lastPercent = p
        setProgressAsync(workDataOf(KEY_PROGRESS to p, KEY_PHASE to phase))
        runCatching { setForegroundAsync(foregroundInfo(p, phase)) }
    }

    private fun foregroundInfo(percent: Int, phase: String): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "音源分離", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("音源分離 $percent%")
            .setContentText(phase)
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val UNIQUE_NAME = "separation"
        const val KEY_OUT_DIR = "out_dir"
        private const val DEFAULT_OUT_DIR = "result"
        const val KEY_URI = "uri"
        const val KEY_NAME = "name"
        const val KEY_PROGRESS = "progress"
        const val KEY_PHASE = "phase"
        const val KEY_ERROR = "error"
        const val SOURCE_NAME_FILE = "source.txt"
        const val MODEL_DESC_FILE = "model.txt"
        private const val CHANNEL_ID = "separation"
        private const val NOTIFICATION_ID = 1001

        fun resultDir(context: Context) = File(context.filesDir, DEFAULT_OUT_DIR)
    }
}
