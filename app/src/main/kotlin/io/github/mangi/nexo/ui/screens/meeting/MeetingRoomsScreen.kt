package io.github.mangi.nexo.ui.screens.meeting

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.fork.meeting.MeetingModelOption
import io.github.mangi.nexo.data.repository.ModelHealthKey
import io.github.mangi.nexo.data.repository.ProviderConnectionHealthStore
import io.github.mangi.nexo.application.model.modelCatalogDetails
import io.github.mangi.nexo.application.model.modelHealthLabel
import io.github.mangi.nexo.fork.meeting.MeetingHostOverride
import io.github.mangi.nexo.agent.subagent.SubagentProfile
import io.github.mangi.nexo.agent.subagent.SubagentProfileCatalog
import io.github.mangi.nexo.fork.meeting.MeetingProfileOption
import io.github.mangi.nexo.fork.meeting.MeetingRoomCreationBridge
import io.github.mangi.nexo.fork.meeting.MeetingRoomCreationOptions
import io.github.zhh_lgtm.nexo.ui.chat.MeetingModeSelector
import io.github.mangi.nexo.fork.meeting.MeetingRoomSelectionDraft
import io.github.mangi.nexo.fork.meeting.MeetingRoomStatus
import io.github.mangi.nexo.fork.meeting.MeetingRoomSummaryRow
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.meeting.MeetingWorkflowCatalog
import io.github.mangi.nexo.fork.meeting.MeetingWorkflowTemplate
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.AgentIdentityAvatar
import io.github.mangi.nexo.ui.components.AgentIdentityPalette
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoSculptedIcon
import io.github.mangi.nexo.ui.components.NexoSettingsTheme
import io.github.mangi.nexo.ui.components.NexoWindowBottomSheet
import io.github.mangi.nexo.ui.components.UnifiedCollapsedModelPickerContent
import io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
import io.github.mangi.nexo.ui.components.UnifiedModelSpecialOption
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.nexoFieldSurface
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

@Composable
internal fun MeetingRoomsScreen(
    onOpenRoom: (String) -> Unit,
    onBack: () -> Unit,
    openCreateOnStart: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rooms by remember(context) { MeetingRepository.rooms(context) }.collectAsStateWithLifecycle(initialValue = emptyList())
    var showCreate by rememberSaveable { mutableStateOf(openCreateOnStart) }

    MiuixScaffoldPage(
        title = stringResource(R.string.meeting_rooms_title),
        onBack = onBack,
        actions = {
            IconButton(onClick = { showCreate = true }) {
                Icon(
                    imageVector = NexoIcons.Add,
                    contentDescription = stringResource(R.string.meeting_room_create),
                )
            }
        },
    ) {
        item(key = "rooms_heading") {
            SmallTitle(stringResource(R.string.meeting_rooms_existing, rooms.size))
        }
        if (rooms.isEmpty()) {
            item(key = "rooms_empty") {
                Card(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    ListEmptyState(
                        title = stringResource(R.string.meeting_rooms_empty_title),
                        summary = stringResource(R.string.meeting_rooms_empty_summary),
                        icon = NexoIcons.Groups,
                        action = {
                            TextButton(
                                text = stringResource(R.string.meeting_room_create),
                                onClick = { showCreate = true },
                            )
                        },
                    )
                }
            }
        } else {
            items(rooms, key = { "room-${it.id}" }) { room ->
                Card(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        ArrowPreference(
                            title = room.title,
                            summary = roomSummary(room),
                            startAction = {
                                AgentIdentityAvatar(displayName = room.title, seed = room.id, size = 28.dp, icon = null,
                                    palette = AgentIdentityPalette.MeetingVivid)
                            },
                            endActions = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = stringResource(R.string.meeting_settings_parallel_value, room.participantCount),
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                    IconButton(
                                        onClick = {
                                            scope.launch {
                                                MeetingRepository.setRoomPinned(context, room.id, room.pinnedAt == null)
                                            }
                                        },
                                    ) {
                                        Icon(
                                            imageVector = NexoIcons.PushPin,
                                            contentDescription = stringResource(
                                                if (room.pinnedAt == null) R.string.meeting_room_pin else R.string.meeting_room_unpin,
                                            ),
                                            modifier = Modifier.size(18.dp),
                                            tint = if (room.pinnedAt == null) {
                                                MiuixTheme.colorScheme.onSurfaceVariantSummary
                                            } else MiuixTheme.colorScheme.primary,
                                        )
                                    }
                                }
                            },
                            onClick = { onOpenRoom(room.id) },
                        )
                }
            }
        }
        item(key = "topology_explainer") {
            SmallTitle(stringResource(R.string.meeting_room_topology_title))
            Card(modifier = Modifier.padding(horizontal = 16.dp)) {
                Text(
                    text = stringResource(R.string.meeting_room_topology_summary),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }

    if (showCreate) {
        MeetingRoomCreateDialog(
            onDismiss = { showCreate = false },
            onCreated = { roomId ->
                showCreate = false
                onOpenRoom(roomId)
            },
        )
    }
}

@Composable
internal fun MeetingSettingsPreferenceEntry(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    startAction: (@Composable () -> Unit)? = null,
) {
    ArrowPreference(
        title = stringResource(R.string.meeting_settings_title),
        startAction = startAction,
        onClick = onClick,
        modifier = modifier,
    )
}

@Composable
internal fun MeetingRoomCreateDialog(
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val createFailedMessage by rememberUpdatedState(stringResource(R.string.meeting_room_create_failed))
    val invalidDraftMessage = stringResource(R.string.meeting_room_invalid_draft)
    var title by rememberSaveable { mutableStateOf("") }
    var systemTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var options by remember { mutableStateOf<MeetingRoomCreationOptions?>(null) }
    var hostProfile by rememberSaveable { mutableStateOf("") }
    var hostOverrideName by rememberSaveable { mutableStateOf("") }
    var hostOverrideInstruction by rememberSaveable { mutableStateOf("") }
    val hostOverride = hostOverrideInstruction.takeIf(String::isNotBlank)?.let { MeetingHostOverride(hostOverrideName, it) }
    var showHostEditor by remember { mutableStateOf(false) }
    var hostEditorName by rememberSaveable { mutableStateOf("") }
    var hostEditorInstruction by rememberSaveable { mutableStateOf("") }
    var selectionInitialized by rememberSaveable { mutableStateOf(false) }
    var showHostChoices by rememberSaveable { mutableStateOf(false) }
    var showParticipantChoices by rememberSaveable { mutableStateOf(false) }
    var selectedProfiles by rememberSaveable(stateSaver = listSaver(
        save = { it.toList() },
        restore = { it.toSet() },
    )) { mutableStateOf(emptySet<String>()) }
    var modelOverrides by remember { mutableStateOf(emptyMap<String, MeetingModelOption>()) }
    var savedModelOverrides by rememberSaveable { mutableStateOf(emptyList<String>()) }
    fun selectModels(overrides: Map<String, MeetingModelOption>) {
        modelOverrides = overrides
        savedModelOverrides = overrides.flatMap { (profile, model) -> listOf(profile, model.providerId, model.modelId) }
    }
    var modelTarget by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var creating by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var templateLoading by remember { mutableStateOf(false) }
    var showRoomTemplates by remember { mutableStateOf(false) }
    var showPresets by remember { mutableStateOf(false) }
    var presetNote by remember { mutableStateOf<String?>(null) }
    var blindComparison by rememberSaveable { mutableStateOf(false) }
    var workflowId by rememberSaveable { mutableStateOf<String?>(null) }
    val roomTemplates by remember(context) { MeetingRepository.rooms(context) }.collectAsStateWithLifecycle(initialValue = emptyList())

    LaunchedEffect(context) {
        try {
            MeetingRoomCreationBridge.optionsFlow(context).collect { loaded ->
                options = loaded
                val availableNames = loaded.profiles.mapTo(hashSetOf()) { it.name }
                val restored = selectionInitialized
                hostProfile = hostProfile.takeIf { it in availableNames } ?: loaded.defaultHostProfile
                val previousSelection = selectedProfiles
                selectedProfiles = if (!restored) emptySet()
                    else previousSelection.filterTo(linkedSetOf()) { it in availableNames && it != hostProfile }
                selectionInitialized = true
                val restoredModels = savedModelOverrides.chunked(3).mapNotNull { saved ->
                    if (saved.size != 3 || saved[0] !in availableNames) null else
                        loaded.models.firstOrNull { it.providerId == saved[1] && it.modelId == saved[2] }?.let { saved[0] to it }
                }.toMap()
                if (restored && (previousSelection.any { it !in availableNames } || restoredModels.size * 3 != savedModelOverrides.size)) {
                    error = "部分参与者或模型已不可用，请检查当前选择。"
                }
                selectModels(restoredModels)
                loading = false
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            loading = false
            error = throwable.message ?: createFailedMessage
        }
    }

    val loadedOptions = options
    val selectedWorkflow = workflowId?.let(MeetingWorkflowCatalog::find)
    val bindingPreview = loadedOptions?.let { loaded -> runCatching {
        MeetingRoomCreationBridge.automaticBindings(MeetingRoomSelectionDraft(title, hostProfile, selectedProfiles + hostProfile,
            modelOverrides, if (blindComparison) null else workflowId, blindComparison = blindComparison), loaded)
    }.getOrNull() }.orEmpty()
    val canConfirmCreate = !loading && !creating && !templateLoading &&
        loadedOptions != null && title.isNotBlank() && hostProfile.isNotBlank() &&
        (!blindComparison || (selectedProfiles - hostProfile).size >= 2)
    fun submitCreateRoom() {
        if (!canConfirmCreate) return
        val profiles = loadedOptions?.profiles.orEmpty()
        val draft = MeetingRoomSelectionDraft(
            title = title,
            systemSuppliedTitle = title == systemTitle,
            hostProfile = hostProfile,
            participantProfiles = selectedProfiles + hostProfile,
            modelOverrides = modelOverrides,
            templateId = if (blindComparison) null else workflowId,
            hostOverride = hostOverride,
            blindComparison = blindComparison,
        )
        if (!draft.validate()) {
            error = invalidDraftMessage
        } else {
            scope.launch {
                creating = true
                error = null
                runCatching {
                    MeetingRoomCreationBridge.createRoom(context, draft, profiles)
                }.onSuccess(onCreated)
                    .onFailure { throwable ->
                        error = throwable.message ?: createFailedMessage
                        creating = false
                    }
            }
        }
    }

    NexoWindowBottomSheet(
        show = true,
        title = stringResource(R.string.meeting_room_create),
        onDismissRequest = { if (!creating) onDismiss() },
        allowDismiss = !creating,
        startAction = {
            NexoCompactAction(
                text = stringResource(R.string.action_cancel),
                enabled = !creating,
                onClick = { if (!creating) onDismiss() },
            )
        },
        endAction = {
            NexoCompactAction(
                text = if (creating) {
                    stringResource(R.string.meeting_room_creating)
                } else {
                    stringResource(R.string.meeting_room_create)
                },
                enabled = canConfirmCreate,
                selected = true,
                onClick = ::submitCreateRoom,
            )
        },
    ) {
        NexoSettingsTheme {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 620.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "mode") {
                    Column {
                        MeetingModeSelector(blindComparison, enabled = !creating) { selected ->
                            blindComparison = selected
                            if (selected) workflowId = null
                        }
                        if (blindComparison && (selectedProfiles - hostProfile).size < 2) {
                            Text(
                                text = "请选择至少两位协作者",
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                modifier = Modifier.padding(horizontal = 14.dp),
                            )
                        }
                    }
                }
                item(key = "basic_card") {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = "基本信息与协作模式",
                                style = MiuixTheme.textStyles.footnote1,
                                fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            TextField(
                                value = title,
                                onValueChange = {
                                    systemTitle = null
                                    title = it.take(120)
                                },
                                label = stringResource(R.string.meeting_room_name),
                                singleLine = true,
                                enabled = !creating,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (!loading && loadedOptions != null) {
                            if (!blindComparison) ArrowPreference(
                                title = selectedWorkflow?.title ?: "选择会议用途",
                                summary = selectedWorkflow?.description ?: presetNote ?: "${MeetingWorkflowCatalog.CURATED_TEMPLATES.size} 种精选协作流程 · 阶段、材料共享与结束规则",
                                enabled = !creating && !templateLoading,
                                onClick = { showPresets = true },
                            )
                            selectedWorkflow?.let { workflow ->
                                Text(
                                    text = "按需招募 ${workflow.minParticipants} 位协作者 · ${workflow.maxCalls} 次请求 / ${workflow.maxMinutes} 分钟 · 成员共享范围遵循所选流程",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                                )
                            }
                            if (roomTemplates.isNotEmpty()) {
                                ArrowPreference(
                                    title = "从现有会议室创建",
                                    summary = "复制主持人、参与者和可用模型，可继续调整",
                                    enabled = !creating && !templateLoading,
                                    onClick = { showRoomTemplates = true },
                                )
                            }
                        }
                    }
                }
                when {
                    loading -> item(key = "loading") { MeetingInlineStatus(stringResource(R.string.meeting_room_loading)) }
                    loadedOptions == null -> item(key = "load_error") {
                        MeetingInlineStatus(error ?: stringResource(R.string.meeting_room_create_failed))
                    }
                    else -> {
                        item(key = "host_section") {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                ProfileChoiceHeading(
                                    title = stringResource(R.string.meeting_room_host),
                                    subtitle = "可仅由主持人开场，收到任务后按需招募协作者",
                                    action = if (showHostChoices) "收起" else "更换",
                                    onAction = { showHostChoices = !showHostChoices },
                                )
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        if (hostOverride == null) {
                                            loadedOptions.profiles.firstOrNull { it.name == hostProfile }?.let { currentHost ->
                                                ProfileChoiceRow(currentHost, true) { showHostChoices = !showHostChoices }
                                            }
                                        }
                                        hostOverride?.let { temporary ->
                                            ProfileChoiceRow(
                                                profile = MeetingProfileOption(
                                                    name = hostProfile,
                                                    summary = "仅本会议 · 临时主持职责",
                                                    builtIn = false,
                                                    displayName = temporary.displayName,
                                                ),
                                                isSelected = true,
                                            ) {
                                                hostEditorName = temporary.displayName
                                                hostEditorInstruction = temporary.instruction
                                                showHostEditor = true
                                            }
                                        }
                                        if (showHostChoices) {
                                            loadedOptions.profiles
                                                .filter { it.name != hostProfile || hostOverride != null }
                                                .forEach { profile ->
                                                    ProfileChoiceRow(
                                                        profile = profile,
                                                        isSelected = profile.name == hostProfile && hostOverride == null,
                                                    ) {
                                                        hostProfile = profile.name
                                                        hostOverrideName = ""
                                                        hostOverrideInstruction = ""
                                                        selectedProfiles = selectedProfiles - profile.name
                                                        showHostChoices = false
                                                    }
                                                }
                                        }
                                    }
                                    ArrowPreference(
                                        title = "临时新建 / 覆盖主持",
                                        summary = "只用于本会议，保留当前主持的模型与工具配置",
                                        enabled = loadedOptions.profiles.firstOrNull { it.name == hostProfile }?.remoteAgentId == null,
                                        onClick = {
                                            scope.launch {
                                                val profile = withContext(Dispatchers.IO) { SubagentProfileCatalog.get(hostProfile) }
                                                hostEditorName = hostOverride?.displayName ?: "临时主持"
                                                hostEditorInstruction = hostOverride?.instruction ?: profile?.roleInstruction ?: SubagentProfile.MEETING_HOST.roleInstruction
                                                showHostEditor = true
                                            }
                                        },
                                    )
                                }
                            }
                        }
                        item(key = "participants_section") {
                            val participantItems = loadedOptions.profiles.filter {
                                it.name != hostProfile && (showParticipantChoices || it.name in selectedProfiles)
                            }
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                ProfileChoiceHeading(
                                    title = stringResource(R.string.meeting_room_participants),
                                    subtitle = if (selectedProfiles.isEmpty()) "暂不预选 · 主持人可按任务动态招募" else "已预选 ${selectedProfiles.size} 位协作者",
                                    action = if (showParticipantChoices) "完成" else "选择",
                                    onAction = { showParticipantChoices = !showParticipantChoices },
                                )
                                if (participantItems.isNotEmpty()) {
                                    Card(modifier = Modifier.fillMaxWidth()) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            participantItems.forEach { profile ->
                                                ProfileChoiceRow(profile, profile.name in selectedProfiles) {
                                                    selectedProfiles = if (profile.name in selectedProfiles) {
                                                        selectedProfiles - profile.name
                                                    } else {
                                                        selectedProfiles + profile.name
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (hostProfile.isNotBlank()) {
                            val localSelections = (selectedProfiles + hostProfile).filter(String::isNotBlank).distinct()
                                .filter { name ->
                                    loadedOptions.profiles.firstOrNull { it.name == name }?.remoteAgentId == null
                                }
                            if (localSelections.isNotEmpty()) {
                                item(key = "model_section") {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        ProfileChoiceHeading(
                                            title = "模型分配",
                                            subtitle = "创建时固定，点按任一角色即可单独指定模型",
                                        )
                                        Card(modifier = Modifier.fillMaxWidth()) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(10.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                localSelections.forEach { profileName ->
                                                    ModelOverrideRow(
                                                        profileName = profileName,
                                                        selected = bindingPreview[profileName],
                                                        automatic = profileName !in modelOverrides,
                                                        onClick = { modelTarget = profileName },
                                                    )
                                                }
                                            }
                                        }
                                        if (bindingPreview.values.map { it.diversityIdentity }.distinct().size < localSelections.size) {
                                            MeetingInlineStatus("当前候选或明确绑定不足以让所有成员使用不同模型；将显示实际绑定，不会把同一模型重复计作多样模型。")
                                        }
                                    }
                                }
                            }
                        }
                        if (loadedOptions.models.isEmpty()) {
                            item(key = "no_models") { MeetingInlineStatus(stringResource(R.string.meeting_room_no_models)) }
                        }
                    }
                }
                error?.takeIf { loadedOptions != null }?.let { text ->
                    item(key = "error") { MeetingInlineStatus(text) }
                }
            }
        }
    }

    if (showPresets) {
        WindowDialog(show = true, title = "选择会议用途", onDismissRequest = { showPresets = false }) {
            NexoSettingsTheme {
                LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 500.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "isolated") {
                        ModelOptionRow(
                            title = "独立分工（兼容原会议）",
                            subtitle = "主持分工 → 成员独立执行 → 主持汇总",
                            selected = workflowId == null,
                            onClick = {
                                workflowId = null
                                presetNote = "独立分工 · 成员互不共享输出"
                                showPresets = false
                            },
                        )
                    }
                    items(MeetingWorkflowCatalog.CURATED_TEMPLATES, key = { it.id }) { workflow ->
                        ModelOptionRow(
                            title = "${workflow.id} · ${workflow.title}",
                            subtitle = workflow.description,
                            selected = workflowId == workflow.id,
                            onClick = {
                                workflowId = workflow.id
                                val available = loadedOptions?.profiles.orEmpty().map { it.name }
                                if (hostProfile !in available) hostProfile = loadedOptions?.defaultHostProfile.orEmpty()
                                val selected = selectedProfiles.filter { it in available && it != hostProfile }.toMutableSet()
                                selectedProfiles = selected
                                if (title.isBlank()) {
                                    title = workflow.title.substringBefore(" /")
                                    systemTitle = title
                                }
                                presetNote = workflow.description
                                error = null
                                showPresets = false
                            },
                        )
                    }
                }
            }
        }
    }

    if (showRoomTemplates) {
        WindowDialog(show = true, title = "选择会议室", onDismissRequest = { if (!templateLoading) showRoomTemplates = false }) {
            NexoSettingsTheme {
                LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(roomTemplates, key = { it.id }) { room ->
                        ModelOptionRow(
                            title = room.title,
                            subtitle = roomSummary(room),
                            selected = false,
                            onClick = {
                                if (templateLoading) return@ModelOptionRow
                                scope.launch {
                                    templateLoading = true
                                    try {
                                        val (snapshot, copiedHostOverride) = withContext(Dispatchers.IO) {
                                            MeetingRepository.snapshot(context, room.id).first() to MeetingRepository.hostOverride(context, room.id)
                                        }
                                        requireNotNull(snapshot) { "会议室不存在" }
                                        val availableProfiles = loadedOptions?.profiles.orEmpty().associateBy { it.name }
                                        val members = snapshot.participants.filter { it.enabled }
                                        fun compatible(member: io.github.mangi.nexo.fork.meeting.MeetingParticipantEntity): Boolean {
                                            val option = availableProfiles[member.profileName] ?: return false
                                            return member.matchesProfile(option.remoteAgentId)
                                        }
                                        val missing = members.filterNot(::compatible)
                                        val host = members.firstOrNull { it.isHost }
                                        require(host != null && compatible(host)) { "原主持人已不可用，请选择其他会议室" }
                                        hostProfile = host.profileName
                                        hostOverrideName = copiedHostOverride?.displayName.orEmpty()
                                        hostOverrideInstruction = copiedHostOverride?.instruction.orEmpty()
                                        selectedProfiles = members.filter { compatible(it) && !it.isHost }.map { it.profileName }.toSet()
                                        workflowId = if (blindComparison) null else snapshot.room.workflowSnapshotJson?.let { MeetingWorkflowTemplate.decode(it).id }
                                        presetNote = "从 ${room.title} 复制"
                                        selectModels(members.mapNotNull { member ->
                                            loadedOptions?.models?.firstOrNull {
                                                it.providerId == member.providerId && it.modelId == member.modelId
                                            }?.let { member.profileName to it }
                                        }.toMap())
                                        val unavailableModels = members.count { member ->
                                            member.requiresLocalModel() && member.profileName !in modelOverrides
                                        }
                                        error = if (missing.isNotEmpty() || unavailableModels > 0) {
                                            "部分参与者或模型已不可用，请检查当前选择。"
                                        } else null
                                        showRoomTemplates = false
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        error = failure.message ?: createFailedMessage
                                        showRoomTemplates = false
                                    } finally {
                                        templateLoading = false
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (showHostEditor) {
        WindowDialog(show = true, title = "本会议临时主持", onDismissRequest = { showHostEditor = false }) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TextField(value = hostEditorName, onValueChange = { hostEditorName = it.take(80) },
                    label = "主持名称", singleLine = true, modifier = Modifier.fillMaxWidth())
                TextField(value = hostEditorInstruction, onValueChange = { hostEditorInstruction = it.take(16_000) },
                    label = "职责、规则与交付要求", modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 320.dp))
                Text(text = "保存后选为本会议主持。会议阶段与工具权限仍受原有规则限制。",
                    style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                MiuixDialogActions(confirmText = "创建并选中", confirmEnabled = MeetingHostOverride(hostEditorName, hostEditorInstruction).validate(),
                    onCancel = { showHostEditor = false }, onConfirm = {
                        hostOverrideName = hostEditorName.trim()
                        hostOverrideInstruction = hostEditorInstruction.trim()
                        selectedProfiles = selectedProfiles - hostProfile
                        showHostEditor = false
                    })
            }
        }
    }

    val target = modelTarget
    if (target != null) {
        val health by ProviderConnectionHealthStore.modelRecords.collectAsStateWithLifecycle()
        LaunchedEffect(context) { withContext(Dispatchers.IO) { ProviderConnectionHealthStore.observe(context) } }
        val usableModels = loadedOptions?.models.orEmpty()
        val modelByKey = remember(usableModels) { usableModels.associateBy { it.providerId to it.modelId } }
        val pickerGroups = remember(usableModels, health) {
            UnifiedModelPickerCatalog.fromMeetingOptions(usableModels, health)
        }
        NexoWindowBottomSheet(
            show = true,
            title = stringResource(R.string.meeting_room_choose_model, target),
            onDismissRequest = { modelTarget = null },
        ) {
            NexoSettingsTheme {
                UnifiedCollapsedModelPickerContent(
                    groups = pickerGroups,
                    selectedProviderId = modelOverrides[target]?.providerId,
                    selectedModelId = modelOverrides[target]?.modelId,
                    specialOption = UnifiedModelSpecialOption(
                        title = "自动分配并固定模型",
                        subtitle = "优先专属绑定，按能力、上下文与成员间模型差异选择",
                        selected = modelOverrides[target] == null,
                        onClick = { selectModels(modelOverrides - target); modelTarget = null },
                    ),
                    horizontalPadding = 0.dp,
                    modifier = Modifier.heightIn(max = 520.dp),
                    onSelect = { item ->
                        modelByKey[item.providerId to item.id]?.let { selectModels(modelOverrides + (target to it)) }
                        modelTarget = null
                    },
                )
            }
        }
    }
}

@Composable
private fun ProfileChoiceHeading(
    title: String,
    subtitle: String? = null,
    action: String? = null,
    onAction: () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.headline2,
                fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.onSurface,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        if (action != null) {
            Spacer(Modifier.width(8.dp))
            NexoCompactAction(action, onClick = onAction)
        }
    }
}

@Composable
private fun ProfileChoiceRow(profile: MeetingProfileOption, isSelected: Boolean, onToggle: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.98f, label = "profile-choice-${profile.name}")
            .nexoControlSurface(
                cornerRadius = 15.dp,
                accent = MiuixTheme.colorScheme.primary,
                elevated = false,
                selected = isSelected,
                pressed = pressed,
                shadowElevation = 0.dp,
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AgentIdentityAvatar(
            displayName = profile.displayName,
            seed = profile.name,
            size = 30.dp,
            icon = null,
            singleInitial = true,
            palette = AgentIdentityPalette.MeetingVivid,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = profile.displayName,
                style = MiuixTheme.textStyles.body2,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface,
            )
            if (profile.summary.isNotBlank()) {
                Text(
                    text = profile.summary,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Checkbox(
            state = ToggleableState(isSelected),
            onClick = onToggle,
        )
    }
}

@Composable
private fun ModelOverrideRow(
    profileName: String,
    selected: MeetingModelOption?,
    automatic: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.98f, label = "model-override-$profileName")
            .nexoControlSurface(
                cornerRadius = 15.dp,
                elevated = false,
                selected = false,
                pressed = pressed,
                shadowElevation = 0.dp,
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = profileName,
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface,
            )
            NexoSingleLineText(
                text = selected?.let { (if (automatic) "自动 · " else "指定 · ") + it.label } ?: "暂未分配可用模型",
                style = MiuixTheme.textStyles.footnote2,
                color = if (automatic) MiuixTheme.colorScheme.onSurfaceVariantSummary else MiuixTheme.colorScheme.primary,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(R.string.meeting_room_change_model),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
            NexoSculptedIcon(
                icon = NexoIcons.ChevronRight,
                contentDescription = null,
                size = 17.dp,
                tint = MiuixTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun ModelOptionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .nexoPressScale(interaction, enabled = enabled, pressedScale = 0.98f, label = "model-opt-$title")
            .nexoControlSurface(
                cornerRadius = 15.dp,
                accent = MiuixTheme.colorScheme.primary,
                elevated = false,
                selected = selected,
                pressed = pressed,
                shadowElevation = 0.dp,
            )
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body2,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (enabled) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Text(
                text = subtitle,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        if (selected) {
            NexoSculptedIcon(
                icon = NexoIcons.Check,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.primary,
                size = 18.dp,
            )
        }
    }
}

@Composable
private fun MeetingInlineStatus(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier
            .fillMaxWidth()
            .nexoGlassSurface(cornerRadius = 15.dp)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    )
}

@Composable
private fun roomSummary(room: MeetingRoomSummaryRow): String =
    stringResource(
        R.string.meeting_room_row_summary,
        room.hostProfile,
        room.participantCount,
        meetingStatusLabel(room.status),
    )

@Composable
internal fun meetingStatusLabel(status: String): String = stringResource(
    when (status) {
        MeetingRoomStatus.RUNNING -> R.string.meeting_room_status_running
        MeetingRoomStatus.WAITING_FOR_USER -> R.string.meeting_room_status_waiting
        MeetingRoomStatus.FAILED -> R.string.meeting_room_status_failed
        else -> R.string.meeting_room_status_idle
    },
)
