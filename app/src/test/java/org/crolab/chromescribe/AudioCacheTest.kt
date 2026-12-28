package org.crolab.chromescribe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

class AudioCacheTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun audio(
        bytes: ByteArray = ByteArray(64) { 1 },
        code: Int = 200,
        type: String? = "audio/mpeg",
        length: Long = bytes.size.toLong(),
    ) = AudioResponse(code, type, length, { ByteArrayInputStream(bytes) })

    @Test fun responsesAreClassified() {
        assertNull(audioFailure(200, "audio/mpeg"))
        assertEquals(FailReason.SIGNED_OUT, audioFailure(302, null))
        assertEquals(FailReason.SIGNED_OUT, audioFailure(401, "application/json"))
        assertEquals(FailReason.SIGNED_OUT, audioFailure(403, null))
        assertEquals(FailReason.SIGNED_OUT, audioFailure(200, "text/html; charset=utf-8"))
        assertEquals(FailReason.UNAVAILABLE, audioFailure(404, "application/json"))
        assertEquals(FailReason.UNAVAILABLE, audioFailure(422, "application/json"))
        assertEquals(FailReason.VOICE, audioFailure(502, "application/json"))
        assertEquals(FailReason.SERVER, audioFailure(500, null))
        assertEquals(FailReason.SERVER, audioFailure(200, "application/json"))
    }

    @Test fun completeAudioIsStoredAndNotRequestedAgain() {
        val cache = AudioCache(tmp.newFolder())
        val bytes = byteArrayOf(1, 2, 3)
        cache.fetch("1") { audio(bytes) }
        val again = cache.fetch("1") { throw AssertionError("requested twice") }
        assertArrayEquals(bytes, again.readBytes())
    }

    @Test fun rejectedAudioLeavesNoFile() {
        val dir = tmp.newFolder()
        val cache = AudioCache(dir, maxBytes = 100)
        val rejected = listOf(
            audio(code = 422),
            audio(type = "text/html"),
            audio(ByteArray(101)),
            audio(ByteArray(101), length = -1),
            audio(ByteArray(10), length = 20),
            audio(ByteArray(0)),
        )
        for (response in rejected) {
            assertThrows(IOException::class.java) { cache.fetch("1") { response } }
        }
        assertEquals(emptyList<String>(), dir.list().orEmpty().toList())
    }

    @Test fun onlyTheNewestFilesAreKept() {
        val dir = tmp.newFolder()
        val cache = AudioCache(dir, keep = 3)
        for (i in 1..5) {
            cache.fetch("$i") { audio() }
            File(dir, "$i.mp3").setLastModified(i * 1000L)
        }
        cache.fetch("6") { audio() }
        assertEquals(listOf("4.mp3", "5.mp3", "6.mp3"), dir.list().orEmpty().sorted())
    }
}
