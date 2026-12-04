package com.imgvault.app.data.upload

import java.io.File
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the video header probe (1.0.50) — the same probe the vault path
 * already ran, now shared with the gallery insert. A real video file
 * cannot exist in a JVM unit test (no media framework), so what is
 * pinned is the failure contract: an unreadable file yields null, never
 * a throw, never half a probe — the caller stores nulls and moves on.
 */
class VideoProbeTest {

    @Test
    fun `missing file probes to null`() {
        assertNull(probeVideoMetadata(File("/definitely/not/a/video.mp4")))
    }

    @Test
    fun `empty file probes to null`() {
        val file = File.createTempFile("empty", ".mp4")
        try {
            assertNull(probeVideoMetadata(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `non-video file probes to null`() {
        val file = File.createTempFile("text", ".txt").apply { writeText("not a video") }
        try {
            assertNull(probeVideoMetadata(file))
        } finally {
            file.delete()
        }
    }
}
