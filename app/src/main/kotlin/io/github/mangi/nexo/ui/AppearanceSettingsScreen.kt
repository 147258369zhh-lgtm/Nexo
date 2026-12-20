package io.github.mangi.nexo.ui

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.zhh_lgtm.nexo.ui.foundation.ReportNexoMotionBlock

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.normalizeInterfaceScale
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.mangi.nexo.ui.app.LocalAppearanceLivePreviewSetter
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.appearance.AppearanceStudioCallbacks
import io.github.mangi.nexo.ui.appearance.AppearanceStudioTab
import io.github.mangi.nexo.ui.appearance.HexAccentColorDialog
import io.github.mangi.nexo.ui.appearance.appearanceTabBasicsItems
import io.github.mangi.nexo.ui.appearance.appearanceTabDiyCraftItems
import io.github.mangi.nexo.ui.appearance.appearanceTabDiyStreamItems
import io.github.mangi.nexo.ui.appearance.appearanceTabWallpaperPetItems
import io.github.mangi.nexo.ui.appearance.colorToHsl
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoSegmentedTabs
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.navigation.SettingsNavigationHints
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun AppearanceSettingsScreen(
    onBack: () -> Unit,
    onOpenMessageTypography: () -> Unit = {},
) {
    val appearance = LocalAppearanceSettings.current
    val setLivePreview = LocalAppearanceLivePreviewSetter.current
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val context = LocalContext.current
    val saveFailedMessage = stringResource(R.string.appearance_save_failed)
    val coroutineScope = rememberCoroutineScope()

    val initialTabHint = remember { SettingsNavigationHints.consumeAppearanceTab() }
    var selectedTabIndex by rememberSaveable {
        mutableIntStateOf(
            when (initialTabHint) {
                null -> 0
                else -> 2
            },
        )
    }
    val activeTab = AppearanceStudioTab.entries[selectedTabIndex.coerceIn(0, AppearanceStudioTab.entries.lastIndex)]
    var lastAdjustedHint by rememberSaveable { mutableStateOf("拖动滑杆或切换参数，上方即时预览会话与壁纸效果") }

    val screenHeight = LocalConfiguration.current.screenHeightDp
    var compactPreview by rememberSaveable(screenHeight < 520) { mutableStateOf(screenHeight < 520) }
    val mainListState = rememberLazyListState()
    ReportNexoMotionBlock(mainListState.isScrollInProgress)

    var localPreview by remember { mutableStateOf<AppearanceSettings?>(null) }
    var localPreviewIsDiscrete by remember { mutableStateOf(false) }
    var previewRevision by remember { mutableIntStateOf(0) }
    val latestAppearance by rememberUpdatedState(appearance)
    val previewAppearance = localPreview ?: appearance

    var showScaleDialog by remember { mutableStateOf(false) }
    var scaleInput by remember { mutableStateOf("") }
    var showHexDialog by remember { mutableStateOf(false) }
    var hexDialogInitial by remember { mutableStateOf("#2E6BFF") }

    DisposableEffect(setLivePreview) {
        onDispose { setLivePreview?.invoke(null) }
    }

    LaunchedEffect(localPreview, localPreviewIsDiscrete) {
        val pending = localPreview ?: return@LaunchedEffect
        if (localPreviewIsDiscrete) return@LaunchedEffect
        delay(32)
        // Avoid resizing the slider track under the user's thumb during continuous interface-scale drags;
        // the top preview stage renders the exact live interfaceScale at 0ms and commits on release.
        val globalPush = if (pending.interfaceScale != latestAppearance.interfaceScale) {
            pending.copy(interfaceScale = latestAppearance.interfaceScale)
        } else {
            pending
        }
        setLivePreview?.invoke(globalPush)
    }

    val callbacks = remember(context, saveFailedMessage, coroutineScope, setLivePreview, onOpenMessageTypography) {
        AppearanceStudioCallbacks(
            previewLive = { hint, transform ->
                if (hint.isNotBlank()) lastAdjustedHint = hint
                val next = transform(localPreview ?: latestAppearance).normalized()
                previewRevision += 1
                localPreviewIsDiscrete = false
                localPreview = next
            },
            update = { hint, transform ->
                if (hint.isNotBlank()) lastAdjustedHint = hint
                val next = transform(localPreview ?: latestAppearance).normalized()
                val commitRevision = ++previewRevision
                localPreviewIsDiscrete = true
                localPreview = next
                setLivePreview?.invoke(next)
                val write = AppearanceSettingsRepository.saveAppearanceChange(transform)
                coroutineScope.launch {
                    AppearancePreviewCommitCoordinator.commit(
                        save = { write.await() },
                        clearPreview = {
                            if (previewRevision == commitRevision) {
                                localPreview = null
                                setLivePreview?.invoke(null)
                            }
                        },
                        reportFailure = { NexoNotice.show(context, saveFailedMessage, NexoNotice.SHORT) },
                    )
                }
            },
            onOpenScaleDialog = { currentPercent ->
                scaleInput = currentPercent.roundToInt().toString()
                showScaleDialog = true
            },
            onOpenHexDialog = { initialHex ->
                hexDialogInitial = initialHex
                showHexDialog = true
            },
            onOpenMessageTypography = onOpenMessageTypography,
        )
    }

    MiuixScaffoldPage(
        title = stringResource(R.string.appearance_title),
        onBack = onBack,
        listState = mainListState,
        aboveContent = {
            Column(modifier = Modifier.fillMaxWidth()) {
                AppearanceLivePreviewStage(
                    appearance = previewAppearance,
                    activeTab = activeTab,
                    lastAdjustedHint = lastAdjustedHint,
                    compact = compactPreview,
                    onToggleCompact = { compactPreview = !compactPreview },
                    onResetAll = {
                        callbacks.update("已恢复默认外观设置") { current ->
                            AppearanceSettings(messageTypography = current.messageTypography)
                        }
                    },
                    modifier = Modifier
                        .padding(horizontal = pageHorizontal)
                        .padding(top = 4.dp, bottom = 6.dp),
                )
                NexoSegmentedTabs(
                    tabs = AppearanceStudioTab.entries.map { it.label },
                    selectedTabIndex = selectedTabIndex.coerceIn(0, AppearanceStudioTab.entries.lastIndex),
                    onTabSelected = { tab -> selectedTabIndex = tab },
                    modifier = Modifier
                        .padding(horizontal = pageHorizontal)
                        .padding(bottom = 6.dp),
                )
            }
        },
    ) {
        when (activeTab) {
            AppearanceStudioTab.BASICS -> appearanceTabBasicsItems(
                appearance = previewAppearance,
                showScaleDialog = showScaleDialog,
                callbacks = callbacks,
            )
            AppearanceStudioTab.WALLPAPER_PET -> appearanceTabWallpaperPetItems(
                appearance = previewAppearance,
                callbacks = callbacks,
            )
            AppearanceStudioTab.ADVANCED_DIY -> {
                appearanceTabDiyStreamItems(
                    appearance = previewAppearance,
                    callbacks = callbacks,
                )
                appearanceTabDiyCraftItems(
                    appearance = previewAppearance,
                    callbacks = callbacks,
                )
            }
        }
    }

    val parsedScale = scaleInput.toIntOrNull()
    WindowDialog(
        show = showScaleDialog,
        title = stringResource(R.string.appearance_interface_scale_dialog_title),
        summary = stringResource(R.string.appearance_interface_scale_dialog_summary),
        onDismissRequest = { showScaleDialog = false },
    ) {
        Column {
            TextField(
                value = scaleInput,
                onValueChange = { value -> scaleInput = value.filter(Char::isDigit).take(3) },
                label = stringResource(R.string.appearance_interface_scale_input_label),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
            )
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_confirm),
                confirmEnabled = parsedScale != null && parsedScale in 80..110,
                onCancel = { showScaleDialog = false },
                onConfirm = {
                    parsedScale?.let { pct ->
                        val scale = normalizeInterfaceScale(pct / 100f)
                        callbacks.update("界面整体缩放 → ${(scale * 100).roundToInt()}%") { it.copy(interfaceScale = scale) }
                    }
                    showScaleDialog = false
                },
            )
        }
    }

    HexAccentColorDialog(
        show = showHexDialog,
        initialHex = hexDialogInitial,
        onDismiss = { showHexDialog = false },
        onConfirm = { color, hex ->
            val hsl = colorToHsl(color)
            callbacks.update("自定义强调色 → $hex") { current ->
                current.copy(
                    customAccentEnabled = true,
                    monetEnabled = true,
                    customAccentHue = hsl.hue,
                    customAccentSaturation = hsl.saturation,
                    customAccentLightness = hsl.lightness,
                )
            }
            showHexDialog = false
        },
    )
}
