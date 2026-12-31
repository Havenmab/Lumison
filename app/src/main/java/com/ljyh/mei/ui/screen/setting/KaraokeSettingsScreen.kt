package com.ljyh.mei.ui.screen.setting

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ljyh.mei.R
import com.ljyh.mei.sing.STARRY_MODEL_BYTES
import com.ljyh.mei.ui.local.LocalNavController
import com.ljyh.mei.ui.local.LocalPlayerAwareWindowInsets
import com.ljyh.mei.ui.navigation.MeiloXPinnedListPage
import java.util.Locale

/**
 * 唱歌的模型信息。
 *
 * StarryStream v1（bottleneck 混合 INT8）随应用内置，不再需要用户导入 ONNX 模型；
 * 开关与强度都在播放器的唱歌按钮里。这里只展示内置模型大小与署名。
 */
@Composable
fun KaraokeSettingsScreen() {
    val navController = LocalNavController.current
    val insets = LocalPlayerAwareWindowInsets.current.asPaddingValues()

    MeiloXPinnedListPage(
        title = stringResource(R.string.karaoke_group_model),
        onNavigateBack = navController::navigateUp,
        bottomPadding = insets.calculateBottomPadding(),
    ) {
        item {
            SettingsGroup(stringResource(R.string.karaoke_group_model)) {
                SettingsCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        Text(stringResource(R.string.karaoke_builtin_status, formatMegabytes(STARRY_MODEL_BYTES)))
                        Text(
                            text = stringResource(R.string.karaoke_builtin_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun formatMegabytes(bytes: Long): String =
    if (bytes <= 0L) "-" else String.format(Locale.ROOT, "%.1f", bytes / (1024.0 * 1024.0))
