package app.offseason.tv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/** Posters for the TV screen, kept in the cache folder. Every call blocks. */
class PosterCache(private val dir: File, private val client: OkHttpClient) {
    /** Null when there is no picture to show; asking again later may work. */
    fun load(url: String, width: Int, height: Int): Bitmap? = runCatching {
        if (!url.startsWith("https://")) return null
        val name = MessageDigest.getInstance("SHA-1").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        val file = File(dir, name)
        if (!file.isFile) download(url, file)
        decode(file, width, height).also { if (it == null) file.delete() }
    }.getOrNull()

    private fun download(url: String, file: File) {
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            val source = response.body?.source()
            if (!response.isSuccessful || source == null || source.request(MAX_BYTES + 1)) return
            dir.mkdirs()
            // Only a handful of series are ever on screen.
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(MAX_FILES - 1)?.forEach { it.delete() }
            val temp = File(file.path + ".tmp")
            temp.writeBytes(source.readByteArray())
            temp.renameTo(file)
        }
    }

    private fun decode(file: File, width: Int, height: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        var sample = 1
        while (options.outWidth / (sample * 2) >= width && options.outHeight / (sample * 2) >= height) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private companion object {
        const val MAX_BYTES = 3L * 1024 * 1024
        const val MAX_FILES = 40
    }
}
