package com.imgvault.app.ui.update

import org.junit.Assert.assertEquals
import org.junit.Test

class UpToDateMessageTest {
    @Test
    fun `names server build, installed build and check time`() {
        val state = UpdateState.UpToDate(
            installedVersionName = "1.0.88",
            installedVersionCode = 89,
            serverVersionName = "1.0.88",
            serverVersionCode = 89,
            checkedAtMs = 0L,
        )
        assertEquals(
            "Checked at 07:23:56 — the server's newest build is " +
                "1.0.88 (89) and you have 1.0.88 (89).",
            upToDateMessage(state, "07:23:56"),
        )
    }
}

class NewerManifestTest {
    @org.junit.Test
    fun `newer versionCode wins, tie keeps web`() {
        val web = UpdateManifest(versionCode = 89, versionName = "1.0.88")
        val raw = UpdateManifest(versionCode = 93, versionName = "1.0.92")
        org.junit.Assert.assertEquals(raw, newerManifest(web, raw))
        org.junit.Assert.assertEquals(web, newerManifest(web, web.copy()))
    }
}
