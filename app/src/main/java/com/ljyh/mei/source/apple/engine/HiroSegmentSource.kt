package com.ljyh.mei.source.apple.engine

import android.content.Context
import app.cadence.backend.engine.media.Http
import app.cadence.backend.engine.stream.HlsSegment
import app.cadence.backend.engine.stream.SegmentSource
import java.io.IOException
import timber.log.Timber

/**
 * Streaming [SegmentSource] backed by Hiro's Kotlin protocol output instead of the native FairPlay
 * bridge: segments are fetched over the shared CDN client and decrypted in Kotlin by [HiroMp4Decrypt],
 * with content keys exchanged by [HiroEngine] and cached per `(adamId, keyUri)`.
 *
 * The constructor takes the [Context] the cache owner holds (for symmetry with the old native source
 * and future on-disk caches); [HiroEngine] already owns all account and network state.
 */
internal class HiroSegmentSource(
    @Suppress("UNUSED_PARAMETER") private val context: Context,
    private val engine: HiroEngine,
) : SegmentSource {
    private val decrypt = HiroMp4Decrypt(
        contentKey = { adamId, keyUri -> engine.contentKey(adamId, keyUri) },
        defaultIv = { adamId, keyUri -> engine.contentKeyDefaultIv(adamId, keyUri) },
        log = { Timber.tag(TAG).d(it) },
    )

    /** The shared first-segment key: the first media segment of every track is under it. */
    fun warmUp() {
        decrypt.prepareKey(0L, PREFETCH_KEY)
    }

    override fun fetch(url: String, offset: Long?, length: Long?): ByteArray = try {
        Http.bytes(url, offset, length)
    } catch (first: IOException) {
        // One retry covers the transient resolver/route failures seen on mobile data.
        Thread.sleep(250)
        Http.bytes(url, offset, length)
    }

    override fun clearInit(originalInit: ByteArray): ByteArray = decrypt.clearInit(originalInit)

    override fun clear(trackId: String, segment: HlsSegment, originalInit: ByteArray, encrypted: ByteArray): ByteArray =
        decrypt.clear(trackId, segment.keyUri, originalInit, encrypted)

    override fun prepare(trackId: String, segment: HlsSegment) {
        decrypt.prepareKey(trackId, segment.keyUri)
    }

    private companion object {
        const val TAG = "AppleMusicEngine"
        const val PREFETCH_KEY = "skd://itunes.apple.com/P000000000/s1/e1"
    }
}
