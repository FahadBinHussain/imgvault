package com.imgvault.app

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the singleTask entry-point routing (1.0.88): recents showed
 * four ImgVault tasks because singleTop let document-flagged shares
 * spawn fresh tasks. Now every entry point routes into the one
 * MainActivity via onNewIntent, and this decision is what keeps a
 * share-while-open processed (queue + modal) instead of dropped as
 * a plain relaunch.
 */
class IncomingIntentKindTest {

    @Test
    fun `share while open is processed, not a plain relaunch`() {
        assertEquals(
            IncomingIntentKind.SHARE,
            incomingIntentKind(Intent.ACTION_SEND, hasOpenRoute = false),
        )
        assertEquals(
            IncomingIntentKind.SHARE,
            incomingIntentKind(Intent.ACTION_SEND_MULTIPLE, hasOpenRoute = false),
        )
    }

    @Test
    fun `view file while open is queued like a share`() {
        assertEquals(
            IncomingIntentKind.VIEW_FILE,
            incomingIntentKind(Intent.ACTION_VIEW, hasOpenRoute = false),
        )
    }

    @Test
    fun `notification tap wins over the action`() {
        assertEquals(
            IncomingIntentKind.NOTIFICATION,
            incomingIntentKind(null, hasOpenRoute = true),
        )
        assertEquals(
            IncomingIntentKind.NOTIFICATION,
            incomingIntentKind(Intent.ACTION_MAIN, hasOpenRoute = true),
        )
    }

    @Test
    fun `launcher and installer return just come forward`() {
        assertEquals(
            IncomingIntentKind.PLAIN,
            incomingIntentKind(Intent.ACTION_MAIN, hasOpenRoute = false),
        )
        assertEquals(
            IncomingIntentKind.PLAIN,
            incomingIntentKind(null, hasOpenRoute = false),
        )
    }
}
