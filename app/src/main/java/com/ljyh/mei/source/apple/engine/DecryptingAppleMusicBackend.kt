package com.ljyh.mei.source.apple.engine

import com.ljyh.mei.source.api.AudioResource
import com.ljyh.mei.source.api.CachePolicy
import com.ljyh.mei.source.api.TrackRef
import com.ljyh.mei.source.apple.AppleMusicBackend
import com.ljyh.mei.source.apple.web.WebAppleMusicBackend
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The Apple Music seam with its catalogue half unchanged and its playback half served by the
 * Hiro-backed streaming engine.
 *
 * Playback is streamed: one HLS segment is fetched and decrypted in Kotlin at a time, so a track
 * starts after its first segment. The decrypted fMP4 bytes are served from the app's own stream
 * cache (see [AppleStreaming]); no Apple or Cadence native library is involved.
 */
@Singleton
class DecryptingAppleMusicBackend @Inject constructor(
    private val catalog: WebAppleMusicBackend,
    private val streaming: AppleStreaming,
) : AppleMusicBackend by catalog {
    /**
     * The rungs a person can ask for. Which of them a track really has is the master playlist's
     * business: the engine serves the highest one at or below what was asked for, and the resource
     * reports the rendition it chose.
     */
    override suspend fun availableQualities(ref: TrackRef): List<String> = QUALITIES

    /**
     * A decoder rejection means the bytes themselves are unusable; the same segments must not be served
     * again, before or after a restart.
     */
    override suspend fun discardCachedPlayback(ref: TrackRef) {
        streaming.discardCachedPlayback(playableRef(ref).trackId)
    }

    override suspend fun prepare(
        ref: TrackRef,
        quality: String,
        onProgress: (Float) -> Unit,
    ): AudioResource {
        onProgress(0f)
        val prepared = streaming.prepare(ref.trackId, quality)
        onProgress(1f)
        return AudioResource(
            uri = prepared.uri,
            quality = prepared.quality,
            contentId = ref.trackId,
            // The container is sniffed from the bytes; a guess here would only mislead the extractor.
            mimeType = null,
            cachePolicy = CachePolicy.NO_STORE,
        )
    }

    /** Only the streaming URIs this engine produced are accepted. */
    override fun accepts(resource: AudioResource): Boolean = streaming.isStreaming(resource.uri)

    private companion object {
        val QUALITIES = listOf(AppleCatalog.RUNG_HIGH, AppleCatalog.RUNG_LOSSLESS, AppleCatalog.RUNG_HIRES)
    }
}
