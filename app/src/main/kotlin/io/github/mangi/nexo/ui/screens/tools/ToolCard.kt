package io.github.mangi.nexo.ui.screens.tools

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.clip
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.zhh_lgtm.nexo.toolpermissions.RootRequirement
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.ItemDescriptionDialog
import io.github.mangi.nexo.ui.components.iconForTool
import io.github.mangi.nexo.ui.model.AgentToolsAction
import io.github.mangi.nexo.ui.model.ToolItemUi
import io.github.mangi.nexo.ui.model.actualToolName
import io.github.mangi.nexo.ui.model.toolCardAction
import io.github.mangi.nexo.ui.model.toolCardRequirement
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ToolCard(
    tool: ToolItemUi,
    rootGranted: Boolean,
    capabilities: AgentToolCapabilities,
    onAction: (AgentToolsAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showDescription by remember(tool.id) { mutableStateOf(false) }
    val description = if (!rootGranted && tool.id == "terminal") {
        stringResource(R.string.capability_terminal_ordinary_summary)
    } else {
        tool.summary
    }
    val requirementText = toolRequirementText(tool.id, rootGranted, capabilities)
    val action = toolCardAction(tool.id, capabilities)
    val context = androidx.compose.ui.platform.LocalContext.current
    val denial = capabilities.denial(actualToolName(tool.id))
    fun activate() {
        val settings = denial?.settingAction
        val opened = settings != null && runCatching {
            val intent = android.content.Intent(settings)
            if (settings == android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                intent.data = android.net.Uri.fromParts("package", context.packageName, null)
            }
            context.startActivity(intent)
        }.isSuccess
        if (!opened) { if (action != null) onAction(action) else showDescription = true }
    }
    val actionText = when (action) {
        AgentToolsAction.OpenWebToolsSettings -> stringResource(R.string.web_tools_configure_action)
        AgentToolsAction.OpenBrowser -> stringResource(R.string.action_open_browser)
        AgentToolsAction.OpenPermissions -> stringResource(R.string.tools_manage_permissions)
        AgentToolsAction.OpenEnhancements -> stringResource(R.string.tools_view_enhancements)
        else -> stringResource(R.string.ui_view_description)
    }
    NexoSettingsCard(modifier = modifier) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(onClick = ::activate)
            .padding(start = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            NexoIconTile(iconForTool(tool.id), tone = NexoIconTone.TOOL,
                accentColor = MiuixTheme.colorScheme.primary, size = 28.dp, glyphSize = 16.dp)
            Spacer(Modifier.width(8.dp))
            Text(tool.title, Modifier.weight(1f), style = MiuixTheme.textStyles.body2,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Text(requirementText ?: actionText, Modifier.width(88.dp), style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantActions, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (action != null) IconButton(onClick = { showDescription = true }) {
                Icon(NexoIcons.Info, stringResource(R.string.ui_description_named, tool.title), Modifier.size(17.dp))
            }
        }
    }
    if (showDescription) {
        ItemDescriptionDialog(
            title = tool.title,
            description = listOfNotNull(description, denial?.guidance ?: requirementText).joinToString("\n\n"),
            onDismiss = { showDescription = false },
        )
    }
}

@Composable
private fun toolRequirementText(id: String, rootGranted: Boolean, capabilities: AgentToolCapabilities): String? {
    val requirement = toolCardRequirement(id)
    val unavailableCode = capabilities.unavailableCode(actualToolName(id))
    return when {
        !rootGranted && requirement.rootRequirement == RootRequirement.REQUIRED -> stringResource(R.string.capability_root_required)
        !capabilities.accessibilityAvailable && requirement.accessibility &&
            !(requirement.wirelessAdbFallback && capabilities.wirelessAdbAvailable) ->
            stringResource(R.string.capability_accessibility_required)
        unavailableCode == "NOTIFICATION_ACCESS_REQUIRED" -> stringResource(R.string.capability_notification_access_required)
        unavailableCode == "APP_USAGE_ACCESS_REQUIRED" -> stringResource(R.string.capability_usage_access_required)
        unavailableCode == "LOCATION_PERMISSION_REQUIRED" -> stringResource(R.string.capability_location_access_required)
        unavailableCode?.startsWith("ANDROID_PERMISSION_REQUIRED:") == true -> stringResource(R.string.tools_manage_permissions)
        requirement.colorOs -> stringResource(R.string.capability_coloros_required)
        !rootGranted && requirement.rootRequirement == RootRequirement.PARTIAL -> stringResource(R.string.capability_root_partial)
        else -> null
    }
}
