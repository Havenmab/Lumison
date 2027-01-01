package com.ljyh.mei.ui.component.player.overlay

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import coil3.compose.AsyncImage
import com.kyant.capsule.ContinuousCapsule
import com.kyant.capsule.ContinuousRoundedRectangle
import com.ljyh.mei.R
import com.ljyh.mei.playback.OutputChoices
import com.ljyh.mei.playback.OutputDevice
import com.ljyh.mei.playback.OutputKind
import com.ljyh.mei.playback.PlaybackBeatMeter
import com.ljyh.mei.playback.PlaybackSpectrum
import com.ljyh.mei.ui.component.player.state.PlayerStateContainer
import com.ljyh.mei.ui.component.utils.rememberDeviceInfo
import com.ljyh.mei.utils.appleArtworkEdge
import io.github.neoruaa.glasmio.core.GlasmioMotion
import io.github.neoruaa.glasmio.core.LocalGlassAppearance
import io.github.neoruaa.glasmio.glass.LocalBlurBackdrop
import io.github.neoruaa.glasmio.glass.LocalGlassBackdrop
import io.github.neoruaa.glasmio.glass.navigationGlassBackground
import io.github.neoruaa.glasmio.glass.rememberNavigationInnerShadows
import io.github.neoruaa.glasmio.glass.rememberStationaryBackdrop
import io.github.neoruaa.glasmio.glass.render.drawBackdrop
import io.github.neoruaa.glasmio.glass.render.effects.blur
import io.github.neoruaa.glasmio.icons.SfIcon

@UnstableApi
@Composable
internal fun AudioOutputPanel(state: PlayerStateContainer, onDismiss: () -> Unit) {
    val service = state.playerConnection.service
    val outputs = service.outputDevices
    val choices by outputs.choices.collectAsStateWithLifecycle(OutputChoices(emptyList(), null, null))
    val device = rememberDeviceInfo()
    val tablet = device.usesTabletLayout
    // A phone in landscape uses the iOS-style split picker: artwork on the left, outputs on the
    // right, and the panel itself grows from the screen centre. Portrait and tablet keep their
    // existing anchored panels.
    val landscapePhone = device.usesWideLayout && !device.isTablet
    val progress = remember { Animatable(0f).apply { updateBounds(lowerBound = 0f) } }
    var closing by remember { mutableStateOf(false) }
    val close = { closing = true }
    BackHandler(onBack = close)
    LaunchedEffect(closing) {
        progress.animateTo(if (closing) 0f else 1f, GlasmioMotion.spring())
        if (closing) onDismiss()
    }
    val direction = LocalLayoutDirection.current
    val safe = WindowInsets.safeDrawing.asPaddingValues()
    val edge = maxOf(40.dp, safe.calculateStartPadding(direction), safe.calculateEndPadding(direction))
    val bottom = when {
        tablet -> maxOf(24.dp, safe.calculateBottomPadding()) + 48.dp
        landscapePhone -> maxOf(28.dp, safe.calculateBottomPadding() + 8.dp)
        else -> maxOf(32.dp, safe.calculateBottomPadding() + 6.dp)
    }
    val top = if (landscapePhone) maxOf(28.dp, safe.calculateTopPadding() + 8.dp)
        else safe.calculateTopPadding() + 8.dp
    val label = stringResource(R.string.player_action_airplay)
    BoxWithConstraints(
        Modifier.fillMaxSize().zIndex(10f)
            .pointerInput(Unit) { detectTapGestures { close() } }
            .padding(
                top = top,
                bottom = bottom,
                start = if (tablet || landscapePhone) edge else 0.dp,
                end = if (landscapePhone) edge else 0.dp,
            ),
        contentAlignment = when {
            tablet -> Alignment.BottomStart
            landscapePhone -> Alignment.Center
            else -> Alignment.BottomCenter
        },
    ) {
        val width = when {
            tablet -> 350.dp
            landscapePhone -> minOf(660.dp, maxWidth)
            else -> minOf(350.dp, maxWidth * .79f)
        }
        val height = when {
            tablet -> 312.dp
            landscapePhone -> minOf(310.dp, maxHeight)
            else -> minOf(366.dp, width * 1.04f)
        }
        val shape = ContinuousRoundedRectangle(34.dp)
        val origin = when {
            tablet -> TransformOrigin(.07f, 1f)
            landscapePhone -> TransformOrigin(.5f, .5f)
            else -> TransformOrigin(.5f, 1f)
        }
        var host by remember { mutableStateOf<LayoutCoordinates?>(null) }
        val sampling = rememberStationaryBackdrop(LocalGlassBackdrop.current, remember { { host } })
        Box(
            Modifier.size(width, height)
                .onGloballyPositioned { host = it }
                .graphicsLayer {
                    // Fade the sampled pixels, shadow, halo and controls as a single surface.
                    alpha = progress.value.coerceIn(0f, 1f)
                    outsets = LayerOutsets(BlurOutset, BlurOutset, BlurOutset, BlurOutset)
                }
        ) {
            PanelBlur(Modifier.matchParentSize(), origin) { progress.value }
            val track = state.mediaMetadata.value
            val title = track?.title?.takeIf(String::isNotBlank)
                ?: stringResource(R.string.player_output_music)
            val artist = track?.artists?.joinToString { it.name }?.takeIf { it.isNotBlank() }
            val coverUrl = track?.coverUrl
            val panelContent = Modifier.fillMaxSize()
                .navigationGlassBackground(
                    backdrop = sampling,
                    layerBlock = {
                        transformOrigin = origin
                        scaleX = outputPanelScale(progress.value)
                        scaleY = scaleX
                    },
                    shape = { shape },
                    containerColor = Color(0xFF424246).copy(alpha = .48f),
                    navigationMaterial = true,
                    innerShadows = rememberNavigationInnerShadows(true),
                    isDark = true,
                    appearance = LocalGlassAppearance.current,
                    blurRadius = 25.dp,
                )
                .clip(shape)
                .pointerInput(Unit) { detectTapGestures {} }
                .semantics {
                    paneTitle = label
                    dismiss {
                        close()
                        true
                    }
                }
            if (landscapePhone) {
                Row(
                    panelContent.padding(horizontal = 20.dp, vertical = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    LandscapeOutputArtwork(
                        title = title,
                        artist = artist,
                        coverUrl = coverUrl,
                        meter = service.beatMeter,
                        playing = state.isPlaying.value,
                        modifier = Modifier.weight(.36f).fillMaxHeight(),
                    )
                    OutputDeviceList(
                        choices = choices,
                        tablet = false,
                        onSelect = outputs::select,
                        modifier = Modifier.weight(.64f).fillMaxHeight(),
                    )
                }
            } else {
                Column(panelContent.padding(horizontal = 16.dp, vertical = 18.dp)) {
                    OutputHeader(
                        title = title,
                        artist = artist,
                        coverUrl = coverUrl,
                        meter = service.beatMeter,
                        playing = state.isPlaying.value,
                    )
                    Spacer(Modifier.height(20.dp))
                    OutputDeviceList(
                        choices = choices,
                        tablet = tablet,
                        onSelect = outputs::select,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun OutputHeader(
    title: String,
    artist: String?,
    coverUrl: String?,
    meter: PlaybackBeatMeter,
    playing: Boolean,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutputCover(coverUrl, Modifier.size(64.dp))
        OutputTrackLabel(title, artist, Modifier.weight(1f), titleMaxLines = 2)
        OutputWaveform(meter, playing)
    }
}

@Composable
private fun OutputTrackLabel(
    title: String,
    artist: String?,
    modifier: Modifier = Modifier,
    titleMaxLines: Int = 1,
) {
    Column(modifier, verticalArrangement = Arrangement.Center) {
        Text(
            title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium,
            maxLines = titleMaxLines, overflow = TextOverflow.Ellipsis,
        )
        if (!artist.isNullOrBlank()) {
            Text(
                artist, color = Color.White.copy(alpha = .62f), fontSize = 13.sp,
                fontWeight = FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun OutputCover(
    coverUrl: String?,
    modifier: Modifier = Modifier,
    large: Boolean = false,
) {
    val corner = if (large) 16.dp else 8.dp
    val coverShape = ContinuousRoundedRectangle(corner)
    Box(
        modifier.clip(coverShape).background(Color.White.copy(alpha = .12f), coverShape),
        contentAlignment = Alignment.Center,
    ) {
        if (!coverUrl.isNullOrBlank()) AsyncImage(
            model = coverUrl.appleArtworkEdge(if (large) 600 else 300),
            contentDescription = null,
            modifier = Modifier.fillMaxSize().clip(coverShape),
            contentScale = ContentScale.Crop,
        )
    }
}

@Composable
private fun LandscapeOutputArtwork(
    title: String,
    artist: String?,
    coverUrl: String?,
    meter: PlaybackBeatMeter,
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        BoxWithConstraints(
            Modifier.fillMaxWidth().weight(1f),
            contentAlignment = Alignment.Center,
        ) {
            val side = minOf(maxWidth, maxHeight)
            OutputCover(coverUrl, Modifier.size(side), large = true)
        }
        Spacer(Modifier.height(10.dp))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutputTrackLabel(title, artist, Modifier.weight(1f), titleMaxLines = 2)
            OutputWaveform(meter, playing)
        }
    }
}

@Composable
private fun OutputDeviceList(
    choices: OutputChoices,
    tablet: Boolean,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
        choices.devices.forEach { device ->
            key(device.id) {
                OutputRow(device, tablet, choices.selected == device.id, choices.pending == device.id) {
                    onSelect(device.id)
                }
            }
        }
    }
}

private val BlurOutset = 72.dp

// Match Glasmio popovers and keep the inverse sampling transform valid at rest.
private fun outputPanelScale(progress: Float) = .02f + .98f * progress.coerceAtLeast(0f)

// Keep backdrop sampling fixed in screen space. Only the feathered mask follows the panel.
internal fun outputBlurStops(length: Float, edge: Float, pivot: Float, progress: Float): FloatArray {
    val inset = (length - 2 * edge) * (1f - outputPanelScale(progress))
    val start = inset * pivot
    val end = length - inset * (1f - pivot)
    return floatArrayOf(
        (start / length).coerceAtLeast(0f),
        (start + edge) / length,
        (end - edge) / length,
        (end / length).coerceAtMost(1f),
    )
}

@Composable
private fun PanelBlur(modifier: Modifier, origin: TransformOrigin, progress: () -> Float) {
    // Isolate the feather masks so DstIn only affects the blurred copy.
    Box(
        modifier.layout { measurable, constraints ->
            val outset = BlurOutset.roundToPx()
            val layer = measurable.measure(constraints.offset(outset * 2, outset * 2))
            layout(constraints.maxWidth, constraints.maxHeight) { layer.place(-outset, -outset) }
        }.graphicsLayer {
            compositingStrategy = CompositingStrategy.Offscreen
        }.drawWithCache {
            val edge = BlurOutset.roundToPx().toFloat()
            val fraction = progress()
            fun stops(length: Float, pivot: Float): Array<Pair<Float, Color>> {
                val positions = outputBlurStops(length, edge, pivot, fraction)
                return arrayOf(
                    positions[0] to Color.Transparent, positions[1] to Color.Black,
                    positions[2] to Color.Black, positions[3] to Color.Transparent,
                )
            }
            val horizontal = Brush.horizontalGradient(*stops(size.width, origin.pivotFractionX))
            val vertical = Brush.verticalGradient(*stops(size.height, origin.pivotFractionY))
            onDrawWithContent {
                drawContent()
                drawRect(horizontal, blendMode = BlendMode.DstIn)
                drawRect(vertical, blendMode = BlendMode.DstIn)
            }
        }
            .drawBackdrop(
                backdrop = LocalBlurBackdrop.current,
                shape = { ContinuousRoundedRectangle(72.dp) },
                effects = { blur(9.dp.toPx()) },
                highlight = null, shadow = null,
            )
    )
}

@Composable
private fun OutputRow(
    device: OutputDevice,
    tablet: Boolean,
    selected: Boolean,
    pending: Boolean,
    onClick: () -> Unit,
) {
    val tint = if (selected) Color.Black else Color.White
    val name = when {
        device.kind == OutputKind.Speaker -> stringResource(R.string.player_device_speaker)
        device.name.isNotBlank() -> device.name
        device.kind == OutputKind.Bluetooth -> stringResource(R.string.player_device_bluetooth)
        else -> stringResource(R.string.audio_output)
    }
    val capsuleShape = ContinuousCapsule
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(capsuleShape)
            .background(if (selected) Color.White.copy(alpha = .47f) else Color.Transparent, capsuleShape)
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val symbol = when (device.kind) {
            OutputKind.Speaker -> if (tablet) "ipad" else "iphone"
            OutputKind.AirPods -> "airpods"
            OutputKind.AirPodsPro -> "airpods.pro"
            OutputKind.AirPodsMax -> "airpods.max"
            OutputKind.Headphones -> "headphones"
            OutputKind.Usb -> "cable.connector"
            OutputKind.Display -> "display"
            OutputKind.Bluetooth -> null
        }
        if (symbol == null) BluetoothIcon(tint) else SfIcon(symbol, null, tint = tint, size = 21.dp)
        Text(
            name, Modifier.weight(1f), color = tint, fontSize = 16.sp, fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (selected) SfIcon("checkmark", null, tint = tint, size = 18.dp, weight = FontWeight.SemiBold)
        else if (pending) CircularProgressIndicator(Modifier.size(16.dp), color = tint, strokeWidth = 2.dp)
    }
}

@Composable
private fun BluetoothIcon(tint: Color) {
    Canvas(Modifier.size(21.dp)) {
        val unit = size.width / 24f
        val path = Path().apply {
            moveTo(6 * unit, 6 * unit)
            lineTo(17 * unit, 17 * unit)
            lineTo(12 * unit, 22 * unit)
            lineTo(12 * unit, 2 * unit)
            lineTo(17 * unit, 7 * unit)
            lineTo(6 * unit, 18 * unit)
        }
        drawPath(path, tint, style = Stroke(2 * unit, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@UnstableApi
@Composable
private fun OutputWaveform(meter: PlaybackBeatMeter, playing: Boolean) {
    val spectrum = if (playing) meter.spectrum.collectAsStateWithLifecycle(PlaybackSpectrum.Zero) else null
    Canvas(Modifier.size(22.dp)) {
        val (low, mid, high) = spectrum?.value ?: PlaybackSpectrum.Zero
        val levels = floatArrayOf(low * .6f, mid, low, high, mid * .75f, high * .6f)
        val step = size.width / levels.size
        levels.forEachIndexed { index, level ->
            val x = (index + .5f) * step
            val amplitude = level * size.height * .42f
            if (amplitude < .01f) {
                drawCircle(Color.White.copy(alpha = .45f), step * .29f, Offset(x, center.y))
            } else drawLine(
                Color.White.copy(alpha = .62f),
                Offset(x, center.y - amplitude), Offset(x, center.y + amplitude),
                strokeWidth = step * .58f, cap = StrokeCap.Round,
            )
        }
    }
}
