package com.ljyh.mei.playback.soundcheck

import android.os.Handler
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.ljyh.mei.data.model.metadata
import com.ljyh.mei.source.api.ProviderIds
import com.ljyh.mei.source.api.TrackRefCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Binds one physical ExoPlayer deck's current MediaItem to its [SoundCheckSlotState].
 *
 * Each deck owns an independent controller and processor; promoting standby during AutoMix simply
 * makes the other deck audible and its slot state already holds that deck's current item's loudness.
 */
@OptIn(UnstableApi::class)
class DeckSoundCheckController(
    private val deck: ExoPlayer,
    private val slotState: SoundCheckSlotState,
    private val repository: SoundCheckLoudnessRepository,
    private val scope: CoroutineScope,
    private val albumPlayEventProvider: () -> Boolean,
    private val qualityProvider: suspend (String) -> String,
) : Player.Listener {
    private val handler = Handler(deck.applicationLooper)
    private var refreshGeneration = 0L
    private var released = false

    private val loudnessListener = SoundCheckLoudnessCache.Listener { appleTrackId, mediaId ->
        if (released) return@Listener
        val current = deck.currentMediaItem ?: return@Listener
        val currentAppleId = appleTrackIdOf(current)
        val relevant = (mediaId != null && mediaId == current.mediaId) ||
            (appleTrackId != null && appleTrackId == currentAppleId)
        if (relevant) {
            handler.post { if (!released) refresh() }
        }
    }

    init {
        deck.addListener(this)
        repository.cache.addListener(loudnessListener)
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        refresh()
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        refresh()
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        refresh()
    }

    /** Re-reads current deck item on the deck's application looper and updates slot state. */
    fun refresh() {
        if (released) return
        if (handler.looper.thread != Thread.currentThread()) {
            handler.post { refresh() }
            return
        }
        val generation = ++refreshGeneration
        val item = deck.currentMediaItem
        if (item == null || !isMusicItem(item)) {
            slotState.loudness = null
            slotState.adjustToAlbumLoudness = false
            return
        }
        val appleTrackId = appleTrackIdOf(item)
        val mediaId = item.mediaId
        val adjustAlbum = albumPlayEventProvider()

        // Immediate memory hit applies synchronously on item change (often before first PCM flush).
        slotState.loudness = repository.lookupMemoryQuick(appleTrackId, mediaId)
        slotState.adjustToAlbumLoudness = adjustAlbum

        scope.launch {
            val quality = runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { qualityProvider(mediaId) }
            }.getOrNull()
            val best = repository.lookupBest(appleTrackId, quality, mediaId)
            if (!released && generation == refreshGeneration) {
                slotState.loudness = best
                slotState.adjustToAlbumLoudness = adjustAlbum
            }
        }
    }

    fun release() {
        if (released) return
        released = true
        deck.removeListener(this)
        repository.cache.removeListener(loudnessListener)
        handler.removeCallbacksAndMessages(null)
    }

    private fun isMusicItem(item: MediaItem): Boolean {
        val meta = item.metadata
        if (meta?.isPodcast == true || meta?.isLiveRadio == true || meta?.stationStream != null ||
            meta?.appleWidevine == true) return false
        return true
    }

    private fun appleTrackIdOf(item: MediaItem): String? {
        val ref = item.metadata?.trackRef ?: TrackRefCodec.decode(item.mediaId)
        return ref?.takeIf { it.providerId == ProviderIds.APPLE_MUSIC }?.trackId
    }
}
