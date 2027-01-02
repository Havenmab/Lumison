package com.ljyh.mei.ui.component.player.component

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerActionToolbarTest {
    @Test
    fun playlistBadgePrefersSingleRepeatThenShuffleThenRepeatAll() {
        assertEquals("repeat.1", playlistModeBadgeSymbol(shuffleEnabled = true, repeatMode = Player.REPEAT_MODE_ONE))
        assertEquals("shuffle", playlistModeBadgeSymbol(shuffleEnabled = true, repeatMode = Player.REPEAT_MODE_ALL))
        assertEquals("repeat", playlistModeBadgeSymbol(shuffleEnabled = false, repeatMode = Player.REPEAT_MODE_ALL))
        assertNull(playlistModeBadgeSymbol(shuffleEnabled = false, repeatMode = Player.REPEAT_MODE_OFF))
    }
}
