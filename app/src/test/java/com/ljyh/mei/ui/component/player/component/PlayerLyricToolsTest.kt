package com.ljyh.mei.ui.component.player.component

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize
import io.github.zennmn.lyrickt.LyricLine
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricToken
import io.github.zennmn.lyrickt.LyricVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerLyricToolsTest {
    @Test
    fun upwardMenuIncludesTheButtonEvenWhenItOnlyFitsWithTheButtonHeight() {
        val anchor = Rect(24f, 96f, 60f, 132f)
        val viewport = lyricMenuViewport(
            anchor, IntSize(390, 844), safeTop = 24, safeBottom = 16,
            menuHeight = 108, opensDownward = false,
        )
        assertEquals(Rect(0f, 0f, 390f, anchor.bottom), viewport)
    }

    @Test
    fun downwardMenuStartsAtTheTopOfTheButton() {
        val anchor = Rect(720f, 64f, 756f, 100f)
        val viewport = lyricMenuViewport(
            anchor, IntSize(800, 600), safeTop = 24, safeBottom = 16,
            menuHeight = 108, opensDownward = true,
        )
        assertEquals(Rect(0f, anchor.top, 800f, 600f), viewport)
    }

    @Test
    fun menuCanFlipWhenThereIsNoRoomInsideTheSafeArea() {
        val window = IntSize(390, 300)
        assertNull(lyricMenuViewport(Rect(24f, 88f, 60f, 124f), window, 24, 16, 108, false))
        assertNull(lyricMenuViewport(Rect(24f, 180f, 60f, 216f), window, 24, 16, 108, true))
    }

    @Test
    fun singFillFollowsTheLevelFromTheBottomAtRestAndWhileStretched() {
        assertEquals(81f, lyricFillTop(90f, 0.1f), 0.001f)
        assertEquals(67.5f, lyricFillTop(135f, 0.5f), 0.001f)
        assertEquals(0f, lyricFillTop(135f, 1.01f), 0f)
        assertEquals(135f, lyricFillTop(135f, -0.01f), 0f)
    }

    @Test
    fun emptySongsAndBlankAnnotationsAreUnavailable() {
        val noSong: LyricSong? = null
        val song = LyricSong(
            lines = listOf(
                LyricLine(
                    begin = 0L,
                    end = 1_000L,
                    main = LyricVoice(translation = "  ", pronunciation = "\n"),
                    background = LyricVoice(),
                ),
            ),
        )

        assertFalse(noSong.hasTranslation())
        assertFalse(LyricSong().hasPronunciation())
        assertFalse(song.hasTranslation())
        assertFalse(song.hasPronunciation())
    }

    @Test
    fun annotationsInBackgroundVoicesAreAvailable() {
        val song = LyricSong(
            lines = listOf(
                LyricLine(
                    begin = 0L,
                    end = 1_000L,
                    main = LyricVoice(text = "Main"),
                    background = LyricVoice(translation = "背景翻译", pronunciation = "haikei"),
                ),
            ),
        )

        assertTrue(song.hasTranslation())
        assertTrue(song.hasPronunciation())
    }

    @Test
    fun tokenPronunciationMakesThePronunciationOptionAvailable() {
        val song = LyricSong(
            lines = listOf(
                LyricLine(
                    begin = 0L,
                    end = 1_000L,
                    main = LyricVoice(
                        text = "歌",
                        tokens = listOf(LyricToken(0L, 1_000L, "歌", pronunciation = "うた")),
                    ),
                ),
            ),
        )

        assertTrue(song.hasPronunciation())
    }
}
