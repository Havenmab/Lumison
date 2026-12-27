package com.ljyh.mei.playback.automix

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import org.junit.Assert.assertEquals
import org.junit.Test

class RandomAccessByteReaderTest {
    private class MemorySource(private val data: ByteArray) : BaseDataSource(false) {
        private var pos = 0
        private var open = false
        var closedCount = 0
        override fun getUri(): Uri? = null
        override fun open(dataSpec: DataSpec): Long = openAt(dataSpec.position)
        fun openAt(p: Long): Long {
            pos = p.toInt()
            open = true
            return (data.size - pos).toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!open || pos >= data.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, data.size - pos)
            System.arraycopy(data, pos, buffer, offset, n)
            pos += n
            return n
        }
        override fun close() { open = false; closedCount++ }
    }

    @Test
    fun sequentialReadsReuseAndSeekReopensAtRequestedOffset() {
        val data = ByteArray(1000) { (it % 251).toByte() }
        var opens = 0
        var lastOpenedPos = -1L
        val sources = mutableListOf<MemorySource>()
        val reader = RandomAccessByteReader { position ->
            opens++
            lastOpenedPos = position
            MemorySource(data).also { sources.add(it) }.let { m -> m.openAt(position); m to data.size.toLong() }
        }
        val b1 = ByteArray(100)
        assertEquals(100, reader.readAt(0L, b1, 0, 100))
        assertEquals(1, opens)
        val b2 = ByteArray(50)
        assertEquals(50, reader.readAt(100L, b2, 0, 50))
        assertEquals(1, opens) // sequential reused the open source
        val b3 = ByteArray(32)
        assertEquals(32, reader.readAt(500L, b3, 0, 32))
        assertEquals(2, opens)
        assertEquals(500L, lastOpenedPos)
        for (i in 0 until 32) assertEquals(data[500 + i], b3[i])
        assertEquals(1000L, reader.size())
        // EOF read returns -1 cleanly.
        val tail = ByteArray(64)
        assertEquals(20, reader.readAt(980L, tail, 0, 64))
        reader.close()
        // After close, non-zero reads must return -1 (EOF), never 0 (which loops MediaExtractor).
        assertEquals(-1, reader.readAt(0L, ByteArray(16), 0, 16))
    }
}
