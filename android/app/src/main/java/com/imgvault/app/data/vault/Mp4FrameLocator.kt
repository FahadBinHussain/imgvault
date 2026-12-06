package com.imgvault.app.data.vault

/**
 * Minimal ISO-BMFF (MP4) locator + rebuilder — a port of
 * `nextgen-extension/src/utils/mp4MinFrame.js` (2.12.88).
 *
 * A preview is a spec of a moment: it needs ONE frame, not the movie. This
 * parses just enough of `moov` (mvhd/mdhd/hdlr/stts/stsc/stco/stsz/stss) to
 * compute the absolute byte range of the frame nearest a target time, so the
 * caller range-fetches ~100 KB instead of the whole blob. It then rebuilds a
 * tiny valid MP4 around that single sample (original stsd copied verbatim —
 * it carries the SPS/PPS the decoder needs).
 *
 * Scope is deliberately narrow and LOUD on anything it doesn't understand:
 * fragmented MP4 (moof/traf), missing sample tables, or an absent moov all
 * return null. No fallback to "download everything" — a preview that can't
 * be located cheaply fails visibly rather than silently pulling 143 MiB.
 *
 * Pure Kotlin — no Android APIs — so the locator is pinned by JVM unit
 * tests (`Mp4FrameLocatorTest`), not by a live vault video.
 */
object Mp4FrameLocator {

    /** candidate positions, in order — the middle first, never frame 0 */
    val CANDIDATE_RATIOS = listOf(0.5, 0.25, 0.75)

    /** a frame passes the "usable" test when it is neither black nor a flat fade */
    const val MIN_MEAN_LUMA = 18.0
    const val MIN_LUMA_SD = 8.0

    /** a single compressed video sample is never anywhere near this big */
    const val MAX_SAMPLE_BYTES = 4 * 1024 * 1024

    /** a moov bigger than this is not a normal video — the search window stops here */
    const val MOOV_MAX_WINDOW_BYTES = 32 * 1024 * 1024

    /** one box inside a window */
    data class Box(
        val type: String,
        val off: Long,
        val size: Long,
        val hdr: Int,
        val dataOff: Long,
        val dataEnd: Long,
    )

    /** everything the rebuilder needs for one frame */
    data class FrameInfo(
        val offset: Long,
        val size: Int,
        val timescale: Long,
        val sampleDuration: Long,
        val stsdBytes: ByteArray,
        val width: Int,
        val height: Int,
    )

    private fun u16(bytes: ByteArray, off: Long): Int =
        ((bytes[off.toInt()].toInt() and 0xFF) shl 8) or
            (bytes[(off + 1).toInt()].toInt() and 0xFF)

    private fun u32(bytes: ByteArray, off: Long): Long {
        val o = off.toInt()
        return ((bytes[o].toLong() and 0xFF) shl 24) or
            ((bytes[o + 1].toLong() and 0xFF) shl 16) or
            ((bytes[o + 2].toLong() and 0xFF) shl 8) or
            (bytes[o + 3].toLong() and 0xFF)
    }

    private fun u64(bytes: ByteArray, off: Long): Long =
        (u32(bytes, off) shl 32) or u32(bytes, off + 4)

    private fun typeAt(bytes: ByteArray, off: Long): String {
        val o = off.toInt()
        return String(bytes, o + 4, 4, Charsets.US_ASCII)
    }

    /**
     * Iterate boxes within [start, end). Handles 64-bit sizes (size == 1,
     * header grows to 16) and the "extends to end of file" size (size == 0).
     */
    fun iterBoxes(bytes: ByteArray, start: Long, end: Long): List<Box> {
        val out = mutableListOf<Box>()
        var off = start
        while (off + 8 <= end) {
            var size = u32(bytes, off)
            val type = typeAt(bytes, off)
            var hdr = 8
            if (size == 1L) {
                size = u64(bytes, off + 8)
                hdr = 16
            } else if (size == 0L) {
                size = end - off
            }
            if (size < hdr) break
            out += Box(type, off, size, hdr, off + hdr, minOf(off + size, end))
            off += size
        }
        return out
    }

    /**
     * Find a box of [type] in [start, end), searching nested boxes too.
     * Depth-first, first match in document order — a lookup scoped to a
     * parent's data range still returns the direct child when one exists
     * (it comes first), but a deep box like stco (moov>trak>mdia>minf>stbl)
     * is found as well. Terminates: every recursion is a strictly smaller
     * byte range.
     */
    fun findBox(bytes: ByteArray, type: String, start: Long, end: Long): Box? {
        for (b in iterBoxes(bytes, start, end)) {
            if (b.type == type) return b
            findBox(bytes, type, b.dataOff, b.dataEnd)?.let { return it }
        }
        return null
    }

    /**
     * Locate the movie metadata box in a window known to contain it.
     *
     * The window is NOT guaranteed to start on a box boundary: the head read
     * starts at byte 0 (ftyp first, so it is aligned), but a TAIL read starts
     * at an arbitrary offset — mid-box — and a strict box walk from offset 0
     * of that slice parses garbage and silently misses moov entirely. So
     * instead of walking boxes, scan for a plausible moov header (4-byte
     * size + 'moov') and VALIDATE it by checking it actually holds mvhd +
     * trak. The mvhd/trak requirement makes a false positive on random
     * compressed video data effectively impossible.
     *
     * A moov whose declared size runs past the end of the window is
     * TRUNCATED: prefer a COMPLETE moov; accept a truncated one only when
     * nothing better exists (the caller treats a truncated moov as "grow
     * the window", never as a parseable one).
     */
    fun findMoov(bytes: ByteArray, start: Long = 0, end: Long = bytes.size.toLong()): Box? {
        var truncated: Box? = null
        var off = start
        while (off + 8 <= end) {
            val o = off.toInt()
            if (bytes[o + 4] != 0x6d.toByte() || bytes[o + 5] != 0x6f.toByte() ||
                bytes[o + 6] != 0x6f.toByte() || bytes[o + 7] != 0x76.toByte()
            ) {
                off += 1
                continue
            }
            var size = u32(bytes, off)
            var hdr = 8
            if (size == 1L) {
                size = u64(bytes, off + 8)
                hdr = 16
            } else if (size == 0L) {
                size = end - off
            }
            if (size < hdr) {
                off += 1
                continue
            }
            val dataOff = off + hdr
            val dataEnd = minOf(off + size, end)
            if (dataEnd - dataOff < 16) {
                off += 1
                continue
            }
            var hasMvhd = false
            var hasTrak = false
            for (b in iterBoxes(bytes, dataOff, dataEnd)) {
                if (b.type == "mvhd") hasMvhd = true
                else if (b.type == "trak") hasTrak = true
            }
            if (!hasMvhd || !hasTrak) {
                off += 1
                continue
            }
            val box = Box("moov", off, size, hdr, dataOff, dataEnd)
            if (off + size > end) {
                // truncated — remember it but keep looking for a complete one
                if (truncated == null) truncated = box
                off += 1
                continue
            }
            return box
        }
        return truncated
    }

    /**
     * Identify the container from the first bytes of the plaintext. The
     * locator below only speaks ISO-BMFF; Matroska/WebM is EBML and has no
     * moov at all, so detecting it up front avoids a pointless head+tail
     * search.
     */
    fun detectContainer(bytes: ByteArray): String {
        if (bytes.size < 8) return "unknown"
        val type = String(bytes, 4, 4, Charsets.US_ASCII)
        if (type == "ftyp") return "iso-bmff"
        // EBML header magic — Matroska (.mkv) and WebM share it.
        if (bytes[0] == 0x1a.toByte() && bytes[1] == 0x45.toByte() &&
            bytes[2] == 0xdf.toByte() && bytes[3] == 0xa3.toByte()
        ) return "matroska"
        return "unknown"
    }

    /** true when the moov carries an mvex — fragmented MP4, samples live in moof */
    fun isFragmented(moovBytes: ByteArray, moov: Box): Boolean =
        findBox(moovBytes, "mvex", moov.dataOff, moov.dataEnd) != null

    private data class SttsEntry(val count: Long, val delta: Long)

    private fun parseStts(bytes: ByteArray, box: Box): List<SttsEntry> {
        val count = u32(bytes, box.dataOff + 4)
        val out = mutableListOf<SttsEntry>()
        var p = box.dataOff + 8
        for (i in 0 until count) {
            if (p + 8 > box.dataEnd) break
            out += SttsEntry(u32(bytes, p), u32(bytes, p + 4))
            p += 8
        }
        return out
    }

    private data class Stsz(val fixed: Long, val count: Long, val sizes: LongArray?)

    private fun parseStsz(bytes: ByteArray, box: Box): Stsz {
        val fixed = u32(bytes, box.dataOff + 4)
        val count = u32(bytes, box.dataOff + 8)
        if (fixed != 0L) return Stsz(fixed, count, null)
        val sizes = LongArray(count.toInt())
        var p = box.dataOff + 12
        for (i in 0 until count) {
            if (p + 4 > box.dataEnd) break
            sizes[i.toInt()] = u32(bytes, p)
            p += 4
        }
        return Stsz(0, count, sizes)
    }

    private data class StscEntry(val firstChunk: Long, val samplesPerChunk: Long)

    private fun parseStsc(bytes: ByteArray, box: Box): List<StscEntry> {
        val count = u32(bytes, box.dataOff + 4)
        val out = mutableListOf<StscEntry>()
        var p = box.dataOff + 8
        for (i in 0 until count) {
            if (p + 12 > box.dataEnd) break
            out += StscEntry(u32(bytes, p), u32(bytes, p + 4))
            p += 12
        }
        return out
    }

    private fun parseStco(bytes: ByteArray, box: Box): LongArray {
        val is64 = box.type == "co64"
        val count = u32(bytes, box.dataOff + 4)
        val out = LongArray(count.toInt())
        var p = box.dataOff + 8
        val step = if (is64) 8L else 4L
        for (i in 0 until count) {
            if (p + step > box.dataEnd) break
            out[i.toInt()] = if (is64) u64(bytes, p) else u32(bytes, p)
            p += step
        }
        return out
    }

    private fun parseStss(bytes: ByteArray, box: Box?): List<Long>? {
        if (box == null) return null
        val count = u32(bytes, box.dataOff + 4)
        val out = mutableListOf<Long>()
        var p = box.dataOff + 8
        for (i in 0 until count) {
            if (p + 4 > box.dataEnd) break
            out += u32(bytes, p)
            p += 4
        }
        return out
    }

    private fun sampleSize(stsz: Stsz, sampleNo: Long): Long {
        if (stsz.fixed != 0L) return stsz.fixed
        val sizes = stsz.sizes ?: return 0
        if (sampleNo in 1..sizes.size) return sizes[(sampleNo - 1).toInt()]
        return 0
    }

    /** map a tick (track timescale) to a 1-based sample index via stts */
    private fun sampleIndexAtTick(stts: List<SttsEntry>, tick: Long): Long {
        var idx = 1L
        var t = 0L
        for (e in stts) {
            val span = e.count * e.delta
            if (t + span >= tick && e.delta > 0) {
                return idx + maxOf(0L, (tick - t) / e.delta)
            }
            t += span
            idx += e.count
        }
        return maxOf(1L, idx - 1)
    }

    /** map a 1-based sample index to its absolute byte range via stsc + stco */
    private fun sampleByteRange(
        stsc: List<StscEntry>,
        stco: LongArray,
        stsz: Stsz,
        sampleIdx: Long,
    ): Pair<Long, Long>? {
        if (stsc.isEmpty() || stco.isEmpty()) return null
        var sampleNo = 1L
        for (g in stsc.indices) {
            val firstChunk = stsc[g].firstChunk
            val lastChunk = if (g + 1 < stsc.size) stsc[g + 1].firstChunk - 1 else stco.size.toLong()
            val perChunk = maxOf(1L, stsc[g].samplesPerChunk)
            for (c in firstChunk..lastChunk) {
                val chunkIdx = (c - 1).toInt()
                if (chunkIdx >= stco.size) return null
                var offset = stco[chunkIdx]
                for (k in 0 until perChunk) {
                    val size = sampleSize(stsz, sampleNo)
                    if (sampleNo == sampleIdx) return offset to size
                    offset += size
                    sampleNo += 1
                }
            }
        }
        return null
    }

    /**
     * Parse the first video track out of moov and locate the sync frame
     * nearest `ratio` of the track duration. Returns null (loudly, via the
     * caller's log) on fragmented MP4, missing tables, or an implausible
     * sample size — never a range that would make the caller fetch tens of
     * MiB for a "frame".
     */
    fun locateVideoFrame(moovBytes: ByteArray, ratio: Double = 0.5): FrameInfo? {
        val moov = findMoov(moovBytes) ?: return null
        if (isFragmented(moovBytes, moov)) return null

        var mvhd: Box? = null
        val traks = mutableListOf<Box>()
        for (b in iterBoxes(moovBytes, moov.dataOff, moov.dataEnd)) {
            if (b.type == "mvhd") mvhd = b
            else if (b.type == "trak") traks += b
        }
        mvhd ?: return null
        val mvhdVer = moovBytes[mvhd.dataOff.toInt()].toInt()
        val timescale = u32(moovBytes, mvhd.dataOff + if (mvhdVer == 0) 12 else 20)
        val duration = if (mvhdVer == 0) u32(moovBytes, mvhd.dataOff + 16)
        else u64(moovBytes, mvhd.dataOff + 24)

        for (trak in traks) {
            val mdia = findBox(moovBytes, "mdia", trak.dataOff, trak.dataEnd) ?: continue
            val hdlr = findBox(moovBytes, "hdlr", mdia.dataOff, mdia.dataEnd) ?: continue
            val handler = String(moovBytes, (hdlr.dataOff + 8).toInt(), 4, Charsets.US_ASCII)
            if (handler != "vide") continue

            val mdhd = findBox(moovBytes, "mdhd", mdia.dataOff, mdia.dataEnd) ?: continue
            val minf = findBox(moovBytes, "minf", mdia.dataOff, mdia.dataEnd) ?: continue
            val stbl = findBox(moovBytes, "stbl", minf.dataOff, minf.dataEnd) ?: continue

            val stsd = findBox(moovBytes, "stsd", stbl.dataOff, stbl.dataEnd) ?: continue
            val stts = findBox(moovBytes, "stts", stbl.dataOff, stbl.dataEnd) ?: continue
            val stsc = findBox(moovBytes, "stsc", stbl.dataOff, stbl.dataEnd) ?: continue
            val stsz = findBox(moovBytes, "stsz", stbl.dataOff, stbl.dataEnd) ?: continue
            val stco = findBox(moovBytes, "stco", stbl.dataOff, stbl.dataEnd)
                ?: findBox(moovBytes, "co64", stbl.dataOff, stbl.dataEnd)
                ?: continue

            val mdhdVer = moovBytes[mdhd.dataOff.toInt()].toInt()
            val ts = u32(moovBytes, mdhd.dataOff + if (mdhdVer == 0) 12 else 20)
                .takeIf { it != 0L } ?: timescale
            val dur = if (mdhdVer == 0) u32(moovBytes, mdhd.dataOff + 16)
            else u64(moovBytes, mdhd.dataOff + 24)
            val trackDur = if (dur != 0L) dur else duration

            val targetTick = minOf(trackDur, maxOf(0L, Math.round(trackDur * ratio)))
            val sttsArr = parseStts(moovBytes, stts)
            var idx = sampleIndexAtTick(sttsArr, targetTick)
            if (idx < 1) idx = 1

            // Prefer a sync sample (keyframe) at or before the target so the
            // frame decodes standalone — a P-frame without its references
            // renders nothing.
            val stss = parseStss(moovBytes, findBox(moovBytes, "stss", stbl.dataOff, stbl.dataEnd))
            if (!stss.isNullOrEmpty()) {
                var sync = 0L
                for (s in stss) {
                    if (s <= idx) sync = s else break
                }
                if (sync > 0) idx = sync
            }

            val stszParsed = parseStsz(moovBytes, stsz)
            if (stszParsed.count == 0L) continue
            val range = sampleByteRange(parseStsc(moovBytes, stsc), parseStco(moovBytes, stco), stszParsed, idx)
                ?: continue
            if (range.second <= 0) continue
            if (range.second > MAX_SAMPLE_BYTES) {
                // A "sample" this big means the moov parse is garbage (false
                // positive in video data, or a moov truncated by the read
                // window whose tables ran into unrelated bytes). Reject it
                // loudly instead of guessing.
                continue
            }

            // stsd payload: [version/flags 4][entry_count 4][entries...] —
            // copy the first sample entry verbatim; it carries avcC
            // (SPS/PPS). The visual sample entry puts width/height at
            // +32/+34 within the entry.
            val stsdCount = u32(moovBytes, stsd.dataOff + 4)
            if (stsdCount < 1) continue
            val entryOff = stsd.dataOff + 8
            val entrySize = u32(moovBytes, entryOff)
            if (entrySize < 16 || entryOff + entrySize > stsd.dataEnd) continue
            val stsdBytes = moovBytes.copyOfRange(entryOff.toInt(), (entryOff + entrySize).toInt())
            val width = u16(moovBytes, entryOff + 32)
            val height = u16(moovBytes, entryOff + 34)

            // Per-sample delta for the rebuilt single-frame timeline.
            val base = if (trackDur != 0L) trackDur else ts
            val sampleDuration = maxOf(1L, Math.round(base.toDouble() / maxOf(1L, stszParsed.count)))

            return FrameInfo(
                offset = range.first,
                size = range.second.toInt(),
                timescale = ts,
                sampleDuration = sampleDuration,
                stsdBytes = stsdBytes,
                width = width,
                height = height,
            )
        }
        return null
    }

    private fun w32(arr: ByteArray, off: Int, v: Long) {
        arr[off] = ((v ushr 24) and 0xFF).toByte()
        arr[off + 1] = ((v ushr 16) and 0xFF).toByte()
        arr[off + 2] = ((v ushr 8) and 0xFF).toByte()
        arr[off + 3] = (v and 0xFF).toByte()
    }

    private fun ascii(str: String): ByteArray = str.toByteArray(Charsets.US_ASCII)

    private fun box(type: String, payload: ByteArray): ByteArray {
        val buf = ByteArray(8 + payload.size)
        w32(buf, 0, (8 + payload.size).toLong())
        buf.set(4, ascii(type))
        buf.set(8, payload)
        return buf
    }

    private fun ByteArray.set(off: Int, src: ByteArray) {
        src.copyInto(this, off)
    }

    private fun u32Box(v: Long): ByteArray {
        val p = ByteArray(4)
        w32(p, 0, v)
        return p
    }

    private fun concat(parts: List<ByteArray>): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var off = 0
        for (p in parts) {
            p.copyInto(out, off)
            off += p.size
        }
        return out
    }

    private val MATRIX = byteArrayOf(
        0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 64, 0, 0, 0, 0,
    )

    /**
     * Rebuild a minimal but valid MP4 holding exactly one video sample. The
     * original stsd entry is embedded unchanged; the sample tables describe
     * a 1-frame, 1-chunk movie, and stco is patched (by box scan, not hand
     * math) to point into our own mdat.
     */
    fun buildSingleFrameMp4(info: FrameInfo, sampleBytes: ByteArray): ByteArray {
        val timescale = info.timescale
        val sampleDuration = info.sampleDuration
        val w = if (info.width != 0) info.width else 640
        val h = if (info.height != 0) info.height else 360

        val ftyp = box(
            "ftyp",
            concat(listOf(ascii("isom"), u32Box(0x200), ascii("isomiso2avc1mp41"))),
        )

        // mvhd v0: version/flags(4) creation(4) modification(4) timescale(4)
        // duration(4) rate(4) volume(2) reserved(10) matrix(36)
        // predefined(24) next_track_ID(4) = 96-byte payload.
        val mvhd = box("mvhd", ByteArray(96).apply {
            w32(this, 12, if (timescale != 0L) timescale else 1000)
            w32(this, 16, if (sampleDuration != 0L) sampleDuration else 1)
            w32(this, 20, 0x00010000) // rate 1.0
            this[24] = 0x01; this[25] = 0x00 // volume 1.0
            MATRIX.copyInto(this, 32)
            w32(this, 92, 2) // next_track_id
        })

        // tkhd v0: version/flags(4) creation(4) modification(4) track_ID(4)
        // reserved(4) duration(4) reserved(8) volume(2) reserved(2)
        // matrix(36) width(4) height(4) = 80-byte payload.
        val tkhd = box("tkhd", ByteArray(80).apply {
            w32(this, 0, 0x0003) // enabled + in_movie
            w32(this, 12, 1) // track_id
            w32(this, 20, if (sampleDuration != 0L) sampleDuration else 1) // duration
            this[32] = 0x01; this[33] = 0x00 // volume 1.0
            MATRIX.copyInto(this, 36)
            w32(this, 72, (w shl 16).toLong()) // width 16.16
            w32(this, 76, (h shl 16).toLong()) // height 16.16
        })

        // mdhd v0: version/flags(4) creation(4) modification(4) timescale(4)
        // duration(4) language(2) pre_defined(2) = 24-byte payload.
        val mdhd = box("mdhd", ByteArray(24).apply {
            w32(this, 12, if (timescale != 0L) timescale else 1000)
            w32(this, 16, if (sampleDuration != 0L) sampleDuration else 1)
            this[20] = 0x55; this[21] = 0xc4.toByte() // und
        })

        // hdlr layout is [version/flags 4][pre_defined 4][handler_type 4]
        // [reserved 12] — handler_type sits at payload offset 8, NOT 4.
        val hdlr = box(
            "hdlr",
            concat(listOf(ByteArray(8), ascii("vide"), ByteArray(12), ascii("VideoHandler\u0000"))),
        )

        val vmhd = box("vmhd", ByteArray(12))

        val stsd = box("stsd", concat(listOf(ByteArray(4), u32Box(1), info.stsdBytes)))
        val stts = box("stts", ByteArray(16).apply {
            w32(this, 4, 1) // entry count
            w32(this, 8, 1) // sample count
            w32(this, 12, if (sampleDuration != 0L) sampleDuration else 1) // delta
        })
        val stsc = box("stsc", ByteArray(20).apply {
            w32(this, 4, 1) // entry count
            w32(this, 8, 1) // first chunk
            w32(this, 12, 1) // samples per chunk
            w32(this, 16, 1) // sample description index
        })
        val stsz = box("stsz", ByteArray(12).apply {
            w32(this, 4, sampleBytes.size.toLong())
            w32(this, 8, 1)
        })
        val stco = box("stco", concat(listOf(ByteArray(4), u32Box(1), u32Box(0))))

        val stbl = box("stbl", concat(listOf(stsd, stts, stsc, stsz, stco)))
        val minf = box("minf", concat(listOf(vmhd, stbl)))
        val mdia = box("mdia", concat(listOf(mdhd, hdlr, minf)))
        val trak = box("trak", concat(listOf(tkhd, mdia)))
        val moov = box("moov", concat(listOf(mvhd, trak)))

        val file = concat(listOf(ftyp, moov, box("mdat", sampleBytes)))

        // Patch stco to point just past the mdat header. Located by walking
        // the box tree rather than summing header sizes by hand.
        val moovBox = findBox(file, "moov", 0, file.size.toLong())
        val trakBox = moovBox?.let { findBox(file, "trak", it.dataOff, it.dataEnd) }
        val mdiaBox = trakBox?.let { findBox(file, "mdia", it.dataOff, it.dataEnd) }
        val minfBox = mdiaBox?.let { findBox(file, "minf", it.dataOff, it.dataEnd) }
        val stblBox = minfBox?.let { findBox(file, "stbl", it.dataOff, it.dataEnd) }
        val coBox = stblBox?.let { findBox(file, "stco", it.dataOff, it.dataEnd) }
        if (coBox != null) {
            w32(file, (coBox.dataOff + 8).toInt(), (ftyp.size + moov.size + 8).toLong())
        }

        return file
    }
}
