package com.ljyh.mei.playback.soundcheck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow

class SoundCheckGainCalculatorTest {
    private fun assertDb(expectedDb: Double, actualLinear: Float, tolDb: Double = 1e-4) {
        val actualDb = 20.0 * kotlin.math.log10(actualLinear.toDouble())
        assertEquals(expectedDb, actualDb, tolDb)
    }

    @Test fun blindingLightsVariantsMatchReportTable() {
        // Report §3.2 Blinding Lights (single): tlou program -7.75 / TP +1.1875 -> -8.25 dB
        val stereo = SoundCheckLoudnessInfo(
            main = SoundCheckItuLoudness(-7.75f, 1.1875f),
            album = SoundCheckItuLoudness(-7.75f, 1.1875f),
        )
        assertDb(-8.25, SoundCheckMath.computeLinearGain(stereo, enabled = true, adjustToAlbumLoudness = false))
        assertDb(-8.25, SoundCheckMath.computeLinearGain(stereo, enabled = true, adjustToAlbumLoudness = true))

        val downmix = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-16.75f, -4.5f))
        assertDb(0.75, SoundCheckMath.computeLinearGain(downmix, enabled = true))

        val binaural = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-15.25f, -3.4375f))
        assertDb(-0.75, SoundCheckMath.computeLinearGain(binaural, enabled = true))

        val atmos = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-17.25f, -7.5625f))
        assertDb(1.25, SoundCheckMath.computeLinearGain(atmos, enabled = true))
    }

    @Test fun album1989AlbumVsTrackSelectionAndPeakLimiting() {
        val info = SoundCheckLoudnessInfo(
            main = SoundCheckItuLoudness(-8.5f, -0.5f), // e.g. Blank Space tlou -> -7.5 dB
            album = SoundCheckItuLoudness(-6.75f, 2.28125f), // 1989 stereo alou -> -9.25 dB
        )
        assertDb(-7.5, SoundCheckMath.computeLinearGain(info, enabled = true, adjustToAlbumLoudness = false))
        assertDb(-9.25, SoundCheckMath.computeLinearGain(info, enabled = true, adjustToAlbumLoudness = true))
        assertDb(-9.25, SoundCheckMath.computeLinearGain(info, enabled = true, adjustToAlbumLoudness = false, forceAlbumLoudness = true))

        // Binaural album: program -17.5, TP -1.90625 -> target +1.5 capped by headroom 0.90625
        val binAlbum = SoundCheckLoudnessInfo(
            main = SoundCheckItuLoudness(-8.5f, 0f),
            album = SoundCheckItuLoudness(-17.5f, -1.90625f),
        )
        assertDb(0.90625, SoundCheckMath.computeLinearGain(binAlbum, enabled = true, adjustToAlbumLoudness = true), 1e-5)

        // Atmos album: program -19.75, TP -3.59375 -> target +3.75 capped by headroom 2.59375
        val atmosAlbum = SoundCheckLoudnessInfo(
            album = SoundCheckItuLoudness(-19.75f, -3.59375f),
        )
        assertDb(2.59375, SoundCheckMath.computeLinearGain(atmosAlbum, enabled = true, adjustToAlbumLoudness = true), 1e-5)
    }

    @Test fun albumParamsMissingFallsBackToMain() {
        val info = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-10f, -2f))
        assertDb(-6.0, SoundCheckMath.computeLinearGain(info, enabled = true, adjustToAlbumLoudness = true))
    }

    @Test fun negativeGainIsNotPeakLimitedAndTruePeakAbsentDefaultsToMinus144() {
        // Loud program (-2 LUFS) and very low true peak (-40 dBTP): negative gain is still -14 dB,
        // never reduced by headroom (which would be negative -> 0 for positive gain).
        val loud = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-2f, -40f))
        assertDb(-14.0, SoundCheckMath.computeLinearGain(loud, enabled = true))

        // Missing true peak (null) defaults to -144 -> +30 dB boost capped only by maxAdjust 20 dB.
        val quietNoTp = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-40f, null))
        assertDb(20.0, SoundCheckMath.computeLinearGain(quietNoTp, enabled = true))
    }

    @Test fun peakLimitFloorIsZeroForPositiveGain() {
        // Quiet program (-20 LUFS -> wants +4 dB) but true peak already above ceiling (+0.5 dBTP):
        // max(0, -1 - 0.5) = 0 -> positive gain capped to 0 dB (never attenuated by limiter).
        val overCeiling = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-20f, 0.5f))
        assertEquals(1.0f, SoundCheckMath.computeLinearGain(overCeiling, enabled = true))
    }

    @Test fun precedenceMainOverPrecalcOverSoundCheckInfo() {
        val legacy = SoundCheckLegacyInfo(avePerceivedPowerCoeff = 2000, peakAmplitude = 32767)
        val precalc = 10.0.pow(-5.0 / 20.0).toFloat()
        val infoAll = SoundCheckLoudnessInfo(
            main = SoundCheckItuLoudness(-10f, null),
            precalculatedScAdjustment = precalc,
            soundCheckInfo = legacy,
        )
        assertDb(-6.0, SoundCheckMath.computeLinearGain(infoAll, enabled = true))

        val infoPrecalcAndLegacy = infoAll.copy(main = null)
        assertDb(-5.0, SoundCheckMath.computeLinearGain(infoPrecalcAndLegacy, enabled = true))

        val infoLegacyOnly = infoAll.copy(main = null, precalculatedScAdjustment = null)
        // coeff=2000 -> +3.0103 dB? No: target - program = -16 - (-16 - 10*log10(1000/2000)) = 10*log10(1000/2000) = -3.01 -> -3 dB
        assertDb(-3.0, SoundCheckMath.computeLinearGain(infoLegacyOnly, enabled = true))
    }

    @Test fun soundCheckInfoIntegerRoundingAndExamples() {
        fun gainForCoeff(coeff: Long): Float = SoundCheckMath.computeLinearGain(
            SoundCheckLoudnessInfo(soundCheckInfo = SoundCheckLegacyInfo(coeff, null)),
            enabled = true,
        )
        assertDb(3.0, gainForCoeff(500))
        assertDb(-3.0, gainForCoeff(2000))
        assertEquals(1.0f, gainForCoeff(1000))

        // Positive gain is peak-limited BEFORE integer rounding: coeff=400 wants ~+3.98 dB;
        // with peak=32767 (TP = 0 dBFS), headroom = max(0, -1 - 0) = -1 -> 0 -> capped to 0 -> rounds to 0 dB.
        val limited = SoundCheckLoudnessInfo(soundCheckInfo = SoundCheckLegacyInfo(400, 32767))
        assertEquals(1.0f, SoundCheckMath.computeLinearGain(limited, enabled = true))

        // Zero coefficient is an iOS error (-50) -> unity gain.
        val zeroCoeff = SoundCheckLoudnessInfo(soundCheckInfo = SoundCheckLegacyInfo(0, null))
        assertEquals(1.0f, SoundCheckMath.computeLinearGain(zeroCoeff, enabled = true))
    }

    @Test fun precalcPathCapsPositiveBoostByMaxAdjust() {
        // precalc represents +25 dB requested boost (linear 10^(25/20)): maxAdjust = min(25, 20) = 20 dB.
        val bigBoost = 10.0.pow(25.0 / 20.0).toFloat()
        val info = SoundCheckLoudnessInfo(precalculatedScAdjustment = bigBoost)
        assertDb(20.0, SoundCheckMath.computeLinearGain(info, enabled = true))
        // precalc linear amplitude round-trips dB gain directly.
        val minus7 = 10.0.pow(-7.0 / 20.0).toFloat()
        assertDb(-7.0, SoundCheckMath.computeLinearGain(SoundCheckLoudnessInfo(precalculatedScAdjustment = minus7), enabled = true))
    }

    @Test fun gatesDisabledNonMusicMissingAndNonFiniteReturnUnity() {
        val normal = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-8f, 0f))
        assertEquals(1.0f, SoundCheckMath.computeLinearGain(normal, enabled = false))
        assertEquals(1.0f, SoundCheckMath.computeLinearGain(null, enabled = true))
        assertEquals(1.0f, SoundCheckMath.computeLinearGain(SoundCheckLoudnessInfo(), enabled = true))
        val podcast = normal.copy(mediaKind = "Podcast")
        assertEquals(1.0f, SoundCheckMath.computeLinearGain(podcast, enabled = true))
        val movie = normal.copy(mediaKind = "Movie")
        assertEquals(1.0f, SoundCheckMath.computeLinearGain(movie, enabled = true))
        val musicVideo = normal.copy(mediaKind = "Music Video")
        assertDb(-8.0, SoundCheckMath.computeLinearGain(musicVideo, enabled = true))
        val nanProgram = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(Float.NaN, null))
        assertEquals(1.0f, SoundCheckMath.computeLinearGain(nanProgram, enabled = true))
        val infPrecalc = SoundCheckLoudnessInfo(precalculatedScAdjustment = Float.POSITIVE_INFINITY)
        assertEquals(1.0f, SoundCheckMath.computeLinearGain(infPrecalc, enabled = true))
    }

    @Test fun targetAndMaxPeakOverrides() {
        val info = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-16f, -6f))
        // Override target to -13 (LM iPhone BuiltIn SC_LoudnessTarget); TP=-6 gives 5 dB headroom to -1 ceiling -> +3 dB.
        assertDb(3.0, SoundCheckMath.computeLinearGain(info, enabled = true, targetLoudnessOverrideDb = -13.0))
        // Quiet track wanting boost with peak ceiling overridden higher: -20 LUFS -> +4 at target -16, ceiling override -2 with TP -3 -> headroom 1 dB.
        val quiet = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-20f, -3f))
        assertDb(1.0, SoundCheckMath.computeLinearGain(quiet, enabled = true, maxPeakLevelOverrideDb = -2.0))
        assertTrue(abs(SoundCheckMath.computeLinearGain(info, true) - 1.0f) < 1e-5f)
        assertNull(SoundCheckMath.computeGainDb(SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(Float.NaN, null)), false))
    }
}
