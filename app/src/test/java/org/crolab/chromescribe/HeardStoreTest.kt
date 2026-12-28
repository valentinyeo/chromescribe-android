package org.crolab.chromescribe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HeardStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test fun heardIdsSurviveRestart() {
        val dir = tmp.newFolder()
        HeardStore(dir).add("7")
        assertEquals(setOf("7"), HeardStore(dir).ids())
    }

    @Test fun oldestIdsFallOutAtTheLimit() {
        val store = HeardStore(tmp.newFolder())
        (1..501).forEach { store.add(it.toString()) }
        assertEquals(500, store.ids().size)
        assertFalse("1" in store.ids())
        assertTrue("501" in store.ids())
    }

    @Test fun hearingAgainKeepsAnIdRecent() {
        val store = HeardStore(tmp.newFolder(), limit = 2)
        listOf("1", "2", "1", "3").forEach(store::add)
        assertEquals(setOf("1", "3"), store.ids())
    }
}
