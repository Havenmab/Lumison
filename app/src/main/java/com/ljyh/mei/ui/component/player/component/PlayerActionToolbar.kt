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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import io.github.neoruaa.glasmio.icons.SfIcon
import com.ljyh.mei.R
import com.ljyh.mei.playback.PlayerConnection
import com.ljyh.mei.ui.local.LocalPlayerConnection

internal val PLAYER_ACTION_BUTTON_SIZE = 48.dp
/** Diameter of the selected-state circle behind the lyrics and queue glyphs. */
internal val PLAYER_ACTION_CIRCLE_SIZE = 36.dp
internal const val PLAYER_ACTION_OPACITY = 0.5f
/** Diameter of the active play-mode badge on the queue glyph's top-right corner (Figure 2). */
internal val PLAYER_ACTION_BADGE_SIZE = 20.dp
internal val PLAYER_ACTION_BADGE_GLYPH_SIZE = 13.dp
/** Badge centre offset from the queue button centre, measured from Figure 2. */
internal val PLAYER_ACTION_BADGE_OFFSET_X = 20.dp
internal val PLAYER_ACTION_BADGE_OFFSET_Y = (-18).dp
internal const val PLAYER_ACTION_BADGE_FILL_ALPHA = 0.08f
/**
 * Room the additive toolbar layer keeps around the queue button so the badge overhang is not
 * clipped. Top covers the 4dp overhang with 1dp slack; end covers the 5dp landscape overhang,
 * the 6dp badge overhang beyond the row, and 1dp slack. Parents still see the original 48dp row.
 */
internal val PLAYER_ACTION_BADGE_TOP_OUTSET = 5.dp
internal val PLAYER_ACTION_BADGE_END_OUTSET = 12.dp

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
    // In landscape the last slot ends `edgeOverhang` past the row, so the badge overhang beyond
    // the row's reported bounds is edgeOverhang + (offset + radius - button half-size).
    val badgeEndOutset = if (edgeAligned) {
        maxOf(PLAYER_ACTION_BADGE_END_OUTSET, edgeOverhang + 6.dp)
    } else PLAYER_ACTION_BADGE_END_OUTSET
    // Dim each button rather than the whole row so the play-mode badge keeps the bright glyph
    // shown in the reference instead of inheriting the row's translucency. The outer layout grows
    // only the additive layer, keeping the badge's top/right overhang inside its clipped bounds.
    Box(
        Modifier
            .playlistBadgeLayerBounds(badgeEndOutset)
            .then(modifier)
            .padding(
                top = PLAYER_ACTION_BADGE_TOP_OUTSET,
                end = badgeEndOutset,
            )
    ) {
        Row(
            rowModifier,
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
                    modifier = Modifier.alpha(PLAYER_ACTION_OPACITY),
                )
            }
            Box(slot, contentAlignment = Alignment.Center) {
                AudioOutputButton(
                    onClick = onAudioOutputClick,
                    modifier = Modifier.alpha(PLAYER_ACTION_OPACITY),
                )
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
                    modifier = Modifier.alpha(PLAYER_ACTION_OPACITY),
                )
                ConnectionPlaylistModeBadge(
                    connection = connection,
                    visible = !queueVisible,
                    modifier = Modifier.offset(
                        x = PLAYER_ACTION_BADGE_OFFSET_X,
                        y = PLAYER_ACTION_BADGE_OFFSET_Y,
                    ),
                )
            }
            if (!evenSpacing) Spacer(Modifier.weight(TransportEdgeWeight))
        }
    }
}

/**
 * Measure the additive toolbar layer with room for the queue badge overhang, while reporting the
 * original row size so the parent layout is unchanged.
 */
private fun Modifier.playlistBadgeLayerBounds(endOutset: Dp): Modifier = layout { measurable, constraints ->
    val endOutsetPx = endOutset.roundToPx()
    val topOutset = PLAYER_ACTION_BADGE_TOP_OUTSET.roundToPx()
    val width = constraints.maxWidth
    val boundedWidth = constraints.hasBoundedWidth
    val childConstraints = constraints.copy(
        minWidth = if (boundedWidth) width + endOutsetPx else constraints.minWidth,
        maxWidth = if (boundedWidth) width + endOutsetPx else constraints.maxWidth,
        maxHeight = if (constraints.hasBoundedHeight) constraints.maxHeight + topOutset else constraints.maxHeight,
    )
    val placeable = measurable.measure(childConstraints)
    layout(if (boundedWidth) width else placeable.width, placeable.height - topOutset) {
        placeable.place(0, -topOutset)
    }
}

/**
 * Map the player's active mode to the queue badge glyph. Shuffle wins when shuffle and repeat
 * are both on, matching PlayerConnection's shuffle-first UI mapping; repeat off has no badge.
 */
internal fun playlistModeBadgeSymbol(shuffleEnabled: Boolean, repeatMode: Int): String? = when {
    shuffleEnabled -> "shuffle"
    repeatMode == Player.REPEAT_MODE_ONE -> "repeat.1"
    repeatMode == Player.REPEAT_MODE_ALL -> "repeat"
    else -> null
}

/** Reads the live play mode from the connection so shuffle / repeat changes refresh the badge. */
@Composable
private fun ConnectionPlaylistModeBadge(
    connection: PlayerConnection,
    visible: Boolean,
    modifier: Modifier = Modifier,
) {
    val player = connection.player
    val shuffleEnabled by connection.shuffleModeEnabled.collectAsState()
    var repeatMode by remember(player) { mutableIntStateOf(player.repeatMode) }
    DisposableEffect(player) {
        repeatMode = player.repeatMode
        val listener = object : Player.Listener {
            override fun onRepeatModeChanged(mode: Int) {
                repeatMode = mode
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    PlaylistModeBadge(
        symbol = if (visible) playlistModeBadgeSymbol(shuffleEnabled, repeatMode) else null,
        modifier = modifier,
    )
}

/**
 * Translucent top-right play-mode badge; draws nothing while [symbol] is null. The fill is a
 * faint white layer over the additive player surface, matching the Figure 2 luminance.
 */
@Composable
internal fun PlaylistModeBadge(
    symbol: String?,
    modifier: Modifier = Modifier,
) {
    if (symbol == null) return
    Box(
        modifier = modifier
            .size(PLAYER_ACTION_BADGE_SIZE)
            .background(Color.White.copy(alpha = PLAYER_ACTION_BADGE_FILL_ALPHA), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        SfIcon(
            systemName = symbol,
            contentDescription = null,
            tint = Color.White,
            size = PLAYER_ACTION_BADGE_GLYPH_SIZE,
            weight = FontWeight.SemiBold,
        )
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
