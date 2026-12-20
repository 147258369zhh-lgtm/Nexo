package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.foundation.Indication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal fun actionHeight(request: Dp): Dp = when {
    request <= 30.dp -> 28.dp
    request <= 36.dp -> 32.dp
    else -> 40.dp
}

/** Keep a single semantics/click target outside the visual surface. */
@Composable
fun NexoActionButton(
    onClick: () -> Unit,
    modifier: Modifier,
    surface: Modifier,
    enabled: Boolean,
    minWidth: Dp,
    minHeight: Dp,
    insideMargin: PaddingValues,
    interactionSource: MutableInteractionSource,
    indication: Indication?,
    content: @Composable RowScope.() -> Unit,
) {
    val height = resolveNexoButtonMinHeight(actionHeight(minHeight), LocalAppearanceSettings.current.buttonHeightScale)
    Box(
        modifier.sizeIn(minWidth = maxOf(minWidth, 48.dp), minHeight = 48.dp)
            .clickable(interactionSource, indication, enabled, role = Role.Button, onClick = onClick),
        propagateMinConstraints = true,
    ) {
        Row(
            modifier = Modifier.wrapContentHeight().height(height).then(surface).padding(
                start = insideMargin.calculateStartPadding(androidx.compose.ui.platform.LocalLayoutDirection.current).coerceAtMost(14.dp),
                end = insideMargin.calculateEndPadding(androidx.compose.ui.platform.LocalLayoutDirection.current).coerceAtMost(14.dp),
            ),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}
