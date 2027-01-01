package com.ljyh.mei.ui.component.player.component.applemusic

import androidx.annotation.OptIn
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.util.UnstableApi
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.kyant.capsule.ContinuousRoundedRectangle
import com.ljyh.mei.constants.OriginalCoverKey
import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.playback.PlayerConnection
import com.ljyh.mei.source.api.SourceMotionArtwork
import com.ljyh.mei.source.api.TrackRef
import com.ljyh.mei.ui.component.MotionArtwork
import com.ljyh.mei.ui.component.player.LocalAutoMixArtworkFrame
import com.ljyh.mei.ui.component.utils.rememberDeviceInfo
import com.ljyh.mei.ui.component.sheet.LocalPlayerSheet
import com.ljyh.mei.ui.component.sheet.playerArtwork
import com.ljyh.mei.utils.image.saveImageToGallery
import com.ljyh.mei.utils.rememberPreference
import com.ljyh.mei.utils.appleArtworkEdge
import com.ljyh.mei.utils.size1600
import com.ljyh.mei.utils.smallImage
import kotlinx.coroutines.launch
import net.engawapg.lib.zoomable.rememberZoomState
import net.engawapg.lib.zoomable.zoomable

/** One cover in the AutoMix stack: its still artwork and, when present, its moving clip. */
private data class CoverMotionLayer(
    val url: String,
    val motionUrl: String?,
    val painter: Painter?,
)

@OptIn(UnstableApi::class)
@Composable
fun Cover(
    playerConnection: PlayerConnection,
    mediaMetadata: MediaMetadata,
    isPlaying: Boolean,
    modifier: Modifier,
    pausedScale: Float = 0.75f,
    onClick: (() -> Unit)? = null,
    onDoubleClick: (Offset, Int) -> Unit = { _, _ -> }
) {
    val sheet = LocalPlayerSheet.current
    val sheetExpanded by remember(sheet) {
        derivedStateOf { sheet == null || sheet.state.isExpanded }
    }
    val originalCover by rememberPreference(
        OriginalCoverKey,
        defaultValue = false
    )

    // A phone shows the tall clip in a tall frame; every other layout is square and takes the square clip.
    val motion by playerConnection.service.currentMotionArtwork.collectAsStateWithLifecycle()
    val device = rememberDeviceInfo()
    val mixFrame = LocalAutoMixArtworkFrame.current
    // The completed mix frame can still carry the incoming clip before currentMotionArtwork catches
    // up with the promotion, so remember each resolved mix clip by its cover URL and prefer it while
    // the keyed layer crosses the handoff.
    val mixMotionByUrl = remember { mutableMapOf<String, SourceMotionArtwork>() }
    SideEffect {
        val frame = mixFrame ?: return@SideEffect
        val mixMotion = frame.motion ?: return@SideEffect
        mixMotionByUrl[frame.url] = mixMotion
    }
    val currentMotion = mixFrame?.takeIf { it.url == mediaMetadata.coverUrl }?.motion
        ?: mixMotionByUrl[mediaMetadata.coverUrl]
        ?: motion
    val tallMotion = !device.isLandscape && !device.isTablet && currentMotion?.tallUrl != null
    val motionUrl = currentMotion?.let { if (tallMotion) it.tallUrl else it.squareUrl ?: it.tallUrl }
    val incomingMotionUrl = mixFrame?.motion?.let {
        if (tallMotion) it.tallUrl ?: it.squareUrl else it.squareUrl ?: it.tallUrl
    }
    // AutoMix is a stack of keyed cover layers. Keeping the incoming layer mounted and moving it to
    // the top of the stack at promotion preserves its TextureView and player, so there is no
    // static/white frame while the new cover takes over. A manual (non-AutoMix) cover change keeps
    // the previous layer for the original 500ms fade.
    val currentLayer = CoverMotionLayer(
        url = mediaMetadata.coverUrl,
        motionUrl = motionUrl,
        painter = mixFrame?.takeIf { it.url == mediaMetadata.coverUrl }?.painter,
    )
    val incomingLayer = mixFrame?.url?.takeIf { it != currentLayer.url }?.let { url ->
        CoverMotionLayer(url = url, motionUrl = incomingMotionUrl, painter = mixFrame?.painter)
    }
    var lastLayer by remember { mutableStateOf(currentLayer) }
    var retainedLayer by remember { mutableStateOf<CoverMotionLayer?>(null) }
    val manualFade = remember { Animatable(1f) }
    val autoMixSeen = remember { booleanArrayOf(false) }
    val previous = lastLayer
    // The first composition of a manual track change already draws the previous layer under the
    // incoming one at alpha 0, so the crossfade does not flash the new cover for a frame first.
    val manualSwitchPending = currentLayer.url != previous.url && !autoMixSeen[0]
    val visibleRetained = if (manualSwitchPending) previous else retainedLayer
    LaunchedEffect(currentLayer.url, mixFrame != null) {
        if (mixFrame != null) {
            autoMixSeen[0] = true
        } else if (currentLayer.url == lastLayer.url) {
            // A mix that was cancelled before promotion must not swallow the next manual fade.
            autoMixSeen[0] = false
        }
        val previousLayer = lastLayer
        if (currentLayer.url != previousLayer.url) {
            // Promotion can clear the AutoMix frame in the same composition that switches the
            // current cover; that is a keyed-layer handoff, not a manual track change.
            if (!autoMixSeen[0]) {
                retainedLayer = previousLayer
                manualFade.snapTo(0f)
                try {
                    manualFade.animateTo(1f, tween(500))
                } finally {
                    if (retainedLayer == previousLayer) retainedLayer = null
                }
            } else {
                retainedLayer = null
                autoMixSeen[0] = false
            }
        }
        lastLayer = currentLayer
    }
    val layers = buildList {
        visibleRetained?.let { add(it to { 1f }) }
        // Box draws children in order: the outgoing cover stays at the bottom, and the incoming
        // AutoMix layer must be above it to fade in. During a manual change the retained previous
        // cover is the bottom layer and the new current cover fades in over it.
        add(currentLayer to {
            when {
                manualSwitchPending -> 0f
                retainedLayer != null -> manualFade.value
                else -> 1f
            }
        })
        incomingLayer?.let { add(it to { mixFrame?.fraction?.invoke() ?: 1f }) }
    }.distinctBy { it.first.url }

    val coverShape = ContinuousRoundedRectangle(12.dp)
    val animatedCoverScale by rememberAppleMusicPlaybackScale(isPlaying, sheetExpanded, pausedScale)
    val coverScale = rememberUpdatedState(
        if (sheetExpanded) animatedCoverScale else if (isPlaying) 1f else pausedScale,
    )

    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnDoubleClick by rememberUpdatedState(onDoubleClick)
    var showFullImage by remember { mutableStateOf(false) }
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Surface(
            modifier = Modifier.graphicsLayer {
                scaleX = coverScale.value
                scaleY = coverScale.value
            }.playerArtwork(
                circle = false,
                shadowElevation = { 12.dp },
                backgroundColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                playbackScale = { coverScale.value },
            ).fillMaxSize()
                .aspectRatio(if (tallMotion) 3f / 4f else 1f)
                .shadow(12.dp, coverShape)
                .pointerInput(onClick != null) {
                    detectTapGestures(
                        onTap = { currentOnClick?.invoke() },
                        onDoubleTap = if (currentOnClick == null) {
                            { offset -> currentOnDoubleClick(offset, size.width) }
                        } else null,
                        onLongPress = { showFullImage = true },
                    )
                },
            shape = coverShape,
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
        ) {
            Box(Modifier.fillMaxSize()) {
                layers.forEach { (layer, layerAlpha) ->
                    key(layer.url) {
                        CoverMotionLayerContent(
                            layer = layer,
                            alpha = layerAlpha,
                            originalCover = originalCover,
                        )
                    }
                }
            }
        }

        if (showFullImage) {
            FullScreenImageViewer(
                imageUrl = mediaMetadata.coverUrl,
                trackRef = mediaMetadata.trackRef,
                onDismiss = { showFullImage = false }
            )
        }
    }
}

/**
 * Draws one cover layer. The still artwork holds the layer until the clip's first frame is drawn,
 * then the clip alone represents the layer (no simultaneous still + moving ghosting; the layer's
 * AutoMix alpha does the crossfade between tracks).
 */
@OptIn(UnstableApi::class)
@Composable
private fun CoverMotionLayerContent(
    layer: CoverMotionLayer,
    alpha: () -> Float,
    originalCover: Boolean,
) {
    val context = LocalContext.current
    var motionRendered by remember(layer.url, layer.motionUrl) { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        if (!motionRendered) {
            val painter = layer.painter
            if (painter != null) {
                Image(
                    painter = painter,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha() },
                )
            } else {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .placeholderMemoryCacheKey(layer.url.smallImage())
                        .data(if (originalCover) layer.url.appleArtworkEdge(3000) else layer.url.appleArtworkEdge(1600))
                        .crossfade(false)
                        .build(),
                    contentScale = ContentScale.Crop,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha() },
                )
            }
        }
        MotionArtwork(
            url = layer.motionUrl,
            modifier = Modifier.fillMaxSize(),
            revealed = true,
            alpha = alpha,
            onRevealed = { motionRendered = true },
        )
    }
}

/**
 * 全屏图片查看器组件
 * 支持：双指缩放、拖拽、保存图片
 */
@Composable
fun FullScreenImageViewer(
    imageUrl: String,
    trackRef: TrackRef? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(Unit) {
                    detectTapGestures(onTap = { onDismiss() })
                }
        ) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(imageUrl)
                    .crossfade(true)
                    .build(),
                contentDescription = "Full Screen Image",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .zoomable(rememberZoomState())
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { onDismiss() })
                    }
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .align(Alignment.TopCenter)
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.TopStart)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = Color.White
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .align(Alignment.BottomCenter)
            ) {
                IconButton(
                    onClick = {
                        scope.launch {
                            saveImageToGallery(context, imageUrl)
                        }
                    },
                    modifier = Modifier.align(Alignment.BottomEnd)
                ) {
                    Icon(
                        imageVector = Icons.Default.SaveAlt,
                        contentDescription = "Save",
                        tint = Color.White
                    )
                }
            }
        }
    }
}
