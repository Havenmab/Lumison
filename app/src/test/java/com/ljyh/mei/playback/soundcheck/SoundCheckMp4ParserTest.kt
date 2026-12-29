package com.ljyh.mei.playback.soundcheck

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundCheckMp4ParserTest {
    private fun box(type: String, vararg bodies: ByteArray): ByteArray {
        val bodySize = bodies.sumOf { it.size }
        val out = ByteBuffer.allocate(8 + bodySize)
        out.putInt(8 + bodySize)
        out.put(type.toByteArray(StandardCharsets.ISO_8859_1))
        for (b in bodies) out.put(b)
        return out.array()
    }

    private fun fullBox(type: String, version: Int, flags: Int, vararg bodies: ByteArray): ByteArray {
        val vf = byteArrayOf(
            version.toByte(),
            ((flags ushr 16) and 0xFF).toByte(),
            ((flags ushr 8) and 0xFF).toByte(),
            (flags and 0xFF).toByte(),
        )
        return box(type, vf, *bodies)
    }

    private fun baseEntryV1(
        eqSetId: Int,
        downmixId: Int,
        drcSetId: Int,
        samplePeakRaw: Int,
        truePeakRaw: Int,
        measurements: List<Pair<Int, Int>>,
        version: Int = 1,
    ): ByteArray {
        val buf = ByteBuffer.allocate((if (version >= 1) 8 else 7) + measurements.size * 3)
        if (version >= 1) buf.put((eqSetId and 0x3f).toByte())
        buf.putShort(((downmixId shl 6) or (drcSetId and 0x3f)).toShort())
        val peaks = ((samplePeakRaw and 0xFFF) shl 12) or (truePeakRaw and 0xFFF)
        buf.put(((peaks ushr 16) and 0xFF).toByte())
        buf.put(((peaks ushr 8) and 0xFF).toByte())
        buf.put((peaks and 0xFF).toByte())
        buf.put(0x21.toByte()) // measurement system / reliability for TP
        buf.put(measurements.size.toByte())
        for ((def, value) in measurements) {
            buf.put(def.toByte())
            buf.put(value.toByte())
            buf.put(0x13.toByte())
        }
        return buf.array()
    }

    private fun loudnessBaseBox(type: String, version: Int, entries: List<ByteArray>): ByteArray {
        val bodies = ArrayList<ByteArray>()
        if (version >= 1) {
            bodies += byteArrayOf(entries.size.toByte())
        }
        bodies += entries
        return fullBox(type, version, 0, *bodies.toTypedArray())
    }

    private fun buildMoovWithLudt(): ByteArray {
        // Non-default EQSetID=5 entry first (program -5.0 LUFS, raw=(55.75-(-5))? compute: -57.75 + raw*0.25 = -5 -> raw=211),
        // default EQSetID=0/DownmixID=0/DRCSetID=0 second with Blinding Lights stereo tlou (-7.75, TP +1.1875).
        val nonDefault = baseEntryV1(5, 0, 0, 600, 600, listOf(1 to 211))
        val defaultTlou = baseEntryV1(
            0, 0, 0, 600, 602,
            listOf(6 to 20, 3 to 190, 1 to 200), // method 1 last -> must still find -7.75, ignore method 6/3
        )
        val tlou = loudnessBaseBox("tlou", 1, listOf(nonDefault, defaultTlou))
        // alou version 0 with program -6.75 (raw=204) and TP +2.28125 (raw=567).
        val defaultAlou = baseEntryV1(0, 0, 0, 570, 567, listOf(1 to 204), version = 0)
        val alou = loudnessBaseBox("alou", 0, listOf(defaultAlou))
        val ludt = box("ludt", tlou, alou)
        val udta = box("udta", ludt)
        return box("moov", udta)
    }

    private fun buildItunNormMoov(itunNorm: String): ByteArray {
        val mean = fullBox("mean", 0, 0, "com.apple.iTunes".toByteArray(StandardCharsets.UTF_8))
        val name = fullBox("name", 0, 0, "iTunNORM".toByteArray(StandardCharsets.UTF_8))
        val dataTypeLocale = byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0) // type 1 (UTF-8) + locale 0
        val data = box("data", dataTypeLocale, itunNorm.toByteArray(StandardCharsets.UTF_8))
        val freeform = box("----", mean, name, data)
        val hdlr = fullBox("hdlr", 0, 0, byteArrayOf(0, 0, 0, 0, 'm'.code.toByte(), 'd'.code.toByte(), 't'.code.toByte(), 'a'.code.toByte()))
        val meta = fullBox("meta", 0, 0, hdlr, box("ilst", freeform))
        return box("moov", box("udta", meta))
    }

    @Test fun parsesTlouAndAlouWithVersion1AndVersion0AndPreferredDefaultSet() {
        val ftyp = box("ftyp", "M4A ".toByteArray(StandardCharsets.ISO_8859_1), byteArrayOf(0, 0, 0, 0))
        val mp4 = ftyp + buildMoovWithLudt() + box("sidx", byteArrayOf(0, 0, 0, 0))
        val info = SoundCheckMp4Parser.parseLoudness(mp4)
        assertNotNull(info)
        assertEquals(-7.75f, info!!.main!!.programLoudnessDb, 1e-6f)
        assertEquals(1.1875f, info.main!!.truePeakDb!!, 1e-6f)
        assertEquals(-6.75f, info.album!!.programLoudnessDb, 1e-6f)
        assertEquals(2.28125f, info.album!!.truePeakDb!!, 1e-6f)

        // End-to-end: parsed values through ComputeLoudnessScalar give report's exact gains.
        val trackGainDb = SoundCheckMath.computeGainDb(info, adjustToAlbumLoudness = false)!!
        val albumGainDb = SoundCheckMath.computeGainDb(info, adjustToAlbumLoudness = true)!!
        assertEquals(-8.25, trackGainDb, 1e-5)
        assertEquals(-9.25, albumGainDb, 1e-5)
    }

    @Test fun truePeakRawZeroMeansAbsentNull() {
        val entry = baseEntryV1(0, 0, 0, 0, 0, listOf(1 to 160))
        val mp4 = box("moov", box("ludt", loudnessBaseBox("tlou", 1, listOf(entry)))) // direct moov/ludt fallback
        val info = SoundCheckMp4Parser.parseLoudness(mp4)
        assertNotNull(info)
        assertNull(info!!.main!!.truePeakDb)
        assertEquals(-17.75f, info.main!!.programLoudnessDb, 1e-5f)
    }

    @Test fun malformedCountNeverReadsOutOfBounds() {
        // Claim measurementCount=200 in only 3-byte body.
        val bad = byteArrayOf(
            0, // eqSetId
            0, 0, // dm/drc
            0, 0, 0, // peaks
            0x11, // ms/rel
            200.toByte(), // huge measurement count
            1, 200.toByte(), 0x13, // one real measurement (method 1, raw 200 -> -7.75)
        )
        val mp4 = box("moov", box("ludt", loudnessBaseBox("tlou", 1, listOf(bad))))
        val info = SoundCheckMp4Parser.parseLoudness(mp4)
        assertNotNull(info)
        assertEquals(-7.75f, info!!.main!!.programLoudnessDb, 1e-5f)
        assertNull(SoundCheckMp4Parser.parseLoudness(byteArrayOf(0, 0, 0, 8, 'f'.code.toByte(), 'r'.code.toByte(), 'e'.code.toByte(), 'e'.code.toByte())))
    }

    @Test fun parsesITunNormFromMetaFullBoxAndFreeformDataAtom() {
        // Sample from id3.org: 0x1E86 = 7814 coeff, peak 0x78FA = 30970.
        val raw = " 00001E86 00001E86 0000A2A3 0000A2A3 000006A6 000006A6 000078FA 000078FA 00000211 00000211"
        val mp4 = buildItunNormMoov(raw)
        val info = SoundCheckMp4Parser.parseLoudness(mp4)
        assertNotNull(info)
        assertEquals(0x1E86L, info!!.soundCheckInfo!!.avePerceivedPowerCoeff)
        assertEquals(0x78FAL, info.soundCheckInfo!!.peakAmplitude!!)
        assertTrue(info.main == null && info.album == null)
        assertTrue(info.hasAnyLoudnessData)

        val legacyOnly = SoundCheckLoudnessInfo(soundCheckInfo = info.soundCheckInfo)
        val gainDb = SoundCheckMath.computeGainDb(legacyOnly, adjustToAlbumLoudness = false)!!
        // coeff 7814 (> 1000 means louder than ref): P = -16 + 10*log10(7.814) = -7.07 LUFS,
        // target - P = -16 - (-7.07) = -8.93 dB -> floor(-8.93 + 0.5) = -9 dB.
        assertEquals(-9.0, gainDb, 1e-6)

        // Positive-gain case: coeff=500, peak=16384 (-6.02 dBFS peak) -> headroom ~5.02 dB -> +3.01 capped to +3.01 -> +3 dB.
        val positive = SoundCheckLoudnessInfo(soundCheckInfo = SoundCheckLegacyInfo(500, 16384))
        val posDb = SoundCheckMath.computeGainDb(positive, adjustToAlbumLoudness = false)!!
        assertEquals(3.0, posDb, 1e-6)
    }

    @Test fun itunNormStringParsingEdgeCases() {
        assertNull(SoundCheckMp4Parser.parseItunNormString(""))
        assertNull(SoundCheckMp4Parser.parseItunNormString("0000"))
        assertNull(SoundCheckMp4Parser.parseItunNormString("00000000 00000000 0000"))
        val ok = SoundCheckMp4Parser.parseItunNormString("0x000001F4 000001F4 0 0 0 0 00008000 00007FFF")
        assertNotNull(ok)
        assertEquals(500L, ok!!.avePerceivedPowerCoeff)
        assertEquals(0x8000L, ok.peakAmplitude!!)
    }

    @Test fun moovSnifferHandlesByteByByteAndIgnoresTrailingMdat() {
        val ftyp = box("ftyp", "M4A ".toByteArray(StandardCharsets.ISO_8859_1), byteArrayOf(0, 0, 0, 0))
        val prefix = ftyp + buildMoovWithLudt()
        val sniffer = SoundCheckMoovSniffer()
        var result: SoundCheckLoudnessInfo? = null
        for (b in prefix) {
            assertFalse(sniffer.isFinished)
            result = sniffer.feed(byteArrayOf(b), 0, 1)
            if (sniffer.isFinished) break
        }
        assertTrue(sniffer.isFinished)
        assertNotNull(result)
        assertEquals(-7.75f, result!!.main!!.programLoudnessDb, 1e-6f)
        // Subsequent reads must be no-ops.
        assertNull(sniffer.feed(byteArrayOf(0, 0, 0, 1), 0, 4))
    }

    @Test fun moovSnifferStopsOnMdatOrNonMp4WithoutBuffering() {
        val mdatFirst = box("ftyp", byteArrayOf(1, 2, 3, 4)) + box("mdat", byteArrayOf(1, 2, 3, 4, 5, 6))
        val s1 = SoundCheckMoovSniffer()
        assertNull(s1.feed(mdatFirst, 0, mdatFirst.size))
        assertTrue(s1.isFinished)

        val ogg = "OggS\u0000\u0002abcdefgh".toByteArray(StandardCharsets.ISO_8859_1)
        val s2 = SoundCheckMoovSniffer()
        assertNull(s2.feed(ogg, 0, ogg.size))
        assertTrue(s2.isFinished)
    }

    @Test fun albumPlayEventClassification() {
        assertTrue(SoundCheckPlayContext.isAlbumPlayEvent("source-applemusic-album-1713845538"))
        assertTrue(SoundCheckPlayContext.isAlbumPlayEvent("source-local-album-42"))
        assertTrue(SoundCheckPlayContext.isAlbumPlayEvent("local_album+1989", sourcePlaylistId = null))
        assertTrue(SoundCheckPlayContext.isAlbumPlayEvent(null, sourcePlaylistId = null, continuationAlbumId = "1713845538"))

        assertFalse(SoundCheckPlayContext.isAlbumPlayEvent("source-applemusic-playlist-pl.123"))
        assertFalse(SoundCheckPlayContext.isAlbumPlayEvent("source-applemusic-track-1488408568"))
        assertFalse(SoundCheckPlayContext.isAlbumPlayEvent("source-applemusic-artist-123"))
        assertFalse(SoundCheckPlayContext.isAlbumPlayEvent("library-liked"))
        assertFalse(SoundCheckPlayContext.isAlbumPlayEvent("source-applemusic-album-1713845538", sourcePlaylistId = "pl.123"))
        assertFalse(SoundCheckPlayContext.isAlbumPlayEvent("local_album", sourcePlaylistId = null))
        assertFalse(SoundCheckPlayContext.isAlbumPlayEvent(null))
    }
}
