package org.crolab.chromescribe

import java.net.URL

/**
 * Null when [url] may carry the dashboard cookie: same scheme, host and port as
 * [base], no userinfo. [base] itself must be https unless [allowCleartextBase],
 * which only debug builds set for a local test server.
 */
fun originViolation(base: URL, url: URL, allowCleartextBase: Boolean): String? = when {
    !base.protocol.equals("https", true) && !(allowCleartextBase && base.protocol.equals("http", true)) ->
        "insecure base URL"
    !url.protocol.equals(base.protocol, true) -> "insecure URL"
    !url.host.equals(base.host, true) -> "cross-origin URL"
    effectivePort(url) != effectivePort(base) -> "cross-origin port"
    !url.userInfo.isNullOrEmpty() -> "URL carries credentials"
    else -> null
}

private fun effectivePort(url: URL): Int = if (url.port == -1) url.defaultPort else url.port
