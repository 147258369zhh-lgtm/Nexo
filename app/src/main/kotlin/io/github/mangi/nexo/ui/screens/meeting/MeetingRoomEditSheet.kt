package io.github.mangi.nexo.ui.screens.meeting

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.repository.ProviderConnectionHealthStore
import io.github.mangi.nexo.fork.meeting.MeetingModelOption
import io.github.mangi.nexo.fork.meeting.MeetingParticipantDraft
import io.github.mangi.nexo.fork.meeting.MeetingProfileOption
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.meeting.MeetingRoomCreationBridge
import io.github.mangi.nexo.fork.meeting.MeetingRoomCreationOptions
import io.github.mangi.nexo.fork.meeting.MeetingRoomEditSpec
import io.github.mangi.nexo.fork.meeting.MeetingRoomUiState
import io.github.mangi.nexo.fork.meeting.MeetingWorkflowCatalog
import io.github.mangi.nexo.fork.meeting.MeetingWorkflowTemplate
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoSettingsTheme
import io.github.mangi.nexo.ui.components.NexoWindowBottomSheet
import io.github.mangi.nexo.ui.components.UnifiedCollapsedModelPickerContent
import io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
import io.github.mangi.nexo.ui.components.UnifiedModelSpecialOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

@Composable
internal fun MeetingRoomEditSheet(
    state: MeetingRoomUiState,
    onRequestNewWorkflowRound: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val roomId = state.room.id
    val initialTemplateId = remember(state.room.workflowSnapshotJson) {
        state.room.workflowSnapshotJson
            ?.takeIf(String::isNotBlank)
            ?.let { raw -> runCatching { MeetingWorkflowTemplate.decode(raw).id }.getOrNull() }
    }
    val initialHost = remember(state.participants, state.room.hostProfile) {
        state.participants.firstOrNull { it.isHost && it.enabled }?.profileName
            ?: state.participants.firstOrNull { it.isHost }?.profileName
            ?: state.room.hostProfile
    }
    val initialMembers = remember(state.participants, initialHost) {
        state.participants
            .filter { it.enabled && it.profileName != initialHost }
            .mapTo(linkedSetOf()) { it.profileName }
    }
    val existingByProfile = remember(state.participants) {
        state.participants.associateBy { it.profileName }
    }

    var title by rememberSaveable(roomId) { mutableStateOf(state.room.title) }
    var workflowId by rememberSaveable(roomId) { mutableStateOf(initialTemplateId) }
    var hostProfile by rememberSaveable(roomId) { mutableStateOf(initialHost) }
    var selectedProfiles by rememberSaveable(
        roomId,
        stateSaver = listSaver(save = { it.toList() }, restore = { it.toSet() }),
    ) { mutableStateOf<Set<String>>(initialMembers) }
    var options by remember { mutableStateOf<MeetingRoomCreationOptions?>(null) }
    var modelOverrides by remember { mutableStateOf<Map<String, MeetingModelOption>>(emptyMap()) }
    var modelsInitialized by remember(roomId) { mutableStateOf(false) }
    var modelTarget by remember { mutableStateOf<String?>(null) }
    var showPresets by remember { mutableStateOf(false) }
    var showHostChoices by remember { mutableStateOf(false) }
    var showParticipantChoices by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(context, roomId) {
        try {
            MeetingRoomCreationBridge.optionsFlow(context).collect { loaded ->
                options = loaded
                if (loaded.catalogLoadFailed || loaded.catalogLoading) return@collect
                if (!modelsInitialized) {
                    modelOverrides = state.participants.mapNotNull { member ->
                        if (member.providerId.isNullOrBlank() || member.modelId.isNullOrBlank()) null
                        else loaded.models.firstOrNull {
                            it.providerId == member.providerId && it.modelId == member.modelId
                        }?.let { member.profileName to it }
                    }.toMap()
                    modelsInitialized = true
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            error = failure.message ?: "加载会议室选项失败"
        }
    }

    val loadedOptions = options
    val allProfiles = remember(loadedOptions, state.participants) {
        val catalog = loadedOptions?.profiles.orEmpty()
        val catalogNames = catalog.mapTo(hashSetOf()) { it.name }
        val dynamic = state.participants
            .filter { it.profileName !in catalogNames }
            .map { existing ->
                MeetingProfileOption(
                    name = existing.profileName,
                    summary = existing.profileSummary.ifBlank { "临时协作者" },
                    builtIn = false,
                    remoteAgentId = existing.providerId?.takeIf { it.startsWith("a2a:") }?.removePrefix("a2a:"),
                    displayName = existing.displayName,
                )
            }
        catalog + dynamic
    }
    val profilesByName = remember(allProfiles) { allProfiles.associateBy { it.name } }
    val selectedWorkflow = workflowId?.let(MeetingWorkflowCatalog::find)
    val canSave = modelsInitialized && loadedOptions?.catalogLoading == false && !loadedOptions.catalogLoadFailed &&
        !saving && !state.isRunning && title.isNotBlank() && hostProfile.isNotBlank()

    fun saveChanges() {
        if (!canSave) return
        scope.launch {
            saving = true
            error = null
            runCatching {
                val activeNames = (listOf(hostProfile) + selectedProfiles.filter { it != hostProfile }).distinct()
                val drafts = activeNames.map { name ->
                    val option = profilesByName[name]
                    val existing = existingByProfile[name]
                    val model = modelOverrides[name]
                    val isRemote = option?.remoteAgentId != null || existing?.providerId?.startsWith("a2a:") == true
                    MeetingParticipantDraft(
                        profileName = name,
                        displayName = existing?.displayName?.takeIf(String::isNotBlank)
                            ?: option?.displayName
                            ?: name,
                        profileSummary = existing?.profileSummary?.takeIf(String::isNotBlank)
                            ?: option?.summary.orEmpty(),
                        providerId = when {
                            isRemote -> option?.remoteAgentId?.let { "a2a:$it" } ?: existing?.providerId
                            model != null -> model.providerId
                            else -> null
                        },
                        modelId = if (isRemote) null else model?.modelId,
                        isHost = name == hostProfile,
                    )
                }
                withContext(Dispatchers.IO) {
                    MeetingRepository.updateRoomConfiguration(
                        context = context,
                        roomId = roomId,
                        spec = MeetingRoomEditSpec(
                            title = title,
                            hostProfile = hostProfile,
                            participants = drafts,
                            templateId = workflowId,
                        ),
                    )
                }
            }.onSuccess {
                NexoNotice.show(context, "会议室配置已更新", NexoNotice.SHORT)
                onDismiss()
            }.onFailure { failure ->
                error = failure.message ?: "保存失败"
                saving = false
            }
        }
    }

    NexoWindowBottomSheet(
        show = true,
        title = "编辑会议室",
        onDismissRequest = { if (!saving) onDismiss() },
        allowDismiss = !saving,
        startAction = {
            NexoCompactAction(
                text = stringResource(R.string.action_cancel),
                enabled = !saving,
                onClick = { if (!saving) onDismiss() },
            )
        },
        endAction = {
            NexoCompactAction(
                text = if (saving) "保存中" else "保存",
                enabled = canSave,
                selected = true,
                onClick = ::saveChanges,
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
                if (state.isRunning) {
                    item(key = "running_guard") {
                        EditorInlineNotice("会议室正在运行中，请先停止本轮后再保存配置更改。")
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
                                text = "名称与协作模式",
                                style = MiuixTheme.textStyles.footnote1,
                                fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            TextField(
                                value = title,
                                onValueChange = { title = it.take(120) },
                                label = stringResource(R.string.meeting_room_name),
                                singleLine = true,
                                enabled = !saving && !state.isRunning,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        ArrowPreference(
                            title = selectedWorkflow?.let { "${it.id} · ${it.title}" } ?: "独立分工（自由讨论）",
                            summary = selectedWorkflow?.description ?: "主持按需分工或 @ 成员直达执行",
                            enabled = !saving && !state.isRunning,
                            onClick = { showPresets = true },
                        )
                        if (selectedWorkflow != null && !state.isRunning) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "已完成后默认上下文追问；可手动开启新一轮",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(8.dp))
                                NexoCompactAction(
                                    text = "开启新一轮工作流",
                                    icon = NexoIcons.PlayArrow,
                                    onClick = {
                                        onRequestNewWorkflowRound()
                                        onDismiss()
                                    },
                                )
                            }
                        }
                    }
                }
                item(key = "host_section") {
                    val hostCandidates = allProfiles.filter { it.remoteAgentId == null }
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        EditorSectionHeading(
                            title = stringResource(R.string.meeting_room_host),
                            subtitle = "切换主持人时，原主持人将自动转为普通参与者",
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
                                profilesByName[hostProfile]?.let { currentHost ->
                                    EditorProfileRow(currentHost, isSelected = true) {
                                        showHostChoices = !showHostChoices
                                    }
                                }
                                if (showHostChoices) {
                                    hostCandidates
                                        .filter { it.name != hostProfile }
                                        .forEach { candidate ->
                                            EditorProfileRow(candidate, isSelected = false) {
                                                val previousHost = hostProfile
                                                hostProfile = candidate.name
                                                selectedProfiles = (selectedProfiles - candidate.name) + previousHost
                                                showHostChoices = false
                                            }
                                        }
                                }
                            }
                        }
                    }
                }
                item(key = "participants_section") {
                    val memberChoices = allProfiles.filter {
                        it.name != hostProfile && (showParticipantChoices || it.name in selectedProfiles)
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        EditorSectionHeading(
                            title = stringResource(R.string.meeting_room_participants),
                            subtitle = if (selectedProfiles.isEmpty()) "暂未选择协作者" else "已启用 ${selectedProfiles.size} 位协作者",
                            action = if (showParticipantChoices) "完成" else "调整成员",
                            onAction = { showParticipantChoices = !showParticipantChoices },
                        )
                        if (memberChoices.isNotEmpty()) {
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    memberChoices.forEach { profile ->
                                        val checked = profile.name in selectedProfiles
                                        EditorProfileRow(profile, isSelected = checked) {
                                            selectedProfiles = if (checked) {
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
                val localActive = (listOf(hostProfile) + selectedProfiles.filter { it != hostProfile })
                    .filter(String::isNotBlank)
                    .distinct()
                    .filter { name -> profilesByName[name]?.remoteAgentId == null }
                if (localActive.isNotEmpty()) {
                    item(key = "models_section") {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            EditorSectionHeading(
                                title = "成员模型配置",
                                subtitle = "点按任意成员即可切换专属模型或恢复自动分配",
                            )
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    localActive.forEach { profileName ->
                                        val display = profilesByName[profileName]?.displayName ?: profileName
                                        val roleLabel = if (profileName == hostProfile) "$display（主持）" else display
                                        EditorModelRow(
                                            label = roleLabel,
                                            selected = modelOverrides[profileName],
                                            onClick = { modelTarget = profileName },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (loadedOptions?.catalogLoadFailed == true) {
                    item(key = "options_error") { EditorInlineNotice(stringResource(R.string.meeting_room_options_failed)) }
                }
                error?.let { msg ->
                    item(key = "error") { EditorInlineNotice(msg) }
                }
            }
        }
    }

    if (showPresets) {
        WindowDialog(show = true, title = "切换会议用途", onDismissRequest = { showPresets = false }) {
            NexoSettingsTheme {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 500.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "freeform") {
                        EditorPresetRow(
                            title = "独立分工（自由讨论）",
                            subtitle = "主持按需分工 → 成员独立执行 → 主持汇总",
                            selected = workflowId == null,
                            onClick = {
                                workflowId = null
                                showPresets = false
                            },
                        )
                    }
                    items(MeetingWorkflowCatalog.CURATED_TEMPLATES, key = { it.id }) { workflow ->
                        EditorPresetRow(
                            title = "${workflow.id} · ${workflow.title}",
                            subtitle = workflow.description,
                            selected = workflowId == workflow.id,
                            onClick = {
                                workflowId = workflow.id
                                showPresets = false
                            },
                        )
                    }
                }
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
            title = stringResource(R.string.meeting_room_choose_model, profilesByName[target]?.displayName ?: target),
            onDismissRequest = { modelTarget = null },
        ) {
            NexoSettingsTheme {
                UnifiedCollapsedModelPickerContent(
                    groups = pickerGroups,
                    selectedProviderId = modelOverrides[target]?.providerId,
                    selectedModelId = modelOverrides[target]?.modelId,
                    specialOption = UnifiedModelSpecialOption(
                        title = "自动选择模型",
                        subtitle = "按 Profile 专属绑定 → 全局 Subagent → 主模型自动路由",
                        selected = modelOverrides[target] == null,
                        onClick = {
                            modelOverrides = modelOverrides - target
                            modelTarget = null
                        },
                    ),
                    horizontalPadding = 0.dp,
                    modifier = Modifier.heightIn(max = 520.dp),
                    onSelect = { item ->
                        modelByKey[item.providerId to item.id]?.let { chosen ->
                            modelOverrides = modelOverrides + (target to chosen)
                        }
                        modelTarget = null
                    },
                )
            }
        }
    }
}
