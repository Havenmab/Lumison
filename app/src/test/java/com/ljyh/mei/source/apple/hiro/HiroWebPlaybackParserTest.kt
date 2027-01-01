package com.ljyh.mei.source.apple.hiro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HiroWebPlaybackParserTest {
    @Test fun readsTheSongListShapeAacOnlyTracksUse() {
        val document = mapOf(
            "status" to 0,
            "songList" to listOf(
                mapOf(
                    "assets" to listOf(
                        mapOf("flavor" to "plus", "URL" to "https://cdn.example/track.m4p"),
                        mapOf(
                            "flavor" to "28:ctrp256",
                            "URL" to "https://play.example/aac.m3u8",
                            "license-url" to "https://play.example/acquireWebPlaybackLicense",
                        ),
                    ),
                ),
            ),
        )

        val source = parseWebPlaybackReply(document)

        assertEquals("https://play.example/aac.m3u8", source?.hlsUrl)
        assertEquals("https://play.example/acquireWebPlaybackLicense", source?.licenseUrl)
        assertEquals("songList.assets:28:ctrp256", source?.origin)
    }

    @Test fun readsTheModernDataShapeWithoutChangingItsPreference() {
        val document = mapOf(
            "data" to listOf(
                mapOf(
                    "attributes" to mapOf(
                        "hls" to "https://play.example/master.m3u8",
                        "assets" to listOf(
                            mapOf(
                                "flavor" to "28:ctrp256",
                                "URL" to "https://play.example/widevine.m3u8",
                                "license-url" to "https://play.example/license",
                            ),
                        ),
                    ),
                ),
            ),
        )

        val source = parseWebPlaybackReply(document)

        assertEquals("https://play.example/master.m3u8", source?.hlsUrl)
        assertEquals("https://play.example/license", source?.licenseUrl)
        assertEquals("data.hls", source?.origin)
    }

    @Test fun readsSongListItemPlaylistUrlAndKeyServerUrl() {
        val document = mapOf(
            "songList" to listOf(
                mapOf(
                    "hls-playlist-url" to "https://play.example/p.m3u8",
                    "hls-key-server-url" to "https://play.example/acquireWebPlaybackLicense",
                ),
            ),
        )

        val source = parseWebPlaybackReply(document)

        assertEquals("https://play.example/p.m3u8", source?.hlsUrl)
        assertEquals("https://play.example/acquireWebPlaybackLicense", source?.licenseUrl)
        assertEquals("songList.hls-playlist-url", source?.origin)
    }

    @Test fun classicM4pAssetIsNotMistakenForAnHlsManifest() {
        val document = mapOf(
            "data" to listOf(
                mapOf(
                    "attributes" to mapOf(
                        "assets" to listOf(
                            mapOf("flavor" to "plus", "URL" to "https://cdn.example/encrypted.m4p"),
                        ),
                    ),
                ),
            ),
        )

        assertNull(parseWebPlaybackReply(document))
    }

    @Test fun shapeDiagnosticsKeepUrlsAndTokensOut() {
        val document = mapOf(
            "songList" to listOf(
                mapOf(
                    "assets" to listOf(
                        mapOf("flavor" to "28:ctrp256", "URL" to "https://secret.example/a.m3u8?token=abc"),
                    ),
                ),
            ),
        )

        val shape = webPlaybackShape(document)

        assertTrue(shape.contains("songList=1"))
        assertTrue(shape.contains("28:ctrp256"))
        assertFalse(shape.contains("secret.example"))
        assertFalse(shape.contains("token"))
    }
}
