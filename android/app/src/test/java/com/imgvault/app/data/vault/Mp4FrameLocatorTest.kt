package com.imgvault.app.data.vault

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the moov parse + mid-frame selection math (port of
 * `mp4MinFrame.js`): the sync frame nearest the target time, the
 * absolute byte range of that frame, the fragmented / missing-moov /
 * oversized-sample rejections, and the single-frame rebuild.
 * The test MP4 comes from [TestMp4]: 10s, 100 samples of 100 bytes, 10
 * samples per chunk, a sync sample every 10th frame, moov AFTER mdat.
 */
class Mp4FrameLocatorTest {

    // -- locate -----------------------------------------------------------

    @Test
    fun `locate at 0 5 picks the sync frame at the middle`() {
        val file = TestMp4.build()
        val info = Mp4FrameLocator.locateVideoFrame(file, 0.5)
        assertNotNull(info)
        // target tick 5000 -> sample 51, which is itself a sync sample
        assertEquals(TestMp4.mdatDataStart(file) + 5000, info!!.offset)
        assertEquals(100, info.size)
        assertEquals(1000L, info.timescale)
        assertEquals(640, info.width)
        assertEquals(360, info.height)
    }

    @Test
    fun `locate at 0 25 steps back to the previous sync sample`() {
        val file = TestMp4.build()
        val info = Mp4FrameLocator.locateVideoFrame(file, 0.25)
        assertNotNull(info)
        // target tick 2500 -> sample 26, sync at or before it is 21 (chunk 3)
        assertEquals(TestMp4.mdatDataStart(file) + 2000, info!!.offset)
        assertEquals(100, info.size)
    }

    @Test
    fun `locate at 0 75 steps back to the previous sync sample`() {
        val file = TestMp4.build()
        val info = Mp4FrameLocator.locateVideoFrame(file, 0.75)
        assertNotNull(info)
        // target tick 7500 -> sample 76, sync at or before it is 71 (chunk 8)
        assertEquals(TestMp4.mdatDataStart(file) + 7000, info!!.offset)
        assertEquals(100, info.size)
    }

    @Test
    fun `locate without stss takes the target sample itself`() {
        val file = TestMp4.build(withStss = false)
        val info = Mp4FrameLocator.locateVideoFrame(file, 0.5)
        assertNotNull(info)
        assertEquals(TestMp4.mdatDataStart(file) + 5000, info!!.offset)
    }

    @Test
    fun `locate returns null when there is no moov`() {
        val file = TestMp4.build(withMoov = false)
        assertNull(Mp4FrameLocator.locateVideoFrame(file, 0.5))
    }

    @Test
    fun `locate returns null for fragmented mp4`() {
        val file = TestMp4.build(withMvex = true)
        assertNull(Mp4FrameLocator.locateVideoFrame(file, 0.5))
        val moov = Mp4FrameLocator.findMoov(file)!!
        assertTrue(Mp4FrameLocator.isFragmented(file, moov))
    }

    @Test
    fun `locate rejects an implausibly large sample`() {
        // the middle sample claims to be 5 MiB — garbage moov, not a frame
        val sizes = List(100) { if (it == 50) 5 * 1024 * 1024 else 100 }
        val file = TestMp4.build(sampleSizes = sizes)
        assertNull(Mp4FrameLocator.locateVideoFrame(file, 0.5))
    }

    // -- findMoov ---------------------------------------------------------

    @Test
    fun `findMoov finds moov in a tail window starting mid-box`() {
        val file = TestMp4.build()
        val moov = Mp4FrameLocator.findMoov(file)!!
        // a tail window that starts 37 bytes into the file: the walk from
        // offset 0 of the slice would parse garbage, the scan must not
        val window = file.copyOfRange(37, file.size)
        val found = Mp4FrameLocator.findMoov(window)
        assertNotNull(found)
        assertEquals(moov.size, found!!.size)
    }

    @Test
    fun `findMoov returns null when there is no moov at all`() {
        val file = TestMp4.build(withMoov = false)
        assertNull(Mp4FrameLocator.findMoov(file))
    }

    // -- container --------------------------------------------------------

    @Test
    fun `detectContainer names ftyp ebml and unknown`() {
        val mp4 = TestMp4.build()
        assertEquals("iso-bmff", Mp4FrameLocator.detectContainer(mp4))
        val ebml = byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte(), 0, 0, 0, 0)
        assertEquals("matroska", Mp4FrameLocator.detectContainer(ebml))
        assertEquals("unknown", Mp4FrameLocator.detectContainer(ByteArray(64)))
        assertEquals("unknown", Mp4FrameLocator.detectContainer(ByteArray(3)))
    }

    // -- rebuild ------------------------------------------------------------

    @Test
    fun `buildSingleFrameMp4 points stco at its own mdat payload`() {
        val file = TestMp4.build()
        val info = Mp4FrameLocator.locateVideoFrame(file, 0.5)!!
        val sample = file.copyOfRange(info.offset.toInt(), info.offset.toInt() + info.size)
        val rebuilt = Mp4FrameLocator.buildSingleFrameMp4(info, sample)
        // the boxes parse
        val ftyp = Mp4FrameLocator.findBox(rebuilt, "ftyp", 0, rebuilt.size.toLong())
        val moov = Mp4FrameLocator.findBox(rebuilt, "moov", 0, rebuilt.size.toLong())
        val mdat = Mp4FrameLocator.findBox(rebuilt, "mdat", 0, rebuilt.size.toLong())
        assertNotNull(ftyp)
        assertNotNull(moov)
        assertNotNull(mdat)
        // stco points just past the mdat header, at the sample bytes
        val stco = Mp4FrameLocator.findBox(rebuilt, "stco", moov!!.dataOff, moov.dataEnd)!!
        val view = ByteBuffer.wrap(rebuilt, stco.dataOff.toInt() + 8, 4).order(ByteOrder.BIG_ENDIAN)
        val chunkOffset = view.int.toLong() and 0xFFFFFFFFL
        assertEquals(mdat!!.dataOff, chunkOffset)
        // and the sample bytes are really there
        val payload = rebuilt.copyOfRange(mdat.dataOff.toInt(), mdat.dataOff.toInt() + sample.size)
        assertTrue(sample.contentEquals(payload))
        // the rebuilt file holds exactly one sample
        val stsz = Mp4FrameLocator.findBox(rebuilt, "stsz", moov.dataOff, moov.dataEnd)!!
        val stszView = ByteBuffer.wrap(rebuilt, stsz.dataOff.toInt() + 4, 4).order(ByteOrder.BIG_ENDIAN)
        assertEquals(sample.size, stszView.int)
    }

    @Test
    fun `buildSingleFrameMp4 keeps the original stsd entry`() {
        val file = TestMp4.build()
        val info = Mp4FrameLocator.locateVideoFrame(file, 0.5)!!
        val rebuilt = Mp4FrameLocator.buildSingleFrameMp4(info, ByteArray(100))
        val stsd = Mp4FrameLocator.findBox(rebuilt, "stsd", 0, rebuilt.size.toLong())!!
        // entry count 1, then the entry verbatim
        val countView = ByteBuffer.wrap(rebuilt, stsd.dataOff.toInt() + 4, 4).order(ByteOrder.BIG_ENDIAN)
        assertEquals(1, countView.int)
        val entry = rebuilt.copyOfRange(stsd.dataOff.toInt() + 8, stsd.dataOff.toInt() + 8 + info.stsdBytes.size)
        assertTrue(info.stsdBytes.contentEquals(entry))
    }
}
