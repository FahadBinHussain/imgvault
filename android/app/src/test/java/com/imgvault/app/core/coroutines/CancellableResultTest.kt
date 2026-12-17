package com.imgvault.app.core.coroutines

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pins the 1.0.64 tile-heal crash: runCatching around a suspending
 * mint swallowed the LaunchedEffect's CancellationException and the
 * tile reported its own cancellation as "TeraBox refresh crashed".
 */
class CancellableResultTest {

    @Test
    fun `cancellation propagates instead of becoming a failure`() {
        try {
            runBlocking {
                runCatchingCancellable<String> {
                    throw CancellationException("The composition was disposed")
                }
            }
            fail("cancellation must propagate")
        } catch (expected: CancellationException) {
            assertEquals("The composition was disposed", expected.message)
        }
    }

    @Test
    fun `ordinary failures are captured for the caller to name`() = runBlocking {
        val result = runCatchingCancellable<String> {
            throw IllegalStateException("mint exploded")
        }
        assertTrue(result.isFailure)
        assertEquals("mint exploded", result.exceptionOrNull()?.message)
    }

    @Test
    fun `success passes through`() = runBlocking {
        assertEquals("url", runCatchingCancellable { "url" }.getOrThrow())
    }
}
