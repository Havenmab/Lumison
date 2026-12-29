package com.ljyh.mei.playback.soundcheck

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundCheckLoudnessCacheTest {

    private fun box(type: String, body: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(8 + body.size)
        b.putInt(8 + body.size).put(type.toByteArray(StandardCharsets.ISO_8859_1)).put(body)
        return b.array()
    }

    private fun sampleLudtMp4(programRaw: Int, truePeakRaw: Int): ByteArray {
        // version 1 tlou, count 1
        val entry = ByteArray(8 + 3)
        entry[0] = 0 // eqSetId
        entry[1] = 0; entry[2] = 0 // dm/drc
        val peaks = (500 shl 12) or truePeakRaw
        entry[3] = ((peaks ushr 16) and 0xFF).toByte()
        entry[4] = ((peaks ushr 8) and 0xFF).toByte()
        entry[5] = (peaks and 0xFF).toByte()
        entry[6] = 0x11
        entry[7] = 1 // measurement count
        entry[8] = 1 // methodDefinition = 1 (program)
        entry[9] = programRaw.toByte()
        entry[10] = 0x11
        val tlouBody = byteArrayOf(1, 0, 0, 0, 1) + entry // version/flags + type/count(1) + entry
        val ludt = box("ludt", box("tlou", tlouBody))
        val moov = box("moov", box("udta", ludt))
        return box("ftyp", byteArrayOf(1, 2, 3, 4)) + moov + box("sidx", byteArrayOf(0, 0))
    }

    @Test fun memoryAndDiskRoundTripPreservesNullableFields() {
        val dir = Files.createTempDirectory("sc-cache-test").toFile()
        try {
            val c1 = SoundCheckLoudnessCache(diskDir = dir)
            val info = SoundCheckLoudnessInfo(
                main = SoundCheckItuLoudness(-7.75f, 1.1875f),
                album = SoundCheckItuLoudness(-6.75f, null),
            )
            c1.storeAppleQuality("123", "lossless+atmos", info, fingerprint = "fp123", persistSynchronously = true)
            assertEquals(info, c1.appleQualityMemory("123", "lossless+atmos"))
            assertEquals(info, c1.appleLatestMemory("123"))

            val infoNullMainTp = info.copy(main = info.main!!.copy(truePeakDb = null))
            c1.storeAppleQuality("456", "high", infoNullMainTp, persistSynchronously = true)

            // Fresh cache instance over same directory must load identical data from disk.
            val c2 = SoundCheckLoudnessCache(diskDir = dir)
            assertNull(c2.appleQualityMemory("123", "lossless+atmos"))
            assertEquals(info, c2.lookupAppleQualityDisk("123", "lossless+atmos"))
            assertEquals(infoNullMainTp, c2.lookupAppleQualityDisk("456", "high"))
            assertEquals(null, c2.lookupAppleQualityDisk("456", "high")!!.album!!.truePeakDb ?: null) // album tp present 2.28
            assertEquals(info, c2.lookupFingerprint("fp123"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun mediaIdStoreAndListenersWork() {
        val dir = Files.createTempDirectory("sc-cache-mid").toFile()
        try {
            val cache = SoundCheckLoudnessCache(diskDir = dir)
            val events = mutableListOf<Pair<String?, String?>>()
            val listener = SoundCheckLoudnessCache.Listener { t, m -> events += (t to m) }
            cache.addListener(listener)
            val info = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-9f, -1f))
            cache.storeMediaId("media-1", info, persistSynchronously = true)
            assertEquals(info, cache.mediaIdMemory("media-1"))
            assertEquals(listOf<Pair<String?, String?>>(null to "media-1"), events)

            cache.removeListener(listener)
            cache.storeMediaId("media-2", info, persistSynchronously = true)
            // Re-storing identical metadata for the same key does not notify listeners again (dedup).
            cache.storeMediaId("media-2", info, persistSynchronously = true)
            assertEquals(1, events.size)

            val fresh = SoundCheckLoudnessCache(diskDir = dir)
            assertEquals(info, fresh.lookupMediaIdDisk("media-1"))
        } finally {
            dir.deleteRecursively()
        }
    }


    /**
     * Builds a bare DataSpec without invoking android.net.Uri (which throws Stub! on plain JVM and
     * returns null on AGP mockable android.jar). Reflection writes public fields directly.
     */
    private fun bareDataSpec(key: String?, position: Long): DataSpec {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val spec = allocate.invoke(theUnsafe, DataSpec::class.java) as DataSpec
        val keyField = DataSpec::class.java.getField("key")
        unsafeClass.getMethod("putObject", Any::class.java, Long::class.javaPrimitiveType, Any::class.java)
            .invoke(theUnsafe, spec, unsafeClass.getMethod("objectFieldOffset", java.lang.reflect.Field::class.java).invoke(theUnsafe, keyField), key)
        unsafeClass.getMethod("putLong", Any::class.java, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            .invoke(theUnsafe, spec, unsafeClass.getMethod("objectFieldOffset", java.lang.reflect.Field::class.java).invoke(theUnsafe, DataSpec::class.java.getField("position")), position)
        unsafeClass.getMethod("putLong", Any::class.java, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            .invoke(theUnsafe, spec, unsafeClass.getMethod("objectFieldOffset", java.lang.reflect.Field::class.java).invoke(theUnsafe, DataSpec::class.java.getField("length")), -1L)
        return spec
    }

    private class FakeDataSource(private val bytes: ByteArray) : DataSource {
        private var pos = 0
        override fun open(dataSpec: DataSpec): Long {
            pos = dataSpec.position.toInt()
            return (bytes.size - pos).toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= bytes.size) return -1
            val n = minOf(length, bytes.size - pos)
            System.arraycopy(bytes, pos, buffer, offset, n)
            pos += n
            return n
        }
        override fun getUri(): Uri? = null
        override fun close() {}
        override fun addTransferListener(transferListener: TransferListener) {}
    }

    @Test fun sniffingDataSourceForwardsBytesUnchangedAndEmitsLoudnessOnce() {
        val mp4 = sampleLudtMp4(programRaw = 200, truePeakRaw = 602) // -7.75 LUFS, TP +1.1875
        // Pad with trailing bytes beyond moov so stream is larger than moov.
        val full = mp4 + ByteArray(4096) { (it % 251).toByte() }
        val received = ArrayList<Byte>()
        val parsedList = ArrayList<Pair<String?, SoundCheckLoudnessInfo>>()
        val ds = SoundCheckSniffingDataSource(FakeDataSource(full)) { id, info -> parsedList += (id to info) }
        val spec = bareDataSpec(key = "media-xyz", position = 0L)
        ds.open(spec)
        val buf = ByteArray(37) // awkward chunk size to exercise incremental sniffer
        while (true) {
            val n = ds.read(buf, 0, buf.size)
            if (n <= 0) break
            for (i in 0 until n) received += buf[i]
        }
        ds.close()
        assertEquals(full.size, received.size)
        assertTrue(full.indices.all { full[it] == received[it] })
        assertEquals(1, parsedList.size)
        assertEquals("media-xyz", parsedList[0].first)
        assertEquals(-7.75f, parsedList[0].second.main!!.programLoudnessDb, 1e-5f)
        assertEquals(1.1875f, parsedList[0].second.main!!.truePeakDb!!, 1e-5f)
    }

    @Test fun sniffingDataSourceSkipsNonZeroStartPosition() {
        val mp4 = sampleLudtMp4(programRaw = 200, truePeakRaw = 602)
        val parsed = ArrayList<SoundCheckLoudnessInfo>()
        val ds = SoundCheckSniffingDataSource(FakeDataSource(mp4)) { _, info -> parsed += info }
        val spec = bareDataSpec(key = "m", position = 120L)
        ds.open(spec)
        val buf = ByteArray(1024)
        while (ds.read(buf, 0, buf.size) > 0) { /* drain */ }
        ds.close()
        assertTrue(parsed.isEmpty())
        assertNotNull(spec)
    }
}
