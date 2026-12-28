package org.crolab.chromescribe

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.URL

class OriginPolicyTest {

    private val https = URL("https://dash.example.dev")
    private val local = URL("http://10.0.2.2:8765")

    private fun check(base: URL, path: String, debug: Boolean = false) =
        originViolation(base, URL(base, path), debug)

    @Test fun releaseAllowsOnlyTheHttpsDashboardOrigin() {
        assertNull(check(https, "/api/speak/1"))
        assertNull(check(https, "https://dash.example.dev:443/api"))
        assertNotNull(check(https, "http://dash.example.dev/api"))
        assertNotNull(check(https, "https://evil.example.dev/api"))
        assertNotNull(check(https, "https://dash.example.dev:8443/api"))
        assertNotNull(check(https, "https://user@dash.example.dev/api"))
    }

    @Test fun cleartextBaseWorksOnlyInDebug() {
        assertNotNull(check(local, "/api/speak/1"))
        assertNull(check(local, "/api/speak/1", debug = true))
        assertNotNull(check(https, "http://dash.example.dev/api", debug = true))
        assertNotNull(check(local, "http://10.0.2.2:9999/api", debug = true))
    }
}
