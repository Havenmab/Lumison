package com.ljyh.mei.ui.component.player.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Touch activity on the player controls.
 *
 * [active] stays true while any finger is down on the controls so auto-hide cannot fire in the
 * middle of a gesture. [revision] advances when the last finger lifts so every completed
 * operation (seek drag, play/pause tap, skip, tool tap, volume drag) restarts the full auto-hide
 * delay, even when a quick tap never spans a recomposition.
 */
@Stable
internal class PlayerControlsInteractionState {
    var active by mutableStateOf(false)
        private set
    var revision by mutableLongStateOf(0L)
        private set

    fun onPressed() {
        if (!active) active = true
    }

    fun onReleased() {
        if (active) active = false
        revision += 1L
    }
}

@Composable
internal fun rememberPlayerControlsInteractionState(): PlayerControlsInteractionState =
    remember { PlayerControlsInteractionState() }

/**
 * Observes pointer activity anywhere in this subtree before children consume it. It never
 * consumes events; it only informs the lyric controls' auto-hide timer.
 */
internal fun Modifier.trackPlayerControlsInteraction(
    state: PlayerControlsInteractionState,
): Modifier = pointerInput(state) {
    awaitPointerEventScope {
        val pressed = mutableSetOf<androidx.compose.ui.input.pointer.PointerId>()
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val wasActive = pressed.isNotEmpty()
                event.changes.forEach { change ->
                    if (change.pressed) pressed.add(change.id) else pressed.remove(change.id)
                }
                val isActive = pressed.isNotEmpty()
                if (!wasActive && isActive) state.onPressed()
                if (wasActive && !isActive) state.onReleased()
            }
        } finally {
            if (pressed.isNotEmpty()) state.onReleased()
        }
    }
}
