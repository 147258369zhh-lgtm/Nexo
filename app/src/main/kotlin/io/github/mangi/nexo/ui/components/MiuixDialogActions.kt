package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 弹窗操作按钮描述：供 [NexoEqualButtonRow] 与 [NexoDialogActionStack] 统一渲染等宽等高按钮。
 */
internal data class NexoDialogActionSpec(
    val text: String,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val primary: Boolean = false,
    val destructive: Boolean = false,
)

/**
 * 单行固定高度按钮：杜绝弹窗中长短文案导致的参差不齐与两行撑高。
 */
@Composable
internal fun NexoUniformDialogButton(
    action: NexoDialogActionSpec,
    modifier: Modifier = Modifier,
    height: Dp = 40.dp,
    cornerRadius: Dp = 14.dp,
) {
    val scheme = MiuixTheme.colorScheme
    val colors = when {
        action.destructive -> ButtonDefaults.buttonColors(
            color = scheme.error,
            disabledColor = scheme.error.copy(alpha = 0.34f),
        )
        action.primary -> ButtonDefaults.buttonColorsPrimary()
        else -> ButtonDefaults.buttonColors()
    }
    val contentColor = when {
        action.destructive -> scheme.onError
        action.primary -> scheme.onPrimary
        else -> scheme.onSurface
    }
    NexoButton(
        onClick = action.onClick,
        enabled = action.enabled,
        cornerRadius = cornerRadius,
        minWidth = 0.dp,
        minHeight = height,
        colors = colors,
        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
        modifier = modifier,
    ) {
        NexoSingleLineText(
            text = action.text,
            style = MiuixTheme.textStyles.body2.copy(
                fontSize = 14.sp,
                lineHeight = 18.sp,
                fontWeight = if (action.primary || action.destructive) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = if (action.enabled) contentColor else contentColor.copy(alpha = 0.45f),
        )
    }
}

/**
 * 弹窗等宽等高按钮排布：
 * - 1 个按钮：整行；
 * - 2 个按钮：严格 1:1 等宽等高（极窄屏或超大字体自动纵向堆叠）；
 * - 3+ 个按钮：主推荐动作独占首行，其余按每行最多 2 个严格 1:1 等宽并排，杜绝 3 按钮挤一行高低错落。
 */
@Composable
internal fun NexoEqualButtonRow(
    actions: List<NexoDialogActionSpec>,
    modifier: Modifier = Modifier,
    buttonHeight: Dp = 40.dp,
    spacing: Dp = 10.dp,
) {
    if (actions.isEmpty()) return
    if (actions.size == 1) {
        NexoUniformDialogButton(actions.first(), modifier = modifier.fillMaxWidth(), height = buttonHeight)
        return
    }
    if (actions.size == 2) {
        BoxWithConstraints(modifier.fillMaxWidth()) {
            if (maxWidth < 260.dp || LocalDensity.current.fontScale >= 1.35f) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    actions.forEach { NexoUniformDialogButton(it, Modifier.fillMaxWidth(), height = buttonHeight) }
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing)) {
                    actions.forEach { NexoUniformDialogButton(it, Modifier.weight(1f), height = buttonHeight) }
                }
            }
        }
        return
    }
    val primaryIndex = actions.indexOfFirst { it.primary }.takeIf { it >= 0 } ?: 0
    val lead = actions[primaryIndex]
    val rest = actions.filterIndexed { index, _ -> index != primaryIndex }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        NexoUniformDialogButton(lead, Modifier.fillMaxWidth(), height = buttonHeight)
        rest.chunked(2).forEach { pair ->
            if (pair.size == 1) {
                NexoUniformDialogButton(pair.first(), Modifier.fillMaxWidth(), height = buttonHeight)
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing)) {
                    pair.forEach { NexoUniformDialogButton(it, Modifier.weight(1f), height = buttonHeight) }
                }
            }
        }
    }
}

/**
 * 弹窗统一主操作 + 次要操作双排 + 底部关闭/取消组合（典型用于 OAuth 等多路选择弹窗）。
 */
@Composable
internal fun NexoDialogActionStack(
    primary: NexoDialogActionSpec,
    secondaryPair: List<NexoDialogActionSpec> = emptyList(),
    dismissText: String? = null,
    onDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        NexoUniformDialogButton(primary, Modifier.fillMaxWidth(), height = 40.dp, cornerRadius = 15.dp)
        if (secondaryPair.isNotEmpty()) {
            NexoEqualButtonRow(secondaryPair, buttonHeight = 40.dp, spacing = 10.dp)
        }
        if (dismissText != null && onDismiss != null) {
            Spacer(Modifier.height(2.dp))
            NexoHairlineDivider()
            Spacer(Modifier.height(2.dp))
            NexoUniformDialogButton(
                action = NexoDialogActionSpec(text = dismissText, onClick = onDismiss),
                modifier = Modifier.fillMaxWidth(),
                height = 40.dp,
                cornerRadius = 14.dp,
            )
        }
    }
}

/**
 * 输入框下方低对比辅助说明（替代把长解释塞进输入框 16sp label 导致的两行大字）。
 */
@Composable
internal fun NexoFieldCaption(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 16.sp),
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = modifier.padding(start = 6.dp, top = 4.dp, end = 6.dp),
    )
}

/**
 * 弹窗共用操作区：常规宽度左右排列，窄屏或大字体纵向排列，保证文字和触控空间。
 *
 * @param confirmText 确认按钮文案。
 * @param onCancel 取消回调。
 * @param onConfirm 确认回调。
 * @param modifier 根修饰符。
 * @param cancelText 取消按钮文案。
 * @param cancelEnabled 取消按钮是否可用。
 * @param confirmEnabled 确认按钮是否可用。
 * @param destructive 确认是否为破坏性操作（使用 error 配色）。
 */
@Composable
fun MiuixDialogActions(
    confirmText: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    cancelText: String? = null,
    cancelEnabled: Boolean = true,
    confirmEnabled: Boolean = true,
    destructive: Boolean = false,
) {
    val tokens = LocalNexoDesignTokens.current
    Column(modifier = modifier.fillMaxWidth()) {
        NexoHairlineDivider()
        Spacer(Modifier.height(12.dp))
        val cancelAction = NexoDialogActionSpec(
            text = cancelText ?: stringResource(R.string.action_cancel),
            onClick = onCancel,
            enabled = cancelEnabled,
        )
        val confirmAction = NexoDialogActionSpec(
            text = confirmText,
            onClick = onConfirm,
            enabled = confirmEnabled,
            primary = !destructive,
            destructive = destructive,
        )
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth < 300.dp || LocalDensity.current.fontScale >= 1.3f) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    NexoUniformDialogButton(confirmAction, Modifier.fillMaxWidth(), height = 40.dp, cornerRadius = 15.dp)
                    NexoUniformDialogButton(cancelAction, Modifier.fillMaxWidth(), height = 40.dp, cornerRadius = 15.dp)
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(tokens.dialogActionSpacing)) {
                    NexoUniformDialogButton(cancelAction, Modifier.weight(1f), height = 40.dp, cornerRadius = 15.dp)
                    NexoUniformDialogButton(confirmAction, Modifier.weight(1f), height = 40.dp, cornerRadius = 15.dp)
                }
            }
        }
    }
}
