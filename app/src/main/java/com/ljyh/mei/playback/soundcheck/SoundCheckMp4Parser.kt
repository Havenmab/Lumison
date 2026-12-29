package com.ljyh.mei.playback.soundcheck

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-JVM ISO-BMFF parser for embedded loudness metadata in MP4 / fMP4 init segments:
 *
 *  - `moov/udta/ludt` (ISO/IEC 14496-12 §12.2.7 Audio Stream Loudness box), children:
 *      - `tlou` TrackLoudnessInfo -> main loudness parameters (`tlou` -> `main`)
 *      - `alou` AlbumLoudnessInfo -> album loudness parameters (`alou` -> `album`)
 *  - `moov/udta/meta/ilst/----` (`mean` = com.apple.iTunes, `name` = iTunNORM) -> `sound check info`
 *
 * `ludt` layout per LoudnessBaseBox (cross-checked against Eyevinn/mp4ff `lou.go` and ISO 23003-4):
 *   FullBox version+flags (4 bytes)
 *   if version >= 1: loudnessInfoType(2 bits)|loudnessBaseCount(6 bits) (1 byte); else count = 1
 *   per loudnessBase:
 *     if version >= 1: EQSetID low 6 bits (1 byte)
 *     DownmixID(10 bits)|DRCSetID(6 bits) (2 bytes BE)
 *     BsSamplePeakLevel(12 bits)|BsTruePeakLevel(12 bits) (3 bytes BE)
 *     MeasurementSystemForTP(4 bits)|ReliabilityForTP(4 bits) (1 byte)
 *     MeasurementCount (1 byte), then per measurement 3 bytes: methodDefinition, methodValue, sys/rel
 *
 * dB conversion (report SoundCheck-ios27.2.1.md §3.1):
 *   true peak dBTP = 20 - raw * 0.03125 (raw = 0 means unmeasured -> absent -> -144 dB default)
 *   method 1 (program loudness) dB = -57.75 + raw * 0.25
 */
object SoundCheckMp4Parser {
    private const val MAX_BASE_COUNT = 256
    private const val METHOD_PROGRAM_LOUDNESS = 1

    internal class Box(val type: String, val start: Int, val end: Int)

    fun parseLoudness(mp4Bytes: ByteArray): SoundCheckLoudnessInfo? =
        parseLoudness(mp4Bytes, mp4Bytes.size)

    fun parseLoudness(mp4Bytes: ByteArray, length: Int): SoundCheckLoudnessInfo? {
        val limit = length.coerceIn(0, mp4Bytes.size)
        val b = ByteBuffer.wrap(mp4Bytes, 0, limit).order(ByteOrder.BIG_ENDIAN)
        val moov = topLevelChildren(b, limit).firstOrNull { it.type == "moov" } ?: return null
        return parseMoovBody(b, moov)
    }

    /** Parses a standalone `moov` box (including its 8/16-byte box header). */
    fun parseMoovBox(moovBox: ByteArray): SoundCheckLoudnessInfo? {
        val b = ByteBuffer.wrap(moovBox).order(ByteOrder.BIG_ENDIAN)
        val box = readBoxHeader(b, 0, b.limit()) ?: return null
        if (box.type != "moov") return null
        return parseMoovBody(b, box)
    }

    private fun parseMoovBody(b: ByteBuffer, moov: Box): SoundCheckLoudnessInfo? {
        val moovKids = children(b, moov.start, moov.end)
        val udta = moovKids.firstOrNull { it.type == "udta" }
        val ludt = (udta?.let { u -> children(b, u.start, u.end).firstOrNull { it.type == "ludt" } })
            ?: findFirstDescendant(b, moov, "ludt", depth = 0)

        var main: SoundCheckItuLoudness? = null
        var album: SoundCheckItuLoudness? = null
        if (ludt != null) {
            val ludtKids = children(b, ludt.start, ludt.end)
            main = parseLoudnessBaseBoxes(b, ludtKids.filter { it.type == "tlou" })
            album = parseLoudnessBaseBoxes(b, ludtKids.filter { it.type == "alou" })
        }

        val legacy = parseItunNorm(b, moov)
        val info = SoundCheckLoudnessInfo(
            main = main,
            album = album,
            soundCheckInfo = legacy,
        )
        return info.takeIf { it.hasAnyLoudnessData }
    }

    private data class BaseCandidate(
        val params: SoundCheckItuLoudness,
        val eqSetId: Int,
        val downmixId: Int,
        val drcSetId: Int,
    )

    private fun parseLoudnessBaseBoxes(b: ByteBuffer, boxes: List<Box>): SoundCheckItuLoudness? {
        if (boxes.isEmpty()) return null
        val all = ArrayList<BaseCandidate>()
        for (box in boxes) {
            all += parseSingleBaseBox(b, box)
        }
        // ISO metadata sets default to EQSetID=0 / DownmixID=0 / DRCSetID=0 (unmodified mix).
        val preferred = all.firstOrNull { it.eqSetId == 0 && it.downmixId == 0 && it.drcSetId == 0 }
            ?: all.firstOrNull()
        return preferred?.params
    }

    private fun parseSingleBaseBox(b: ByteBuffer, box: Box): List<BaseCandidate> {
        var p = box.start
        if (p + 4 > box.end) return emptyList()
        val version = b.get(p).toInt() and 0xFF
        p += 4 // FullBox version (1) + flags (3)
        val count: Int
        if (version >= 1) {
            if (p + 1 > box.end) return emptyList()
            val typeAndCount = b.get(p).toInt() and 0xFF
            p += 1
            val infoType = (typeAndCount ushr 6) and 0x3
            if (infoType != 0) return emptyList()
            count = (typeAndCount and 0x3f).coerceAtMost(MAX_BASE_COUNT)
        } else {
            count = 1
        }

        val out = ArrayList<BaseCandidate>(count)
        repeat(count) {
            val entryStart = p
            // Minimum entry bytes after optional EQSetID byte: 2 (dm/drc) + 3 (peaks) + 1 (ms/rel) + 1 (count) = 7.
            val headerBytes = if (version >= 1) 8 else 7
            if (p + headerBytes > box.end) {
                p = entryStart
                return@repeat
            }
            val eqSetId = if (version >= 1) (b.get(p++).toInt() and 0xFF and 0x3f) else 0
            val dmDrc = u16(b, p)
            p += 2
            val downmixId = dmDrc ushr 6
            val drcSetId = dmDrc and 0x3f
            val peaks = u24(b, p)
            p += 3
            val truePeakRaw = peaks and 0x0FFF
            p += 1 // measurementSystemForTP (high nibble) + reliabilityForTP (low nibble)
            val measurementCount = b.get(p++).toInt() and 0xFF
            var programRaw: Int? = null
            var m = 0
            while (m < measurementCount && p + 3 <= box.end) {
                val methodDef = b.get(p).toInt() and 0xFF
                val methodVal = b.get(p + 1).toInt() and 0xFF
                p += 3
                if (methodDef == METHOD_PROGRAM_LOUDNESS && programRaw == null) {
                    programRaw = methodVal
                }
                m++
            }
            if (programRaw != null) {
                // Exact binary fractions: -57.75 = -231/4, 0.25 = 1/4; 20 and 0.03125 = 1/32.
                val loudnessDb = -57.75f + programRaw * 0.25f
                val truePeakDb = if (truePeakRaw != 0) 20.0f - truePeakRaw * 0.03125f else null
                out += BaseCandidate(
                    params = SoundCheckItuLoudness(loudnessDb, truePeakDb),
                    eqSetId = eqSetId,
                    downmixId = downmixId,
                    drcSetId = drcSetId,
                )
            }
        }
        return out
    }

    private fun parseItunNorm(b: ByteBuffer, moov: Box): SoundCheckLegacyInfo? {
        val metaBoxes = ArrayList<Box>()
        fun collectMeta(parent: Box) {
            for (child in children(b, parent.start, parent.end)) {
                if (child.type == "meta") metaBoxes += child
            }
        }
        val udta = children(b, moov.start, moov.end).firstOrNull { it.type == "udta" }
        if (udta != null) collectMeta(udta)
        collectMeta(moov) // moov/meta/ilst layout variant

        for (meta in metaBoxes) {
            // `meta` is a FullBox: its children start after 4 bytes of version/flags.
            if (meta.start + 4 > meta.end) continue
            val ilsts = children(b, meta.start + 4, meta.end).filter { it.type == "ilst" }
            for (ilst in ilsts) {
                for (item in children(b, ilst.start, ilst.end)) {
                    if (item.type != "----") continue
                    var mean: String? = null
                    var name: String? = null
                    val dataPayloads = ArrayList<String>()
                    for (field in children(b, item.start, item.end)) {
                        when (field.type) {
                            "mean" -> mean = readFullBoxUtf8(b, field, extraHeaderBytes = 4)
                            "name" -> name = readFullBoxUtf8(b, field, extraHeaderBytes = 4)
                            "data" -> {
                                // data FullBox: version/flags (4) + type_indicator (4) = 8 bytes before UTF-8.
                                readFullBoxUtf8(b, field, extraHeaderBytes = 8)?.let { dataPayloads += it }
                            }
                        }
                    }
                    if (!name.equals("iTunNORM", ignoreCase = true)) continue
                    if (mean != null && mean != "com.apple.iTunes") continue
                    for (payload in dataPayloads) {
                        parseItunNormString(payload)?.let { return it }
                    }
                }
            }
        }
        return null
    }

    private fun readFullBoxUtf8(b: ByteBuffer, box: Box, extraHeaderBytes: Int): String? {
        val start = box.start + extraHeaderBytes
        if (start > box.end) return null
        val len = box.end - start
        if (len == 0) return ""
        val bytes = ByteArray(len)
        val dup = b.duplicate().order(ByteOrder.BIG_ENDIAN)
        dup.position(start)
        dup.get(bytes, 0, len)
        return String(bytes, StandardCharsets.UTF_8).trim { it == '\u0000' || it.isWhitespace() }
    }

    /** Parses the 5 L/R hex pairs: 0/1 = ave perceived power coeff (x1000), 6/7 = sample peak (32767 FS). */
    fun parseItunNormString(raw: String): SoundCheckLegacyInfo? {
        val tokens = raw.trim().split(Regex("[\\s,]+")).filter { it.isNotEmpty() }
        if (tokens.size < 2) return null
        val words = tokens.map { tok ->
            val clean = tok.removePrefix("0x").removePrefix("0X")
            if (clean.isEmpty()) return null
            clean.toLongOrNull(16) ?: return null
        }
        val coeff = maxOf(words[0], words[1])
        if (coeff <= 0L) return null
        val peak = if (words.size >= 8) maxOf(words[6], words[7]).takeIf { it > 0L } else null
        return SoundCheckLegacyInfo(avePerceivedPowerCoeff = coeff, peakAmplitude = peak)
    }

    private fun u16(b: ByteBuffer, at: Int): Int = ((b.get(at).toInt() and 0xFF) shl 8) or (b.get(at + 1).toInt() and 0xFF)
    private fun u24(b: ByteBuffer, at: Int): Int =
        (u16(b, at) shl 8) or (b.get(at + 2).toInt() and 0xFF)

    private fun readBoxHeader(b: ByteBuffer, at: Int, limit: Int): Box? {
        if (at + 8 > limit) return null
        var size = (b.getInt(at).toLong() and 0xFFFFFFFFL)
        var header = 8
        if (size == 1L) {
            if (at + 16 > limit) return null
            size = b.getLong(at + 8)
            header = 16
        }
        val type = String(
            byteArrayOf(b.get(at + 4), b.get(at + 5), b.get(at + 6), b.get(at + 7)),
            StandardCharsets.ISO_8859_1,
        )
        val boxEnd = if (size == 0L) limit.toLong() else at.toLong() + size
        if (size != 0L && size < header) return null
        if (boxEnd > limit.toLong() || boxEnd > Int.MAX_VALUE.toLong()) return null
        return Box(type, at + header, boxEnd.toInt())
    }

    private fun children(b: ByteBuffer, from: Int, to: Int): List<Box> {
        val out = ArrayList<Box>()
        var at = from
        val limit = to.coerceAtMost(b.limit())
        while (at + 8 <= limit) {
            val box = readBoxHeader(b, at, limit) ?: break
            out += box
            val next = box.end
            if (next <= at) break
            at = next
        }
        return out
    }

    private fun topLevelChildren(b: ByteBuffer, limit: Int): List<Box> = children(b, 0, limit)

    private val containerTypes = setOf(
        "moov", "trak", "mdia", "minf", "stbl", "dinf", "udta", "mvex", "moof", "traf", "edts", "ludt",
    )

    private fun findFirstDescendant(b: ByteBuffer, parent: Box, type: String, depth: Int): Box? {
        if (depth > 6) return null
        val kids = children(b, parent.start, parent.end)
        kids.firstOrNull { it.type == type }?.let { return it }
        for (kid in kids) {
            if (kid.type in containerTypes) {
                findFirstDescendant(b, kid, type, depth + 1)?.let { return it }
            }
        }
        return null
    }
}

/**
 * Incremental top-level box sniffer for bytes passing through a playback DataSource at position 0.
 * Buffers only leading non-`moov` headers and the `moov` box itself (capped at [maxMoovBytes]), stops
 * immediately on `mdat` / `moof` or non-MP4 headers, and never issues extra I/O.
 */
class SoundCheckMoovSniffer(private val maxMoovBytes: Int = DEFAULT_MAX_MOOV_BYTES) {
    private var buffer = ByteArray(64 * 1024)
    private var size = 0
    var isFinished: Boolean = false
        private set

    fun feed(source: ByteArray, offset: Int, count: Int): SoundCheckLoudnessInfo? {
        if (isFinished || count <= 0) return null
        val room = maxMoovBytes - size
        if (room <= 0) {
            isFinished = true
            return null
        }
        val toCopy = minOf(count, room)
        if (size + toCopy > buffer.size) {
            var newCap = buffer.size
            while (newCap < size + toCopy) newCap = (newCap * 2).coerceAtMost(maxMoovBytes)
            buffer = buffer.copyOf(newCap)
        }
        System.arraycopy(source, offset, buffer, size, toCopy)
        size += toCopy
        val result = tryExtract()
        if (!isFinished && size >= maxMoovBytes) {
            isFinished = true
        }
        return result
    }

    private fun tryExtract(): SoundCheckLoudnessInfo? {
        val b = ByteBuffer.wrap(buffer, 0, size).order(ByteOrder.BIG_ENDIAN)
        var at = 0
        while (at + 8 <= size) {
            var boxSize = b.getInt(at).toLong() and 0xFFFFFFFFL
            var header = 8
            if (boxSize == 1L) {
                if (at + 16 > size) return null
                boxSize = b.getLong(at + 8)
                header = 16
            }
            val type = String(
                byteArrayOf(buffer[at + 4], buffer[at + 5], buffer[at + 6], buffer[at + 7]),
                StandardCharsets.ISO_8859_1,
            )
            // Non-MP4 stream (e.g. OggS / fLaC / ID3) or garbage size.
            if (!type.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }) {
                isFinished = true
                return null
            }
            if (boxSize != 0L && boxSize < header) {
                isFinished = true
                return null
            }
            if (type == "moov") {
                val totalMoov = if (boxSize == 0L) return null else boxSize
                if (totalMoov > maxMoovBytes.toLong()) {
                    isFinished = true
                    return null
                }
                val endLong = at.toLong() + totalMoov
                if (endLong > size.toLong()) return null // moov not fully arrived yet
                val moovBytes = buffer.copyOfRange(at, endLong.toInt())
                isFinished = true
                return SoundCheckMp4Parser.parseMoovBox(moovBytes)
            }
            // Before `moov`, only allow leading header/metadata boxes; anything else means moov is
            // at the end of a large progressive file (mdat/moof) or this is not an MP4 stream.
            if (type !in LEADING_BOXES) {
                isFinished = true
                return null
            }
            if (boxSize == 0L) {
                isFinished = true
                return null
            }
            val next = at.toLong() + boxSize
            if (next > size.toLong()) return null // leading box header not fully buffered yet
            at = next.toInt()
        }
        return null
    }

    companion object {
        const val DEFAULT_MAX_MOOV_BYTES = 8 * 1024 * 1024
        private val LEADING_BOXES = setOf("ftyp", "free", "skip", "wide", "pdin")
    }
}
