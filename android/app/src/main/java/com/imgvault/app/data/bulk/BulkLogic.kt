package com.imgvault.app.data.bulk

import kotlinx.coroutines.CancellationException

/**
 * Bulk operations (parity #16/#17/#29): sequential, every item
 * tried, partial success counted and named — never one failure
 * silently stopping or swallowing the rest. Pure accounting so
 * tests pin it; callers supply the per-item work.
 */

/** one item that did not make it, with the reason it gave */
data class BulkFailure(val label: String, val reason: String)

/** the counted outcome of one bulk run */
data class BulkResult(
    val total: Int,
    val succeeded: Int,
    val failures: List<BulkFailure> = emptyList(),
    /** partial-success notes from items that DID land (e.g. a vault leg) */
    val warnings: List<String> = emptyList(),
) {
    val failed: Int get() = failures.size
    val allSucceeded: Boolean get() = failures.isEmpty()

    /**
     * The loud one-line summary: "3 saved to Downloads/ImgVault,
     * 2 failed: Title — reason; Other — reason". First [maxReasons]
     * failures named; the rest counted, never dropped silently.
     */
    fun summary(doneVerb: String, maxReasons: Int = 3): String {
        val head = when {
            total == 0 -> "Nothing selected."
            failures.isEmpty() -> "$succeeded $doneVerb."
            succeeded == 0 -> "0 of $total $doneVerb — all $failed failed."
            else -> "$succeeded $doneVerb, $failed failed."
        }
        val named = failures.take(maxReasons).joinToString("; ") {
            "${it.label} — ${it.reason}"
        }
        val rest = if (failures.size > maxReasons) {
            " (+${failures.size - maxReasons} more failed)"
        } else {
            ""
        }
        val warned = if (warnings.isEmpty()) {
            ""
        } else {
            " Warnings: " + warnings.take(maxReasons).joinToString("; ") +
                if (warnings.size > maxReasons) {
                    " (+${warnings.size - maxReasons} more)"
                } else {
                    ""
                }
        }
        return head +
            (if (named.isEmpty()) "" else " $named$rest.") +
            warned
    }
}

/** progress of a running bulk op: item [current] of [total] is in flight */
data class BulkProgress(
    val current: Int,
    val total: Int,
    val label: String,
    val bytesRead: Long = -1L,
    val bytesTotal: Long = -1L,
) {
    val line: String
        get() = "$current of $total · $label"
}

/**
 * Run [action] over [items] one at a time. A throw is that item's
 * failure (named, counted) and the run continues; cancellation is
 * NOT a failure — it rethrows, because the user stopped the run.
 * [action] returns partial-success warnings for an item that landed.
 */
suspend fun <T> runBulk(
    items: List<T>,
    labelOf: (T) -> String,
    onProgress: (BulkProgress) -> Unit = {},
    action: suspend (T) -> List<String>,
): BulkResult {
    var succeeded = 0
    val failures = mutableListOf<BulkFailure>()
    val warnings = mutableListOf<String>()
    items.forEachIndexed { index, item ->
        val label = labelOf(item).ifBlank { "untitled" }
        onProgress(BulkProgress(index + 1, items.size, label))
        try {
            warnings += action(item).map { "$label: $it" }
            succeeded++
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            failures += BulkFailure(
                label,
                error.message ?: error::class.java.simpleName,
            )
        }
    }
    return BulkResult(items.size, succeeded, failures, warnings)
}
