package com.imgvault.app.core.coroutines

import kotlinx.coroutines.CancellationException

/**
 * [runCatching] for suspending work, without swallowing cancellation.
 *
 * Plain runCatching catches [CancellationException] too. Around a
 * network mint inside a tile's LaunchedEffect that turned the effect
 * being cancelled into a fake failure outcome ("TeraBox refresh
 * crashed: The composition…") and let the cancelled coroutine keep
 * writing tile state. Cancellation is control flow, not a failure:
 * it always propagates. Every other exception is captured so the
 * caller can name it loudly.
 */
suspend inline fun <T> runCatchingCancellable(
    crossinline block: suspend () -> T,
): Result<T> = try {
    Result.success(block())
} catch (error: CancellationException) {
    throw error
} catch (error: Exception) {
    Result.failure(error)
}
