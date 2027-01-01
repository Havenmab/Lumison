package com.ljyh.mei.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import com.ljyh.mei.data.model.metadata
import com.ljyh.mei.source.api.ProviderIds
import com.ljyh.mei.source.api.Track
import com.ljyh.mei.source.api.TrackRef
import com.ljyh.mei.source.core.SourceRouter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

private data class HydrationCandidate(val ref: TrackRef, val playbackId: String?)

/**
 * Fills in Apple `audioTraits` for queue entries that came from a store without them (history rows,
 * pre-trait snapshots, library rows). Catalog ids are batched in one request; library rows need their
 * own catalog-twin lookup, so only the start/next positions are fetched there.
 */
@UnstableApi
internal suspend fun hydrateAppleAudioTraits(
    items: List<MediaItem>,
    sourceRouter: SourceRouter?,
    startIndex: Int,
): List<MediaItem> {
    val router = sourceRouter ?: return items
    val candidates = items.mapIndexedNotNull { _, item ->
        val metadata = item.metadata ?: return@mapIndexedNotNull null
        if (metadata.trackRef.providerId != ProviderIds.APPLE_MUSIC || metadata.audioTraits.isNotEmpty()) {
            return@mapIndexedNotNull null
        }
        HydrationCandidate(metadata.trackRef, metadata.playbackId)
    }
    if (candidates.isEmpty()) return items
    val hydrated = withContext(Dispatchers.IO) {
        val found = mutableMapOf<TrackRef, Track>()
        val batchRefs = linkedSetOf<TrackRef>()
        val libraryByPlayback = mutableMapOf<String, MutableList<TrackRef>>()
        for (candidate in candidates) {
            if (candidate.ref.trackId.all { it in '0'..'9' }) {
                batchRefs.add(candidate.ref)
            } else {
                val playbackId = candidate.playbackId?.takeIf { it.all { ch -> ch in '0'..'9' } } ?: continue
                val catalogRef = TrackRef(ProviderIds.APPLE_MUSIC, playbackId)
                batchRefs.add(catalogRef)
                libraryByPlayback.getOrPut(playbackId) { mutableListOf() }.add(candidate.ref)
            }
        }
        if (batchRefs.isNotEmpty()) {
            val fetched = try {
                withTimeoutOrNull(6_000L) { router.getTracks(batchRefs.toList()) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            fetched.orEmpty().forEach { track ->
                val libraryRefs = libraryByPlayback[track.ref.trackId]
                if (libraryRefs != null) {
                    libraryRefs.forEach { libraryRef ->
                        found[libraryRef] = track.copy(ref = libraryRef, playbackId = track.playbackId ?: track.ref.trackId)
                    }
                }
                found[track.ref] = track
            }
        }
        for (index in items.indices.filter { it == startIndex || it == startIndex + 1 }) {
            val metadata = items.getOrNull(index)?.metadata ?: continue
            val ref = metadata.trackRef
            if (ref.providerId != ProviderIds.APPLE_MUSIC || metadata.audioTraits.isNotEmpty()) continue
            if (ref.trackId.all { it in '0'..'9' } || ref in found) continue
            val track = try {
                withTimeoutOrNull(3_000L) { router.getTrack(ref) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (track != null) found[ref] = track
        }
        found
    }
    if (hydrated.isEmpty()) return items
    Timber.tag("AppleTraitHydration").d("hydrated %d of %d Apple items", hydrated.size, candidates.size)
    return items.map { item ->
        val metadata = item.metadata
        val track = metadata?.let { hydrated[it.trackRef] }
        if (metadata == null || track == null) item
        else item.buildUpon().setTag(metadata.copy(audioTraits = track.audioTraits, playbackId = track.playbackId)).build()
    }
}
