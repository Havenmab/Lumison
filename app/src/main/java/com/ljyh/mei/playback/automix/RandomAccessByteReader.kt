package com.ljyh.mei.playback.automix

import androidx.media3.datasource.DataSource

/**
 * Random-access byte reader over already-opened ExoPlayer [DataSource] instances for
 * MediaExtractor's MediaDataSource. Sequential reads reuse the open stream; non-sequential
 * reads close and reopen at the requested byte position. All methods are synchronized because
 * MediaExtractor can invoke MediaDataSource callbacks from native threads concurrently.
 */
internal class RandomAccessByteReader(
    /** Opens a fresh DataSource at byte position; returns it and its total length (or -1 unknown). */
    private val openSource: (position: Long) -> Pair<DataSource, Long>,
) {
    private var active: DataSource? = null
    private var activeLength: Long = -1L
    private var nextPosition: Long = -1L
    private var eof: Boolean = false
    private var cachedSize: Long = -1L
    private var closed: Boolean = false

    private fun closeActive() {
        try {
            active?.close()
        } catch (_: Exception) {
        }
        active = null
        eof = false
    }

    private fun openAt(position: Long) {
        closeActive()
        val (source, length) = openSource(position)
        active = source
        activeLength = length
        nextPosition = position
        eof = false
    }

    @Synchronized
    fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || size <= 0) return 0
        if (offset < 0 || offset.toLong() + size > buffer.size) return -1
        return try {
            val current = if (active != null && !eof && position == nextPosition) {
                active!!
            } else {
                openAt(position)
                active!!
            }
            var total = 0
            while (total < size) {
                val n = try {
                    current.read(buffer, offset + total, size - total)
                } catch (error: Exception) {
                    if (total == 0) return -1 else break
                }
                if (n <= 0) {
                    eof = true
                    break
                }
                total += n
                nextPosition += n.toLong()
            }
            if (total > 0) total else -1
        } catch (error: Exception) {
            closeActive()
            -1
        }
    }

    @Synchronized
    fun size(): Long {
        if (cachedSize > 0L) return cachedSize
        // Total byte size of a random-access source = open(0)'s remaining length (when positioned
        // at 0), cached once probed. Probe uses its own handle so active playback is untouched.
        if (active != null && nextPosition == 0L && activeLength > 0L) {
            cachedSize = activeLength
            return cachedSize
        }
        return try {
            val (probe, length) = openSource(0L)
            try {
                cachedSize = if (length > 0L) length else -1L
            } finally {
                try { probe.close() } catch (_: Exception) {}
            }
            cachedSize
        } catch (error: Exception) {
            -1L
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        closeActive()
    }
}
