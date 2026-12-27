package com.ljyh.mei.playback.automix

import androidx.media3.datasource.DataSource
import java.util.concurrent.locks.ReentrantLock

/**
 * Random-access byte reader over already-opened ExoPlayer [DataSource] instances for
 * MediaExtractor's MediaDataSource. Sequential reads reuse the open stream; non-sequential
 * reads close and reopen at the requested byte position.
 *
 * [close] never waits on slow network I/O locks: it marks closed and closes the active handle so a
 * blocked read aborts promptly. Reads serialize on [ioLock] with interruptible locking so
 * runInterruptible cancellation wakes them.
 */
internal class RandomAccessByteReader(
    /** Opens a fresh DataSource at byte position; returns it and its remaining length (or -1). */
    private val openSource: (position: Long) -> Pair<DataSource, Long>,
) {
    private val stateLock = Object()
    private val ioLock = ReentrantLock()

    private var active: DataSource? = null
    private var activeLength: Long = -1L
    private var nextPosition: Long = -1L
    private var eof: Boolean = false
    private var cachedSize: Long = -1L
    private var closed: Boolean = false

    private fun isClosed(): Boolean = synchronized(stateLock) { closed }

    private fun setActive(source: DataSource, length: Long, position: Long) {
        var old: DataSource? = null
        synchronized(stateLock) {
            if (active !== source) old = active
            active = source
            activeLength = length
            nextPosition = position
            eof = false
        }
        try { old?.close() } catch (_: Exception) {}
    }

    private fun dropActive(source: DataSource) {
        var toClose: DataSource? = null
        synchronized(stateLock) {
            if (active === source) {
                toClose = source
                active = null
            }
        }
        try { toClose?.close() } catch (_: Exception) {}
    }

    fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (isClosed()) return -1
        if (size <= 0) return 0
        if (offset < 0 || offset.toLong() + size > buffer.size) return -1

        try {
            ioLock.lockInterruptibly()
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            return -1
        }
        try {
            if (isClosed()) return -1
            val current: DataSource
            val reuse = synchronized(stateLock) {
                active != null && !eof && position == nextPosition
            }
            if (reuse) {
                current = synchronized(stateLock) { active!! }
            } else {
                val (opened, len) = openSource(position)
                if (isClosed()) {
                    try { opened.close() } catch (_: Exception) {}
                    return -1
                }
                setActive(opened, len, position)
                current = opened
            }

            var total = 0
            while (total < size) {
                if (isClosed()) return if (total > 0) total else -1
                val n = try {
                    current.read(buffer, offset + total, size - total)
                } catch (error: Exception) {
                    dropActive(current)
                    break
                }
                if (n <= 0) {
                    synchronized(stateLock) { if (active === current) eof = true }
                    break
                }
                total += n
                nextPosition += n.toLong()
            }
            return if (total > 0) total else -1
        } catch (error: Exception) {
            return -1
        } finally {
            ioLock.unlock()
        }
    }

    fun size(): Long {
        synchronized(stateLock) { if (cachedSize > 0L) return cachedSize }
        try {
            ioLock.lockInterruptibly()
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            return -1L
        }
        try {
            synchronized(stateLock) { if (cachedSize > 0L) return cachedSize }
            val (probe, length) = openSource(0L)
            try {
                if (length > 0L) {
                    synchronized(stateLock) { cachedSize = length }
                }
                return length
            } finally {
                try { probe.close() } catch (_: Exception) {}
            }
        } catch (error: Exception) {
            return -1L
        } finally {
            ioLock.unlock()
        }
    }

    fun close() {
        val toClose: DataSource?
        synchronized(stateLock) {
            if (closed) return
            closed = true
            toClose = active
            active = null
        }
        try { toClose?.close() } catch (_: Exception) {}
    }
}
