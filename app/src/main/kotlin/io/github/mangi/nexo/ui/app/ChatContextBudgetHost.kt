package io.github.mangi.nexo.ui.app

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.data.model.ModelRoleBinding
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
import io.github.mangi.nexo.ui.components.LocalNexoInDialogWindow
import io.github.mangi.nexo.ui.components.NexoGlassPopupSurface
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.TrackNexoActiveOverlay
import io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.ui.chat.ChatCompactionBinding
import io.github.zhh_lgtm.nexo.ui.chat.ChatCompactionModel
import io.github.zhh_lgtm.nexo.ui.chat.ChatCompactionProvider
import io.github.zhh_lgtm.nexo.ui.chat.ChatContextBudgetChrome
import io.github.zhh_lgtm.nexo.ui.chat.ChatContextBudgetDialog
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ConversationContextBudgetDialog(
    conversationId: String,
    historySize: Int,
    onCompactSelection: (IntRange?) -> Unit,
    onCompactSelections: (List<IntRange>) -> Unit = { ranges -> onCompactSelection(ranges.firstOrNull()) },
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val providers by ProviderRepository.providersFlow().collectAsStateWithLifecycle(initialValue = emptyList())
    val choices = remember(providers) {
        UnifiedModelPickerCatalog.filterUsableGroups(providers).map { group ->
            ChatCompactionProvider(
                id = group.providerId,
                name = group.providerName,
                models = group.models.map { ChatCompactionModel(it.id, it.displayName) },
            )
        }
    }
    ChatContextBudgetDialog(
        conversationId = conversationId,
        historySize = historySize,
        providers = choices,
        loadWindow = { ConversationExtensionRepository.contextWindowOverride(context, conversationId) },
        loadBinding = {
            ConversationExtensionRepository.compactionBinding(context, conversationId)?.let { ChatCompactionBinding(it.modelId, it.providerId) }
        },
        save = { window, binding ->
            ConversationExtensionRepository.setContextWindowOverride(context, conversationId, window)
            ConversationExtensionRepository.setCompactionBinding(context, conversationId,
                binding?.let { ModelRoleBinding(it.modelId, it.providerId) })
        },
        showNotice = { message, long ->
            NexoNotice.show(context, message, if (long) NexoNotice.LONG else NexoNotice.SHORT)
        },
        onCompactSelection = onCompactSelection,
        onCompactSelections = onCompactSelections,
        onDismiss = onDismiss,
        dialogDimAmount = LocalAppearanceSettings.current.dialogDimAmount,
        renderInRootScaffold = !LocalNexoInDialogWindow.current,
        chrome = AppChatContextBudgetChrome,
    )
}

private object AppChatContextBudgetChrome : ChatContextBudgetChrome {
    @Composable override fun TrackActiveOverlay() = TrackNexoActiveOverlay(true)

    @Composable override fun HandleBack(enabled: Boolean, onBack: () -> Unit) = EntryBackHandler(enabled, onBack)

    @Composable override fun PopupSurface(modifier: Modifier, cornerRadius: Dp, contentPadding: PaddingValues,
        content: @Composable ColumnScope.() -> Unit) = NexoGlassPopupSurface(
        modifier = modifier, cornerRadius = cornerRadius, contentPadding = contentPadding, content = content,
    )

    @Composable override fun ControlSurface(modifier: Modifier, cornerRadius: Dp, accent: Color?, selected: Boolean): Modifier =
        modifier.nexoControlSurface(cornerRadius = cornerRadius, accent = accent ?: MiuixTheme.colorScheme.primary,
            elevated = false, selected = selected, shadowElevation = 0.dp)

    @Composable override fun Field(value: String, onValueChange: (String) -> Unit, label: String, singleLine: Boolean, modifier: Modifier) =
        NexoTextField(value = value, onValueChange = onValueChange, label = label, singleLine = singleLine, modifier = modifier)

    @Composable override fun Action(text: String, enabled: Boolean, minHeight: Dp, cornerRadius: Dp, modifier: Modifier,
        primary: Boolean, onClick: () -> Unit) = NexoTextButton(
        text = text, onClick = onClick, modifier = modifier, enabled = enabled, minHeight = minHeight,
        cornerRadius = cornerRadius, colors = if (primary) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors(),
    )
}
