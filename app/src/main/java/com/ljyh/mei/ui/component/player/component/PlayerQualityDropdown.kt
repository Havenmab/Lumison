package com.ljyh.mei.ui.component.player.component

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kyant.capsule.ContinuousRoundedRectangle
import com.ljyh.mei.R
import com.ljyh.mei.playback.LocalPlaybackInfo
import com.ljyh.mei.playback.StreamQuality
import com.ljyh.mei.sing.KaraokeRuntimeState
import com.ljyh.mei.ui.component.sheet.LocalPlayerSheet
import com.ljyh.mei.ui.local.LocalPlayerConnection
import io.github.neoruaa.glasmio.ui.GlasmioMenuItem
import io.github.neoruaa.glasmio.ui.GlasmioMenu
import io.github.neoruaa.glasmio.icons.SfIcon
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun localPlaybackQualityTitle(
    info: LocalPlaybackInfo?,
    includeSource: Boolean = false,
): String {
    val localTitle = stringResource(R.string.track_quality_local_file)
    val format = when (info?.mimeType?.substringBefore(';')?.lowercase(Locale.ROOT)) {
        "audio/mpeg" -> "MP3"
        "audio/flac", "audio/x-flac" -> "FLAC"
        "audio/mp4a-latm", "audio/aac" -> "AAC"
        "audio/mp4" -> "M4A"
        "audio/opus" -> "Opus"
        "audio/vorbis", "audio/ogg" -> "Ogg"
        "audio/alac" -> "ALAC"
        "audio/ac3" -> "AC-3"
        "audio/eac3", "audio/eac3-joc" -> "E-AC-3"
        "audio/raw" -> "PCM"
        "audio/wav", "audio/x-wav" -> "WAV"
        else -> null
    }
    val bitrate = info?.bitrate?.takeIf { it > 0 }?.let { "${(it / 1_000f).roundToInt()} kbps" }
    val sampleRate = info?.sampleRate?.takeIf { it > 0 }?.let { rate ->
        val khz = rate / 1_000f
        "${if (rate % 1_000 == 0) khz.toInt().toString() else String.format(Locale.ROOT, "%.1f", khz)} kHz"
    }
    val details = listOfNotNull(format, bitrate ?: sampleRate).joinToString(" · ")
    return when {
        details.isEmpty() -> localTitle
        includeSource -> "$localTitle · ${format ?: bitrate ?: sampleRate}"
        else -> details
    }
}

/** What a served rendition is called: its tier, plus the numbers behind a lossless one. */
@Composable
internal fun streamQualityTitle(quality: StreamQuality, includeSpec: Boolean = false): String {
    val label = stringResource(
        when (quality.tier) {
            StreamQuality.Tier.EFFICIENT -> R.string.audio_quality_efficient
            StreamQuality.Tier.HIGH -> R.string.audio_quality_high
            StreamQuality.Tier.LOSSLESS -> R.string.track_quality_lossless
            StreamQuality.Tier.HIRES -> R.string.track_quality_hires
            StreamQuality.Tier.ATMOS -> R.string.track_quality_dolby
            StreamQuality.Tier.SPATIAL -> R.string.player_quality_spatial
        }
    )
    if (!includeSpec || !quality.isLossless || quality.bitDepth <= 0 || quality.sampleRate <= 0) return label
    return stringResource(
        R.string.player_quality_lossless_spec,
        label,
        quality.bitDepth,
        sampleRateKhz(quality.sampleRate),
    )
}

/** Sample rate for the quality lines: whole kHz without a trailing `.0`, one decimal otherwise. */
internal fun sampleRateKhz(rate: Int): String =
    if (rate % 1_000 == 0) "${rate / 1_000}" else String.format(Locale.ROOT, "%.1f", rate / 1_000f)

/**
 * 进度条下方那枚徽标当前该显示什么：音质、自动混音、还是唱歌。
 *
 * 三者互斥：唱歌开着时自动混音会被挂起（见 AutoMixController.setKaraokeActive），
 * 所以唱歌优先级最高，退出唱歌后自然回到音质或混音状态。
 */
private enum class ProgressBadgeMode { Quality, AutoMix, Karaoke }

/**
 * The badge under the progress bar. It names the rendition the source really served, so a lossless,
 * hi-res or Dolby Atmos stream is announced and a lossy one says nothing. Tapping a lossless or
 * hi-res badge opens the quality alert; local playback and spatial audio keep the menu that offers
 * the downloaded copy of the track and leads to the audio quality settings.
 *
 * 同一枚位置还会被自动混音的"混音中"和唱歌的"唱歌"占用（见 [ProgressBadgeMode]）。
 */
@Composable
fun PlayerQualityDropdown(
    quality: StreamQuality?,
    localPlaybackInfo: LocalPlaybackInfo?,
    isPlayingLocalSource: Boolean,
    onLocalSourceSelected: () -> Unit,
    onOpenQualitySettings: () -> Unit,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    backgroundColor: Color = Color.White.copy(alpha = 0.15f),
    cornerRadius: Dp = 6.dp,
    onMenuVisibilityChanged: (Boolean) -> Unit = {},
    viewportBounds: Rect? = null,
) {
    val connection = LocalPlayerConnection.current
    val mixStatus = connection?.autoMixStatus?.collectAsStateWithLifecycle()
    val isMixing by rememberIsAutoMixing(mixStatus)
    val karaokeEnabled by KaraokeRuntimeState.enabled.collectAsStateWithLifecycle()
    var showMixLabel by remember { mutableStateOf(false) }
    var mixedAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(isMixing) {
        if (isMixing) {
            mixedAt = SystemClock.uptimeMillis()
            showMixLabel = true
        } else {
            if (showMixLabel && mixStatus?.value?.progress == 1f) {
                delay((AutoMixIndicatorFirstCycleMs - (SystemClock.uptimeMillis() - mixedAt)).coerceAtLeast(0L))
            }
            showMixLabel = false
        }
    }
    // 唱歌期间让位给"唱歌"标签，退出后音质徽标自动回来。唱歌优先：两者互斥（唱歌时自动混音已挂起）。
    val badgeMode = when {
        karaokeEnabled -> ProgressBadgeMode.Karaoke
        showMixLabel -> ProgressBadgeMode.AutoMix
        else -> ProgressBadgeMode.Quality
    }
    AnimatedContent(
        targetState = badgeMode,
        modifier = modifier,
        transitionSpec = {
            val entering = targetState != ProgressBadgeMode.Quality
            val enter = if (entering) {
                tween<Float>(AutoMixIndicatorFadeMs, AutoMixQualityBadgeFadeMs, AutoMixIndicatorFadeEasing)
            } else {
                tween(AutoMixQualityBadgeFadeMs, AutoMixIndicatorFadeMs)
            }
            val exit = if (entering) {
                tween<Float>(AutoMixQualityBadgeFadeMs)
            } else {
                tween<Float>(AutoMixIndicatorFadeMs, easing = AutoMixIndicatorFadeEasing)
            }
            (fadeIn(enter) togetherWith fadeOut(exit)) using null
        },
        contentAlignment = Alignment.Center,
        label = "Player progress badge",
    ) { mode ->
        when (mode) {
            ProgressBadgeMode.AutoMix -> {
                if (mixStatus != null) AutoMixProgressBadge(mixStatus, style)
                return@AnimatedContent
            }
            ProgressBadgeMode.Karaoke -> {
                KaraokeProgressBadge(style)
                return@AnimatedContent
            }
            ProgressBadgeMode.Quality -> Unit
        }
        val onlineTitle = quality?.takeIf { it.showsBadge }?.let { streamQualityTitle(it) }
        val title = if (isPlayingLocalSource) localPlaybackQualityTitle(localPlaybackInfo) else onlineTitle
        // Nothing worth announcing: a lossy stream, or a source that has not resolved yet.
        if (title == null) return@AnimatedContent
        val onlineQuality = quality?.takeIf { !isPlayingLocalSource }
        val isDolby = onlineQuality?.tier == StreamQuality.Tier.ATMOS
        // Only an online lossless / Hi-Res rendition opens the quality alert. Local playback and
        // spatial audio keep the menu with the source switch and the settings entry.
        val losslessQuality = onlineQuality?.takeIf { it.isLossless }
        val sheet = LocalPlayerSheet.current
        val mediaMetadata = connection?.mediaMetadata?.collectAsStateWithLifecycle()?.value
        var expanded by remember { mutableStateOf(false) }
        val menuVisibilityChanged by rememberUpdatedState(onMenuVisibilityChanged)
        // Controls may not auto-hide while either overlay is open: [expanded] is the alert's
        // visible state and the menu's expanded state, reported again by onClosed after collapse.
        LaunchedEffect(expanded) {
            menuVisibilityChanged(expanded)
        }
        // Switching away from a lossless badge (Dolby, local, spatial, mixing) drops any open alert;
        // a lossless track change keeps it open and refreshes the details.
        val hasLosslessBadge = losslessQuality != null
        LaunchedEffect(isMixing, isDolby, hasLosslessBadge) {
            if (isMixing || isDolby || !hasLosslessBadge) expanded = false
        }
        DisposableEffect(Unit) {
            onDispose { menuVisibilityChanged(false) }
        }
        val titleAlpha = remember(title) { Animatable(0f) }
        LaunchedEffect(titleAlpha) {
            // Animatable follows the system animator duration scale, including disabled motion.
            titleAlpha.animateTo(1f, tween(160))
        }
        if (isDolby) {
            // Apple's official double-D + Dolby Atmos wordmark, shown bare and intentionally not
            // clickable: only the lossless/quality badge opens the quality alert or menu.
            Image(
                painter = painterResource(R.drawable.ic_apple_music_dolby_atmos),
                contentDescription = title,
                colorFilter = ColorFilter.tint(color),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .height(15.dp)
                    .aspectRatio(83f / 15f)
                    .graphicsLayer { alpha = titleAlpha.value },
            )
            return@AnimatedContent
        }
        if (losslessQuality != null) {
            QualityBadge(
                title = title,
                lossless = true,
                style = style,
                color = color,
                backgroundColor = backgroundColor,
                cornerRadius = cornerRadius,
                titleAlpha = { titleAlpha.value },
                enabled = !isMixing,
                onClick = { expanded = true },
            )
            PlayerQualityAlert(
                visible = expanded,
                quality = losslessQuality,
                audioTraits = mediaMetadata?.audioTraits.orEmpty(),
                onDismissRequest = { expanded = false },
                onOpenQualitySettings = {
                    // Dismiss the alert, collapse the player, then open the quality settings page.
                    expanded = false
                    sheet?.collapse()
                    onOpenQualitySettings()
                },
            )
            return@AnimatedContent
        }
        val detailTitle = onlineQuality?.let { streamQualityTitle(it, includeSpec = true) }

        GlasmioMenu(
            expanded = expanded,
            onExpandedChange = { expanded = it },
            // Keep the anchor in place until the popup has finished collapsing.
            onClosed = { menuVisibilityChanged(false) },
            itemCount = (if (detailTitle != null) 1 else 0) + (if (localPlaybackInfo != null) 1 else 0) + 1,
            fullScreen = true,
            centerHorizontally = true,
            expandFromAnchor = Alignment.CenterHorizontally,
            viewportBounds = viewportBounds,
            anchorEnabled = !isMixing,
            anchor = { onClick ->
                QualityBadge(
                    title = title,
                    lossless = false,
                    style = style,
                    color = color,
                    backgroundColor = backgroundColor,
                    cornerRadius = cornerRadius,
                    titleAlpha = { titleAlpha.value },
                    enabled = !isMixing,
                    onClick = onClick,
                )
            },
        ) { childBackdrop, close ->
            detailTitle?.let {
                GlasmioMenuItem(
                    title = it,
                    checked = !isPlayingLocalSource,
                    onClick = {},
                    enabled = false,
                    backdrop = childBackdrop,
                )
            }
            localPlaybackInfo?.let { info ->
                GlasmioMenuItem(
                    title = localPlaybackQualityTitle(info, includeSource = true),
                    onClick = {
                        onLocalSourceSelected()
                        close()
                    },
                    checked = isPlayingLocalSource,
                    backdrop = childBackdrop,
                )
            }
            GlasmioMenuItem(
                title = stringResource(R.string.player_quality_change_in_settings),
                onClick = {
                    close()
                    onOpenQualitySettings()
                },
                systemName = "gearshape",
                backdrop = childBackdrop,
            )
        }
    }
}

/** The quality pill under the progress bar, shared by the alert and menu branches. */
@Composable
private fun QualityBadge(
    title: String,
    lossless: Boolean,
    style: TextStyle,
    color: Color,
    backgroundColor: Color,
    cornerRadius: Dp,
    titleAlpha: () -> Float,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .background(backgroundColor, ContinuousRoundedRectangle(cornerRadius))
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clickable(
                interactionSource = null,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (lossless) {
            Image(
                painter = painterResource(R.drawable.ic_apple_music_lossless),
                contentDescription = null,
                colorFilter = ColorFilter.tint(color),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .padding(end = 4.dp)
                    .height(10.dp)
                    .aspectRatio(14f / 9f),
            )
        } else {
            SfIcon(
                systemName = "waveform",
                contentDescription = null,
                tint = color,
                size = 10.dp,
                modifier = Modifier.padding(end = 4.dp),
            )
        }
        Text(
            text = title,
            style = style,
            color = color,
            modifier = Modifier.widthIn(max = 136.dp)
                .graphicsLayer { alpha = titleAlpha() },
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
