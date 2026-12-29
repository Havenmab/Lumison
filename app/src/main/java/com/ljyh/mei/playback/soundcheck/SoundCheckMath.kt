package com.ljyh.mei.playback.soundcheck

import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** ITU-R BS.1770 parameters from a `tlou` / `alou` LoudnessBase entry (ISO/IEC 14496-12 §12.2.7). */
data class SoundCheckItuLoudness(
    val programLoudnessDb: Float,
    /** dBTP, or null when the 12-bit true-peak field is 0 (no measurement -> -144 dBTP default). */
    val truePeakDb: Float?,
)

/** Legacy iTunes SoundCheck info (`iTunNORM` / `sound check info` dictionary strings). */
data class SoundCheckLegacyInfo(
    /** Unsigned decimal `sc ave perceived power coeff`; 1000 corresponds to -16 dB. */
    val avePerceivedPowerCoeff: Long,
    /** Unsigned decimal `sc peak amplitude` in 16-bit sample units (32767 = full scale), null if absent. */
    val peakAmplitude: Long?,
)

/**
 * Equivalent of the LoudnessInfo Dictionary (LID) consumed by AudioToolboxCore's
 * `AudioFormat_ComputeLoudnessScalar`.
 */
data class SoundCheckLoudnessInfo(
    val main: SoundCheckItuLoudness? = null,
    val album: SoundCheckItuLoudness? = null,
    /** Linear amplitude (`10^(dB/20)`), not dB. */
    val precalculatedScAdjustment: Float? = null,
    val soundCheckInfo: SoundCheckLegacyInfo? = null,
    val mediaKind: String = MEDIA_KIND_MUSIC,
) {
    val hasAnyLoudnessData: Boolean
        get() = main != null || album != null || precalculatedScAdjustment != null || soundCheckInfo != null

    companion object {
        const val MEDIA_KIND_MUSIC = "Music"
        const val MEDIA_KIND_MUSIC_VIDEO = "Music Video"
    }
}

data class SoundCheckConfiguration(
    /** iOS `MusicSoundCheckEnabledSetting` default is true. */
    val enabled: Boolean = true,
    /** Mirrors iOS `com.apple.coreaudio` / `force_album_loudness` preference when set. */
    val forceAlbumLoudness: Boolean = false,
)

/**
 * Pure-JVM port of iOS 27.2.1 AudioToolboxCore `AudioFormat_ComputeLoudnessScalar` (0x19ef3d1f8).
 *
 * Precedence verified from disassembly:
 *   1. album params when (`adjustToAlbumLoudness` or `force_album_loudness` override) and present
 *   2. main params when present
 *   3. precalc (linear amplitude) iff no `target_loudness` pref and precalc present
 *   4. legacy `sound check info` (integer-dB rounding at the very end)
 * Positive gain is capped by max(0, maxPeak - truePeak) and maxAdjust (20 dB default);
 * negative gain is never peak-limited. Any iOS `-50` error path returns unity gain (1.0).
 */
object SoundCheckMath {
    const val DEFAULT_TARGET_LOUDNESS_DB = -16.0
    const val DEFAULT_MAX_PEAK_LEVEL_DB = -1.0
    const val ABSENT_TRUE_PEAK_DB = -144.0
    const val DEFAULT_MAX_ADJUST_DB = 20.0

    /** Smallest normal positive float, 2^-126 (0x00800000) — NOT Float.MIN_VALUE (2^-149). */
    private const val MIN_NORMAL_FLOAT = 1.17549435E-38f
    private const val MIN_NORMAL_DOUBLE = 1.1754943508222875E-38

    fun computeLinearGain(
        info: SoundCheckLoudnessInfo?,
        enabled: Boolean,
        adjustToAlbumLoudness: Boolean = false,
        forceAlbumLoudness: Boolean = false,
        targetLoudnessOverrideDb: Double? = null,
        maxPeakLevelOverrideDb: Double? = null,
    ): Float {
        if (!enabled || info == null) return 1.0f
        if (info.mediaKind != SoundCheckLoudnessInfo.MEDIA_KIND_MUSIC &&
            info.mediaKind != SoundCheckLoudnessInfo.MEDIA_KIND_MUSIC_VIDEO
        ) {
            return 1.0f
        }
        val gainDb = computeGainDb(
            info = info,
            adjustToAlbumLoudness = adjustToAlbumLoudness,
            forceAlbumLoudness = forceAlbumLoudness,
            targetLoudnessOverrideDb = targetLoudnessOverrideDb,
            maxPeakLevelOverrideDb = maxPeakLevelOverrideDb,
        ) ?: return 1.0f
        return 10.0.pow(gainDb * 0.05).toFloat()
    }

    /** Returns dB adjustment, or null when iOS returns paramErr (-50) and leaves scalar at 1.0. */
    fun computeGainDb(
        info: SoundCheckLoudnessInfo,
        adjustToAlbumLoudness: Boolean,
        forceAlbumLoudness: Boolean = false,
        targetLoudnessOverrideDb: Double? = null,
        maxPeakLevelOverrideDb: Double? = null,
    ): Double? {
        // iOS LID media-kind gate (isMusic is checked before any dictionary values are read).
        if (info.mediaKind != SoundCheckLoudnessInfo.MEDIA_KIND_MUSIC &&
            info.mediaKind != SoundCheckLoudnessInfo.MEDIA_KIND_MUSIC_VIDEO
        ) {
            return 0.0
        }

        var target = DEFAULT_TARGET_LOUDNESS_DB
        var program = 0.0
        var truePeak = ABSENT_TRUE_PEAK_DB
        var maxAdjust = DEFAULT_MAX_ADJUST_DB
        var roundToInteger = false

        val useAlbum = forceAlbumLoudness || adjustToAlbumLoudness
        val album = if (useAlbum) info.album else null
        val main = info.main

        when {
            album != null -> {
                val loudness = album.programLoudnessDb
                if (!loudness.isFinite()) return null
                program = loudness.toDouble()
                album.truePeakDb?.let { tp -> if (!tp.isFinite()) return null else truePeak = tp.toDouble() }
            }
            main != null -> {
                val loudness = main.programLoudnessDb
                if (!loudness.isFinite()) return null
                program = loudness.toDouble()
                main.truePeakDb?.let { tp -> if (!tp.isFinite()) return null else truePeak = tp.toDouble() }
            }
            info.precalculatedScAdjustment != null -> {
                val precalc = info.precalculatedScAdjustment
                if (!precalc.isFinite()) return null
                val pclamp = maxOf(precalc, MIN_NORMAL_FLOAT)
                val dB = 20.0 * log10(pclamp.toDouble())
                program = -16.0 - dB
                maxAdjust = minOf(dB, DEFAULT_MAX_ADJUST_DB)
                // truePeak stays -144.0 (peak headroom is not read on precalc path).
            }
            info.soundCheckInfo != null -> {
                val coeff = info.soundCheckInfo.avePerceivedPowerCoeff
                if (coeff <= 0L) return null
                val ratio = 1000.0 / coeff.toDouble()
                program = -16.0 - 20.0 * log10(sqrt(ratio))
                truePeak = info.soundCheckInfo.peakAmplitude?.let { peak ->
                    val linear = maxOf(peak.toDouble() / 32767.0, MIN_NORMAL_DOUBLE)
                    20.0 * log10(linear)
                } ?: ABSENT_TRUE_PEAK_DB
                roundToInteger = true
            }
            else -> {
                // "LID HAS NO LOUDNESS INFO": iOS leaves *outLinearScalar at 1.0 and returns 0.
                return 0.0
            }
        }

        // LID per-item overrides replace default (and preference) target/max peak.
        targetLoudnessOverrideDb?.let { target = it }
        val maxPeak = maxPeakLevelOverrideDb ?: DEFAULT_MAX_PEAK_LEVEL_DB

        var diff = target - program
        if (diff > 0.0) {
            val allowed = maxOf(0.0, maxPeak - truePeak)
            diff = minOf(diff, allowed)
            diff = minOf(diff, maxAdjust)
        }
        if (roundToInteger) {
            diff = floor(diff + 0.5)
        }
        return diff
    }
}

/**
 * Decides whether a playback session is an iOS-style album play event (`MPModelPlayEvent.itemType == 1`),
 * which selects `alou` over `tlou` when both are present.
 */
object SoundCheckPlayContext {
    fun isAlbumPlayEvent(
        queueId: String?,
        sourcePlaylistId: String? = null,
        continuationAlbumId: String? = null,
    ): Boolean {
        if (!sourcePlaylistId.isNullOrBlank()) return false
        if (!continuationAlbumId.isNullOrBlank()) return true
        if (queueId == null) return false
        // Source detail screens build ids as "source-<providerId>-<wireType>-<contentId>".
        if (queueId.startsWith("source-")) {
            val rest = queueId.removePrefix("source-")
            val firstDash = rest.indexOf('-')
            if (firstDash <= 0) return false
            val provider = rest.substring(0, firstDash)
            if (!provider.all { it.isLetterOrDigit() || it == '_' }) return false
            return rest.removePrefix("$provider-").startsWith("album-")
        }
        // LocalSongListScreen builds "local_<filterType>+<filterValue>" with filterType == "album".
        return queueId.startsWith("local_album+")
    }
}
