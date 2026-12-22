package io.github.mangi.nexo.ui.screens.characters

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.roleplay.CharacterProfile
import io.github.mangi.nexo.ui.app.CharacterLibraryStore
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoInputField as InputField
import io.github.mangi.nexo.ui.components.NexoSculptedIcon
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoPageLoadingIndicator
import top.yukonga.miuix.kmp.basic.SearchBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val CharacterCardPadding = 16.dp
private val CharacterGridSpacing = 10.dp

@Composable
internal fun CharacterLibraryScreen(
    store: CharacterLibraryStore,
    onNavigate: (AppRoute) -> Unit,
    onOpenInstructions: () -> Unit = {},
    onBack: () -> Unit,
) {
    var showSortDialog by rememberSaveable { mutableStateOf(false) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) store.importCard(uri) { onNavigate(AppRoute.CharacterDetail(it)) }
    }
    val importCard = {
        importer.launch(arrayOf("*/*"))
    }
    val createCharacter = {
        store.discardEditor()
        onNavigate(AppRoute.CharacterEditor())
    }
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    MiuixScaffoldPage(
        title = "角色库",
        onBack = onBack,
        actions = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(end = 6.dp),
            ) {
                NexoGlassIconButton(
                    onClick = onOpenInstructions,
                    enabled = !store.busy,
                    size = 38.dp,
                ) {
                    NexoSculptedIcon(
                        icon = NexoIcons.Tune,
                        contentDescription = "指令注入",
                        tint = MiuixTheme.colorScheme.onSurface,
                        size = 19.dp,
                    )
                }
                NexoGlassIconButton(
                    onClick = importCard,
                    enabled = !store.busy,
                    size = 38.dp,
                ) {
                    NexoSculptedIcon(
                        icon = NexoIcons.FileUpload,
                        contentDescription = "导入角色卡",
                        tint = MiuixTheme.colorScheme.onSurface,
                        size = 19.dp,
                    )
                }
                NexoGlassIconButton(
                    onClick = createCharacter,
                    enabled = !store.busy,
                    size = 38.dp,
                ) {
                    NexoSculptedIcon(
                        icon = NexoIcons.Add,
                        contentDescription = "创建角色",
                        tint = MiuixTheme.colorScheme.onSurface,
                        size = 20.dp,
                    )
                }
            }
        },
    ) {
        item(key = "search") {
            SearchBar(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal)
                    .padding(top = 4.dp, bottom = 10.dp),
                // 去掉组件自带的横向内边距，让搜索框与下方卡片左右对齐。
                insideMargin = DpSize(0.dp, 0.dp),
                expanded = false,
                onExpandedChange = {},
                inputField = {
                    InputField(
                        query = store.query,
                        onQueryChange = { store.query = it },
                        onSearch = { store.query = it },
                        expanded = false,
                        onExpandedChange = {},
                        label = "搜索名称、昵称或标签",
                    )
                },
                content = {},
            )
        }
        if (store.characters.isNotEmpty()) {
            item(key = "filter-sort-strip") {
                val tags = store.availableTags
                val isAllSelected = !store.favoritesOnly && store.selectedTagFilter == null
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                    contentPadding = PaddingValues(horizontal = pageHorizontal),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "sort") {
                        NexoChoiceChip(
                            text = "排序：${store.sortMode.label}",
                            selected = false,
                            enabled = !store.busy,
                            onClick = { showSortDialog = true },
                        )
                    }
                    item(key = "filter-all") {
                        NexoChoiceChip(
                            text = "全部 (${store.characters.size})",
                            selected = isAllSelected,
                            enabled = !store.busy,
                            onClick = {
                                store.favoritesOnly = false
                                store.selectedTagFilter = null
                            },
                        )
                    }
                    item(key = "filter-favorites") {
                        NexoChoiceChip(
                            text = "收藏",
                            selected = store.favoritesOnly,
                            enabled = !store.busy,
                            onClick = {
                                store.favoritesOnly = !store.favoritesOnly
                                if (store.favoritesOnly) store.selectedTagFilter = null
                            },
                        )
                    }
                    items(tags, key = { "tag-$it" }) { tag ->
                        NexoChoiceChip(
                            text = tag,
                            selected = store.selectedTagFilter == tag,
                            enabled = !store.busy,
                            onClick = {
                                store.favoritesOnly = false
                                store.selectedTagFilter = if (store.selectedTagFilter == tag) null else tag
                            },
                        )
                    }
                }
            }
        }
        when {
            store.busy && store.characters.isEmpty() -> {
                item(key = "loading") {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        NexoPageLoadingIndicator(size = 28.dp)
                    }
                }
            }
            store.characters.isEmpty() -> {
                item(key = "empty-library") {
                    ListEmptyState(
                        title = "还没有角色",
                        summary = "创建一个角色，或导入 PNG、JSON、CHARX 角色卡开始对话",
                        icon = NexoIcons.Person,
                        action = {
                            NexoEqualButtonRow(
                                actions = listOf(
                                    NexoDialogActionSpec(
                                        text = "恢复默认角色",
                                        enabled = !store.busy,
                                        onClick = { store.restoreDefaultCharacter() },
                                    ),
                                    NexoDialogActionSpec(
                                        text = "创建角色",
                                        primary = true,
                                        enabled = !store.busy,
                                        onClick = createCharacter,
                                    ),
                                ),
                                modifier = Modifier.padding(horizontal = 24.dp),
                            )
                        },
                    )
                }
            }
            store.filteredCharacters.isEmpty() -> {
                item(key = "empty-search") {
                    ListEmptyState(
                        title = "没有找到匹配的角色",
                        summary = "换个关键词或筛选标签试试",
                        icon = NexoIcons.SearchOff,
                    )
                }
            }
        }
        // 两列紧凑卡片（1.15f 比例，单屏约可见近三行）：每行一个 Lazy 项，长列表仍按行组合。
        // 未筛选时末尾追加一张等比例新建卡，既补齐单数空位，也让创建与导入就近可达。
        val showAddTile = store.query.isBlank() &&
            !store.favoritesOnly &&
            store.selectedTagFilter == null &&
            store.characters.isNotEmpty()
        val tiles: List<CharacterProfile?> = store.filteredCharacters + if (showAddTile) listOf(null) else emptyList()
        val rows = tiles.chunked(2)
        items(rows, key = { row -> row.joinToString("|") { it?.id ?: "add" } }) { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal)
                    .padding(bottom = CharacterGridSpacing),
                horizontalArrangement = Arrangement.spacedBy(CharacterGridSpacing),
            ) {
                row.forEach { profile ->
                    if (profile == null) {
                        CharacterAddTile(
                            enabled = !store.busy,
                            onCreate = createCharacter,
                            onImport = importCard,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        CharacterPortraitCard(
                            profile = profile,
                            onClick = { if (!store.busy) onNavigate(AppRoute.CharacterDetail(profile.id)) },
                            onToggleFavorite = { store.toggleFavorite(profile.id) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        item(key = "persona") {
            SmallTitle("我的与指令")
            Card(
                modifier = Modifier
                    .padding(horizontal = pageHorizontal)
                    .padding(bottom = 12.dp),
            ) {
                ArrowPreference(
                    title = "我的人设",
                    summary = "管理多套故事身份与称呼",
                    onClick = { onNavigate(AppRoute.CharacterPersona) },
                )
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                ArrowPreference(
                    title = "指令注入",
                    summary = "管理全局与角色级提示词注入模板",
                    onClick = onOpenInstructions,
                )
            }
        }
    }

    if (showSortDialog) {
        CharacterSortDialog(
            current = store.sortMode,
            onDismiss = { showSortDialog = false },
            onSelect = { mode ->
                store.sortMode = mode
                showSortDialog = false
            },
        )
    }
}

@Composable
internal fun CharacterPageMessage(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.body2,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 8.dp),
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
}
