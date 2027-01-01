package com.ljyh.mei.playback

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionEventListener
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.KeyRequestInfo
import androidx.media3.exoplayer.drm.MediaDrmCallback
import androidx.media3.exoplayer.drm.MediaDrmCallbackException
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MediaSourceEventListener
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.ljyh.mei.data.model.metadata
import com.ljyh.mei.source.api.ProviderIds
import com.ljyh.mei.source.apple.engine.HiroEngine
import com.ljyh.mei.source.apple.hiro.HiroWidevineManifest
import com.ljyh.mei.source.apple.web.stationLicenseUrl
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import timber.log.Timber

private const val TAG = "AppleWidevine"
private const val MANIFEST_TIMEOUT_SECONDS = 25L
private const val LICENSE_TIMEOUT_SECONDS = 20L
private const val MAX_MANIFEST_BYTES = 4_194_304
private const val WEB_LICENSE_URL =
    "https://play.itunes.apple.com/WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense"

/**
 * Turns the Widevine AAC media playlist Apple's web player hands out into one ExoPlayer HLS source.
 *
 * The playlist is fetched lazily on the loader thread: the initial request resolves the `28:ctrp256`
 * asset through `webPlayback`, every playlist is fetched and rewritten (ISO-23001-7 key lines become
 * Widevine SAMPLE-AES-CENC with a CENC PSSH, and relative URIs become absolute), and the key URI is
 * kept for the license callback. The platform MediaDrm handles decryption; no Cadence native code is
 * involved.
 */
@UnstableApi
@Singleton
class AppleWidevinePlayback @Inject constructor(
    private val engine: HiroEngine,
) {
    fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val metadata = mediaItem.metadata
        val trackId = metadata?.playbackId?.takeIf(String::isNotBlank)
            ?: metadata?.trackRef?.takeIf { it.providerId == ProviderIds.APPLE_MUSIC }?.trackId
            ?: throw IllegalArgumentException("Not an Apple Music track")
        val headers = stationMediaHeaders()
        val state = AppleWidevineState()
        val hls = HlsMediaSource.Factory(HlsDataSourceFactory { type ->
            if (type == C.DATA_TYPE_MANIFEST) {
                AppleWidevineManifestDataSource(engine, trackId, state, headers)
            } else {
                OkHttpDataSource.Factory(stationMediaClient)
                    .setDefaultRequestProperties(headers)
                    .createDataSource()
            }
        }).setMetadataType(HlsMediaSource.METADATA_TYPE_ID3)
            .setUseSessionKeys(true)
        val license = AppleWidevineLicense(engine, trackId, state)
        hls.setDrmSessionManagerProvider {
            DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .setMultiSession(true)
                .setLoadErrorHandlingPolicy(AppleWidevineDrmRetryPolicy())
                .build(license)
        }
        val source = hls.createMediaSource(mediaItem)
        val events = AppleWidevineEvents()
        val handler = Handler(Looper.getMainLooper())
        source.addEventListener(handler, events)
        source.addDrmEventListener(handler, events)
        return source
    }
}

private class AppleWidevineState {
    @Volatile var licenseUrl: String? = null
    @Volatile var keyUri: String? = null
}

/**
 * Pure HLS Widevine playlist rewriting, shared with unit tests.
 *
 * Mirrors the pre-Hiro Cadence web player: Apple's `#EXT-X-KEY:METHOD=ISO-23001-7` carries a
 * `data:text/plain;base64,<keyId>` URI, while ExoPlayer's HLS parser needs
 * `METHOD=SAMPLE-AES-CENC,KEYFORMAT="urn:uuid:edef8ba9-...",URI="data:...;<Widevine PSSH>"`.
 */
internal object AppleWidevinePlaylist {
    private const val WIDEVINE_KEY_FORMAT = "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
    private val URI_ATTRIBUTE = Regex("""URI="([^"]*)"""")

    data class Rewritten(val text: String, val keyUri: String?)

    fun buildWidevineCencPssh(keyId: ByteArray): ByteArray =
        byteArrayOf(0x08, 0x01, 0x12, keyId.size.toByte()) + keyId

    fun extractKeyUri(m3u8: String): String? {
        val keyTags = m3u8.lineSequence().map { it.trim() }.filter { isKeyTag(it) }.toList()
        val chosen = keyTags.firstOrNull { isWidevineKeyTag(it) } ?: keyTags.firstOrNull()
        return chosen?.let { uriOfTag(it) }
    }

    fun rewrite(m3u8: String, baseUrl: String): Rewritten {
        var keyUri: String? = null
        val lines = m3u8.lineSequence().map { raw ->
            val line = raw.trimEnd('\r')
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                isKeyTag(trimmed) -> {
                    val tagged = uriOfTag(trimmed)
                    if (tagged != null && (isWidevineKeyTag(trimmed) || keyUri == null)) keyUri = tagged
                    rewriteKeyTag(trimmed)
                }
                trimmed.startsWith("#") ->
                    if (URI_ATTRIBUTE.containsMatchIn(line)) resolveUriAttributes(line, baseUrl) else line
                else -> resolveValue(baseUrl, trimmed)
            }
        }.joinToString("\n")
        return Rewritten(lines + "\n", keyUri)
    }

    private fun isKeyTag(line: String): Boolean =
        line.startsWith("#EXT-X-KEY:") || line.startsWith("#EXT-X-SESSION-KEY:")

    private fun isWidevineKeyTag(line: String): Boolean =
        line.contains("ISO-23001-7", ignoreCase = true) ||
            line.contains("SAMPLE-AES-CENC", ignoreCase = true) ||
            line.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed", ignoreCase = true) ||
            line.contains("com.widevine", ignoreCase = true)

    private fun uriOfTag(line: String): String? =
        URI_ATTRIBUTE.find(line)?.groupValues?.get(1)?.takeIf(String::isNotBlank)

    private fun rewriteKeyTag(line: String): String {
        if (!line.contains("METHOD=ISO-23001-7")) return line
        var rewritten = line.replace(
            "METHOD=ISO-23001-7",
            "METHOD=SAMPLE-AES-CENC,KEYFORMAT=\"$WIDEVINE_KEY_FORMAT\"",
        )
        val match = URI_ATTRIBUTE.find(rewritten) ?: return rewritten
        val dataUri = match.groupValues[1]
        if (!dataUri.startsWith("data:", ignoreCase = true)) return rewritten
        val base64 = dataUri.substringAfter(";base64,", "").takeIf(String::isNotBlank) ?: return rewritten
        val keyId = runCatching { Base64.getDecoder().decode(base64) }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?: return rewritten
        val pssh = Base64.getEncoder().encodeToString(buildWidevineCencPssh(keyId))
        return rewritten.replaceRange(match.range, "URI=\"data:text/plain;base64,$pssh\"")
    }

    private fun resolveUriAttributes(line: String, baseUrl: String): String =
        URI_ATTRIBUTE.replace(line) { match ->
            val value = match.groupValues[1]
            if (value.isBlank()) match.value else "URI=\"" + resolveValue(baseUrl, value) + "\""
        }

    private fun resolveValue(baseUrl: String, value: String): String {
        if (value.startsWith("data:", ignoreCase = true) ||
            value.startsWith("skd:", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true) ||
            value.startsWith("http://", ignoreCase = true)
        ) return value
        return runCatching { URL(URL(baseUrl), value).toString() }.getOrDefault(value)
    }
}

@UnstableApi
private class AppleWidevineManifestDataSource(
    private val engine: HiroEngine,
    private val trackId: String,
    private val state: AppleWidevineState,
    private val headers: Map<String, String>,
) : BaseDataSource(/* isNetwork = */ true) {
    private var input: ByteArrayInputStream? = null
    private var remaining = 0L
    private var opened = false
    private var uri: Uri? = null
    private var call: Call? = null

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val started = System.nanoTime()
        val initial = dataSpec.uri.scheme != "https"
        val manifest: HiroWidevineManifest? = if (initial) resolveManifest() else null
        val sourceUrl = manifest?.playlistUrl ?: dataSpec.uri.toString()
        manifest?.licenseUrl?.let { state.licenseUrl = it }
        val raw = fetch(sourceUrl)
        val rewritten = AppleWidevinePlaylist.rewrite(raw, sourceUrl)
        rewritten.keyUri?.let { state.keyUri = it }
        val bytes = rewritten.text.toByteArray(Charsets.UTF_8)
        if (dataSpec.position > bytes.size) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        val start = dataSpec.position.toInt()
        val available = bytes.size - start
        val length = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            available.toLong()
        } else {
            minOf(dataSpec.length, available.toLong())
        }
        input = ByteArrayInputStream(bytes, start, available)
        remaining = length
        opened = true
        transferStarted(dataSpec)
        val elapsed = (System.nanoTime() - started) / 1_000_000
        Timber.tag(TAG).i(
            "manifest loaded track=%s initial=%s bytes=%d key=%s in %dms",
            trackId, initial, bytes.size, state.keyUri != null, elapsed,
        )
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val source = input ?: return C.RESULT_END_OF_INPUT
        val want = minOf(length.toLong(), remaining).toInt()
        val count = source.read(buffer, offset, want)
        if (count < 0) return C.RESULT_END_OF_INPUT
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        input = null
        remaining = 0L
        call?.cancel()
        call = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    private fun resolveManifest(): HiroWidevineManifest {
        val adamId = trackId.toLongOrNull()
            ?: throw IOException("Missing Apple catalog id for Widevine track $trackId")
        return boundedWidevine(MANIFEST_TIMEOUT_SECONDS, "manifest") {
            try {
                engine.widevineManifest(adamId)
            } catch (error: Exception) {
                Timber.tag(TAG).w("widevine manifest failed track=%s (%s)", trackId, stationFailureSummary(error))
                throw IOException("Widevine manifest lookup failed", error)
            }
        }
    }

    private fun fetch(sourceUrl: String): String {
        val url = sourceUrl.toHttpUrlOrNull() ?: throw IOException("Widevine manifest URL is invalid")
        if (url.scheme != "https") throw IOException("Widevine manifest URL is insecure")
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) -> builder.header(name, value) }
        val active = stationMediaClient.newCall(builder.build())
        call = active
        try {
            active.execute().use { response ->
                if (!response.isSuccessful) throw IOException("Widevine manifest HTTP " + response.code)
                val body = response.body ?: throw IOException("Widevine manifest reply is empty")
                val declared = body.contentLength()
                if (declared > MAX_MANIFEST_BYTES) throw IOException("Widevine manifest is too large")
                val bytes = body.bytes()
                if (bytes.size > MAX_MANIFEST_BYTES) throw IOException("Widevine manifest is too large")
                return bytes.toString(Charsets.UTF_8)
            }
        } finally {
            call = null
        }
    }
}

@UnstableApi
private class AppleWidevineLicense(
    private val engine: HiroEngine,
    private val trackId: String,
    private val state: AppleWidevineState,
) : MediaDrmCallback {
    private val provisionRoute = StationProvisionRoute()
    private companion object {
        val provision by lazy { HttpMediaDrmCallback(null, OkHttpDataSource.Factory(stationProvisionClient())) }
    }

    override fun executeProvisionRequest(
        uuid: UUID,
        request: ExoMediaDrm.ProvisionRequest,
    ): MediaDrmCallback.Response = provisionRoute.execute(request) { routed, endpoint ->
        Timber.tag(TAG).i("provision endpoint=%s", endpoint)
        provision.executeProvisionRequest(uuid, routed)
    }

    override fun executeKeyRequest(uuid: UUID, request: ExoMediaDrm.KeyRequest): MediaDrmCallback.Response {
        val started = System.nanoTime()
        val keyUri = state.keyUri ?: throw IOException("Missing Widevine key URI for track $trackId")
        val licenseUrl = state.licenseUrl?.let { stationLicenseUrl(it)?.toString() } ?: WEB_LICENSE_URL
        val adamId = trackId.toLongOrNull() ?: throw IOException("Missing Apple catalog id for Widevine track $trackId")
        Timber.tag(TAG).i("license started track=%s", trackId)
        return try {
            val bytes = boundedWidevine(LICENSE_TIMEOUT_SECONDS, "license") {
                try {
                    engine.widevineLicense(adamId, licenseUrl, keyUri, request.data)
                } catch (error: Exception) {
                    Timber.tag(TAG).w("widevine license failed track=%s (%s)", trackId, stationFailureSummary(error))
                    throw IOException("Widevine license failed", error)
                }
            }
            val elapsed = (System.nanoTime() - started) / 1_000_000
            Timber.tag(TAG).i("license completed track=%s bytes=%d in %dms", trackId, bytes.size, elapsed)
            MediaDrmCallback.Response(bytes)
        } catch (error: Exception) {
            val elapsed = (System.nanoTime() - started) / 1_000_000
            Timber.tag(TAG).w(
                "license failed track=%s in %dms (%s)",
                trackId, elapsed, stationFailureSummary(error),
            )
            val spec = DataSpec.Builder().setUri("mei:apple-widevine").build()
            throw MediaDrmCallbackException(spec, spec.uri, emptyMap(), 0L, error)
        }
    }
}

@UnstableApi
private class AppleWidevineDrmRetryPolicy : DefaultLoadErrorHandlingPolicy(1) {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        if (loadErrorInfo.errorCount > 1) return C.TIME_UNSET
        return super.getRetryDelayMsFor(loadErrorInfo)
    }
}

@UnstableApi
private class AppleWidevineEvents : MediaSourceEventListener, DrmSessionEventListener {
    private var loggedManifest = false
    private var loggedMedia = false

    override fun onLoadCompleted(
        windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?, loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
    ) {
        if (mediaLoadData.dataType == C.DATA_TYPE_MANIFEST && !loggedManifest) {
            loggedManifest = true
            Timber.tag(TAG).i("first manifest loaded bytes=%d elapsedMs=%d", loadEventInfo.bytesLoaded, loadEventInfo.loadDurationMs)
        } else if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA && !loggedMedia) {
            loggedMedia = true
            Timber.tag(TAG).i("first segment loaded bytes=%d elapsedMs=%d", loadEventInfo.bytesLoaded, loadEventInfo.loadDurationMs)
        }
    }

    override fun onLoadError(
        windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?, loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData, error: IOException, wasCanceled: Boolean,
    ) {
        Timber.tag(TAG).w("load failed type=%d elapsedMs=%d (%s)",
            mediaLoadData.dataType, loadEventInfo.loadDurationMs, stationFailureSummary(error))
    }

    override fun onDrmKeysLoaded(
        windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?, keyRequestInfo: KeyRequestInfo,
    ) {
        Timber.tag(TAG).i("platform keys loaded")
    }

    override fun onDrmSessionManagerError(
        windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?, error: Exception,
    ) {
        Timber.tag(TAG).w("platform DRM failed (%s)", stationFailureSummary(error))
    }
}

private val WIDEVINE_EXECUTOR = Executors.newCachedThreadPool { runnable ->
    Thread(runnable, "apple-widevine").apply { isDaemon = true }
}

private fun <T> boundedWidevine(timeoutSeconds: Long, what: String, block: () -> T): T {
    val task = WIDEVINE_EXECUTOR.submit(Callable { block() })
    return try {
        task.get(timeoutSeconds, TimeUnit.SECONDS)
    } catch (timeout: TimeoutException) {
        task.cancel(true)
        throw SocketTimeoutException("Widevine $what timed out after " + timeoutSeconds + "s")
    } catch (interrupted: InterruptedException) {
        task.cancel(true)
        Thread.currentThread().interrupt()
        throw IOException("Widevine $what interrupted", interrupted)
    } catch (failed: ExecutionException) {
        throw (failed.cause as? IOException) ?: IOException("Widevine $what failed", failed.cause)
    }
}
