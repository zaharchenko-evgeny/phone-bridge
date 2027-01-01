package bridge.phone

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request

/** One pinned file. An interrupted download stays in [temp] and goes on from there the next time. */
class Download(private val url: String, private val temp: File, private val size: Long, private val sha: Set<String>) {
    /** Bytes that are already here. */
    val done get() = temp.length().coerceAtMost(size)

    /** Moves the file to [target] only when its size and SHA-256 match. Blocks, so call it off the main thread. */
    suspend fun run(client: OkHttpClient, target: File, progress: (Long) -> Unit) {
        if (temp.length() > size) temp.delete()
        var digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        val block = ByteArray(256 * 1024)
        if (temp.exists()) temp.inputStream().use { input ->
            while (true) { val n = input.read(block); if (n < 0) break; digest.update(block, 0, n); count += n }
        }
        if (count < size) {
            val request = Request.Builder().url(url).apply { if (count > 0) header("Range", "bytes=$count-") }.build()
            client.newCall(request).execute().use { response ->
                if (response.code == 416) broken("size")
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                // A server may ignore the range and send the whole file again.
                val goesOn = response.code == 206
                if (goesOn && response.header("Content-Range")?.startsWith("bytes $count-") != true) broken("size")
                if (!goesOn) { digest = MessageDigest.getInstance("SHA-256"); count = 0 }
                val input = checkNotNull(response.body).byteStream()
                FileOutputStream(temp, goesOn).use { out ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(block)
                        if (n < 0) break
                        count += n
                        if (count > size) broken("size")
                        digest.update(block, 0, n)
                        out.write(block, 0, n)
                        progress(count)
                    }
                }
            }
            if (count < size) throw IOException("interrupted")
        }
        if (digest.digest().joinToString("") { "%02x".format(it) } !in sha) broken("integrity")
        if (!temp.renameTo(target)) throw IOException("rename")
    }

    /** Nothing of this file can be used, so the next try starts again. */
    private fun broken(reason: String): Nothing { temp.delete(); throw IOException(reason) }
}
