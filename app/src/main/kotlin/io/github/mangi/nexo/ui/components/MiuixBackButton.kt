package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.layout.size
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 二级页面统一返回按钮，采用光学玻璃胶囊底座与弹簧压感反馈，
 * 保证在全透、毛玻璃与浅色/深色背景中始终轮廓分明、手感一致。
 */
@Composable
fun MiuixBackButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    NexoGlassIconButton(
        onClick = onClick,
        modifier = modifier,
        size = 38.dp,
    ) {
        NexoSculptedIcon(
            icon = NexoIcons.MirroredArrowBack,
            contentDescription = stringResource(R.string.action_back),
            tint = MiuixTheme.colorScheme.onSurface,
            size = 20.dp,
        )
    }
}
