package com.eidric.imagetopdf.pdf

/**
 * Best-effort detection of a full storage device.
 *
 * Android surfaces `ENOSPC` in different ways depending on the API level and
 * the provider: `IOException` messages usually contain either the errno name or
 * the platform's English description. The whole cause chain is inspected
 * because callers commonly wrap the original exception.
 */
internal fun Throwable.indicatesStorageFull(): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        val message = current.message
        if (message != null &&
            (message.contains("ENOSPC", ignoreCase = true) ||
                message.contains("no space left", ignoreCase = true))
        ) {
            return true
        }
        current = current.cause
        depth++
    }
    return false
}

private const val MAX_CAUSE_DEPTH = 10
