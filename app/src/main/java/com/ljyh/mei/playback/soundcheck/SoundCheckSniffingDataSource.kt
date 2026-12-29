package com.ljyh.mei.playback.soundcheck

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/**
 * Passive DataSource decorator that extracts embedded loudness (`ludt` / `iTunNORM`) from the first
 * `moov` box flowing from position 0 to ExoPlayer — covering fully disk-cached items, landed `.m4a`
 * files, local files and progressive MP4 URLs without any extra network or file I/O.
 *
 * Bytes are forwarded unmodified (`ByteArray` copy only into a small bounded [SoundCheckMoovSniffer]).
 */
@OptIn(UnstableApi::class)
class SoundCheckSniffingDataSource(
    private val upstream: DataSource,
    private val onParsed: (mediaId: String?, loudness: SoundCheckLoudnessInfo) -> Unit,
) : DataSource {
    private var mediaId: String? = null
    private var sniffer: SoundCheckMoovSniffer? = null

    override fun open(dataSpec: DataSpec): Long {
        val openedLength = upstream.open(dataSpec)
        mediaId = dataSpec.key
        sniffer = if (dataSpec.position == 0L && openedLength != 0L) SoundCheckMoovSniffer() else null
        return openedLength
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = upstream.read(buffer, offset, length)
        val currentSniffer = sniffer
        if (count > 0 && currentSniffer != null) {
            val parsed = currentSniffer.feed(buffer, offset, count)
            if (currentSniffer.isFinished) {
                sniffer = null
                if (parsed != null) {
                    runCatching { onParsed(mediaId, parsed) }
                }
            }
        }
        return count
    }

    override fun getUri(): Uri? = upstream.uri

    override fun close() {
        sniffer = null
        upstream.close()
    }

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val onParsed: (mediaId: String?, loudness: SoundCheckLoudnessInfo) -> Unit,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            SoundCheckSniffingDataSource(upstreamFactory.createDataSource(), onParsed)
    }
}
