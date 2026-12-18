package com.imgvault.app.ui.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Pins the viewer URL assembly (parity #2): the page is only ever
 * loaded from the intercepted same-origin host, carrying id + title
 * and nothing else — no host link, no credential.
 */
class SceneViewerUrlTest {

    @Test
    fun `url carries only id and title on the intercepted host`() {
        assertEquals(
            "https://imgvault.scene/scene-viewer.html?id=scene-1&title=My%20Room",
            sceneViewerUrl("scene-1", "My Room"),
        )
    }

    @Test
    fun `title cannot smuggle extra query params`() {
        val url = sceneViewerUrl("s1", "x&url=https://evil.example/a.spz")
        assertFalse(url.contains("&url="))
        assertEquals(
            "https://imgvault.scene/scene-viewer.html" +
                "?id=s1&title=x%26url%3Dhttps%3A%2F%2Fevil.example%2Fa.spz",
            url,
        )
    }

    @Test
    fun `percent encode keeps unreserved and encodes utf8`() {
        assertEquals("aZ09-_.~", percentEncode("aZ09-_.~"))
        assertEquals("%E0%A6%AC", percentEncode("ব"))
    }
}
