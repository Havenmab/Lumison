package com.ljyh.mei.ui.component.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.ljyh.mei.source.api.SourceMotionArtwork

internal class AutoMixArtworkFrame(
    val url: String,
    val painter: Painter?,
    val motion: SourceMotionArtwork? = null,
    val completed: Boolean,
    val fraction: () -> Float,
)

internal val LocalAutoMixArtworkFrame = compositionLocalOf<AutoMixArtworkFrame?> { null }

@Composable
internal fun PlayerArtworkTransition(
    coverUrl: String?,
    modifier: Modifier,
    transitionSpec: AnimatedContentTransitionScope<String?>.() -> ContentTransform,
    contentDescription: String? = null,
    autoMixIncoming: Boolean = true,
    content: @Composable AnimatedContentScope.(String?) -> Unit,
) {
    val frame = LocalAutoMixArtworkFrame.current
    val promoted = frame?.takeIf { it.completed }
    // Only hide the animated content when the promoted overlay will actually draw the incoming
    // still. A clip-only frame has no painter, and a caller that disables the overlay (the portrait
    // wallpaper supplies the incoming cover itself) still needs the base content as its fallback.
    val promotedOverlay = autoMixIncoming && promoted?.painter != null
    Box(modifier, propagateMinConstraints = true) {
        AnimatedContent(
            targetState = promoted?.url ?: coverUrl,
            transitionSpec = {
                if (promoted?.url == targetState && promoted != null) {
                    (EnterTransition.None togetherWith ExitTransition.None).using(null)
                } else transitionSpec()
            },
            modifier = if (!promotedOverlay) Modifier else Modifier
                .graphicsLayer { alpha = 0f }
                .clearAndSetSemantics { },
            label = "CoverTransition",
            content = content,
        )
        if (autoMixIncoming) AutoMixIncomingArtwork(contentDescription.takeIf { promoted != null })
    }
}

@Composable
internal fun BoxScope.AutoMixIncomingArtwork(
    contentDescription: String? = null,
    parentFraction: () -> Float = { 1f },
) {
    val frame = LocalAutoMixArtworkFrame.current ?: return
    val painter = frame.painter ?: return
    // Keep the same image node mounted as the incoming deck becomes current.
    key(frame.url) {
        Image(
            painter = painter,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize().graphicsLayer {
                alpha = frame.fraction() * parentFraction()
                compositingStrategy = CompositingStrategy.ModulateAlpha
            },
        )
    }
}
