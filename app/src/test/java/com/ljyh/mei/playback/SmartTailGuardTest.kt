package com.ljyh.mei.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.ljyh.mei.playback.automix.AutoMixSmartPcmProcessor
import com.ljyh.mei.playback.automix.AutoMixSmartState
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class SmartTailGuardTest {
    @Test
    fun multichannelAtmosOrMismatchedItemNeverHoldsSmartTail() {
        // Atmos 12ch PCM (pcmSupported=false): must not hold oldActive even for style 44.
        assertFalse(smartTailShouldKeepDeck(44, smartStateActive = true, pcmSupported = false, oldActiveMediaId = "A", outgoingMediaId = "A"))
        assertFalse(smartTailShouldKeepDeck(33, smartStateActive = true, pcmSupported = false, oldActiveMediaId = "A", outgoingMediaId = "A"))
        // Stereo PCM supported + matching outgoing item: hold allowed.
        assertTrue(smartTailShouldKeepDeck(44, smartStateActive = true, pcmSupported = true, oldActiveMediaId = "A", outgoingMediaId = "A"))
        // Already advanced into next item or non-tail style: never hold.
        assertFalse(smartTailShouldKeepDeck(44, smartStateActive = true, pcmSupported = true, oldActiveMediaId = "B", outgoingMediaId = "A"))
        assertFalse(smartTailShouldKeepDeck(20, smartStateActive = true, pcmSupported = true, oldActiveMediaId = "A", outgoingMediaId = "A"))
        assertFalse(smartTailShouldKeepDeck(null, smartStateActive = true, pcmSupported = true, oldActiveMediaId = "A", outgoingMediaId = "A"))
    }

    @Test
    fun tailQueueTrimCutsEverythingAfterCurrentOutgoingOnly() {
        assertEquals(4 to 10, tailGuardQueueTrim(curIndex = 3, mediaItemCount = 10, currentItemMatchesOutgoing = true))
        assertNull(tailGuardQueueTrim(curIndex = 9, mediaItemCount = 10, currentItemMatchesOutgoing = true))
        assertNull(tailGuardQueueTrim(curIndex = 3, mediaItemCount = 10, currentItemMatchesOutgoing = false))
    }

    @Test
    fun smartPcmPublishesPcmSupportedAndFinishesTailOnUnexpectedNewStream() {
        val state = AutoMixSmartState()
        state.activate(style = 44, 0.0, 0.05, 0.0, 8.0)
        val processor = AutoMixSmartPcmProcessor(state)
        // 12ch Atmos PCM -> pcmSupported false, never holds tail.
        processor.configure(AudioProcessor.AudioFormat(48_000, 12, C.ENCODING_PCM_16BIT))
        assertFalse(state.pcmSupported)
        // Stereo PCM -> pcmSupported true; feed past end -> tailFinished eventually true via EOS/getOutput.
        processor.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        assertTrue(state.pcmSupported)
        // Feed a small piece of stereo PCM at 0.0s (inside [0, 0.05] smart region) so effect engages.
        processor.queueInput(ByteBuffer.allocateDirect(4800 * 2 * 2))
        processor.getOutput()
        // Also verify early EOS before smart region just marks tailFinished without hanging.
        processor.queueEndOfStream()
        var guard = 0
        while (!state.tailFinished && guard++ < 20_000) {
            processor.getOutput()
        }
        assertTrue(state.tailFinished)
    }

    @Test
    fun eosBeforeSmartRegionMarksTailFinishedQuickly() {
        val state = AutoMixSmartState()
        state.activate(style = 44, 222.84, 228.97, 0.0, 6.0)
        val processor = AutoMixSmartPcmProcessor(state)
        processor.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        assertTrue(state.pcmSupported)
        // Only feed 1 s of PCM at song position 0 (far before 222.84s smart region), then EOS.
        processor.queueInput(ByteBuffer.allocateDirect(48_000 * 2 * 2))
        processor.getOutput()
        processor.queueEndOfStream()
        var guard = 0
        while (!state.tailFinished && guard++ < 1_000) {
            processor.getOutput()
        }
        assertTrue("early EOS before smart region must finish tail flag quickly", state.tailFinished)
    }
}
