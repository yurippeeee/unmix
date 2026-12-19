package app.unmix.audio

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File

/** 端末の「ミュージック」「ムービー」フォルダに保存する（Android 10 以上） */
object MediaSaver {
    fun canSave() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** @return 保存先の表示名（失敗なら null） */
    fun saveAudio(context: Context, src: File, displayName: String): String? =
        save(context, src, displayName, "audio/wav", "Music/Unmix", isVideo = false)

    fun saveVideo(context: Context, src: File, displayName: String): String? =
        save(context, src, displayName, "video/mp4", "Movies/Unmix", isVideo = true)

    private fun save(context: Context, src: File, name: String, mime: String, relPath: String, isVideo: Boolean): String? {
        if (!canSave() || !src.exists()) return null
        return runCatching {
            val collection: Uri = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values)!!
            resolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out, 1 shl 20) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "$relPath/$name"
        }.getOrNull()
    }

    fun safeName(s: String) = s.replace(Regex("[\\\\/:*?\"<>| ]"), "_")
}
