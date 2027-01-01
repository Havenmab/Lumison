package com.ljyh.mei.source.apple.engine

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.ljyh.mei.source.api.isLossyOnlyAudioTraits
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleCatalogWidevineTest {
    private val gson = Gson()

    @Test fun lossyOnlyTraitsRouteToWidevineEvenWhenTheLossyAssetIsPresent() {
        val attributes = attributes(
            """{"audioTraits":["lossy-stereo"],"extendedAssetUrls":{"plus":"https://cdn.example/a.m4p"}}"""
        )

        assertTrue(AppleCatalog.isWidevineOnly(attributes))
    }

    @Test fun aLosslessTraitKeepsTheTrackOnFairPlay() {
        val attributes = attributes(
            """{"audioTraits":["lossless","lossy-stereo"],"extendedAssetUrls":{"plus":"https://cdn.example/a.m4p"}}"""
        )

        assertFalse(AppleCatalog.isWidevineOnly(attributes))
    }

    @Test fun missingTraitsFallBackToTheNoEncryptedMasterShape() {
        val aacOnly = attributes("""{"extendedAssetUrls":{"plus":"https://cdn.example/a.m4p"}}""")
        val fairPlay = attributes(
            """{"extendedAssetUrls":{"plus":"https://cdn.example/a.m4p","enhancedHls":"https://cdn.example/m.m3u8"}}"""
        )

        assertTrue(AppleCatalog.isWidevineOnly(aacOnly))
        assertFalse(AppleCatalog.isWidevineOnly(fairPlay))
    }

    @Test fun emptyOrMixedTraitListsAreNotLossyOnly() {
        assertFalse(isLossyOnlyAudioTraits(emptyList()))
        assertFalse(isLossyOnlyAudioTraits(listOf("lossy-stereo", "atmos")))
        assertFalse(isLossyOnlyAudioTraits(listOf("hi-res-lossless", "lossy-stereo")))
        assertTrue(isLossyOnlyAudioTraits(listOf("lossy-stereo")))
    }

    private fun attributes(json: String): JsonObject = gson.fromJson(json, JsonObject::class.java)
}
