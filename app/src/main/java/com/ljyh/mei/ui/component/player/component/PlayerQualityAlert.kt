package com.ljyh.mei.ui.component.player.component

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ljyh.mei.R
import com.ljyh.mei.playback.StreamQuality
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonLayout
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonRole
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonSpec
import io.github.neoruaa.glasmio.ui.GlasmioAlertDialog
import java.util.Locale

/**
 * Whether the track's declared formats include a Hi-Res Lossless master. Apple's `audioTraits`
 * names it `hi-res-lossless` (possibly suffixed with the channel layout), so match the trait
 * loosely; `lossless`, `atmos`, `spatial` and `lossy-stereo` never match.
 */
internal fun supportsHiResLossless(audioTraits: Collection<String>): Boolean = audioTraits.any { trait ->
    val name = trait.lowercase(Locale.ROOT)
    "hi-res" in name || "hires" in name || "hi_res" in name
}

/**
 * The Apple Music lossless alert opened by the lossless / Hi-Res badge: a large lossless mark,
 * the tier name, the served bit depth / sample rate / ALAC line, and — while a track that also
 * offers Hi-Res Lossless plays plain Lossless — a note announcing the higher rendition.
 *
 * Keep this call composed and drive [visible]; GlasmioAlertDialog retains its window through the
 * native dismiss animation.
 */
@Composable
internal fun PlayerQualityAlert(
    visible: Boolean,
    quality: StreamQuality,
    audioTraits: List<String>,
    onDismissRequest: () -> Unit,
    onOpenQualitySettings: () -> Unit,
) {
    val colors = LocalGlassColors.current
    val title = stringResource(
        if (quality.tier == StreamQuality.Tier.HIRES) R.string.track_quality_hires
        else R.string.track_quality_lossless,
    )
    val detail = if (quality.bitDepth > 0 && quality.sampleRate > 0) {
        stringResource(
            R.string.player_quality_alert_detail,
            quality.bitDepth,
            sampleRateKhz(quality.sampleRate),
        )
    } else {
        null
    }
    val offersHiResLossless = quality.tier == StreamQuality.Tier.LOSSLESS &&
        supportsHiResLossless(audioTraits)
    GlasmioAlertDialog(
        visible = visible,
        onDismissRequest = onDismissRequest,
        title = title,
        buttonLayout = GlasmioAlertButtonLayout.SideBySide,
        buttons = listOf(
            GlasmioAlertButtonSpec(
                label = stringResource(R.string.player_quality_alert_settings),
                onClick = onOpenQualitySettings,
                role = GlasmioAlertButtonRole.Cancel,
            ),
            GlasmioAlertButtonSpec(
                label = stringResource(R.string.player_quality_alert_ok),
                onClick = onDismissRequest,
            ),
        ),
        titleContent = {
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_apple_music_lossless),
                    contentDescription = null,
                    colorFilter = ColorFilter.tint(colors.content),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.height(56.dp).aspectRatio(14f / 9f),
                )
                Spacer(Modifier.height(28.dp))
                Text(
                    text = title,
                    style = IosTypography.title2.copy(fontWeight = FontWeight.Bold),
                    color = colors.content,
                    textAlign = TextAlign.Center,
                )
                if (detail != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = detail,
                        style = IosTypography.body,
                        color = colors.content,
                        textAlign = TextAlign.Center,
                    )
                }
                if (offersHiResLossless) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.player_quality_alert_hires_available),
                        style = IosTypography.body,
                        color = colors.content,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        },
    )
}
