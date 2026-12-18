package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.model.AgentModelOptionUi
import io.github.mangi.nexo.ui.model.AgentModelPickerUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoOverlayBottomSheet as OverlayBottomSheet

internal fun AgentModelOptionUi.compactWorkBuddyLogo(): Int? {
    val route = modelId.substringBefore('/', "").substringBefore('@')
    val vendor = upstreamProviderName.orEmpty().substringBefore('·').trim().lowercase()
    val isWorkBuddy = when (vendor) {
        "workbuddy", "workbuddy-ai", "workbuddy 国内", "workbuddy 国际", "workbuddy 国内版", "workbuddy 国际版" -> true
        else -> listOf(upstreamProviderId, route, providerId, providerSourceType).any {
            val key = it?.trim()
            key.equals("workbuddy", ignoreCase = true) || key.equals("workbuddy-ai", ignoreCase = true)
        }
    }
    return if (isWorkBuddy) R.drawable.brand_logo_workbuddy else null
}

/**
 * 聊天模型选择入口：统一打开折叠服务商分组的精简模型选择面板。
 */
@Composable
internal fun AgentModelPickerButton(
    state: AgentModelPickerUiState,
    isStreaming: Boolean,
    onModelSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showSheet by remember { mutableStateOf(false) }
    // 每次打开面板换一个 key，搜索词与折叠展开状态都从头开始。
    var sheetSession by remember { mutableIntStateOf(0) }
    val selected = state.selectedModel
    val enabled = !isStreaming && !state.isChanging && state.providerGroups.isNotEmpty()
    LaunchedEffect(enabled) {
        if (!enabled) showSheet = false
    }
    val currentModel = selected?.let { opt ->
        listOfNotNull(opt.upstreamProviderName, opt.displayName).joinToString(" · ")
    } ?: stringResource(R.string.model_not_selected)
    val switchModelDescription = stringResource(R.string.model_switch_current, currentModel)
    val compactLogo = remember(selected) { selected?.compactWorkBuddyLogo() }
    val upstreamTag = selected?.upstreamProviderName?.takeIf { compactLogo == null && it.isNotBlank() }
    Box(modifier = modifier) {
        if (upstreamTag != null) {
            val pillInteraction = rememberNexoInteractionSource()
            val themeTokens = io.github.mangi.nexo.ui.app.LocalNexoThemeTokens.current
            val dark = MiuixTheme.colorScheme.surface.luminance() < 0.42f
            val pillShape = smoothShape(ComposerActionButtonSize / 2)
            Row(
                modifier = Modifier
                    .height(ComposerActionButtonSize)
                    .clip(pillShape)
                    .background(MiuixTheme.colorScheme.onSurface.copy(alpha = if (dark) 0.09f else 0.055f), pillShape)
                    .border(themeTokens.border.hairlineWidth, themeTokens.border.hairlineColor, pillShape)
                    .clickable(
                        enabled = enabled,
                        interactionSource = pillInteraction,
                        indication = nexoRippleIndication(),
                        onClick = {
                            sheetSession += 1
                            showSheet = true
                        },
                    )
                    .padding(start = 7.dp, end = 9.dp)
                    .semantics { contentDescription = switchModelDescription },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                ModelBrandMark(
                    modelId = selected.modelId,
                    sourceType = selected.providerSourceType,
                    size = ComposerActionGlyphSize - 2.dp,
                )
                Text(
                    text = upstreamTag,
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, lineHeight = 14.sp),
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 84.dp),
                )
            }
        } else {
            NexoGlassIconButton(
                onClick = {
                    sheetSession += 1
                    showSheet = true
                },
                enabled = enabled,
                size = ComposerActionButtonSize,
                elevated = false,
                modifier = Modifier.semantics {
                    contentDescription = switchModelDescription
                },
            ) {
                ModelBrandMark(
                    modelId = selected?.modelId,
                    sourceType = selected?.providerSourceType,
                    size = ComposerActionGlyphSize,
                    logoOverride = compactLogo,
                )
            }
        }

        val tokens = LocalNexoDesignTokens.current
        val glass = tokens.skin.isGlass
        val sheetBg = if (glass) null else MiuixTheme.colorScheme.surface.copy(alpha = 0.96f)
        OverlayBottomSheet(
            show = showSheet,
            title = null,
            onDismissRequest = { showSheet = false },
            insideMargin = DpSize(16.dp, 0.dp),
            cornerRadius = 28.dp,
            backgroundColor = sheetBg,
            dragHandleColor = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.24f),
        ) {
            key(sheetSession) {
                ModelSheetContent(
                    state = state,
                    onDismiss = { showSheet = false },
                    onModelSelected = { modelId ->
                        showSheet = false
                        onModelSelected(modelId)
                    },
                )
            }
        }
    }
}

@Composable
private fun ModelSheetContent(
    state: AgentModelPickerUiState,
    onDismiss: () -> Unit,
    onModelSelected: (String) -> Unit,
) {
    val quotaSnapshots by io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.providerSnapshots.collectAsStateWithLifecycle()
    val unifiedGroups = remember(state.providerGroups, quotaSnapshots) {
        UnifiedModelPickerCatalog.fromAgentPickerGroups(state.providerGroups).map { group ->
            val badge = if (group.providerId == io.github.mangi.nexo.data.model.EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID) {
                null
            } else {
                quotaSnapshots[group.providerId]?.primaryLabel
            }
            if (badge != null) group.copy(balanceBadge = badge) else group
        }
    }
    val select = rememberConfirmedSelection(onModelSelected)
    val selectedProviderId = select.pendingProviderId ?: state.selectedModel?.providerId
    val selectedId = select.pendingModelId ?: state.selectedModel?.id
    val density = LocalDensity.current
    val sheetHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() } * 0.78f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(sheetHeight)
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .nexoControlSurface(
                        cornerRadius = 12.dp,
                        accent = MiuixTheme.colorScheme.primary,
                        elevated = false,
                        selected = true,
                        shadowElevation = 0.dp,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                state.selectedModel?.let { selected ->
                    ModelBrandMark(
                        modelId = selected.modelId,
                        sourceType = selected.providerSourceType,
                        size = 22.dp,
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = stringResource(R.string.model_picker_title),
                    style = MiuixTheme.textStyles.title3,
                )
                Text(
                    text = state.selectedModel?.let {
                        listOfNotNull(it.providerName, it.upstreamProviderName, it.displayName).joinToString(" · ")
                    } ?: stringResource(R.string.model_not_selected),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onDismiss,
                minWidth = 32.dp,
                minHeight = 32.dp,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "关闭模型选择",
                    modifier = Modifier.size(17.dp),
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        UnifiedCollapsedModelPickerContent(
            groups = unifiedGroups,
            selectedProviderId = selectedProviderId,
            selectedModelId = selectedId,
            searchPlaceholder = stringResource(R.string.ui_search_model_df5586),
            emptyMessage = stringResource(R.string.page_no_matching_model_found_ae7e96),
            horizontalPadding = 14.dp,
            modifier = Modifier.weight(1f),
            onSelect = { item -> select(item.providerId, item.id) },
        )
    }
}

/**
 * 点选后先把对勾移到新模型上，停留片刻再收起弹层，让人看清选中了谁。
 * 弹层收起会让作用域随组合一起离开，未完成的确认随之取消，不会回写已关闭的界面。
 */
private class ConfirmedSelection(
    private val onConfirm: (String) -> Unit,
    private val launch: (suspend () -> Unit) -> Unit,
) {
    var pendingProviderId by mutableStateOf<String?>(null)
        private set
    var pendingModelId by mutableStateOf<String?>(null)
        private set

    operator fun invoke(providerId: String, modelId: String) {
        if (pendingModelId != null) return
        pendingProviderId = providerId
        pendingModelId = modelId
        launch {
            delay(SelectionConfirmMs)
            onConfirm(modelId)
        }
    }
}

@Composable
private fun rememberConfirmedSelection(onConfirm: (String) -> Unit): ConfirmedSelection {
    val scope = rememberCoroutineScope()
    val currentOnConfirm by rememberUpdatedState(onConfirm)
    return remember { ConfirmedSelection({ currentOnConfirm(it) }) { block -> scope.launch { block() } } }
}

@Composable
internal fun ModelBrandMark(
    modelId: String?,
    sourceType: String?,
    size: Dp,
    logoOverride: Int? = null,
) {
    val logo = logoOverride ?: modelOrProviderBrandLogoRes(modelId, sourceType)
    if (logo != null) {
        Image(
            painter = painterResource(logo),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(size)
                .clip(CircleShape),
        )
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .background(MiuixTheme.colorScheme.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Dns,
                contentDescription = null,
                modifier = Modifier.size(size * 0.56f),
                tint = MiuixTheme.colorScheme.primary,
            )
        }
    }
}

private const val SelectionConfirmMs = 140L
