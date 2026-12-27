package com.ljyh.mei.source.apple.web

import com.google.gson.JsonObject
import com.ljyh.mei.source.api.ProviderIds
import com.ljyh.mei.source.api.TrackRef
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlin.math.round
import kotlin.math.roundToLong
import timber.log.Timber

/**
 * Apple Music's own audio analysis of a catalog song: tempo, beat and bar times, key, loudness and mood.
 *
 * The resource is public catalog data, so it answers with the developer token alone; a song Apple has no
 * analysis for is an ordinary miss, and the caller falls back to its own beat detection.
 */
data class AppleAudioAnalysis(
    val bpm: Double,
    val bpmBeginning: Double? = null,
    val bpmEnding: Double? = null,
    val percentDeviation: Double? = null,
    val beatsMs: LongArray = LongArray(0),
    val barsMs: LongArray = LongArray(0),
    /** Tonic and mode of the main section, for example "C minor". */
    val key: String? = null,
    val loudness: Double? = null,
    val energy: Double? = null,
    val danceability: Double? = null,
    val acousticness: Double? = null,
    val melodicness: Double? = null,
    val valence: Double? = null,
    /** Tonic and mode of the opening / closing section; Apple reports three key snapshots. */
    val keyBeginning: String? = null,
    val keyEnding: String? = null,
    val loudnessBeginning: Double? = null,
    val loudnessEnding: Double? = null,
    /** Vocal-activity regions; Apple publishes these alongside the beat grid. */
    val vocalActivity: List<AppleVocalRegion> = emptyList(),
    /**
     * Real flexml-analysis videoEvents (scale 0 beat, 1 bar, 2 segment, 3 section), when the
     * optional flexml endpoint answered. Empty means callers must use the beats/bars fallback.
     */
    val flexEvents: List<AppleFlexEvent> = emptyList(),
    /** Host AudioAnalysis.loudnessCurve (Float[] values), available with extend=loudnessCurve. */
    val loudnessCurve: List<Double> = emptyList(),
    /** Apple's published fadeOut window (ms), available with extend=fades; -1 when absent. */
    val fadeOutStartMs: Long = -1L,
    val fadeOutEndMs: Long = -1L,
    /**
     * True only when Apple's vocal-activity map decoded in full (every element valid). Hand-built
     * fixtures default to true; the parser sets false and discards partial lists when unresolved.
     */
    val vocalMapResolved: Boolean = true,
)

/** One decoded flexml-analysis videoEvents marker. */
data class AppleFlexEvent(
    val time: Double,
    val scale: Int,
    val amplitude: Double = 0.0,
)

/** One vocal-activity region from Apple's analysis (times in ms, strength bucket as published). */
data class AppleVocalRegion(
    val startMs: Long,
    val endMs: Long,
    val strength: String?,
) {
    /** 0..4 for very-low..very-high (also veryLow / very_low); null for an unknown bucket. */
    val strengthRank: Int?
        get() = when (strength?.lowercase()?.filter { it != '-' && it != '_' && it != ' ' }) {
            "verylow" -> 0
            "low" -> 1
            "medium" -> 2
            "high" -> 3
            "veryhigh" -> 4
            else -> null
        }
}

/** Three-state observation of a catalog song's genre chain: pending/unresolved vs observed. */
sealed interface GenreObservation {
    /** Not fetched yet, failed to fetch, or returned genre names this build cannot map reliably. */
    data object Pending : GenreObservation

    /**
     * Observed genre state. Empty [ids] is a confirmed absent-genre observation, not a pending one.
     * [orderedIds] retains raw id strings including root "34" so a hierarchy builder can resolve
     * parent edges; [parentById] maps a child id string to its attributes.parentId.
     */
    data class Observed(
        val ids: Set<Int>,
        val orderedIds: List<String> = emptyList(),
        val parentById: Map<String, String> = emptyMap(),
        val complete: Boolean = true,
        val fromNameFallback: Boolean = false,
    ) : GenreObservation
}

@Singleton
class AppleMusicAudioAnalysisSource @Inject constructor(
    private val http: AppleMusicHttp,
) {
    /** A song's analysis never changes, so a miss is remembered as well as a hit. */
    private val cache = ConcurrentHashMap<String, AppleAudioAnalysis?>()
    private val missing = ConcurrentHashMap.newKeySet<String>()
    private val genreCache = ConcurrentHashMap<String, GenreObservation.Observed>()
    private val genreFailureAt = ConcurrentHashMap<String, Long>()
    private val spatialCache = ConcurrentHashMap<String, AppleSongSpatialInfo>()

    /** The analysis of [ref], or null when it is not a catalog song or Apple publishes none. */
    suspend fun analysis(ref: TrackRef?, cacheMiss: Boolean = true): AppleAudioAnalysis? {
        val id = ref?.takeIf { it.providerId == ProviderIds.APPLE_MUSIC }?.trackId?.takeIf(::isCatalogSongId)
            ?: return null
        cache[id]?.let { return it }
        if (missing.contains(id)) return null
        val body = fetch(
            "/v1/catalog/%s/songs/%s/audio-analysis".format(http.storefront(), id),
            id,
            // Apple official requests both; fades carry the published fadeOut window too.
            mapOf("extend" to "loudnessCurve,fades"),
        )
        val base = body?.children("data")?.firstOrNull()?.child("attributes")
            ?.let(::parse)
        val serverDataArray = body?.get("data")?.takeIf { it.isJsonArray }
        var analysis = base
        if (base == null || base.flexEvents.isEmpty()) {
            // flexml is a separate catalog resource; fetch it even when audio-analysis omitted
            // beats (HappyCoaster keeps its beat/bar/section grid in flexml-analysis).
            val flex = fetch(
                "/v1/catalog/%s/songs/%s/flexml-analysis".format(http.storefront(), id),
                id + ":flexml",
            )
            if (flex != null) {
                val flexEvents = parseFlexEvents(flex)
                if (flexEvents.isNotEmpty()) {
                    analysis = if (base != null) {
                        base.copy(flexEvents = flexEvents)
                    } else {
                        AppleAudioAnalysis(bpm = 0.0, flexEvents = flexEvents)
                    }
                }
            }
        }
        if (analysis != null) analysis = analysis.withFlexBeatGridIfMissing()
        if (analysis == null && serverDataArray != null && cacheMiss) {
            // Only remember a miss on a real data array that had nothing usable (never on network
            // failures or non-data error bodies that could be transient).
            if (missing.size >= MAX_CACHED) missing.clear()
            missing += id
        }
        if (analysis != null) {
            if (cache.size >= MAX_CACHED) cache.clear()
            cache[id] = analysis
        }
        return analysis
    }

    /**
     * The already-cached analysis for [ref], without starting a request. The controller's
     * emergency A1 fallback runs synchronously (main thread) when analysis has been skipped or
     * failed, so it can only use what the prefetch/plan path already fetched.
     */
    fun cachedAnalysis(ref: TrackRef?): AppleAudioAnalysis? {
        val id = ref?.takeIf { it.providerId == ProviderIds.APPLE_MUSIC }?.trackId?.takeIf(::isCatalogSongId)
            ?: return null
        return cache[id]
    }

    /** The already-cached catalog genre ids for [ref]; empty when not fetched yet or observed empty. */
    fun cachedGenreIds(ref: TrackRef?): Set<Int> = genreCache[cacheKey(ref)]?.ids.orEmpty()

    /** The cached genre observation for [ref] (Pending when not cached); never starts a request. */
    fun cachedGenreObservation(ref: TrackRef?): GenreObservation =
        cacheKey(ref)?.let { genreCache[it] } ?: GenreObservation.Pending

    /** Spatial timing and smart-transition support for a catalog song, or null when unavailable. */
    @Suppress("UNUSED_PARAMETER")
    suspend fun spatialInfo(ref: TrackRef?, cacheMiss: Boolean = true): AppleSongSpatialInfo? {
        val id = ref?.takeIf { it.providerId == ProviderIds.APPLE_MUSIC }?.trackId?.takeIf(::isCatalogSongId)
            ?: return null
        spatialCache[id]?.let { return it }
        val body = fetch(
            "/v1/catalog/%s/songs/%s".format(http.storefront(), id),
            id,
            mapOf("extend" to "spatialOffsets,supportsSmartTransitions"),
        )
        val attributes = body.children("data").firstOrNull()?.child("attributes") ?: return null
        val info = parseSongSpatialAttributes(attributes)
        // Never cache transport failures (a single transient error must neither bypass a cached
        // supportsSmartTransitions=false nor block later retries) and never cache empty shells
        // where the server ignored extend. Real supportsSmartTransitions=false IS non-null here
        // and is cached like a hit.
        if (info.supportsSmartTransitions == null && info.spatialOffsets == null) return null
        if (spatialCache.size >= MAX_CACHED) spatialCache.clear()
        spatialCache[id] = info
        return info
    }

    /** The already-cached spatial info for [ref], without starting a request. */
    fun cachedSpatialInfo(ref: TrackRef?): AppleSongSpatialInfo? {
        val id = ref?.takeIf { it.providerId == ProviderIds.APPLE_MUSIC }?.trackId?.takeIf(::isCatalogSongId)
            ?: return null
        return spatialCache[id]
    }

    /**
     * Warms the analysis and genre caches for [ref] so planning does not wait on the network.
     * A failed prefetch is not remembered as a miss, so the plan-time lookup retries it.
     */
    suspend fun prefetch(ref: TrackRef?) {
        if (ref?.providerId != ProviderIds.APPLE_MUSIC) return
        analysis(ref, cacheMiss = false)
        genreIds(ref, cacheMiss = false)
        spatialInfo(ref, cacheMiss = false)
    }

    /**
     * The song's catalog genre ids (excluding root 34), or empty when pending or observed without
     * non-root genres. Kept with its exact signature for existing callers.
     */
    suspend fun genreIds(ref: TrackRef?, cacheMiss: Boolean = true): Set<Int> =
        (genreObservation(ref, cacheMiss) as? GenreObservation.Observed)?.ids.orEmpty()

    /**
     * Three-state genre lookup. Fetches include=raw-genres first and falls back once to include=genres
     * when the first fetch fails (non-2xx such as 400/404 or transport error) or throws.
     *
     * Caching rules:
     * - Observed (including confirmed empty ids) is cached; a failure cooldown is never written on 2xx.
     * - Network/HTTP failure with no song object records a short [GENRE_FAILURE_COOLDOWN_MS] timestamp
     *   (never a permanent blacklist), honored only when [cacheMiss] is true; prefetch passes false.
     * - Unmapped non-empty genreNames return Pending without caching Observed and without recording a
     *   failure timestamp, so a later call can retry raw-genres immediately.
     */
    suspend fun genreObservation(ref: TrackRef?, cacheMiss: Boolean = true): GenreObservation {
        val id = ref?.takeIf { it.providerId == ProviderIds.APPLE_MUSIC }?.trackId?.takeIf(::isCatalogSongId)
            ?: return GenreObservation.Pending
        genreCache[id]?.let { return it }
        if (cacheMiss) {
            val failedAt = genreFailureAt[id]
            if (failedAt != null && System.currentTimeMillis() - failedAt < GENRE_FAILURE_COOLDOWN_MS) {
                return GenreObservation.Pending
            }
        }
        val path = "/v1/catalog/%s/songs/%s".format(http.storefront(), id)
        val body = fetch(path, id, mapOf("include" to "raw-genres"))
            ?: fetch(path, id, mapOf("include" to "genres"))
        val song = body?.children("data")?.firstOrNull()
        if (song == null) {
            if (genreFailureAt.size >= MAX_CACHED) genreFailureAt.clear()
            genreFailureAt[id] = System.currentTimeMillis()
            return GenreObservation.Pending
        }
        genreFailureAt.remove(id)
        val observation = parseGenreObservationFromSong(song) ?: GenreObservation.Pending
        if (observation is GenreObservation.Observed) {
            if (genreCache.size >= MAX_CACHED) genreCache.clear()
            genreCache[id] = observation
        }
        return observation
    }

    /** One request for up to [IDS_PER_REQUEST] catalog ids; ids without an analysis are simply absent. */
    suspend fun analyses(refs: List<TrackRef>): Map<String, AppleAudioAnalysis> {
        val ids = refs.mapNotNull { ref ->
            ref.takeIf { it.providerId == ProviderIds.APPLE_MUSIC }?.trackId?.takeIf(::isCatalogSongId)
        }.distinct().filterNot { missing.contains(it) || cache.containsKey(it) }
        if (ids.isEmpty()) return emptyMap()
        val storefront = http.storefront()
        val result = LinkedHashMap<String, AppleAudioAnalysis>()
        for (chunk in ids.chunked(IDS_PER_REQUEST)) {
            val body = fetch(
                "/v1/catalog/%s/audio-analysis".format(storefront),
                chunk.first(),
                mapOf("extend" to "loudnessCurve,fades"),
            ) ?: continue
            for (row in body.children("data")) {
                val id = row.text("id") ?: continue
                val analysis = row.child("attributes")?.let(::parse)?.withFlexBeatGridIfMissing() ?: continue
                result[id] = analysis
                if (cache.size >= MAX_CACHED) cache.clear()
                cache[id] = analysis
            }
        }
        return result
    }

    private suspend fun fetch(
        path: String,
        label: String,
        params: Map<String, String> = emptyMap(),
    ): JsonObject? = try {
        http.get(path, params)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failed: Exception) {
        Timber.tag(TAG).d("audio analysis unavailable for %s (%s)", label, failed.javaClass.simpleName)
        null
    }

    private fun parse(attributes: JsonObject): AppleAudioAnalysis? =
        parseAudioAnalysisAttributes(attributes)

    /** Library rows carry their own ids; only the numeric Adam id addresses a catalog song. */
    private fun isCatalogSongId(value: String): Boolean =
        value.isNotEmpty() && value.length <= MAX_ID_LENGTH && value.all { it in '0'..'9' }

    private fun cacheKey(ref: TrackRef?): String? =
        ref?.takeIf { it.providerId == ProviderIds.APPLE_MUSIC }?.trackId?.takeIf(::isCatalogSongId)

    private companion object {
        const val TAG = "AppleMusic"
        const val MAX_ID_LENGTH = 32
        const val IDS_PER_REQUEST = 50
        const val MAX_CACHED = 256
        const val GENRE_FAILURE_COOLDOWN_MS = 60_000L
    }
}

/** The catalog genre tree root ("Music"): every song's genre chain ends there. */
private const val GENRE_ROOT_ID = 34

private const val MAX_GENRE_ITEMS = 128
private val GENRE_ID_STRING = Regex("[0-9]{1,20}")

/**
 * Genre names -> catalog genre ids, for the song attributes fallback when the genre
 * relationship lists only the root. The names are the storefront (en-US) names of the
 * ids the BeatMatched family tables use (StrategyFamily), plus the common top-level ones.
 */
private val GENRE_IDS_BY_NAME: Map<String, Int> = mapOf(
    "Blues" to 2, "Children's Music" to 4, "Classical" to 5, "Country" to 6,
    "Electronic" to 7, "Holiday" to 8, "Jazz" to 11, "Latin" to 12, "New Age" to 13,
    "Pop" to 14, "R&B/Soul" to 15, "Soundtrack" to 16, "Dance" to 17,
    "Hip-Hop/Rap" to 18, "Worldwide" to 19, "Alternative" to 20, "Rock" to 21,
    "Christian" to 22, "Vocal" to 23, "Reggae" to 24, "J-Pop" to 27, "Anime" to 29,
    "Alte" to 41, "Amapiano" to 42, "Afro-fusion" to 44, "African Dancehall" to 45,
    "Fitness & Workout" to 50, "Karaoke" to 52, "Instrumental" to 53,
    "Wedding Music" to 1032, "House" to 1048, "Lounge" to 1054,
    "Christian Pop" to 1096, "Christian Rap" to 1097, "Contemporary Gospel" to 1100,
    "Contemporary Latin" to 1116, "Pop Latino" to 1117, "Urbano latino" to 1119,
    "Traditional Pop" to 1174, "Vocal Pop" to 1176, "Afro-Beat" to 1177,
    "Afro-Pop" to 1178, "Indian Pop" to 1185, "Baile Funk" to 1229,
    "Arabic Pop" to 1286, "Inspirational" to 100000, "EMO" to 100018,
    "Pop Punk" to 100019, "Indie Pop" to 100020, "Punjabi Pop" to 100033,
    "Malayalam" to 100035, "Kannada" to 100036, "Assamese" to 100039,
    "Bhojpuri" to 100040, "Haryanvi" to 100041, "Odia" to 100042,
    "Afro House" to 100049, "Afro Soul" to 100050, "Afrobeats" to 100051,
    "Bongo-Flava" to 100053, "Coupé-Décalé" to 100054, "Gqom" to 100055,
)

/**
 * Pure genre parser for a catalog song resource (an element of a songs response's 'data' array).
 * Returns null only when [song] is null. Prefers relationships.raw-genres data over genres data.
 */
internal fun parseGenreObservationFromSong(song: JsonObject?): GenreObservation? {
    if (song == null) return null
    val relationships = song.child("relationships")
    val rawRelationship = relationships?.child("raw-genres")
    val rawData = rawRelationship?.get("data").arrayOrNull()
    val relationship = if (rawData != null) rawRelationship else relationships?.child("genres") ?: rawRelationship
    val data = rawData ?: relationship?.get("data").arrayOrNull()

    val orderedIds = LinkedHashSet<String>()
    val parentById = LinkedHashMap<String, String>()
    var complete = data != null && data.size() <= MAX_GENRE_ITEMS && relationship?.has("next") != true
    if (data != null) {
        for (element in data) {
            val item = element.objectOrNull()
            val id = item?.text("id")
            if (item == null || item.text("type") != "genres" || id == null ||
                !GENRE_ID_STRING.matches(id) || id.toIntOrNull() == null
            ) {
                complete = false
                continue
            }
            orderedIds.add(id)
            val parentId = item.child("attributes").text("parentId")
            if (parentId != null) parentById[id] = parentId
        }
    }

    val ids = orderedIds.mapNotNull { it.toIntOrNull() }
        .filterNot { it == GENRE_ROOT_ID }
        .toSet()
    if (ids.isNotEmpty()) {
        return GenreObservation.Observed(
            ids = ids,
            orderedIds = orderedIds.toList(),
            parentById = parentById,
            complete = complete,
            fromNameFallback = false,
        )
    }

    // The relationship normally lists the chain up to root "Music", but some storefront tracks answer
    // only that root or nothing; attributes.genreNames still identify the genre when mapped below.
    val genreNames = song.child("attributes").strings("genreNames")
    val mappedIds = genreNames.mapNotNull { GENRE_IDS_BY_NAME[it] }
        .filterNot { it == GENRE_ROOT_ID }
        .toSet()
    if (mappedIds.isNotEmpty()) {
        return GenreObservation.Observed(
            ids = mappedIds,
            orderedIds = mappedIds.map(Int::toString),
            parentById = emptyMap(),
            complete = true,
            fromNameFallback = true,
        )
    }
    // Names exist but none are in our table: name-map coverage is incomplete, so stay Pending rather
    // than falsely claiming the song has no genre.
    if (genreNames.isNotEmpty()) return GenreObservation.Pending

    // Confirmed empty (explicit empty data, or beta45's 2xx-without-genre-relationship sentinel).
    return GenreObservation.Observed(
        ids = emptySet(),
        orderedIds = emptyList(),
        parentById = parentById,
        complete = true,
        fromNameFallback = false,
    )
}

/** Decodes flexml-analysis videoEvents; invalid score/time entries are skipped like the target. */
internal fun parseFlexEvents(body: JsonObject): List<AppleFlexEvent> {
    val resource = body.children("data").firstOrNull { it.text("type") == "flexml-analysis" }
        ?: return emptyList()
    val video = resource.child("attributes")?.child("videoEvents") ?: return emptyList()
    val times = video.get("timeInSeconds").arrayOrNull() ?: return emptyList()
    val scores = video.get("score").arrayOrNull() ?: return emptyList()
    val count = minOf(times.size(), scores.size())
    val result = ArrayList<AppleFlexEvent>(count)
    for (index in 0 until count) {
        val timeElement = times.get(index)
        val scoreElement = scores.get(index)
        if (!timeElement.isJsonPrimitive || !timeElement.asJsonPrimitive.isNumber) continue
        if (!scoreElement.isJsonPrimitive || !scoreElement.asJsonPrimitive.isNumber) continue
        val time = timeElement.asDouble
        val score = scoreElement.asLong
        if (!time.isFinite() || score < 200L || score >= 900L || (score / 100L) % 2L != 0L) continue
        val scale = ((score / 100L - 2L) / 2L).toInt()
        val amplitude = (score % 100L) / 100.0
        result.add(AppleFlexEvent(time, scale, amplitude))
    }
    return result
}

/** Parses audio-analysis attributes, keeping loudnessCurve / fades even when beats or bpm are absent. */
internal fun parseAudioAnalysisAttributes(attributes: JsonObject): AppleAudioAnalysis? {
    val beats = attributes.child("beats")
    val beatTimes = beats?.longs("beatsInMilliseconds").orEmpty()
    val bpmObj = attributes.child("bpm")
    val mainBpm = bpmObj?.doubleNumber("main")?.takeIf { it > 0.0 }
    val loudnessCurve = attributes.child("loudnessCurve")?.get("value").arrayOrNull()
        ?.mapNotNull { element ->
            element.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
        }.orEmpty()
    val fadeOut = attributes.child("fades")?.child("fadeOut")
    val vocalMap = decodeVocalActivity(attributes)
    val loudnessMain = attributes.child("loudness")?.child("main")?.doubleNumber("value")
    // A song like HappyCoaster publishes loudnessCurve (2 Hz) + fades on audio-analysis with no
    // beats/bpm and its beats in flexml-analysis. Never discard loudness/fades for lack of beats.
    if (beatTimes.isEmpty() && loudnessCurve.isEmpty() && loudnessMain == null && fadeOut == null) return null
    fun keyOf(section: String): String? = attributes.child("key")?.child(section)
        ?.let { part -> listOfNotNull(part.text("tonic"), part.text("mode")).joinToString(" ") }
        ?.takeIf(String::isNotBlank)
    val key = keyOf("main")
    return AppleAudioAnalysis(
        bpm = mainBpm ?: 0.0,
        bpmBeginning = bpmObj?.doubleNumber("beginning"),
        bpmEnding = bpmObj?.doubleNumber("ending"),
        percentDeviation = bpmObj?.doubleNumber("percentDeviation"),
        beatsMs = beatTimes.toLongArray(),
        barsMs = beats?.longs("barsInMilliseconds")?.toLongArray() ?: LongArray(0),
        key = key,
        loudness = loudnessMain,
        energy = attributes.child("energy")?.doubleNumber("main"),
        danceability = attributes.child("danceability")?.doubleNumber("main"),
        acousticness = attributes.child("acousticness")?.doubleNumber("main"),
        melodicness = attributes.child("melodicness")?.doubleNumber("main"),
        valence = attributes.child("valence")?.doubleNumber("main"),
        keyBeginning = keyOf("beginning"),
        keyEnding = keyOf("ending"),
        loudnessBeginning = attributes.child("loudness")?.child("beginning")?.doubleNumber("value"),
        loudnessEnding = attributes.child("loudness")?.child("ending")?.doubleNumber("value"),
        vocalActivity = vocalMap.first,
        loudnessCurve = loudnessCurve,
        fadeOutStartMs = fadeOut?.wholeNumber("startInMilliseconds") ?: -1L,
        fadeOutEndMs = fadeOut?.wholeNumber("endInMilliseconds") ?: -1L,
        vocalMapResolved = vocalMap.second,
    )
}

/**
 * Strict vocal-activity decode: prefer vocalActivity, else vocalActivities (never concatenate both).
 * Unless every raw element decodes with finite 0 <= start < end ms and a known 0..4 strength, returns
 * an empty list and resolved=false so partial maps are never treated as complete.
 */
private fun decodeVocalActivity(attributes: JsonObject): Pair<List<AppleVocalRegion>, Boolean> {
    val array = attributes.get("vocalActivity").arrayOrNull()
        ?: attributes.get("vocalActivities").arrayOrNull()
        ?: return emptyList<AppleVocalRegion>() to false
    val decoded = ArrayList<AppleVocalRegion>(array.size())
    for (element in array) {
        val row = element.objectOrNull() ?: return emptyList<AppleVocalRegion>() to false
        val start = row.doubleNumber("startInMilliseconds")?.takeIf { it.isFinite() && it >= 0.0 }
            ?: return emptyList<AppleVocalRegion>() to false
        val end = row.doubleNumber("endInMilliseconds")?.takeIf { it.isFinite() && it > start }
            ?: return emptyList<AppleVocalRegion>() to false
        val strength = row.text("strength")
        val region = AppleVocalRegion(start.roundToLong(), end.roundToLong(), strength)
        val rank = region.strengthRank ?: return emptyList<AppleVocalRegion>() to false
        if (rank !in 0..4) return emptyList<AppleVocalRegion>() to false
        decoded.add(region)
    }
    return decoded.sortedBy(AppleVocalRegion::startMs) to true
}

/** Median-interval BPM from scale-0 beat timestamps (ms); 0 when fewer than 2 plausible intervals. */
internal fun bpmFromBeatIntervalsMs(beatMs: List<Long>): Double {
    val intervals = beatMs.zipWithNext { a, b -> (b - a).toDouble() }
        .filter { it in 250.0..2_500.0 }
        .sorted()
    if (intervals.size < 2) return 0.0
    val median = intervals[intervals.size / 2]
    return if (median > 0.0) round(60_000.0 / median * 100.0) / 100.0 else 0.0
}

/** Fills beats/bars/BPM from flexml scale-0/1 events when audio-analysis omitted the beat grid. */
internal fun AppleAudioAnalysis.withFlexBeatGridIfMissing(): AppleAudioAnalysis {
    if (beatsMs.isNotEmpty() && bpm > 0.0) return this
    // Scale-1 bar markers sit on beat 1 and replace scale 0 in flexml's one-marker-per-time
    // stream, so both scale 0 and scale 1 timestamps form the complete musical beat grid.
    val flexBeats = flexEvents.filter { it.scale == 0 || it.scale == 1 }.map { it.time }.sorted()
        .map { (it * 1_000.0).roundToLong() }
        .distinct()
    val flexBars = flexEvents.filter { it.scale == 1 }.map { it.time }.sorted()
        .map { (it * 1_000.0).roundToLong() }
    val resolvedBeats = if (beatsMs.isNotEmpty()) beatsMs.toList() else flexBeats
    val derivedBpm = if (bpm > 0.0) bpm else bpmFromBeatIntervalsMs(resolvedBeats)
    return copy(
        bpm = derivedBpm,
        beatsMs = resolvedBeats.toLongArray(),
        barsMs = if (barsMs.isEmpty()) flexBars.toLongArray() else barsMs,
    )
}
