package io.github.mangi.nexo.ui.pages.providers

import io.github.mangi.nexo.application.model.RemoteModelImport
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.components.NexoInputField
import io.github.mangi.nexo.ui.components.NexoOverlayBottomSheet
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.zhh_lgtm.nexo.ui.providers.RemoteModelCandidate
import io.github.zhh_lgtm.nexo.ui.providers.RemoteModelImportContent
import io.github.zhh_lgtm.nexo.ui.providers.RemoteModelImportLabels
import top.yukonga.miuix.kmp.basic.ButtonDefaults

/** 一次拉取的待选结果；确认时保留连接和账号绑定，避免将过期目录写到另一连接。 */
/**
 * 拉取后只列出尚未添加的模型，默认一个都不选：聚合平台返回的模型大多用不到，
 * 由用户挑出需要的再加入。关闭面板不做任何修改。
 */
@Composable
internal fun RemoteModelImportSheet(
    pending: RemoteModelImport?,
    onDismissRequest: () -> Unit,
    onConfirm: (RemoteModelImport, Set<String>) -> Unit,
) {
    NexoOverlayBottomSheet(
        show = pending != null,
        title = stringResource(R.string.remote_model_import_title),
        onDismissRequest = onDismissRequest,
        insideMargin = DpSize(0.dp, 0.dp),
    ) {
        // 面板退场动画期间 pending 已为 null，保留最后一次内容避免闪空。
        var shown by remember { mutableStateOf(pending) }
        if (pending != null) shown = pending
        shown?.let { current ->
            key(current) {
                RemoteModelImportContent(
                    candidates = remember(current.candidates) {
                        current.candidates.map { RemoteModelCandidate(it.modelId, it.displayName) }
                    },
                    labels = RemoteModelImportLabels(
                        summary = stringResource(R.string.remote_model_import_summary, current.candidates.size),
                        selectAll = stringResource(R.string.page_select_all_3e44b2),
                        selectNone = stringResource(R.string.page_select_none_ba20eb),
                        search = stringResource(R.string.ui_search_model_df5586),
                        noResults = stringResource(R.string.page_no_matching_model_found_ae7e96),
                        pickHint = stringResource(R.string.remote_model_import_pick_hint),
                        confirm = { count -> stringResource(R.string.remote_model_import_confirm, count) },
                    ),
                    onConfirm = { selected -> onConfirm(current, selected) },
                    searchField = { query, onQueryChange, label, modifier ->
                        NexoInputField(
                            query = query,
                            onQueryChange = onQueryChange,
                            onSearch = {},
                            expanded = false,
                            onExpandedChange = {},
                            label = label,
                            modifier = modifier,
                        )
                    },
                    primaryButton = { button, onClick ->
                        NexoTextButton(
                            text = button.text,
                            onClick = onClick,
                            modifier = button.modifier,
                            enabled = button.enabled,
                            minWidth = button.minWidth,
                            minHeight = button.minHeight,
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                            insideMargin = button.insideMargin,
                        )
                    },
                )
            }
        }
    }
}
