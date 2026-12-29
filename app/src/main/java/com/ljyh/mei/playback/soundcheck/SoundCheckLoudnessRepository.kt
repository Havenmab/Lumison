package com.ljyh.mei.playback.soundcheck

import android.content.Context
import app.cadence.backend.engine.media.Http
import app.cadence.backend.engine.stream.HlsMedia
import com.ljyh.mei.source.api.ProviderIds
import com.ljyh.mei.source.api.TrackRefCodec
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Process-wide Sound Check loudness metadata provider. Shared by:
 *  - AppleStreamDataSource (parses exact rendition init `head` synchronously before returning open())
 *  - SoundCheckSniffingDataSource (passively sniffs moov from cached/local/progressive playback bytes)
 *  - Per-deck DeckSoundCheckController (looks up by trackId/quality/mediaId).
 *
 * Never blocks playback on extra network requests: `head` parsing and fingerprint cache hits are
 * synchronous local CPU/memory work; only when init `head` has no loudness box does a background
 * daemon thread fetch the (unencrypted) HLS init segment once.
 */
@Singleton
class SoundCheckLoudnessRepository @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val tag = "SoundCheck"
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "sound-check-meta").apply { isDaemon = true }
    }
    private val inFlightLock = Any()
    private val inFlightInitKeys = HashSet<String>()

    val cache: SoundCheckLoudnessCache = SoundCheckLoudnessCache(
        diskDir = File(context.cacheDir, "sound-check-loudness"),
        log = { msg -> Timber.tag(tag).d(msg) },
    ).apply {
        asyncWriteDispatcher = { task ->
            runCatching { ioExecutor.execute(task) }
        }
    }

    /**
     * Called from AppleStreamDataSource.open right after `cache.stream(...)` returns.
     * Runs synchronously on the player loader thread (before any PCM is decoded for the stream).
     */
    fun onAppleStreamOpened(
        trackId: String,
        quality: String,
        head: ByteArray,
        initUrl: String,
        initOffset: Long?,
        initLength: Long?,
        resolveMedia: () -> HlsMedia?,
    ) {
        val fingerprint = SoundCheckLoudnessCache.fingerprintOf(head)
        val parsed = runCatching { SoundCheckMp4Parser.parseLoudness(head) }.getOrNull()
        if (parsed != null && parsed.hasAnyLoudnessData) {
            cache.storeAppleQuality(trackId, quality, parsed, fingerprint)
            Timber.tag(tag).d(
                "loudness from stream head track=%s q=%s main=%s album=%s",
                trackId, quality, parsed.main?.programLoudnessDb, parsed.album?.programLoudnessDb,
            )
            return
        }

        val cachedByHead = cache.lookupFingerprint(fingerprint)
        if (cachedByHead != null) {
            cache.storeAppleQuality(trackId, quality, cachedByHead, fingerprint)
            return
        }

        // No loudness in clearInit head (e.g. native clearInit dropped udta): fetch original init
        // segment (unencrypted by SAMPLE-AES per ISO box layout) on a background thread once.
        val flightKey = "$trackId|$quality|$fingerprint"
        synchronized(inFlightLock) {
            if (!inFlightInitKeys.add(flightKey)) return
        }
        ioExecutor.execute {
            try {
                var url = initUrl
                var off = initOffset
                var len = initLength
                if (url.isBlank()) {
                    val resolved = runCatching {
                        val future = ioExecutorSubmitNested { resolveMedia() }
                        future.get(15, TimeUnit.SECONDS)
                    }.getOrNull()
                    if (resolved != null) {
                        url = resolved.initUrl
                        off = resolved.initOffset
                        len = resolved.initLength
                    }
                }
                if (url.isNotBlank()) {
                    val originalInit = runCatching { Http.bytes(url, off, len) }.getOrNull()
                    val info = originalInit?.let { runCatching { SoundCheckMp4Parser.parseLoudness(it) }.getOrNull() }
                    if (info != null && info.hasAnyLoudnessData) {
                        cache.storeAppleQuality(trackId, quality, info, fingerprint)
                        Timber.tag(tag).d(
                            "loudness from original init track=%s q=%s main=%s album=%s legacy=%s",
                            trackId, quality, info.main?.programLoudnessDb, info.album?.programLoudnessDb,
                            info.soundCheckInfo != null,
                        )
                    } else {
                        Timber.tag(tag).d("no loudness box in init segment for track=%s q=%s", trackId, quality)
                    }
                }
            } catch (t: Throwable) {
                Timber.tag(tag).d("background init loudness lookup failed for %s: %s", trackId, t.javaClass.simpleName)
            } finally {
                synchronized(inFlightLock) { inFlightInitKeys.remove(flightKey) }
            }
        }
    }

    private fun <T> ioExecutorSubmitNested(block: () -> T): java.util.concurrent.FutureTask<T> {
        val task = java.util.concurrent.FutureTask<T> { block() }
        Thread(task, "sound-check-resolve").apply { isDaemon = true }.start()
        return task
    }

    /** Called by SoundCheckSniffingDataSource when a moov box was parsed from playback bytes. */
    fun onSniffedLoudness(mediaId: String?, info: SoundCheckLoudnessInfo) {
        if (!info.hasAnyLoudnessData) return
        if (!mediaId.isNullOrBlank()) {
            cache.storeMediaId(mediaId, info)
            val ref = TrackRefCodec.decode(mediaId)
            if (ref != null && ref.providerId == ProviderIds.APPLE_MUSIC) {
                cache.storeAppleTrackLatest(ref.trackId, info)
            }
        }
    }

    /** Fast non-suspending memory lookup (used on player looper before launching IO lookup). */
    fun lookupMemoryQuick(appleTrackId: String?, mediaId: String): SoundCheckLoudnessInfo? {
        if (appleTrackId != null) {
            cache.appleLatestMemory(appleTrackId)?.let { return it }
        }
        return cache.mediaIdMemory(mediaId)
    }

    /** Full lookup (memory first, small disk Properties read on IO), exact quality preferred. */
    suspend fun lookupBest(
        appleTrackId: String?,
        quality: String?,
        mediaId: String,
    ): SoundCheckLoudnessInfo? {
        if (appleTrackId != null && quality != null) {
            cache.appleQualityMemory(appleTrackId, quality)?.let { return it }
            withContext(Dispatchers.IO) { cache.lookupAppleQualityDisk(appleTrackId, quality) }?.let { return it }
        }
        cache.mediaIdMemory(mediaId)?.let { return it }
        if (appleTrackId != null) {
            cache.appleLatestMemory(appleTrackId)?.let { return it }
        }
        return withContext(Dispatchers.IO) {
            cache.lookupMediaIdDisk(mediaId)
        }
    }
}
