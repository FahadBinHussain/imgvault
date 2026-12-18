package com.imgvault.app.data.bulk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Parity #16/#17/#29: bulk accounting — partial success is counted and named. */
class BulkLogicTest {

    @Test
    fun `every item is tried and failures are named`() = runBlocking {
        val tried = mutableListOf<String>()
        val result = runBulk(
            items = listOf("a", "b", "c"),
            labelOf = { it },
        ) { item ->
            tried += item
            if (item == "b") throw Exception("host said no")
            emptyList()
        }
        assertEquals(listOf("a", "b", "c"), tried)
        assertEquals(3, result.total)
        assertEquals(2, result.succeeded)
        assertEquals(1, result.failed)
        assertEquals("b", result.failures[0].label)
        assertTrue(result.summary("saved").contains("2 saved, 1 failed"))
        assertTrue(result.summary("saved").contains("b — host said no"))
    }

    @Test
    fun `warnings ride along without failing the item`() = runBlocking {
        val result = runBulk(listOf("x"), labelOf = { it }) {
            listOf("telegram leg failed")
        }
        assertEquals(1, result.succeeded)
        assertTrue(result.allSucceeded)
        assertTrue(result.summary("moved to vault").contains("x: telegram leg failed"))
    }

    @Test
    fun `summary names first reasons and counts the rest`() {
        val result = BulkResult(
            total = 6,
            succeeded = 1,
            failures = (1..5).map { BulkFailure("item$it", "reason$it") },
        )
        val summary = result.summary("deleted forever")
        assertTrue(summary.contains("item1 — reason1"))
        assertTrue(summary.contains("item3 — reason3"))
        assertTrue(summary.contains("+2 more failed"))
    }

    @Test
    fun `all failed and empty runs read honestly`() {
        assertTrue(
            BulkResult(2, 0, listOf(BulkFailure("a", "x"), BulkFailure("b", "y")))
                .summary("restored").startsWith("0 of 2 restored"),
        )
        assertEquals("Nothing selected.", BulkResult(0, 0).summary("saved"))
    }

    @Test
    fun `cancellation is not counted as a failure`() {
        try {
            runBlocking {
                runBulk(listOf("a"), labelOf = { it }) {
                    throw CancellationException("stopped")
                }
            }
            fail("cancellation must rethrow")
        } catch (expected: CancellationException) {
            // the user stopped the run — not an item failure
        }
    }

    @Test
    fun `progress reports each item in order`() = runBlocking {
        val seen = mutableListOf<String>()
        runBulk(
            items = listOf("one", "two"),
            labelOf = { it },
            onProgress = { seen += it.line },
        ) { emptyList() }
        assertEquals(listOf("1 of 2 · one", "2 of 2 · two"), seen)
    }
}
