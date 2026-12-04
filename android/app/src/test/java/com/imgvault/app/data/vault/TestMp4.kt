package com.imgvault.app.data.vault

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A synthetic MP4 for the vault preview tests: 10s, 100 samples of 100
 * bytes, 10 samples per chunk, a sync sample every 10th frame, moov
 * AFTER mdat (moov-at-end, the hard case — the head read finds no moov
 * at all). Shared by [Mp4FrameLocatorTest] and
 * [VaultPreviewDerivationTest] so the two never drift apart.
 */
internal object TestMp4 {

    private fun w32(v: Long): ByteArray {
        val b = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
        b.putInt(v.toInt())
        return b.array()
    }

    fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        out.putInt(8 + payload.size)
        out.put(type.toByteArray(Charsets.US_ASCII))
        out.put(payload)
        return out.array()
    }

    fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var off = 0
        for (p in parts) {
            p.copyInto(out, off)
            off += p.size
        }
        return out
    }

    /** one visual sample entry: size + 'avc1' + 24 filler bytes, width/height at +32/+34 */
    private fun sampleEntry(width: Int, height: Int): ByteArray {
        val entry = ByteArray(86)
        val view = ByteBuffer.wrap(entry).order(ByteOrder.BIG_ENDIAN)
        view.putInt(0, 86)
        entry[4] = 'a'.code.toByte(); entry[5] = 'v'.code.toByte()
        entry[6] = 'c'.code.toByte(); entry[7] = '1'.code.toByte()
        view.putShort(32, width.toShort())
        view.putShort(34, height.toShort())
        return entry
    }

    /**
     * Build the test file. Two passes: the first measures the moov size
     * (stco's chunk offsets depend on it), the second writes the real
     * offsets — the moov size does not change between passes because the
     * stco entry count is fixed.
     */
    fun build(
        sampleSizes: List<Int> = List(100) { 100 },
        withMvex: Boolean = false,
        withStss: Boolean = true,
        withMoov: Boolean = true,
    ): ByteArray {
        val chunkCount = 10
        val samplesPerChunk = 10
        val mdatData = ByteArray(sampleSizes.sum())
        for (i in sampleSizes.indices) {
            val off = sampleSizes.take(i).sum()
            mdatData.fill(i.toByte(), off, off + sampleSizes[i])
        }

        fun buildWith(chunkOffsets: List<Long>): ByteArray {
            val ftyp = box("ftyp", concat("isom".toByteArray(), w32(0x200), "isomiso2avc1mp41".toByteArray()))
            if (!withMoov) return concat(ftyp, box("mdat", mdatData))
            val mvhd = box("mvhd", ByteArray(96).apply {
                val view = ByteBuffer.wrap(this).order(ByteOrder.BIG_ENDIAN)
                view.putInt(12, 1000) // timescale
                view.putInt(16, 10_000) // duration (10s)
            })
            val tkhd = box("tkhd", ByteArray(80))
            val mdhd = box("mdhd", ByteArray(24).apply {
                val view = ByteBuffer.wrap(this).order(ByteOrder.BIG_ENDIAN)
                view.putInt(12, 1000)
                view.putInt(16, 10_000)
            })
            val hdlr = box("hdlr", concat(ByteArray(8), "vide".toByteArray(), ByteArray(12), "VideoHandler\u0000".toByteArray()))
            val vmhd = box("vmhd", ByteArray(12))
            val stsd = box("stsd", concat(ByteArray(4), w32(1), sampleEntry(640, 360)))
            val stts = box("stts", ByteArray(16).apply {
                val view = ByteBuffer.wrap(this).order(ByteOrder.BIG_ENDIAN)
                view.putInt(4, 1) // entry count
                view.putInt(8, sampleSizes.size) // sample count
                view.putInt(12, 100) // delta (100ms)
            })
            val stsc = box("stsc", ByteArray(20).apply {
                val view = ByteBuffer.wrap(this).order(ByteOrder.BIG_ENDIAN)
                view.putInt(4, 1)
                view.putInt(8, 1) // first chunk
                view.putInt(12, samplesPerChunk) // samples per chunk
                view.putInt(16, 1)
            })
            val stszPayload = ByteBuffer.allocate(12 + sampleSizes.size * 4).order(ByteOrder.BIG_ENDIAN)
            stszPayload.putInt(0) // version/flags
            stszPayload.putInt(0) // fixed size (0 = per-sample)
            stszPayload.putInt(sampleSizes.size)
            for (size in sampleSizes) stszPayload.putInt(size)
            val stsz = box("stsz", stszPayload.array())
            val stcoPayload = ByteBuffer.allocate(8 + chunkCount * 4).order(ByteOrder.BIG_ENDIAN)
            stcoPayload.putInt(0)
            stcoPayload.putInt(chunkCount)
            for (off in chunkOffsets) stcoPayload.putInt(off.toInt())
            val stco = box("stco", stcoPayload.array())
            val stblChildren = mutableListOf(stsd, stts, stsc, stsz, stco)
            if (withStss) {
                val syncs = (1..100 step 10).toList()
                val stssPayload = ByteBuffer.allocate(8 + syncs.size * 4).order(ByteOrder.BIG_ENDIAN)
                stssPayload.putInt(0)
                stssPayload.putInt(syncs.size)
                for (s in syncs) stssPayload.putInt(s)
                stblChildren += box("stss", stssPayload.array())
            }
            val stbl = box("stbl", concat(*stblChildren.toTypedArray()))
            val minf = box("minf", concat(vmhd, stbl))
            val mdia = box("mdia", concat(mdhd, hdlr, minf))
            val trak = box("trak", concat(tkhd, mdia))
            val moovChildren = mutableListOf(mvhd, trak)
            if (withMvex) moovChildren += box("mvex", ByteArray(8))
            val moov = box("moov", concat(*moovChildren.toTypedArray()))
            return concat(ftyp, moov, box("mdat", mdatData))
        }

        // pass 1: zero offsets, just to measure the moov size
        if (!withMoov) return buildWith(emptyList())
        val probe = buildWith(List(chunkCount) { 0L })
        val moovBox = Mp4FrameLocator.findMoov(probe)!!
        val ftypSize = 8 + 4 + 4 + 16
        val mdatDataStart = ftypSize + moovBox.size.toInt() + 8
        val chunkSize = sampleSizes.take(10).sum()
        val offsets = List(chunkCount) { (mdatDataStart + it * chunkSize).toLong() }
        return buildWith(offsets)
    }

    /** where the mdat payload starts in a built file */
    fun mdatDataStart(file: ByteArray): Long {
        val moov = Mp4FrameLocator.findMoov(file)!!
        val ftyp = Mp4FrameLocator.findBox(file, "ftyp", 0, file.size.toLong())!!
        return ftyp.off + ftyp.size + moov.size + 8
    }
}
