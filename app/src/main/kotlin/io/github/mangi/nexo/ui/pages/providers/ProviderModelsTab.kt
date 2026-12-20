@file:android.annotation.SuppressLint("LocalContextGetResourceValueCall")

package io.github.mangi.nexo.ui.pages.providers

import io.github.mangi.nexo.application.model.RemoteModelImport
import io.github.mangi.nexo.application.model.RemoteCatalogUpdate
import io.github.mangi.nexo.application.model.modelChannelPrefix
import io.github.mangi.nexo.application.model.modelIdSubtitleText
import io.github.mangi.nexo.application.model.isLocalModelServiceUrl
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.agent.auth.ProviderAuthException
import io.github.mangi.nexo.agent.cloud.OnlineImageGeneration
import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.chatSelectionIssue
import io.github.mangi.nexo.data.model.usesEmbeddedMagpie
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.data.provider.OfficialModelCatalog
import io.github.mangi.nexo.data.repository.ModelHealthKey
import io.github.mangi.nexo.data.repository.ModelHealthRecord
import io.github.mangi.nexo.data.repository.ModelRepository
import io.github.mangi.nexo.data.repository.ProviderConnectionProbe
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.data.repository.connectionHealthFailure
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.LocalNexoSettingsVisuals
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.ModelHealthIndicator
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoPreferenceGroupItem
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.model.formatCompactTokenCount
import io.github.mangi.nexo.application.model.healthIsStale
import io.github.zhh_lgtm.nexo.ui.foundation.ModelSearchQuery
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.FloatingToolbar
import top.yukonga.miuix.kmp.basic.FloatingToolbarDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoInputField as InputField
import io.github.mangi.nexo.ui.components.NexoOverlayDialog as OverlayDialog
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton

internal fun filterProviderModels(models: List<Model>, query: String): List<Model> {
    val search = ModelSearchQuery(query)
    return models
        .sortedBy { it.sortOrder }
        .filter { model -> search.matches(model.displayName, model.modelId) }
}

@Composable
internal fun ProviderModelsTab(
    provider: ProviderSetting,
    visible: Boolean,
    scope: CoroutineScope,
    scrollBehavior: ScrollBehavior,
    contentSidePadding: Dp,
    externalProbingModelId: String? = null,
    unavailableCount: Int = 0,
    onDeleteUnavailable: (() -> Unit)? = null,
) {
    if (!visible) return
    val context = LocalContext.current
    val fetchScope = rememberCoroutineScope()
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val catalogSnapshot by remember { NexoModelCatalog.snapshot }.collectAsStateWithLifecycle()
    val primaryChat = catalogSnapshot.primaryChat
    val modelHealth = catalogSnapshot.modelHealth
    var probingModelId by remember(provider.id) { mutableStateOf<String?>(null) }
    var isFetching by remember { mutableStateOf(false) }
    var isMutatingModel by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var editingModel by remember { mutableStateOf<Model?>(null) }
    var isCreatingModel by remember { mutableStateOf(false) }
    var editorError by remember { mutableStateOf<String?>(null) }
    var modelPendingDelete by remember { mutableStateOf<Model?>(null) }
    var selectionMode by remember(provider.id) { mutableStateOf(false) }
    var selectedModelIds by remember(provider.id) { mutableStateOf(setOf<String>()) }
    var showBatchDeleteDialog by remember { mutableStateOf(false) }
    var modelSearchQuery by remember(provider.id) { mutableStateOf("") }
    var pendingImport by remember(provider.id) { mutableStateOf<RemoteModelImport?>(null) }
    val listState = rememberLazyListState()
    val normalizedModelSearchQuery = modelSearchQuery.trim()
    val filteredModels = remember(provider.models, modelSearchQuery) {
        filterProviderModels(provider.models, modelSearchQuery)
    }

    EntryBackHandler(enabled = visible && selectionMode) {
        selectionMode = false
    }

    fun pullRemoteModels() {
        fetchScope.launch {
            isFetching = true
            message = null
            try {
                val catalog = ProviderConnectionProbe.testCatalog(context, provider).getOrElse { throwable ->
                    message = context.getString(R.string.provider_error, connectionHealthFailure(throwable))
                    return@launch
                }
                when (val update = NexoModelCatalog.prepareRemoteImport(catalog)) {
                    is RemoteModelImport -> pendingImport = update
                    is RemoteCatalogUpdate.AccountSync -> {
                        val sync = update.result
                        message = if (sync.applied) "已同步 ${sync.fetchedCount} 个远端模型"
                        else "远端目录未返回可用模型，已保留现有模型"
                    }
                    is RemoteCatalogUpdate.ExistingModels -> {
                        message = if (update.result.applied) {
                            context.getString(R.string.provider_models_up_to_date)
                        } else {
                            context.getString(R.string.page_the_remote_end_did_not_return_a_usable_conversation__781487)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                message = context.getString(
                    R.string.provider_error,
                    throwable.message ?: context.getString(R.string.provider_sync_failed),
                )
            } finally {
                isFetching = false
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .scrollEndHaptic()
                .overScrollVertical()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(start = contentSidePadding, end = contentSidePadding),
            overscrollEffect = null,
        ) {
            item(key = "actions", contentType = "section") {
                AnimatedVisibility(
                    visible = !selectionMode,
                    enter = expandVertically(selectionMotion(), expandFrom = Alignment.Top) +
                        fadeIn(selectionFade(delayMillis = SelectionMotionMillis / 3)),
                    exit = shrinkVertically(selectionMotion(), shrinkTowards = Alignment.Top) +
                        fadeOut(selectionFade()),
                ) {
                    val showUnavailableAction = unavailableCount > 0 && onDeleteUnavailable != null
                    val actionPadding = if (showUnavailableAction) 8.dp else 11.dp
                    val missingBailianMedia = OfficialModelCatalog.missingBailianMediaModels(provider).isNotEmpty()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = pageHorizontal)
                            .padding(top = 6.dp, bottom = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            NexoCompactAction(
                                text = if (isFetching) "拉取中…" else "拉取模型",
                                icon = Icons.Rounded.CloudDownload,
                                enabled = !isFetching && !isMutatingModel,
                                horizontalPadding = actionPadding,
                                onClick = ::pullRemoteModels,
                                modifier = Modifier.weight(1f),
                            )
                            NexoCompactAction(
                                text = "添加模型",
                                icon = Icons.Rounded.Add,
                                enabled = !isFetching && !isMutatingModel,
                                horizontalPadding = actionPadding,
                                onClick = {
                                    editorError = null
                                    isCreatingModel = true
                                    editingModel = Model(
                                        id = "",
                                        modelId = "",
                                        displayName = context.getString(R.string.page_custom_model_25be0f),
                                    )
                                },
                                modifier = Modifier.weight(1f),
                            )
                            if (showUnavailableAction) {
                                DestructiveCompactAction(
                                    text = "删不可用($unavailableCount)",
                                    icon = Icons.Rounded.DeleteOutline,
                                    enabled = !isFetching && !isMutatingModel,
                                    horizontalPadding = 8.dp,
                                    onClick = onDeleteUnavailable,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        if (missingBailianMedia) {
                            NexoCompactAction(
                                text = stringResource(R.string.bailian_media_add_presets),
                                icon = Icons.Rounded.Add,
                                enabled = !isFetching && !isMutatingModel,
                                onClick = {
                                    fetchScope.launch {
                                        isFetching = true
                                        message = null
                                        try {
                                            val count = ModelRepository.addBailianMediaPresets(provider.id)
                                            if (count > 0) RuntimeConfigRepository.syncToRemotePreferences(NexoApp.serviceInstance)
                                            message = context.getString(R.string.bailian_media_presets_added, count)
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            message = context.getString(R.string.provider_sync_failed)
                                        } finally {
                                            isFetching = false
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        message?.let { statusText ->
                            Text(
                                text = statusText,
                                style = MiuixTheme.textStyles.footnote2,
                                color = if (statusText.startsWith(context.getString(R.string.page_fail_3e3c80))) StatusError
                                else StatusSuccess,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }

            item(key = "model_search", contentType = "search") {
                InputField(
                    query = modelSearchQuery,
                    onQueryChange = { modelSearchQuery = it },
                    onSearch = {},
                    expanded = false,
                    onExpandedChange = {},
                    label = stringResource(R.string.ui_search_model_df5586),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = pageHorizontal)
                        .padding(top = 4.dp, bottom = 6.dp),
                )
            }

            val modelListTitle = if (normalizedModelSearchQuery.isBlank()) {
                context.getString(R.string.provider_model_list_count, provider.models.size)
            } else {
                context.getString(
                    R.string.provider_model_list_matches,
                    filteredModels.size,
                    provider.models.size,
                )
            }
            if (provider.models.isEmpty() || filteredModels.isEmpty()) {
                item(key = "models_empty", contentType = "empty") {
                    ProviderSection(title = modelListTitle) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (provider.models.isEmpty()) {
                                    context.getString(R.string.page_there_is_no_model_yet_please_pull_it_from_the_remote_ced865)
                                } else {
                                    context.getString(R.string.page_no_matching_model_found_ae7e96)
                                },
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            } else {
                item(key = "models_title", contentType = "section_title") {
                    if (selectionMode) {
                        val visibleIds = filteredModels.mapTo(mutableSetOf()) { it.id }
                        val allVisibleSelected = visibleIds.isNotEmpty() && selectedModelIds.containsAll(visibleIds)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SmallTitle(
                                text = pluralStringResource(
                                    R.plurals.provider_models_selected,
                                    selectedModelIds.size,
                                    selectedModelIds.size,
                                ),
                                modifier = Modifier.weight(1f),
                            )
                            SelectionHeaderAction(
                                text = stringResource(
                                    if (allVisibleSelected) R.string.page_select_none_ba20eb else R.string.page_select_all_3e44b2,
                                ),
                                color = MiuixTheme.colorScheme.primary,
                                enabled = !isFetching && !isMutatingModel && visibleIds.isNotEmpty(),
                                onClick = {
                                    selectedModelIds = if (allVisibleSelected) {
                                        selectedModelIds - visibleIds
                                    } else {
                                        selectedModelIds + visibleIds
                                    }
                                },
                            )
                        }
                    } else {
                        SmallTitle(modelListTitle)
                    }
                }
                itemsIndexed(
                    items = filteredModels,
                    key = { _, model -> "model:${model.id}" },
                    contentType = { _, _ -> "model" },
                ) { index, model ->
                    val drawManualDivider = index > 0 &&
                        !LocalNexoSettingsVisuals.current &&
                        !LocalNexoThemeTokens.current.isGlass
                    NexoPreferenceGroupItem(
                        isFirst = index == 0,
                        isLast = index == filteredModels.lastIndex,
                    ) {
                        if (drawManualDivider) {
                            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                        }
                        val issue = provider.chatSelectionIssue(model)
                        val health = modelHealth[ModelHealthKey(provider.id, model.id)]?.takeIf { it.wireModelId == model.modelId }
                        ModelListItem(
                            model = model,
                            health = health,
                            issue = issue,
                            probing = probingModelId == model.id || externalProbingModelId == model.id,
                            onProbe = if (issue == null && probingModelId == null && externalProbingModelId == null && !isFetching && !isMutatingModel) {
                                {
                                    if (probingModelId == null) {
                                        probingModelId = model.id
                                        fetchScope.launch {
                                            try { ProviderConnectionProbe.test(context, provider, model) }
                                            finally { probingModelId = null }
                                        }
                                    }
                                }
                            } else null,
                            enabled = !isFetching && !isMutatingModel,
                            isSelected = primaryChat?.providerId == provider.id && primaryChat.modelId == model.id,
                            selectionMode = selectionMode,
                            checked = model.id in selectedModelIds,
                            onToggleChecked = {
                                selectedModelIds = if (model.id in selectedModelIds) {
                                    selectedModelIds - model.id
                                } else {
                                    selectedModelIds + model.id
                                }
                            },
                            onEnterSelection = {
                                selectionMode = true
                                selectedModelIds = setOf(model.id)
                            },
                            onEdit = {
                                editorError = null
                                isCreatingModel = false
                                editingModel = model
                            },
                            onSetCurrent = {
                                scope.launch {
                                    try {
                                        if (issue == null) {
                                            NexoModelCatalog.selectPrimary(provider.id, model.id)
                                        } else {
                                            editorError = null
                                            isCreatingModel = false
                                            editingModel = model
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: ProviderAuthException) {
                                        message = context.getString(
                                            R.string.provider_error,
                                            failure.message ?: context.getString(R.string.state_ui_model_switching_failed_please_try_again_later_4af439),
                                        )
                                    } catch (_: Exception) {
                                        message = context.getString(
                                            R.string.provider_error,
                                            context.getString(R.string.state_ui_model_switching_failed_please_try_again_later_4af439),
                                        )
                                    }
                                }
                            },
                        )
                    }
                }
                item(key = "models_section_gap", contentType = "spacer") {
                    Spacer(modifier = Modifier.height(24.dp))
                }
            }

            item(key = "bottom_spacer", contentType = "spacer") {
                Spacer(
                    modifier = Modifier
                        .height(if (selectionMode) 88.dp else 24.dp)
                        .navigationBarsPadding(),
                )
            }
        }

        AnimatedVisibility(
            visible = selectionMode,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(selectionMotion()) { it } + fadeIn(selectionFade()),
            exit = slideOutVertically(selectionMotion()) { it } + fadeOut(selectionFade()),
        ) {
            ModelDeleteBar(
                selectedCount = selectedModelIds.size,
                enabled = !isFetching && !isMutatingModel,
                onCancel = { selectionMode = false },
                onDelete = { showBatchDeleteDialog = true },
            )
        }
    }

    editingModel?.let { model ->
        val isLocalService = !provider.usesMagpieGateway &&
            !provider.usesEmbeddedMagpie &&
            isLocalModelServiceUrl(provider.baseUrl)
        ModelEditDialog(
            nativeGemini = provider is GeminiProviderSetting,
            openAiImages = OnlineImageGeneration.api(provider) == OnlineImageGeneration.Api.OPENAI,
            localService = isLocalService,
            model = model,
            isNew = isCreatingModel,
            isSaving = isMutatingModel,
            error = editorError,
            onDismiss = { if (!isMutatingModel) editingModel = null },
            onSubmit = { updated ->
                if (isMutatingModel) return@ModelEditDialog
                scope.launch {
                    isMutatingModel = true
                    editorError = null
                    try {
                        val saved = NexoSettingsControlPlane.get(context).saveModel(provider.id, updated)
                        val created = isCreatingModel
                        if (created && provider.chatSelectionIssue(saved) == null) {
                            NexoModelCatalog.selectPrimary(provider.id, saved.id)
                        } else {
                            RuntimeConfigRepository.syncToRemotePreferences(NexoApp.serviceInstance)
                        }
                        editingModel = null
                        isCreatingModel = false
                        message = context.getString(R.string.provider_model_saved, saved.displayName)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (throwable: Throwable) {
                        editorError = throwable.message ?: context.getString(R.string.page_save_failed_40525a)
                    } finally {
                        isMutatingModel = false
                    }
                }
            },
            onDelete = if (isCreatingModel) null else {
                {
                    modelPendingDelete = model
                    editingModel = null
                }
            },
        )
    }

    modelPendingDelete?.let { model ->
        OverlayDialog(
            show = true,
            title = stringResource(R.string.ui_delete_model_cf24da),
            summary = stringResource(R.string.provider_model_delete_summary, model.displayName),
            onDismissRequest = { if (!isMutatingModel) modelPendingDelete = null },
        ) {
            MiuixDialogActions(
                confirmText = if (isMutatingModel) context.getString(R.string.page_deleting_6f941d)
                else context.getString(R.string.page_delete_3755f5),
                cancelEnabled = !isMutatingModel,
                confirmEnabled = !isMutatingModel,
                destructive = true,
                onCancel = { modelPendingDelete = null },
                onConfirm = {
                    scope.launch {
                        isMutatingModel = true
                        try {
                            NexoModelCatalog.deleteModel(provider.id, model.id)
                            message = context.getString(R.string.provider_model_deleted, model.displayName)
                            modelPendingDelete = null
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (throwable: Throwable) {
                            message = context.getString(
                                R.string.provider_error,
                                throwable.message ?: context.getString(R.string.provider_delete_failed),
                            )
                            modelPendingDelete = null
                        } finally {
                            isMutatingModel = false
                        }
                    }
                },
            )
        }
    }

    if (showBatchDeleteDialog) {
        OverlayDialog(
            show = true,
            title = stringResource(R.string.ui_delete_model_cf24da),
            summary = pluralStringResource(
                R.plurals.provider_selected_delete_summary,
                selectedModelIds.size,
                selectedModelIds.size,
            ),
            onDismissRequest = { if (!isMutatingModel) showBatchDeleteDialog = false },
        ) {
            MiuixDialogActions(
                confirmText = if (isMutatingModel) context.getString(R.string.page_deleting_6f941d)
                else context.getString(R.string.page_delete_3755f5),
                cancelEnabled = !isMutatingModel,
                confirmEnabled = !isMutatingModel,
                destructive = true,
                onCancel = { showBatchDeleteDialog = false },
                onConfirm = {
                    scope.launch {
                        val deletedCount = selectedModelIds.size
                        isMutatingModel = true
                        try {
                            NexoModelCatalog.deleteModels(provider.id, selectedModelIds)
                            message = context.resources.getQuantityString(
                                R.plurals.provider_models_deleted,
                                deletedCount,
                                deletedCount,
                            )
                            showBatchDeleteDialog = false
                            selectionMode = false
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (throwable: Throwable) {
                            message = context.getString(
                                R.string.provider_error,
                                throwable.message ?: context.getString(R.string.provider_delete_failed),
                            )
                            showBatchDeleteDialog = false
                        } finally {
                            isMutatingModel = false
                        }
                    }
                },
            )
        }
    }

    RemoteModelImportSheet(
        pending = pendingImport,
        onDismissRequest = { pendingImport = null },
        onConfirm = { pending, adopted ->
            pendingImport = null
            scope.launch {
                isMutatingModel = true
                try {
                    val sync = NexoModelCatalog.syncRemoteCatalog(pending.catalog, adopted)
                    message = when {
                        !sync.applied -> context.getString(R.string.page_the_remote_end_did_not_return_a_usable_conversation__781487)
                        adopted.isEmpty() -> context.getString(R.string.provider_models_up_to_date)
                        else -> context.resources.getQuantityString(
                            R.plurals.provider_models_added,
                            sync.addedCount,
                            sync.addedCount,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (throwable: Throwable) {
                    message = context.getString(
                        R.string.provider_error,
                        throwable.message ?: context.getString(R.string.provider_sync_failed),
                    )
                } finally {
                    isMutatingModel = false
                }
            }
        },
    )
}

private const val SelectionMotionMillis = 360
private val SelectionEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

private fun <T> selectionMotion() = tween<T>(SelectionMotionMillis, easing = SelectionEasing)

private fun selectionFade(delayMillis: Int = 0) =
    tween<Float>(SelectionMotionMillis / 2, delayMillis = delayMillis, easing = LinearEasing)

@Composable
private fun SelectionHeaderAction(
    text: String,
    color: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    NexoCompactAction(
        text = text,
        enabled = enabled,
        selected = color == MiuixTheme.colorScheme.primary,
        onClick = onClick,
    )
}

@Composable
private fun ModelDeleteBar(
    selectedCount: Int,
    enabled: Boolean,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val active = enabled && selectedCount > 0
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomPadding = if (navBarBottom > 0.dp) 20.dp + navBarBottom else 28.dp
    FloatingToolbar(
        outSidePadding = PaddingValues(
            start = 24.dp,
            top = 8.dp,
            end = 24.dp,
            bottom = bottomPadding,
        ),
        showDivider = true,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NexoCompactAction(
                text = stringResource(R.string.action_cancel),
                onClick = onCancel,
                horizontalPadding = 16.dp,
            )
            TextButton(
                text = if (selectedCount > 0) {
                    pluralStringResource(R.plurals.provider_delete_models_action, selectedCount, selectedCount)
                } else {
                    stringResource(R.string.page_delete_3755f5)
                },
                enabled = active,
                onClick = onDelete,
                cornerRadius = FloatingToolbarDefaults.CornerRadius,
                insideMargin = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
                colors = ButtonDefaults.textButtonColorsPrimary(
                    color = MiuixTheme.colorScheme.error,
                    textColor = MiuixTheme.colorScheme.onError,
                ),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ModelListItem(
    model: Model,
    health: ModelHealthRecord?,
    issue: String?,
    probing: Boolean,
    onProbe: (() -> Unit)?,
    enabled: Boolean,
    isSelected: Boolean,
    selectionMode: Boolean,
    checked: Boolean,
    onToggleChecked: () -> Unit,
    onEnterSelection: () -> Unit,
    onEdit: () -> Unit,
    onSetCurrent: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val freshHealth = health?.takeIf { it.wireModelId == model.modelId && !healthIsStale(it.checkedAt) }
    val errorSummary = issue ?: freshHealth?.takeIf { !it.verified }?.message
    val channelTag = modelChannelPrefix(model.displayName, model.modelId)
    val subtitleId = modelIdSubtitleText(model.displayName, model.modelId)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                enabled = enabled,
                onClick = if (selectionMode) onToggleChecked else onSetCurrent,
                onLongClick = {
                    if (selectionMode) onToggleChecked() else onEnterSelection()
                },
            )
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ModelHealthIndicator(
                    modelId = model.modelId,
                    health = health,
                    probing = probing,
                    showUnchecked = true,
                )
                Text(
                    text = model.displayName,
                    modifier = Modifier.weight(1f),
                    fontSize = MiuixTheme.textStyles.headline1.fontSize,
                    fontWeight = FontWeight.Medium,
                    color = if (isSelected && !selectionMode) {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            subtitleId?.let { idText ->
                Text(
                    text = idText,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            errorSummary?.let { err ->
                Text(
                    text = err,
                    style = MiuixTheme.textStyles.footnote2,
                    color = StatusError,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(top = 2.dp),
            ) {
                channelTag?.let { channel ->
                    TagChip(text = channel)
                }
                capabilityTags(model).forEach { tag ->
                    TagChip(text = tag)
                }
                if (isSelected) {
                    TagChip(text = stringResource(R.string.ui_current_25e74d), tone = TagChipTone.Emphasized)
                }
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        if (selectionMode) {
            Checkbox(
                state = if (checked) ToggleableState.On else ToggleableState.Off,
                onClick = onToggleChecked,
                enabled = enabled,
            )
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (onProbe != null || probing) {
                    NexoCompactAction(
                        text = if (probing) "检测中" else "测通",
                        onClick = { onProbe?.invoke() },
                        enabled = onProbe != null && !probing,
                    )
                }
                IconButton(onClick = onEdit, enabled = enabled) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = stringResource(R.string.ui_edit_model_parameters_ba4864),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                    )
                }
            }
        }
    }
}

@Composable
private fun capabilityTags(model: Model): List<String> {
    val context = LocalContext.current
    return buildList {
        add(
            model.effectiveContextWindow?.let { contextWindow ->
                stringResource(
                    R.string.provider_context_tag,
                    formatCompactTokenCount(contextWindow),
                )
            } ?: context.getString(R.string.page_context_unknown_b6ae7b),
        )
        if (model.supportsReasoning) add(context.getString(R.string.page_support_thinking_5b9e4c))
        if (model.supportsTools) add("工具")
        if (model.attachment == true) add("视觉")
        if (model.outputModalities.any { it.equals(Model.IMAGE_MODALITY, ignoreCase = true) }) add("生图")
    }
}
