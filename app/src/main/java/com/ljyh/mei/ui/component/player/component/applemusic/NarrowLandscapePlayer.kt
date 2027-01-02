package com.ljyh.mei.ui.component.player.component.applemusic

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.shapes.Capsule
import com.ljyh.mei.sing.KaraokeEnabledKey
import com.ljyh.mei.sing.KaraokeLevelKey
import com.ljyh.mei.ui.component.player.OverlayState
import com.ljyh.mei.ui.component.player.component.KARAOKE_DRAG_WIDTH
import com.ljyh.mei.ui.component.player.component.LYRIC_TOOL_BUTTON_SIZE
import com.ljyh.mei.ui.component.player.component.LyricScreen
import io.github.zennmn.lyrickt.LyricTypography
import com.ljyh.mei.ui.component.player.component.PlayerActionToolbar
import com.ljyh.mei.ui.component.player.component.PLAYER_ACTION_BUTTON_SIZE
import com.ljyh.mei.ui.component.player.component.PLAYER_ACTION_CIRCLE_SIZE
import com.ljyh.mei.ui.component.player.component.PlayerControls
import com.ljyh.mei.ui.component.player.component.PlayerLyricTools
import com.ljyh.mei.ui.component.player.component.PlayerProgressSection
import com.ljyh.mei.ui.component.player.component.SystemVolumeSlider
import com.ljyh.mei.ui.component.player.component.rememberPlayerControlsInteractionState
import com.ljyh.mei.ui.component.player.component.trackPlayerControlsInteraction
import com.ljyh.mei.ui.component.player.overlay.PlayerOverlayHandler
import com.ljyh.mei.ui.component.player.state.PlayerStateContainer
import com.ljyh.mei.ui.component.sheet.LocalPlayerSheet
import com.ljyh.mei.utils.rememberPreference
import kotlin.math.roundToInt

private val LandscapeProgressInset = 1.dp
/** Figure 3: lyric tool centres sit 71dp above the action-row centres. */
private val LandscapeToolCenterLift = 71.dp
// The selected circle sits 6dp inside the 48dp action button; overhanging the toolbar by the
// remainder after the 1dp progress inset puts the circle's outer edge on the progress rail's end.
private val LandscapeActionEdgeOverhang =
    (PLAYER_ACTION_BUTTON_SIZE - PLAYER_ACTION_CIRCLE_SIZE) / 2f - LandscapeProgressInset

/** Phone landscape layout with artwork left and portrait detail behavior on the right. */
@Composable
internal fun NarrowLandscapePlayer(
    state: PlayerStateContainer,
    overlay: PlayerOverlayHandler,
    page: AppleMusicPlayerPage,
    active: Boolean,
    onPageSelected: (AppleMusicPlayerPage) -> Unit,
    artwork: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    val metadata by state.mediaMetadata
    val playing by state.isPlaying
    val playbackState by state.playbackState
    val liked by state.isLiked
    val canLike by state.canLike
    val sheet = LocalPlayerSheet.current
    SideEffect { sheet?.coverSwipeEnabled = active }
    DisposableEffect(sheet) { onDispose { sheet?.coverSwipeEnabled = false } }
    val expanded by remember(sheet) {
        derivedStateOf { sheet?.state?.isExpanded == true && !sheet.isTransitioning }
    }
    val showDetail = page != AppleMusicPlayerPage.Artwork
    val showLyrics = page == AppleMusicPlayerPage.Lyrics
    val showQueue = page == AppleMusicPlayerPage.Queue
    var lyricToolsInteracting by remember { mutableStateOf(false) }
    val controlsInteraction = rememberPlayerControlsInteractionState()
    LaunchedEffect(page) { state.controlsVisible = true }
    val queueSelected by state.queueSelected
    val entry = animateFloatAsState(
        targetValue = if (showDetail) 1f else 0f,
        animationSpec = if (expanded) appleMusicLyricSpring() else snap(),
        label = "NarrowDetailEntry",
    )
    val detailAtRest by remember { derivedStateOf { entry.value >= 1f } }
    val detailStarted by remember { derivedStateOf { entry.value > 0f } }
    val detailProgress = { if (expanded) entry.value.coerceIn(0f, 1f) else if (showDetail) 1f else 0f }
    val queueHeaderFraction = remember { Animatable(if (queueSelected) 1f else 0f) }
    LaunchedEffect(queueSelected) {
        val target = if (queueSelected) 1f else 0f
        if (entry.value == 0f) queueHeaderFraction.snapTo(target)
        else queueHeaderFraction.animateTo(target, appleMusicLyricSpring())
    }
    val queueHeaderSettled by remember { derivedStateOf { queueHeaderFraction.value == 1f } }
    val animateQueueEntryScroll by remember {
        derivedStateOf { entry.value > 0f && queueHeaderFraction.value > 0f }
    }
    var queueHeaderPosition by remember { mutableStateOf<State<PlayerQueueHeaderPosition>?>(null) }
    val queueOwnsTitle = showQueue && (!expanded || detailAtRest && queueHeaderSettled)
    val controlsShown = !showLyrics || state.controlsVisible
    val toolbarVisibility = animateFloatAsState(
        targetValue = if (controlsShown) 1f else 0f,
        animationSpec = if (expanded) appleMusicControlsFadeSpring(controlsShown) else snap(),
        label = "NarrowToolbarVisibility",
    )
    val density = LocalDensity.current
    // Keep the original progress/volume column positions and move only the transport row up to
    // the midpoint of the two rails. Measuring the unshifted row lets us preserve the existing
    // gap between the progress rail and the title/artist block.
    var progressRailTop by remember { mutableStateOf<Float?>(null) }
    var transportCenterY by remember { mutableStateOf<Float?>(null) }
    var volumeCenterY by remember { mutableStateOf<Float?>(null) }
    val transportShiftPx = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(progressRailTop, transportCenterY, volumeCenterY, density) {
        val railTop = progressRailTop ?: return@LaunchedEffect
        val transport = transportCenterY ?: return@LaunchedEffect
        val volume = volumeCenterY ?: return@LaunchedEffect
        // AppleMusicProgressSlider's rail is the first 20dp box of its section, centred 10dp below its top.
        val railCenter = railTop + with(density) { 10.dp.toPx() }
        transportShiftPx.floatValue = (railCenter + volume) / 2f - transport
    }
    val titleHeight = with(density) { maxOf(42.sp.toDp(), 34.dp) }
    val detailHorizontalInset = AppleMusicDimensions.albumMarqueeEdgeWidth
    var toolbarHeightPx by remember { mutableIntStateOf(0) }
    var titleTextCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var titleRowCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var rightCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }


    val title: @Composable (Modifier) -> Unit = { titleModifier ->
        metadata?.let { track ->
            Title(
                title = track.title,
                subTitle = track.artists.joinToString { it.name },
                isLiked = liked,
                showLikeButton = canLike,
                onLikeClick = { state.playerViewModel.like(track) },
                onMoreClick = overlay::showMoreAction,
                onTitleClick = {
                    overlay.showAlbumArtist(track.album, track.artists, track.coverUrl,
                        anchorBounds = playerMetadataAnchorBounds(titleTextCoordinates, titleRowCoordinates),
                        viewportBounds = rightCoordinates?.takeIf { it.isAttached }?.boundsInWindow(),
                        trackRef = track.trackRef)
                },
                onTextPositioned = { titleTextCoordinates = it },
                onRowPositioned = { titleRowCoordinates = it },
                titleStyle = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 18.sp, lineHeight = 21.sp, fontWeight = FontWeight.Bold,
                    platformStyle = PlatformTextStyle(includeFontPadding = false),
                ),
                subTitleStyle = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 17.sp, lineHeight = 21.sp,
                    platformStyle = PlatformTextStyle(includeFontPadding = false),
                ),
                enabled = active,
                marqueeEnabled = expanded,
                needShadow = false,
                modifier = titleModifier.fillMaxWidth().height(titleHeight),
            )
        }
    }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val safe = WindowInsets.displayCutout.asPaddingValues()
        val direction = LocalLayoutDirection.current
        val start = maxOf(64.dp, safe.calculateStartPadding(direction))
        val end = maxOf(64.dp, safe.calculateEndPadding(direction))
        val top = maxOf(40.dp, safe.calculateTopPadding())
        val bottom = maxOf(40.dp, safe.calculateBottomPadding())
        val coverSize = minOf(
            (maxHeight - top - bottom).coerceAtLeast(1.dp),
            (maxWidth - start - end - 32.dp).coerceAtLeast(1.dp) * 0.46f,
        )
        artwork(Modifier.padding(start = start, top = top).size(coverSize))
        Box(Modifier.align(Alignment.TopCenter)
            .padding(top = safe.calculateTopPadding() + AppleMusicDimensions.handleTopInset)
            .size(58.dp, AppleMusicDimensions.handleHeight)
            .playerAdditiveBlend()
            .background(Color.White.copy(alpha = 0.3f), Capsule()))

        BoxWithConstraints(Modifier.fillMaxSize().padding(start = start + coverSize + 32.dp, end = end)
            .onGloballyPositioned { rightCoordinates = it }) {
            val heightPx = constraints.maxHeight.toFloat()
            val topPx = with(density) { top.toPx() }
            val bottomPx = with(density) { bottom.toPx() }
            val titleTop = { topPx + with(density) { 32.dp.toPx() - 24.dp.toPx() * detailProgress() } }
            val titleBottom = { titleTop() + with(density) { titleHeight.toPx() } }
            val toolbarHeight = with(density) { toolbarHeightPx.toDp().coerceAtLeast(40.dp) }
            val bottomControlsHeightPx = bottomPx + with(density) { toolbarHeight.toPx() }
            val obstruction = { bottomControlsHeightPx * toolbarVisibility.value }
            val contentTop = { titleBottom() + with(density) { 16.dp.toPx() } }
            val bodyHeight = (maxHeight - top - 32.dp - titleHeight - 16.dp - bottom - toolbarHeight).coerceAtLeast(1.dp)

            val metadataHeaderTop = {
                appleMusicInfoOffset(
                    albumOrigin = Offset(0f, topPx + with(density) { 32.dp.toPx() }),
                    headerOrigin = Offset(0f, topPx + with(density) { 8.dp.toPx() } +
                        (queueHeaderPosition?.value?.top ?: 0f) * queueHeaderFraction.value),
                    progress = detailProgress(),
                    fromAlbum = true,
                    placementOrigin = Offset.Zero,
                ).y
            }
            val headerOpacity = {
                val position = queueHeaderPosition?.value ?: PlayerQueueHeaderPosition(0f, 0f)
                val headerHeight = with(density) { titleHeight.toPx() }
                val target = appleMusicQueueArtworkTarget(
                    Rect(0f, titleTop() + position.top, headerHeight, titleTop() + position.top + headerHeight),
                    titleTop(), titleTop() + position.viewportHeight,
                )
                1f - (1f - target.opacity) * queueHeaderFraction.value * detailProgress()
            }


            Box(Modifier.fillMaxWidth().height(bodyHeight)
                .offset { IntOffset(0, (topPx + with(density) { 32.dp.toPx() + titleHeight.toPx() + 16.dp.toPx() }).roundToInt()) }
                .narrowPlayerLayer(opacity = { 1f - detailProgress() }, enabled = active && !showDetail)) {
                Column(
                    Modifier.align(Alignment.Center).offset(y = (-12).dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Box(
                        Modifier.fillMaxWidth().onGloballyPositioned {
                            progressRailTop = it.positionInRoot().y
                        }
                    ) {
                        PlayerProgressSection(
                            position = { state.sliderPosition.toLong() }, duration = { state.duration },
                            isPlaying = playing, playerConnection = state.playerConnection,
                            horizontalPadding = LandscapeProgressInset,
                            onQualityMenuVisibilityChanged = { state.qualityMenuVisible = it },
                            onSeekPreviewChanged = { state.seekPreviewMs = it },
                        )
                    }
                    Box(
                        Modifier.fillMaxWidth().onGloballyPositioned {
                            transportCenterY = it.positionInRoot().y + it.size.height / 2f
                        }
                    ) {
                        PlayerControls(
                            playerConnection = state.playerConnection, canSkipPrevious = state.canSkipPrevious.value,
                            canSkipNext = state.canSkipNext.value, isPlaying = playing, playbackState = playbackState,
                            showSideSpacers = false, evenSpacing = true,
                            modifier = Modifier.offset { IntOffset(0, transportShiftPx.floatValue.roundToInt()) },
                        )
                    }
                    Box(
                        Modifier.fillMaxWidth().onGloballyPositioned {
                            volumeCenterY = it.positionInRoot().y + it.size.height / 2f
                        }
                    ) {
                        SystemVolumeSlider(
                            modifier = Modifier.playerAdditiveBlend(),
                            horizontalPadding = LandscapeProgressInset,
                        )
                    }
                }
            }

            val detailTop = titleTop
            val detailTranslation = {
                (heightPx - bottomControlsHeightPx - contentTop())
                    .coerceAtLeast(0f) * (1f - detailProgress())
            }
            fun controlsFade(viewportHeight: Float, origin: Float): ClosedFloatingPointRange<Float> =
                appleMusicLyricsControlsFadeRange(
                    viewportHeight = viewportHeight,
                    shift = 0.6f * (1f - toolbarVisibility.value),
                    translationY = detailTranslation(),
                    controlsTop = heightPx - bottomControlsHeightPx - origin,
                )
            val detailFade: (Float) -> ClosedFloatingPointRange<Float> = { controlsFade(it, detailTop()) }
            // Measure the resident viewport to the moving toolbar boundary. Once it is
            // hidden, the viewport reaches the actual screen bottom, including the inset.
            Box(Modifier.fillMaxWidth().offset { IntOffset(0, detailTop().roundToInt()) }
                .layout { measurable, constraints ->
                    val height = (heightPx - detailTop() - obstruction()).roundToInt().coerceAtLeast(1)
                    val inset = detailHorizontalInset.roundToPx()
                    val expanded = constraints.offset(horizontal = inset * 2)
                    val placeable = measurable.measure(expanded.copy(minHeight = height, maxHeight = height))
                    layout(constraints.constrainWidth(placeable.width - inset * 2), placeable.height) {
                        placeable.placeRelative(-inset, 0)
                    }
                }.clipToBounds()) {
                AppleMusicDetailPages(
                    queueSelected = queueSelected,
                    active = active && showDetail,
                    animate = expanded && showDetail && detailAtRest,
                    preloadQueue = active,
                    modifier = Modifier.fillMaxSize().narrowPlayerLayer(
                        opacity = { appleMusicLyricsAlpha(detailProgress()) },
                        enabled = active && showDetail,
                        translationY = detailTranslation,
                    ),
                    lyrics = { selected ->
                        LyricScreen(
                            playerConnection = state.playerConnection,
                            active = selected,
                            controlsVisible = state.controlsVisible,
                            onToggleControls = { state.controlsVisible = it },
                            controlsTapContainer = { rightCoordinates },
                            controlsHeightPx = bottomControlsHeightPx,
                            controlsAutoHideBlocked =
                                state.qualityMenuVisible ||
                                    lyricToolsInteracting ||
                                    overlay.currentOverlayValue != OverlayState.None,
                            controlsAutoHideInteractionActive = controlsInteraction.active,
                            controlsAutoHideInteractionRevision = controlsInteraction.revision,
                            seekPreviewMs = state.seekPreviewMs,
                            // 容器高度已经扣掉底部控件，这里不需要再让出遮挡。
                            bottomObstructionPx = 0f,
                            typography = LyricTypography(
                                leftContentInsetDp = detailHorizontalInset.value,
                                rightContentInsetDp = detailHorizontalInset.value,
                            ),
                            modifier = Modifier.fillMaxSize().padding(top = titleHeight + 16.dp),
                        )
                    },
                    queue = { selected ->
                        PlayerQueuePage(
                            playerConnection = state.playerConnection, active = selected,
                            selected = showQueue, animateEntryScroll = expanded && animateQueueEntryScroll,
                            onHeaderPositionChanged = { queueHeaderPosition = it },
                            currentHeader = {
                                Spacer(Modifier.fillMaxWidth().height(titleHeight))
                            },
                            controlsFadeRange = detailFade,
                            currentHeaderHeight = titleHeight,
                            horizontalPadding = detailHorizontalInset, contentEndPadding = detailHorizontalInset,
                            bottomContentPadding = 0.dp,
                            modifier = Modifier.fillMaxSize(),
                        )
                    },
                )
            }

            // One resident header owns rendering and input above both detail pages.
            // The queue's measured slot supplies its scroll position.
            title(Modifier.offset { IntOffset(0, metadataHeaderTop().roundToInt()) }
                .graphicsLayer {
                    clip = queueOwnsTitle
                    if (clip) {
                        shape = object : Shape {
                            override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
                                val top = (titleTop() - metadataHeaderTop()).coerceIn(0f, size.height)
                                val viewportHeight = queueHeaderPosition?.value?.viewportHeight ?: 0f
                                val bottom = (titleTop() + viewportHeight - metadataHeaderTop()).coerceIn(top, size.height)
                                return Outline.Rectangle(Rect(-with(density) { detailHorizontalInset.toPx() }, top, size.width, bottom))
                            }
                        }
                    }
                }
                .narrowPlayerLayer(opacity = headerOpacity, enabled = active))

            if (showLyrics) {
                val karaokeEnabledPreference = rememberPreference(KaraokeEnabledKey, false)
                val karaokeLevelPreference = rememberPreference(KaraokeLevelKey, 1f)
                LaunchedEffect(state.karaokeLevel) {
                    val level = state.karaokeLevel
                    karaokeLevelPreference.value = level
                    karaokeEnabledPreference.value = level < 1f
                }
                val toolCenterLiftPx = with(density) { LandscapeToolCenterLift.toPx() }
                val toolRadiusPx = with(density) { LYRIC_TOOL_BUTTON_SIZE.toPx() } / 2f
                // Figure 3: the tool row sits above the action toolbar, aligned with the lyrics
                // and playlist buttons' centres. Bottom-anchoring this layer keeps the karaoke
                // slider's bottom fixed while it grows upward.
                Box(
                    Modifier.fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .offset {
                            val toolbarTop = heightPx - obstruction()
                            val toolbarCenter = toolbarTop + toolbarHeightPx / 2f
                            val toolsBottom = toolbarCenter - toolCenterLiftPx + toolRadiusPx
                            IntOffset(0, (toolsBottom - heightPx).roundToInt())
                        }
                        .trackPlayerControlsInteraction(controlsInteraction)
                        .narrowPlayerLayer(opacity = { toolbarVisibility.value }, enabled = active && controlsShown),
                ) {
                    PlayerLyricTools(
                        playerConnection = state.playerConnection,
                        karaokeLevel = state.karaokeLevel,
                        karaokeResumeLevel = state.karaokeResumeLevel,
                        onKaraokeLevelChange = state::updateKaraokeLevel,
                        onKaraokeLevelPreview = state::previewKaraokeLevel,
                        onInteractionChanged = { lyricToolsInteracting = it },
                        centerMenuHorizontally = true,
                        modifier = Modifier.landscapeLyricToolRow(),
                    )
                }
            }

            Box(Modifier.fillMaxWidth()
                .offset {
                    IntOffset(0, (heightPx - obstruction()).roundToInt())
                }
                .onSizeChanged { toolbarHeightPx = it.height }
                .trackPlayerControlsInteraction(controlsInteraction)
                .narrowPlayerLayer(opacity = { toolbarVisibility.value }, enabled = active && controlsShown)) {
                PlayerActionToolbar(
                    modifier = Modifier.playerAdditiveBlend(),
                    evenSpacing = true,
                    edgeOverhang = LandscapeActionEdgeOverhang,
                    lyricsVisible = showLyrics, queueVisible = showQueue,
                    onLyricClick = { onPageSelected(if (showLyrics) AppleMusicPlayerPage.Artwork else AppleMusicPlayerPage.Lyrics) },
                    onPlaylistClick = { onPageSelected(if (showQueue) AppleMusicPlayerPage.Artwork else AppleMusicPlayerPage.Queue) },
                    onAudioOutputClick = overlay::showAudioOutput,
                )
            }
        }
    }
}

/**
 * Figure 3 aligns the tool circles with the toolbar's outer circle centres: the translate circle's
 * outer edge sits on the 1dp progress inset at the pane start, and the karaoke circle's outer edge
 * sits on the same inset at the pane end. PlayerLyricTools reports the annotation at BottomStart
 * and the 54dp karaoke drag slot at BottomEnd, so widen the row by the slot's overhang.
 */
private fun Modifier.landscapeLyricToolRow(): Modifier = layout { measurable, constraints ->
    val overhang = ((KARAOKE_DRAG_WIDTH - LYRIC_TOOL_BUTTON_SIZE) / 2 - LandscapeProgressInset).roundToPx()
    val width = constraints.maxWidth + overhang
    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(constraints.maxWidth, placeable.height) { placeable.place(0, 0) }
}.padding(start = LandscapeProgressInset)

/** Keep fading layers measured, but remove hidden input targets. */
private fun Modifier.narrowPlayerLayer(
    opacity: () -> Float,
    enabled: Boolean,
    translationY: () -> Float = { 0f },
): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height) {
        if (opacity() > 0f) placeable.place(0, 0)
    }
}.graphicsLayer {
    alpha = opacity().coerceIn(0f, 1f)
    this.translationY = translationY()
    compositingStrategy = CompositingStrategy.ModulateAlpha
}.pointerInput(enabled) {
    if (!enabled) awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}
