package io.github.mangi.nexo.ui.screens.characters

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.roleplay.CharacterWorldbook
import io.github.mangi.nexo.ui.app.CharacterLibraryStore
import io.github.mangi.nexo.ui.components.CharacterAvatar
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoSculptedIcon
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CharacterEditorScreen(
    id: String?,
    store: CharacterLibraryStore,
    onBack: () -> Unit,
    onSaved: (String) -> Unit,
) {
    var selectedTab by rememberSaveable(id) { mutableIntStateOf(0) }
    val profileListState = rememberLazyListState()
    val greetingListState = rememberLazyListState()
    val worldbookListState = rememberLazyListState()
    val metadataListState = rememberLazyListState()
    var worldbookExpanded by rememberSaveable { mutableStateOf(false) }
    var worldbookEntry by rememberSaveable { mutableStateOf<Int?>(null) }
    val card = store.draft
    val estimatedTokens = remember(card) { card?.let(CharacterWorldbook::estimateCardTokens) ?: 0 }

    var tagsText by rememberSaveable(id) { mutableStateOf(card?.tags?.filter(String::isNotBlank)?.joinToString("\n").orEmpty()) }
    var tagsInitialized by rememberSaveable(id) { mutableStateOf(card != null) }
    LaunchedEffect(card != null) {
        if (card != null && !tagsInitialized) {
            tagsText = card.tags.map(String::trim).filter(String::isNotBlank).joinToString("\n")
            tagsInitialized = true
        }
    }

    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) store.stageEditorAvatar(uri)
    }
    val lorebookImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) store.importWorldbookIntoDraft(uri)
    }

    MiuixScaffoldPage(
        title = if (id == null) "创建角色" else "编辑角色",
        onBack = onBack,
        modifier = Modifier.imePadding(),
        listState = when (selectedTab) {
            0 -> profileListState
            1 -> greetingListState
            2 -> worldbookListState
            else -> metadataListState
        },
        aboveContent = {
            NexoSettingsTabs(
                tabs = listOf(
                    "人物",
                    "开场",
                    "世界书",
                    stringResource(R.string.settings_tab_metadata),
                ),
                selectedTab = selectedTab,
                onTabSelected = { selectedTab = it },
            )
        },
        actions = {
            IconButton(
                onClick = { store.saveEditor(onSaved) },
                enabled = !store.busy && store.draftName.isNotBlank(),
            ) {
                Icon(NexoIcons.Check, contentDescription = "保存角色")
            }
        },
    ) {
        if (card == null) {
            item { CharacterPageMessage(if (store.busy) "正在读取…" else "无法读取角色，请返回重试") }
            return@MiuixScaffoldPage
        }
        if (selectedTab == 0) {
            item(key = "editor-header") {
                EditorHeaderCard(
                    name = store.draftName.ifBlank { card.name },
                    nickname = card.rawNickname,
                    avatarPath = store.selected?.takeIf { it.id == id }?.avatarPath,
                    stagedAvatarBytes = store.draftAvatarBytes,
                    estimatedTokens = estimatedTokens,
                    enabled = !store.busy,
                    onPickAvatar = { avatarPicker.launch("image/*") },
                )
            }
            item(key = "name") {
                CharacterTextField("名称", store.draftName, store::updateName, !store.busy, singleLine = true)
            }
            item(key = "nickname") {
                CharacterTextField(
                    label = "昵称 / {{char}} 别名（留空同名称）",
                    value = card.rawNickname,
                    onChange = { value -> store.updateDraft { it.withEdits(nickname = value) } },
                    enabled = !store.busy,
                    singleLine = true,
                )
            }
            item(key = "description-title") { SmallTitle("角色设定") }
            item(key = "description") {
                CharacterTextField(
                    "外貌、性格与经历",
                    card.description,
                    { value -> store.updateDraft { it.withEdits(description = value) } },
                    !store.busy,
                    minLines = 5,
                )
            }
            item(key = "personality") {
                CharacterTextField(
                    "性格与说话风格",
                    card.personality,
                    { value -> store.updateDraft { it.withEdits(personality = value) } },
                    !store.busy,
                )
            }
            item(key = "scenario") {
                CharacterTextField(
                    "故事背景",
                    card.scenario,
                    { value -> store.updateDraft { it.withEdits(scenario = value) } },
                    !store.busy,
                )
            }
            item(key = "examples") {
                CharacterTextField(
                    "示例对话",
                    card.exampleMessages,
                    { value -> store.updateDraft { it.withEdits(exampleMessages = value) } },
                    !store.busy,
                    minLines = 4,
                )
            }
            item(key = "prompts-title") { SmallTitle("提示词与深度备注") }
            item(key = "system") {
                CharacterTextField(
                    "系统提示词",
                    card.systemPrompt,
                    { value -> store.updateDraft { it.withEdits(systemPrompt = value) } },
                    !store.busy,
                )
            }
            item(key = "post-history") {
                CharacterTextField(
                    "对话后置指令",
                    card.postHistoryInstructions,
                    { value -> store.updateDraft { it.withEdits(postHistoryInstructions = value) } },
                    !store.busy,
                )
            }
            item(key = "depth-prompt") {
                val currentDepth = card.depthPrompt
                val depthValue = currentDepth?.depth ?: 4
                val roleValue = currentDepth?.role ?: "system"
                val promptValue = currentDepth?.prompt.orEmpty()
                Column(modifier = Modifier.fillMaxWidth()) {
                    CharacterTextField(
                        label = "深度提示词（depth_prompt，留空不启用）",
                        value = promptValue,
                        onChange = { value ->
                            store.updateDraft { it.withDepthPrompt(value, depthValue, roleValue) }
                        },
                        enabled = !store.busy,
                        minLines = 3,
                    )
                    if (promptValue.isNotBlank()) {
                        DepthPromptControls(
                            depth = depthValue,
                            role = roleValue,
                            enabled = !store.busy,
                            onDepthChange = { next ->
                                store.updateDraft { it.withDepthPrompt(promptValue, next, roleValue) }
                            },
                            onRoleChange = { next ->
                                store.updateDraft { it.withDepthPrompt(promptValue, depthValue, next) }
                            },
                        )
                    }
                }
            }
        }
        if (selectedTab == 1) {
            item(key = "greeting-title") { SmallTitle("开场白") }
            item(key = "greeting") {
                CharacterTextField(
                    "默认开场白",
                    card.firstMessage,
                    { value -> store.updateDraft { it.withEdits(firstMessage = value) } },
                    !store.busy,
                )
            }
            itemsIndexed(card.alternateGreetings, key = { index, _ -> "alternate-$index" }) { index, value ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextField(
                        value = value,
                        onValueChange = { updated ->
                            store.updateDraft {
                                it.withEdits(alternateGreetings = it.alternateGreetings.toMutableList().apply { this[index] = updated })
                            }
                        },
                        label = "开场白 ${index + 2}",
                        useLabelAsPlaceholder = true,
                        enabled = !store.busy,
                        minLines = 2,
                        modifier = Modifier.weight(1f).padding(vertical = 6.dp),
                    )
                    IconButton(
                        onClick = {
                            store.updateDraft {
                                it.withEdits(alternateGreetings = it.alternateGreetings.filterIndexed { i, _ -> i != index })
                            }
                        },
                        enabled = !store.busy,
                        minWidth = 36.dp,
                        minHeight = 36.dp,
                    ) {
                        Icon(
                            imageVector = NexoIcons.Close,
                            contentDescription = "移除此开场白",
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
            item(key = "add-greeting") {
                TextButton(
                    text = "添加备用开场白",
                    onClick = { store.updateDraft { it.withEdits(alternateGreetings = it.alternateGreetings + "") } },
                    enabled = !store.busy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
        }
        if (selectedTab == 2) {
            characterWorldbookEditor(
                store = store,
                expanded = worldbookExpanded,
                expandedEntry = worldbookEntry,
                onToggleExpanded = { worldbookExpanded = !worldbookExpanded },
                onExpandEntry = { worldbookEntry = it },
                onImportLorebook = {
                    lorebookImporter.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*"))
                },
            )
            item(key = "compatibility") {
                CharacterPageMessage("角色卡中的第三方脚本与扩展界面不会执行，相关数据会保留在导出的角色卡中。")
            }
        }
        if (selectedTab == 3) {
            item(key = "credits-title") { SmallTitle("作者信息") }
            item(key = "creator-notes") {
                CharacterTextField(
                    "作者备注",
                    card.creatorNotes,
                    { value -> store.updateDraft { it.withEdits(creatorNotes = value) } },
                    !store.busy,
                )
            }
            item(key = "tags") {
                CharacterTextField(
                    label = "标签（每行一个，自动忽略空行）",
                    value = tagsText,
                    onChange = { value ->
                        tagsText = value
                        val clean = value.lines().map(String::trim).filter(String::isNotBlank)
                        store.updateDraft { it.withEdits(tags = clean) }
                    },
                    enabled = !store.busy,
                )
            }
            item(key = "creator") {
                CharacterTextField(
                    "作者",
                    card.creator,
                    { value -> store.updateDraft { it.withEdits(creator = value) } },
                    !store.busy,
                    singleLine = true,
                )
            }
            item(key = "version") {
                CharacterTextField(
                    "角色版本",
                    card.version,
                    { value -> store.updateDraft { it.withEdits(version = value) } },
                    !store.busy,
                    singleLine = true,
                )
            }
        }
        item(key = "save") {
            TextButton(
                text = if (store.busy) "正在处理…" else "保存角色",
                onClick = { store.saveEditor(onSaved) },
                enabled = !store.busy && store.draftName.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

@Composable
private fun EditorHeaderCard(
    name: String,
    nickname: String,
    avatarPath: String?,
    stagedAvatarBytes: ByteArray?,
    estimatedTokens: Int,
    enabled: Boolean,
    onPickAvatar: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val shape = smoothShape(LocalNexoThemeTokens.current.radius.md)
    val stagedBitmap by produceState<ImageBitmap?>(initialValue = null, stagedAvatarBytes) {
        value = stagedAvatarBytes?.let { bytes ->
            withContext(Dispatchers.IO) { decodePreviewBitmap(bytes) }
        }
    }
    Card(
        modifier = Modifier
            .padding(horizontal = 16.dp)
            .padding(top = 6.dp, bottom = 10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onPickAvatar)
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                CharacterAvatar(
                    name = name.ifBlank { "角" },
                    avatarPath = if (stagedBitmap != null) null else avatarPath,
                    size = 76.dp,
                    shape = RectangleShape,
                    image = stagedBitmap,
                    modifier = Modifier
                        .width(56.dp)
                        .height(76.dp)
                        .clip(shape),
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = name.ifBlank { "未命名角色" },
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (nickname.isNotBlank()) {
                    Text(
                        text = "{{char}} 别名：$nickname",
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "约 $estimatedTokens tokens",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.primary,
                        modifier = Modifier
                            .nexoControlSurface(
                                cornerRadius = 8.dp,
                                accent = colors.primary,
                                elevated = false,
                                selected = true,
                                shadowElevation = 0.dp,
                            )
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                    Text(
                        text = if (stagedAvatarBytes != null) "已选新头像" else "点击更换头像",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }
            NexoGlassIconButton(
                onClick = onPickAvatar,
                enabled = enabled,
                size = 38.dp,
            ) {
                NexoSculptedIcon(
                    icon = NexoIcons.PhotoCamera,
                    contentDescription = "更换头像",
                    size = 18.dp,
                    tint = colors.onSurface,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DepthPromptControls(
    depth: Int,
    role: String,
    enabled: Boolean,
    onDepthChange: (Int) -> Unit,
    onRoleChange: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Card(
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "插入深度：$depth",
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                    )
                    Text(
                        text = "0 为最新消息末尾，数字越大越靠前插入",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = { onDepthChange((depth - 1).coerceAtLeast(0)) },
                        enabled = enabled && depth > 0,
                        minWidth = 34.dp,
                        minHeight = 34.dp,
                    ) {
                        Icon(NexoIcons.Remove, contentDescription = "减少深度", modifier = Modifier.size(18.dp))
                    }
                    IconButton(
                        onClick = { onDepthChange((depth + 1).coerceAtMost(32)) },
                        enabled = enabled && depth < 32,
                        minWidth = 34.dp,
                        minHeight = 34.dp,
                    ) {
                        Icon(NexoIcons.Add, contentDescription = "增加深度", modifier = Modifier.size(18.dp))
                    }
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf("system" to "系统视角", "user" to "用户视角", "assistant" to "角色视角").forEach { (key, label) ->
                    NexoChoiceChip(
                        text = label,
                        selected = role == key,
                        enabled = enabled,
                        onClick = { onRoleChange(key) },
                    )
                }
            }
        }
    }
}

private fun decodePreviewBitmap(bytes: ByteArray): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 256) sample *= 2
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        ?.asImageBitmap()
}.getOrNull()

@Composable
internal fun CharacterTextField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    enabled: Boolean,
    singleLine: Boolean = false,
    minLines: Int = 2,
) {
    TextField(
        value = value,
        onValueChange = onChange,
        label = label,
        useLabelAsPlaceholder = !singleLine,
        enabled = enabled,
        singleLine = singleLine,
        minLines = if (singleLine) 1 else minLines,
        maxLines = if (singleLine) 1 else Int.MAX_VALUE,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    )
}

@Composable
internal fun CharacterFieldGroupLabel(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(horizontal = 28.dp, vertical = 6.dp),
    )
}
