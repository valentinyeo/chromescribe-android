package org.crolab.chromescribe

import java.io.File

/** Ids played to the end, oldest first, bounded to [limit]. Pure JVM. */
class HeardStore(dir: File, private val limit: Int = 500) {

    private val file = File(dir, "heard.txt")

    @Synchronized
    fun ids(): Set<String> = read().toSet()

    @Synchronized
    fun add(id: String) {
        AtomicFiles.write(file, (read() - id + id).takeLast(limit).joinToString("\n"))
    }

    private fun read(): List<String> = try {
        if (file.exists()) file.readLines().filter { it.isNotBlank() } else emptyList()
    } catch (e: Exception) {
        emptyList()
    }
}
