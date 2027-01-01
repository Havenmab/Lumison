package com.ljyh.mei.ui.component.player.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.media3.common.util.UnstableApi
import io.github.neoruaa.glasmio.icons.SfIcon
import com.ljyh.mei.R
import com.ljyh.mei.ui.local.LocalPlayerConnection

internal val PLAYER_ACTION_BUTTON_SIZE = 48.dp
/** Diameter of the selected-state circle behind the lyrics and queue glyphs. */
internal val PLAYER_ACTION_CIRCLE_SIZE = 36.dp
internal const val PLAYER_ACTION_OPACITY = 0.5f

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun PlayerActionToolbar(
    lyricsVisible: Boolean,
    queueVisible: Boolean,
    onLyricClick: () -> Unit,
    onAudioOutputClick: () -> Unit,
    onPlaylistClick: () -> Unit,
    modifier: Modifier = Modifier,
    evenSpacing: Boolean = false,
    /** Move the first/last weighted button outward by this distance (portrait glyph alignment). */
    outerShift: Dp = 0.dp,
    /** Extend an evenly spaced row by this distance on both sides (landscape circle alignment). */
    edgeOverhang: Dp = 0.dp,
) {
    val connection = LocalPlayerConnection.current ?: return
    val lyricsAvailable = rememberLyricsAvailable(connection)
    val edgeAligned = edgeOverhang > 0.dp
    val rowModifier = if (edgeAligned) Modifier.layout { measurable, constraints ->
        val overhang = edgeOverhang.roundToPx()
        val width = constraints.maxWidth + overhang * 2
        val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
        layout(constraints.maxWidth, placeable.height) { placeable.place(-overhang, 0) }
    } else Modifier.fillMaxWidth()
    Row(
        modifier.then(rowModifier).alpha(PLAYER_ACTION_OPACITY),
        horizontalArrangement = when {
            edgeAligned -> Arrangement.SpaceBetween
            evenSpacing -> Arrangement.SpaceEvenly
            else -> Arrangement.Start
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val slot = when {
            edgeAligned -> Modifier.width(PLAYER_ACTION_BUTTON_SIZE)
            evenSpacing -> Modifier.width(TransportButtonSize)
            else -> Modifier.weight(1f)
        }
        if (!evenSpacing) Spacer(Modifier.weight(TransportEdgeWeight))
        Box(
            slot.then(
                if (!edgeAligned && outerShift != 0.dp) Modifier.offset(x = -outerShift) else Modifier
            ),
            contentAlignment = Alignment.Center,
        ) {
            PlayerPageActionButton(
                systemName = if (lyricsVisible) "quote.bubble.fill" else "quote.bubble",
                contentDescription = stringResource(R.string.player_action_lyrics),
                isSelected = lyricsVisible,
                pressedAlpha = 0.6f,
                enabled = lyricsAvailable,
                onClick = onLyricClick,
            )
        }
        Box(slot, contentAlignment = Alignment.Center) {
            AudioOutputButton(onClick = onAudioOutputClick)
        }
        Box(
            slot.then(
                if (!edgeAligned && outerShift != 0.dp) Modifier.offset(x = outerShift) else Modifier
            ),
            contentAlignment = Alignment.Center,
        ) {
            PlayerPageActionButton(
                systemName = "list.bullet",
                contentDescription = stringResource(R.string.player_action_queue),
                isSelected = queueVisible,
                iconSize = 22.dp,
                iconWeight = FontWeight.SemiBold,
                pressedAlpha = 0.6f,
                onClick = onPlaylistClick,
            )
        }
        if (!evenSpacing) Spacer(Modifier.weight(TransportEdgeWeight))
    }
}

@Composable
internal fun AudioOutputButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    ShadowedIconButton(onClick = onClick, modifier = modifier, pressedAlpha = 0.6f) {
        SfIcon(
            "airplay.audio", stringResource(R.string.player_action_airplay),
            size = 22.dp, weight = FontWeight.Medium, tint = Color.White,
        )
    }
}

private const val DISABLED_ALPHA = 0.35f

@Composable
internal fun PlayerPageActionButton(
    systemName: String,
    contentDescription: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    iconSize: Dp = 24.dp,
    iconWeight: FontWeight = FontWeight.Medium,
    pressedAlpha: Float = 0.3f,
    enabled: Boolean = true,
    showSelectedBackground: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val selectedBackground = isSelected && showSelectedBackground
    ShadowedIconButton(
        modifier = modifier.semantics { selected = isSelected }.alpha(if (enabled) 1f else DISABLED_ALPHA),
        onClick = onClick,
        enabled = enabled,
        pressedAlpha = pressedAlpha,
        dimOnPress = !selectedBackground,
    ) {
        Box(
            modifier = Modifier
                .size(PLAYER_ACTION_CIRCLE_SIZE)
                .then(
                    if (selectedBackground) Modifier.graphicsLayer {
                        // Keep the glyph cutout inside the button background.
                        compositingStrategy = CompositingStrategy.Offscreen
                    } else Modifier
                )
                .background(if (selectedBackground) Color.White else Color.Transparent, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            SfIcon(
                systemName = systemName,
                contentDescription = contentDescription,
                modifier = Modifier.playerIconCutout(selectedBackground),
                tint = Color.White,
                size = iconSize,
                weight = iconWeight,
            )
        }
    }
}

internal fun Modifier.playerIconCutout(active: Boolean): Modifier =
    if (active) graphicsLayer {
        blendMode = BlendMode.DstOut
        compositingStrategy = CompositingStrategy.Offscreen
    } else this

@Composable
fun ShadowedIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    pressedAlpha: Float = 0.3f,
    dimOnPress: Boolean = true,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    Box(
        modifier = modifier
            .size(PLAYER_ACTION_BUTTON_SIZE)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.graphicsLayer {
                alpha = if (isPressed && dimOnPress) pressedAlpha else 1f
            }
        ) {
            content()
        }
    }
}
