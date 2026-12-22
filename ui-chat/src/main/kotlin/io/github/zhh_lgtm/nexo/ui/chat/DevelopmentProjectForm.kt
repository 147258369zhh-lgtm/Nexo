package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun DevelopmentProjectForm(busy: Boolean, onDirectory: () -> Unit, onCreate: (Boolean, String) -> Unit) {
    var github by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var localName by rememberSaveable { mutableStateOf("") }
    var githubUrl by rememberSaveable { mutableStateOf("") }
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    if (github == null) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ProjectOptionRow(
                label = "本机工作区",
                modifier = Modifier.clickable(enabled = !busy, role = Role.Button) { github = false },
                detail = "在 Nexo 中创建空项目",
                icon = NexoIcons.OutlineFolder,
            )
            ProjectOptionRow(
                label = "手机目录",
                modifier = Modifier.clickable(enabled = !busy, role = Role.Button, onClick = onDirectory),
                detail = "选择目录，使用共享副本",
                icon = NexoIcons.PhoneAndroid,
            )
            ProjectOptionRow(
                label = "GitHub 仓库",
                modifier = Modifier.clickable(enabled = !busy, role = Role.Button) { github = true },
                detail = "从已有仓库克隆",
                icon = NexoIcons.Public,
            )
        }
    } else {
        val clone = github == true
        val input = if (clone) githubUrl else localName
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = if (clone) "GitHub 仓库地址" else "本地项目名",
                style = MiuixTheme.textStyles.footnote1,
                fontWeight = FontWeight.Medium,
                color = colors.onSurfaceVariantSummary,
            )
            val fieldShape = RoundedCornerShape(12.dp)
            @Suppress("DEPRECATION")
            BasicTextField(
                value = input,
                onValueChange = { if (clone) githubUrl = it else localName = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(fieldShape)
                    .background(tokens.surface.nestedWell, fieldShape)
                    .border(tokens.border.hairlineWidth, tokens.border.hairlineColor, fieldShape)
                    .heightIn(min = 46.dp)
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                enabled = !busy,
                singleLine = true,
                cursorBrush = SolidColor(colors.primary),
                textStyle = MiuixTheme.textStyles.body1.copy(color = colors.onSurface),
                decorationBox = { editor ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (input.isEmpty()) {
                            NexoSingleLineText(
                                text = if (clone) "https://github.com/owner/repo" else "输入项目名",
                                color = colors.onSurfaceVariantSummary,
                            )
                        }
                        editor()
                    }
                },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                WorkflowButton("返回来源选择", Modifier.weight(1f), primary = false, enabled = !busy) { github = null }
                WorkflowButton("继续", Modifier.weight(1f), enabled = !busy && input.isNotBlank()) { onCreate(clone, input) }
            }
        }
    }
}

@Composable
fun GithubCredentialChoices(
    credentials: List<Pair<String, String>>,
    selectedId: String?,
    busy: Boolean,
    onSelect: (String?) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "GitHub 凭据（可选）",
            style = MiuixTheme.textStyles.footnote1,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        if (credentials.isEmpty()) {
            Text(
                "公开仓库可匿名克隆，私有仓库请先登录。",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        credentials.forEach { (id, label) ->
            val checked = id == selectedId
            ProjectOptionRow(
                label = label,
                modifier = Modifier.toggleable(checked, enabled = !busy, role = Role.Checkbox) {
                    onSelect(if (it) id else null)
                },
                icon = NexoIcons.Key,
                selected = checked,
            )
        }
    }
}

@Composable
internal fun ProjectOptionRow(
    label: String,
    modifier: Modifier,
    detail: String? = null,
    icon: ImageVector? = null,
    selected: Boolean? = null,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val shape = RoundedCornerShape(14.dp)
    val isSelected = selected == true
    val containerColor = if (isSelected) colors.primary.copy(alpha = 0.10f) else tokens.surface.nestedWell
    val borderColor = if (isSelected) colors.primary.copy(alpha = 0.45f) else tokens.border.hairlineColor
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(containerColor, shape)
            .border(if (isSelected) 1.dp else tokens.border.hairlineWidth, borderColor, shape)
            .then(modifier)
            .heightIn(min = 52.dp)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (isSelected) colors.primary.copy(alpha = 0.16f)
                        else colors.onSurface.copy(alpha = 0.06f),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = it,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (isSelected) colors.primary else colors.onSurfaceVariantSummary,
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = label,
                style = MiuixTheme.textStyles.body2,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val trailing = when (selected) {
            null -> NexoIcons.ChevronRight
            true -> NexoIcons.CheckCircle
            false -> NexoIcons.RadioButtonUnchecked
        }
        Icon(
            imageVector = trailing,
            contentDescription = null,
            modifier = Modifier.size(if (selected == null) 16.dp else 20.dp),
            tint = if (isSelected) colors.primary else colors.onSurfaceVariantSummary.copy(alpha = 0.72f),
        )
    }
}
