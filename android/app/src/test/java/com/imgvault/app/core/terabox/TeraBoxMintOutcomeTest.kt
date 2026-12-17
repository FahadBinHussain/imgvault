package com.imgvault.app.core.terabox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tile must name the REAL mint failure (1.0.63) — a dead session,
 * the security-verification gate and a gone file are different
 * problems with different fixes, and none of them may collapse into
 * the old generic "TeraBox refresh failed".
 */
class TeraBoxMintOutcomeTest {

    @Test
    fun `errno -6 is a dead login that needs signing in again`() {
        val failure = teraBoxErrnoFailure(-6, "user not logged in")
        assertEquals(-6, failure.errno)
        assertTrue(failure.needsLogin)
        assertFalse(failure.needsVerify)
        assertTrue(failure.message.contains("login expired"))
        assertTrue(failure.message.contains("errno -6"))
    }

    @Test
    fun `errno 4000023 is the verification gate a page-context refresh heals`() {
        val failure = teraBoxErrnoFailure(4000023, "need verify")
        assertEquals(4000023, failure.errno)
        assertTrue(failure.needsVerify)
        assertFalse(failure.needsLogin)
        assertTrue(failure.message.contains("security verification"))
        assertTrue(failure.message.contains("4000023"))
    }

    @Test
    fun `errno -9 says the file is no longer on TeraBox`() {
        val failure = teraBoxErrnoFailure(-9)
        assertEquals(-9, failure.errno)
        assertFalse(failure.needsLogin)
        assertFalse(failure.needsVerify)
        assertTrue(failure.message.startsWith("File no longer on TeraBox"))
    }

    @Test
    fun `unknown errno keeps the errno and the server errmsg`() {
        val failure = teraBoxErrnoFailure(12345, "something specific broke")
        assertEquals(12345, failure.errno)
        assertTrue(failure.message.contains("errno 12345"))
        assertTrue(failure.message.contains("something specific broke"))
    }

    @Test
    fun `missing errno still names what happened`() {
        val withErrmsg = teraBoxErrnoFailure(null, "weird answer")
        assertNull(withErrmsg.errno)
        assertTrue(withErrmsg.message.contains("weird answer"))

        val bare = teraBoxErrnoFailure(null, null)
        assertTrue(bare.message.contains("without an errno"))
    }

    @Test
    fun `no cookie and no token both point at signing in again`() {
        val noCookie = teraBoxNoCookieFailure()
        assertTrue(noCookie.needsLogin)
        assertTrue(noCookie.message.contains("not logged in"))

        val noToken = teraBoxNoTokenFailure()
        assertTrue(noToken.needsLogin)
        assertTrue(noToken.needsVerify)
        assertTrue(noToken.message.contains("session expired"))
    }

    @Test
    fun `gone file is its own message with no login action`() {
        val gone = teraBoxFileGoneFailure()
        assertEquals("File no longer on TeraBox", gone.message)
        assertFalse(gone.needsLogin)
        assertFalse(gone.needsVerify)
    }

    @Test
    fun `pickMintFailure prefers the actionable session failure`() {
        val gone = teraBoxFileGoneFailure()
        val verify = teraBoxErrnoFailure(4000023)
        assertEquals(verify, pickMintFailure(listOf(gone, verify)))
        assertEquals(gone, pickMintFailure(listOf(gone)))
        assertNull(pickMintFailure(emptyList()))
    }

    @Test
    fun `a thrown mint names the exception class`() {
        val failure = teraBoxMintCrashFailure(
            IllegalStateException("Element is not a JsonObject"),
        )
        assertTrue(failure.message.contains("IllegalStateException"))
        assertTrue(failure.message.contains("Element is not a JsonObject"))
    }
}
