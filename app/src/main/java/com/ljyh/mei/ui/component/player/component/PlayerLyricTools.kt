package com.ljyh.mei.ui.component.player.component

import android.view.ViewConfiguration
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.InfiniteTransition
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kyant.shapes.Capsule
import com.ljyh.mei.R
import com.ljyh.mei.constants.LyricRomanizationEnabledKey
import com.ljyh.mei.constants.LyricTranslationEnabledKey
import com.ljyh.mei.playback.PlayerConnection
import com.ljyh.mei.sing.KaraokeSettings
import com.ljyh.mei.ui.component.sheet.LocalPlayerSheet
import com.ljyh.mei.utils.rememberPreference
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.core.defaultGlassColors
import io.github.neoruaa.glasmio.core.glasmioSafeDrawing
import io.github.neoruaa.glasmio.glass.GlassEmphasis
import io.github.neoruaa.glasmio.glass.GlassSurface
import io.github.neoruaa.glasmio.glass.LocalGlassBackdrop
import io.github.neoruaa.glasmio.glass.NavigationGlassMaterial
import io.github.neoruaa.glasmio.glass.glasmioMenuAnchor
import io.github.neoruaa.glasmio.glass.rememberGlasmioMenuAnchorState
import io.github.neoruaa.glasmio.glass.render.Backdrop
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.GlasmioCascadingMenu
import io.github.neoruaa.glasmio.ui.GlasmioCascadingMenuItem
import io.github.neoruaa.glasmio.ui.GlasmioIconButton
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricVoice
import kotlin.math.abs
import kotlinx.coroutines.delay

private const val KARAOKE_PRESS_SCALE = 1.5f
internal val LYRIC_TOOL_BUTTON_SIZE = 36.dp
internal val KARAOKE_DRAG_WIDTH = LYRIC_TOOL_BUTTON_SIZE * KARAOKE_PRESS_SCALE
private val KARAOKE_SLIDER_HEIGHT = LYRIC_TOOL_BUTTON_SIZE * 2.5f
private val KARAOKE_DRAG_HEIGHT = KARAOKE_SLIDER_HEIGHT * KARAOKE_PRESS_SCALE
private val ANNOTATION_ICON_SIZE = 28.dp
private val AnnotationMenuGap = 8.dp
// Two rows (44dp each) plus the menu's 20dp vertical content padding.
private val AnnotationMenuEstimatedHeight = 108.dp
private val LyricMenuIconSize = 20.dp
private const val INACTIVE_TOOL_GLYPH_ALPHA = 0.55f
// The karaoke slider's level indicator is a translucent white overlay over the dark glass
// capsule; keep it subtle so the expanded slider never reads as a white slab.
private const val KARAOKE_TRACK_ALPHA = 0.14f
private const val KARAOKE_LEVEL_FILL_ALPHA = 0.42f
// One step lighter than the previous FontWeight.Black (SF Heavy / W800).
private val TRANSLATE_ICON_WEIGHT = FontWeight.ExtraBold
// One step heavier than GlasmioMenuItem's default Normal symbol weight.
private val LYRIC_MENU_ICON_WEIGHT = FontWeight.Medium

private val KARAOKE_MIN_VALUE = KaraokeSettings.MIN_LEVEL

internal fun LyricSong?.hasTranslation(): Boolean =
    this?.lines?.any { line ->
        line.main.translation.isNotBlank() || line.background.translation.isNotBlank()
    } == true

internal fun LyricSong?.hasPronunciation(): Boolean =
    this?.lines?.any { it.main.hasPronunciation() || it.background.hasPronunciation() } == true

private fun LyricVoice.hasPronunciation(): Boolean =
    pronunciation.isNotBlank() || tokens.any { it.pronunciation.isNotBlank() }

@Composable
private fun PlayerLyricAnnotationButton(
    translationEnabled: Boolean,
    romanizationEnabled: Boolean,
    translationAvailable: Boolean,
    romanizationAvailable: Boolean,
    onTranslationChange: (Boolean) -> Unit,
    onRomanizationChange: (Boolean) -> Unit,
    onMenuOpenChanged: (Boolean) -> Unit,
    backdrop: Backdrop,
    menuOpensDownward: Boolean = false,
    centerMenuHorizontally: Boolean = false,
) {
    if (!translationAvailable && !romanizationAvailable) return

    val showPronunciation = romanizationAvailable && romanizationEnabled
    val showTranslation = translationAvailable && translationEnabled
    val active = showPronunciation || showTranslation
    val description = stringResource(R.string.player_lyrics_annotations)
    val density = LocalDensity.current
    val window = LocalWindowInfo.current.containerSize
    val gapPx = with(density) { AnnotationMenuGap.toPx() }
    val menuHeightPx = with(density) { AnnotationMenuEstimatedHeight.roundToPx() }
    val safeTopPx = WindowInsets.glasmioSafeDrawing.getTop(density)
    val menuAnchor = rememberGlasmioMenuAnchorState()
    var expanded by remember { mutableStateOf(false) }
    val currentOnMenuOpenChanged by rememberUpdatedState(onMenuOpenChanged)
    val openMenu: () -> Unit = {
        if (!expanded) {
            expanded = true
            currentOnMenuOpenChanged(true)
        }
    }
    DisposableEffect(Unit) {
        onDispose { currentOnMenuOpenChanged(false) }
    }
    // Glasmio aligns an upward menu bottom to the anchor bottom; clipping the viewport to the
    // anchor top with a gap both forces the upward direction and keeps the menu clear of the
    // button. Freeze it for this open session so the morph does not move the popup.
    val viewportBounds = remember(
        expanded, menuOpensDownward, window.width, gapPx, menuHeightPx, safeTopPx,
    ) {
        if (!expanded || menuOpensDownward) {
            null
        } else {
            menuAnchor.bounds?.takeIf { bounds ->
                bounds.top - gapPx - safeTopPx >= menuHeightPx
            }?.let { bounds ->
                Rect(0f, 0f, window.width.toFloat(), bounds.top - gapPx)
            }
        }
    }
    // The active button is white prominent glass with a true cutout glyph: the glass and the
    // DstOut glyph share one offscreen layer, so the glyph erases the glass and lets the player
    // backdrop show through. The icon is hidden while the menu owns the anchor so the source
    // morph does not carry a duplicated glyph.
    Box(
        modifier = Modifier
            .size(LYRIC_TOOL_BUTTON_SIZE)
            .then(
                if (active) {
                    Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        GlasmioIconButton(
            onClick = openMenu,
            modifier = Modifier
                .glasmioMenuAnchor(menuAnchor, onOpenMenu = openMenu)
                .semantics {
                    selected = active
                    if (active) contentDescription = description
                },
            backdrop = backdrop,
            emphasis = if (active) GlassEmphasis.Prominent else GlassEmphasis.Regular,
            navigationSurfaceColor = if (active) Color.White else null,
            size = LYRIC_TOOL_BUTTON_SIZE,
        ) {
            if (!active) {
                SfIcon(
                    systemName = "translate",
                    contentDescription = description,
                    tint = Color.White.copy(alpha = INACTIVE_TOOL_GLYPH_ALPHA),
                    size = ANNOTATION_ICON_SIZE,
                    weight = TRANSLATE_ICON_WEIGHT,
                )
            }
        }
        if (active && !expanded) {
            SfIcon(
                systemName = "translate",
                contentDescription = null,
                modifier = Modifier
                    .align(Alignment.Center)
                    .graphicsLayer {
                        blendMode = BlendMode.DstOut
                        compositingStrategy = CompositingStrategy.Offscreen
                    },
                tint = Color.White,
                size = ANNOTATION_ICON_SIZE,
                weight = TRANSLATE_ICON_WEIGHT,
            )
        }
    }
    if (expanded) {
        GlasmioCascadingMenu(
            anchorBounds = menuAnchor.bounds,
            menuAnchorState = menuAnchor,
            items = listOf(
                GlasmioCascadingMenuItem(
                    title = stringResource(
                        if (showPronunciation) {
                            R.string.player_hide_pronunciation
                        } else {
                            R.string.player_show_pronunciation
                        },
                    ),
                    enabled = romanizationAvailable,
                    icon = {
                        LyricAnnotationMenuIcon(
                            systemName = "captions.bubble",
                            slashed = showPronunciation,
                            clearGlyphUnderSlash = true,
                            contentDescription = null,
                        )
                    },
                    onClick = { onRomanizationChange(!romanizationEnabled) },
                ),
                GlasmioCascadingMenuItem(
                    title = stringResource(
                        if (showTranslation) {
                            R.string.player_hide_translation
                        } else {
                            R.string.player_show_translation
                        },
                    ),
                    enabled = translationAvailable,
                    icon = {
                        LyricAnnotationMenuIcon(
                            systemName = "character.bubble",
                            slashed = showTranslation,
                            clearGlyphUnderSlash = false,
                            contentDescription = null,
                        )
                    },
                    onClick = { onTranslationChange(!translationEnabled) },
                ),
            ),
            title = description,
            expandedDescription = stringResource(R.string.menu_expanded),
            collapsedDescription = stringResource(R.string.menu_collapsed),
            onDismiss = {
                expanded = false
                currentOnMenuOpenChanged(false)
            },
            useAccentIcons = false,
            // Portrait clamps the menu to the left edge beside the translate button; landscape
            // anchors near the window centre, where centring the menu keeps it above the button.
            centerHorizontally = centerMenuHorizontally,
            expandFromAnchor = Alignment.CenterHorizontally,
            forceBelowAnchor = menuOpensDownward,
            // Native liquid morph from the glass anchor: the state is attached through
            // Modifier.glasmioMenuAnchor above, so the menu transfers the button's glass.
            morphFromAnchor = true,
            viewportBounds = viewportBounds,
        )
    }
}

/**
 * Menu-row symbol for the annotation actions. The pronunciation action uses a caption bubble
 * with pronunciation marks; enabling slashes the bubble and cuts a gap through the inner glyph so
 * the marks stay readable, while the translation action draws its slash directly over the glyph.
 */
@Composable
private fun LyricAnnotationMenuIcon(
    systemName: String,
    slashed: Boolean,
    clearGlyphUnderSlash: Boolean,
    contentDescription: String?,
) {
    val tint = LocalGlassColors.current.content
    val slot = LyricMenuIconSize
    Box(
        modifier = Modifier
            .size(slot)
            .then(
                if (slashed && clearGlyphUnderSlash) {
                    Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        SfIcon(
            systemName = systemName,
            contentDescription = contentDescription,
            tint = tint,
            size = slot,
            weight = LYRIC_MENU_ICON_WEIGHT,
        )
        if (slashed) {
            Canvas(Modifier.matchParentSize()) {
                val extent = size.minDimension
                // The slash spans the symbol's ink corners (SfIcon fits ink to 88% of the slot).
                val start = Offset(extent * 0.07f, extent * 0.055f)
                val end = Offset(extent * 0.93f, extent * 0.94f)
                val slashWidth = extent * 0.085f
                if (clearGlyphUnderSlash) {
                    // Clear a band orthogonal to the slash so the pronunciation marks are split on
                    // either side of the slash instead of being covered by it. The band leaves
                    // ~1.2dp of clearance on each side (measured from the Figure 2 menu icons).
                    drawLine(
                        color = Color.Black,
                        start = start,
                        end = end,
                        strokeWidth = slashWidth + extent * 0.12f,
                        cap = StrokeCap.Round,
                        blendMode = BlendMode.Clear,
                    )
                }
                drawLine(
                    color = tint,
                    start = start,
                    end = end,
                    strokeWidth = slashWidth,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

@Composable
private fun PlayerKaraokeButton(
    level: Float,
    resumeLevel: Float,
    onValueChange: (Float) -> Unit,
    onLevelPreview: (Float) -> Unit,
    onTouchChanged: (Boolean) -> Unit,
    growDownward: Boolean,
    backdrop: Backdrop,
) {
    val expanded = level < 1f
    val density = LocalDensity.current
    val sheet = LocalPlayerSheet.current
    var holding by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    var stretch by remember { mutableFloatStateOf(0f) }
    // A full drag preview stays expanded until the finger is lifted.
    var dragLevel by remember { mutableStateOf<Float?>(null) }
    val sliderTravel = with(density) { KARAOKE_DRAG_HEIGHT.toPx() }
    val stretchDistance = with(density) { 300.dp.toPx() }
    val tapTimeout = ViewConfiguration.getTapTimeout().toLong()
    LaunchedEffect(holding, tapTimeout) {
        if (holding) {
            delay(tapTimeout)
            if (holding) pressed = true
        }
    }
    val expansion by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.86f, stiffness = 350f),
        label = "karaoke expansion",
    )
    val pressProgress by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.6f, stiffness = 450f),
        label = "karaoke press",
    )
    val animatedStretch by animateFloatAsState(
        targetValue = stretch,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 480f),
        label = "karaoke stretch",
    )
    val stretchProgress = animatedStretch.coerceIn(-1f, 1f)
    val displayedLevel = dragLevel ?: level
    val animatedLevel = animateFloatAsState(
        targetValue = displayedLevel,
        animationSpec = if (pressed) snap() else tween(
            durationMillis = 850,
            delayMillis = if (expanded) 350 else 0,
            easing = CubicBezierEasing(0.75f, 0f, 0.25f, 1f),
        ),
        label = "karaoke level",
    )
    val currentLevel by rememberUpdatedState(level)
    val currentResumeLevel by rememberUpdatedState(resumeLevel)
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnLevelPreview by rememberUpdatedState(onLevelPreview)
    val currentOnTouchChanged by rememberUpdatedState(onTouchChanged)
    val label = stringResource(R.string.player_karaoke)
    val fraction = expansion.coerceIn(0f, 1f)
    val press = pressProgress.coerceIn(0f, 1f)
    val capsuleHeight = lerp(LYRIC_TOOL_BUTTON_SIZE, KARAOKE_SLIDER_HEIGHT, fraction)
    val extraHeight = 25.dp * abs(stretchProgress)
    val baseHeight = lerp(capsuleHeight, KARAOKE_DRAG_HEIGHT, press)
    val glyphSlot = lerp(LYRIC_TOOL_BUTTON_SIZE, KARAOKE_DRAG_WIDTH, press)
    val width = glyphSlot - 4.dp * abs(stretchProgress)
    val stretchesAbove = growDownward && stretchProgress > 0f
    Box(
        modifier = Modifier
            .width(width)
            .layout { measurable, constraints ->
                val height = constraints.constrainHeight((baseHeight + extraHeight).roundToPx())
                val placeable = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
                // An upward stretch keeps the slider bottom and the menu below it in place.
                val occupiedHeight = if (stretchesAbove) constraints.constrainHeight(baseHeight.roundToPx()) else height
                layout(placeable.width, occupiedHeight) {
                    placeable.placeRelative(0, occupiedHeight - height)
                }
            }
            .semantics {
                contentDescription = label
                role = Role.Button
                selected = expanded
                onClick {
                    onValueChange(if (expanded) 1f else resumeLevel)
                    true
                }
                if (expanded) {
                    progressBarRangeInfo = ProgressBarRangeInfo(displayedLevel, KARAOKE_MIN_VALUE..1f)
                    setProgress { requested ->
                        onValueChange(requested.coerceIn(KARAOKE_MIN_VALUE, 1f))
                        true
                    }
                }
            }
            .pointerInput(sheet, sliderTravel, stretchDistance, tapTimeout) {
                awaitEachGesture {
                    val down = awaitFirstDown(pass = PointerEventPass.Main)
                    val dragBase = currentLevel
                    val wasExpanded = dragBase < 1f
                    holding = wasExpanded
                    var dragging = false
                    var displacement = Offset.Zero
                    try {
                        // A finger resting on the slider (collapsed or expanded) keeps the
                        // controls on screen; releasing an expanded slider unblocks auto-hide.
                        currentOnTouchChanged(true)
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (change.isConsumed) break
                            displacement += change.positionChange()
                            val next = dragBase - displacement.y / sliderTravel
                            val bounded = next.coerceIn(KARAOKE_MIN_VALUE, 1f)
                            if (change.changedToUp()) {
                                if (dragging) {
                                    change.consume()
                                    currentOnValueChange(bounded)
                                } else if (displacement.getDistance() <= viewConfiguration.touchSlop) {
                                    change.consume()
                                    val held = wasExpanded && change.uptimeMillis - down.uptimeMillis >= tapTimeout
                                    if (!held) currentOnValueChange(if (wasExpanded) 1f else currentResumeLevel)
                                }
                                break
                            }
                            if (!dragging) {
                                if (displacement.getDistance() <= viewConfiguration.touchSlop) continue
                                if (!wasExpanded || abs(displacement.y) <= abs(displacement.x)) break
                                dragging = true
                                pressed = true
                                sheet?.lyricsGestureActive = true
                            }
                            change.consume()
                            dragLevel = bounded
                            // 拖动过程中就把强度推给音频线程：松手才生效会明显"跟手"不良。
                            currentOnLevelPreview(bounded)
                            val excess = (next - bounded) * sliderTravel
                            stretch = (excess / stretchDistance).coerceIn(-1f, 1f)
                        }
                    } finally {
                        currentOnTouchChanged(false)
                        if (dragging) sheet?.lyricsGestureActive = false
                        holding = false
                        pressed = false
                        dragLevel = null
                        stretch = 0f
                    }
                }
            }
            .graphicsLayer {
                translationY = if (!growDownward && stretchProgress < 0f) extraHeight.toPx() else 0f
            },
    ) {
        GlassSurface(
            modifier = Modifier.matchParentSize(),
            backdrop = backdrop,
            shape = Capsule(),
            material = NavigationGlassMaterial.RegularSmall,
            emphasis = GlassEmphasis.Regular,
            contentAlignment = Alignment.BottomCenter,
        ) {
            if (fraction > 0f || press > 0f) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .clip(Capsule())
                        .drawWithCache {
                            val fillTop = size.height * (1f - animatedLevel.value)
                            // Translucent white level overlay on the dark glass capsule.
                            val trackColor = Color.White.copy(alpha = KARAOKE_TRACK_ALPHA)
                            val fillColor = Color.White.copy(
                                alpha = KARAOKE_TRACK_ALPHA +
                                    fraction * (KARAOKE_LEVEL_FILL_ALPHA - KARAOKE_TRACK_ALPHA),
                            )
                            onDrawBehind {
                                if (fillTop <= 0f) {
                                    drawRect(fillColor)
                                } else {
                                    drawRect(trackColor, size = Size(size.width, fillTop))
                                    drawRect(
                                        color = fillColor,
                                        topLeft = Offset(0f, fillTop),
                                        size = Size(size.width, size.height - fillTop),
                                    )
                                }
                            }
                        },
                )
            }
            KaraokeGlyph(
                active = expanded,
                modifier = Modifier
                    .size(glyphSlot)
                    .graphicsLayer { alpha = if (expanded) 1f else INACTIVE_TOOL_GLYPH_ALPHA },
            )
        }
    }
}

@Composable
private fun KaraokeGlyph(active: Boolean, modifier: Modifier = Modifier) {
    val transition = if (active) rememberInfiniteTransition(label = "Karaoke sparkles") else null
    Box(modifier) {
        Image(
            painter = painterResource(R.drawable.player_sing_microphone),
            contentDescription = null,
            modifier = Modifier.matchParentSize(),
        )
        KaraokeSparkle(R.drawable.player_sing_sparkle_top, transition, 0, Modifier.matchParentSize())
        KaraokeSparkle(R.drawable.player_sing_sparkle_right, transition, 1, Modifier.matchParentSize())
        KaraokeSparkle(R.drawable.player_sing_sparkle_bottom, transition, 2, Modifier.matchParentSize())
    }
}

@Composable
private fun KaraokeSparkle(
    drawableId: Int,
    transition: InfiniteTransition?,
    index: Int,
    modifier: Modifier = Modifier,
) {
    val opacity = transition?.animateFloat(
        initialValue = 1f,
        targetValue = 0.2f,
        animationSpec = infiniteRepeatable(
            animation = tween(520, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
            initialStartOffset = StartOffset(index * 170),
        ),
        label = "Sparkle ${index + 1}",
    )
    Image(
        painter = painterResource(drawableId),
        contentDescription = null,
        modifier = modifier.graphicsLayer { alpha = opacity?.value ?: 1f },
    )
}

@Composable
internal fun PlayerLyricTools(
    playerConnection: PlayerConnection,
    karaokeLevel: Float,
    karaokeResumeLevel: Float,
    onKaraokeLevelChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    vertical: Boolean = false,
    centerMenuHorizontally: Boolean = false,
    onInteractionChanged: (Boolean) -> Unit = {},
    onKaraokeLevelPreview: (Float) -> Unit = {},
) {
    val lyricState by playerConnection.service.lyricManager.state.collectAsStateWithLifecycle()
    val song = lyricState.song
    val translationAvailable = remember(song) { song.hasTranslation() }
    val pronunciationAvailable = remember(song) { song.hasPronunciation() }
    val translation = rememberPreference(LyricTranslationEnabledKey, true)
    val romanization = rememberPreference(LyricRomanizationEnabledKey, true)
    var menuOpen by remember { mutableStateOf(false) }
    var karaokeTouching by remember { mutableStateOf(false) }
    // Read the interaction state in composition so the parent recomposes and updates its
    // auto-hide blocker when it changes. The open annotation menu and a finger resting on the
    // karaoke slider block auto-hide; an expanded slider left alone after release does not.
    val interacting = menuOpen || karaokeTouching
    val currentOnInteractionChanged by rememberUpdatedState(onInteractionChanged)
    SideEffect { currentOnInteractionChanged(interacting) }
    DisposableEffect(Unit) {
        onDispose { currentOnInteractionChanged(false) }
    }
    // The host supplies a backdrop without the lyric tools' own layer (portrait wraps this
    // composition with a background-only rasterized backdrop; landscape already does).
    val glassBackdrop = LocalGlassBackdrop.current
    // The player UI is always dark over artwork and lyrics, independent of the app theme. The
    // tools and their popup menu resolve the dark glass palette so glass stays transparent with
    // a dark rim instead of turning into the light theme's opaque grey/white fills. Kept stable
    // across dynamic-accent animations because the tools never tint with the accent.
    val playerGlassColors = remember { defaultGlassColors(isDark = true) }

    val annotationButton: @Composable () -> Unit = {
        PlayerLyricAnnotationButton(
            translationEnabled = translation.value,
            romanizationEnabled = romanization.value,
            translationAvailable = translationAvailable,
            romanizationAvailable = pronunciationAvailable,
            onTranslationChange = { translation.value = it },
            onRomanizationChange = { romanization.value = it },
            onMenuOpenChanged = { menuOpen = it },
            backdrop = glassBackdrop,
            menuOpensDownward = vertical,
            centerMenuHorizontally = centerMenuHorizontally,
        )
    }
    val karaokeButton: @Composable () -> Unit = {
        PlayerKaraokeButton(
            level = karaokeLevel,
            resumeLevel = karaokeResumeLevel,
            onValueChange = onKaraokeLevelChange,
            onLevelPreview = onKaraokeLevelPreview,
            onTouchChanged = { karaokeTouching = it },
            growDownward = vertical,
            backdrop = glassBackdrop,
        )
    }
    CompositionLocalProvider(LocalGlassColors provides playerGlassColors) {
        if (vertical) {
            Column(
                modifier = modifier,
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                karaokeButton()
                annotationButton()
            }
        } else {
            Box(modifier) {
                Box(Modifier.align(Alignment.BottomStart)) {
                    annotationButton()
                }
                Box(
                    modifier = Modifier.align(Alignment.BottomEnd).width(KARAOKE_DRAG_WIDTH),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    karaokeButton()
                }
            }
        }
    }
}
