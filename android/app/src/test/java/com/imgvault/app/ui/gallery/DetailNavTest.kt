package com.imgvault.app.ui.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins detail prev/next (parity #33): walks the handed-over list in
 * order, stops at both ends without wrapping, and shows no position
 * when the item is not in the list (cold start into detail).
 */
class DetailNavTest {

    private val ids = listOf("a", "b", "c")

    @Test
    fun `prev and next walk the list`() {
        assertEquals("a", detailPrevId(ids, "b"))
        assertEquals("c", detailNextId(ids, "b"))
        assertEquals(1, detailNavIndex(ids, "b"))
    }

    @Test
    fun `ends stop and never wrap`() {
        assertNull(detailPrevId(ids, "a"))
        assertNull(detailNextId(ids, "c"))
    }

    @Test
    fun `position label is one-based and honest`() {
        assertEquals("2 / 3", detailPositionLabel(ids, "b"))
        assertEquals("1 / 3", detailPositionLabel(ids, "a"))
        assertEquals("", detailPositionLabel(ids, "gone"))
        assertEquals("", detailPositionLabel(listOf("a"), "a"))
        assertEquals("", detailPositionLabel(emptyList(), "a"))
    }

    @Test
    fun `unknown id has no neighbours`() {
        assertNull(detailPrevId(ids, "gone"))
        assertNull(detailNextId(ids, "gone"))
        assertEquals(-1, detailNavIndex(ids, "gone"))
    }
}
