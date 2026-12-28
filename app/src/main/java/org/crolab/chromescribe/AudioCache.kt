package org.crolab.chromescribe

import java.io.File
import java.io.IOException
import java.io.InputStream

/** One answer from `/api/speak/<id>`, detached from HttpURLConnection so it is testable. */
class AudioResponse(
    val code: Int,
    val contentType: String?,
    val length: Long,
    val body: () -> InputStream,
    val close: () -> Unit = {},
)

class AudioException(val reason: FailReason, message: String = reason.name) : IOException(message)

/** Null means the response is playable audio. */
fun audioFailure(code: Int, contentType: String?): FailReason? {
    val type = contentType.orEmpty().lowercase()
    return when {
        code in 300..399 || code == 401 || code == 403 || type.startsWith("text/html") -> FailReason.SIGNED_OUT
        code == 404 || code == 422 -> FailReason.UNAVAILABLE
        code == 502 -> FailReason.VOICE
        code != 200 || !type.startsWith("audio/mpeg") -> FailReason.SERVER
        else -> null
    }
}

/** The newest [keep] spoken summaries on disk. A file exists only when complete. */
class AudioCache(
    private val dir: File,
    private val maxBytes: Long = 20L * 1024 * 1024,
    private val keep: Int = 10,
) {
    fun cached(id: String): File? {
        if (!SAFE_ID.matches(id)) return null
        val f = file(id)
        if (!f.isFile) return null
        f.setLastModified(System.currentTimeMillis())
        return f
    }

    fun fetch(id: String, open: () -> AudioResponse): File {
        if (!SAFE_ID.matches(id)) throw AudioException(FailReason.UNAVAILABLE, "unsafe id")
        cached(id)?.let { return it }
        val response = open()
        try {
            audioFailure(response.code, response.contentType)?.let { throw AudioException(it) }
            if (response.length > maxBytes) throw AudioException(FailReason.SERVER, "audio too large")
            dir.mkdirs()
            val tmp = File(dir, "$id.${System.nanoTime()}.part")
            try {
                val total = response.body().use { input -> copyBounded(input, tmp) }
                if (total == 0L) throw AudioException(FailReason.SERVER, "empty audio")
                if (response.length >= 0 && total != response.length) throw IOException("truncated audio")
                if (!tmp.renameTo(file(id))) throw IOException("could not store audio")
            } finally {
                tmp.delete()
            }
        } finally {
            response.close()
        }
        prune(id)
        return file(id)
    }

    fun remove(id: String) {
        if (SAFE_ID.matches(id)) file(id).delete()
    }

    private fun copyBounded(input: InputStream, target: File): Long {
        var total = 0L
        target.outputStream().use { out ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) throw AudioException(FailReason.SERVER, "audio too large")
                out.write(buf, 0, n)
            }
        }
        return total
    }

    private fun prune(justWritten: String) {
        val files = dir.listFiles() ?: return
        files.filter { it.name.endsWith(".mp3") && it != file(justWritten) }
            .sortedByDescending { it.lastModified() }
            .drop(keep - 1)
            .forEach { it.delete() }
        val stale = System.currentTimeMillis() - 60 * 60 * 1000
        files.filter { it.name.endsWith(".part") && it.lastModified() < stale }.forEach { it.delete() }
    }

    private fun file(id: String) = File(dir, "$id.mp3")

    private companion object {
        val SAFE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}
