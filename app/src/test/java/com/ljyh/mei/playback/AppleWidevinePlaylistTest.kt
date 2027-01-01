package com.ljyh.mei.playback

import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleWidevinePlaylistTest {
    private val keyId = ByteArray(16) { index -> (index + 1).toByte() }
    private val keyDataUri = "data:text/plain;base64," + Base64.getEncoder().encodeToString(keyId)
    private val psshDataUri = "data:text/plain;base64," +
        Base64.getEncoder().encodeToString(AppleWidevinePlaylist.buildWidevineCencPssh(keyId))

    @Test fun isoKeyBecomesWidevineCencPsshAndRelativeUrisBecomeAbsolute() {
        val m3u8 = listOf(
            "#EXTM3U",
            "#EXT-X-VERSION:7",
            "#EXT-X-MAP:URI=\"init.mp4\"",
            "#EXT-X-KEY:METHOD=ISO-23001-7,URI=\"$keyDataUri\"",
            "#EXTINF:3.0,",
            "segments/1.m4s",
        ).joinToString("\n")

        val rewritten = AppleWidevinePlaylist.rewrite(m3u8, "https://cdn.example/path/list.m3u8")

        assertEquals(keyDataUri, rewritten.keyUri)
        assertTrue(rewritten.text.contains(
            "METHOD=SAMPLE-AES-CENC,KEYFORMAT=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\""
        ))
        assertTrue(rewritten.text.contains("URI=\"$psshDataUri\""))
        assertFalse(rewritten.text.contains("METHOD=ISO-23001-7"))
        assertTrue(rewritten.text.contains("URI=\"https://cdn.example/path/init.mp4\""))
        assertTrue(rewritten.text.contains("https://cdn.example/path/segments/1.m4s"))
    }

    @Test fun masterPlaylistMediaAttributesAndVariantUrisBecomeAbsolute() {
        val m3u8 = listOf(
            "#EXTM3U",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",URI=\"audio/media.m3u8\"",
            "#EXT-X-STREAM-INF:BANDWIDTH=128000,GROUP-ID=\"audio\"",
            "video/media.m3u8",
        ).joinToString("\n")

        val rewritten = AppleWidevinePlaylist.rewrite(m3u8, "https://cdn.example/path/master.m3u8")

        assertTrue(rewritten.text.contains("URI=\"https://cdn.example/path/audio/media.m3u8\""))
        assertTrue(rewritten.text.contains("https://cdn.example/path/video/media.m3u8"))
    }

    @Test fun sessionKeyLineIsRewrittenAndCaptured() {
        val m3u8 = "#EXTM3U\n#EXT-X-SESSION-KEY:METHOD=ISO-23001-7,URI=\"$keyDataUri\"\n"

        val rewritten = AppleWidevinePlaylist.rewrite(m3u8, "https://cdn.example/master.m3u8")

        assertEquals(keyDataUri, rewritten.keyUri)
        assertTrue(rewritten.text.contains("METHOD=SAMPLE-AES-CENC"))
        assertTrue(rewritten.text.contains("URI=\"$psshDataUri\""))
    }

    @Test fun cencPsshMatchesTheWidevineHeaderAppleExpects() {
        assertArrayEquals(
            byteArrayOf(0x08, 0x01, 0x12, 16) + keyId,
            AppleWidevinePlaylist.buildWidevineCencPssh(keyId),
        )
    }

    @Test fun extractKeyUriPrefersAWidevineKeyOverAFairPlayOne() {
        val m3u8 = listOf(
            "#EXTM3U",
            "#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI=\"skd://fairplay\"",
            "#EXT-X-KEY:METHOD=ISO-23001-7,URI=\"$keyDataUri\"",
        ).joinToString("\n")

        assertEquals(keyDataUri, AppleWidevinePlaylist.extractKeyUri(m3u8))
    }
}
