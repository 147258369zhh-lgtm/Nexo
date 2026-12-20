package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun DevelopmentProjectForm(busy: Boolean, onDirectory: () -> Unit, onCreate: (Boolean, String) -> Unit) {
    var github by remember { mutableStateOf<Boolean?>(null) }
    var input by remember { mutableStateOf("") }
    val colors = MiuixTheme.colorScheme
    Row(Modifier.fillMaxWidth()) {
        listOf("新建项目", "GitHub", "挂载目录").forEachIndexed { i, label ->
            NexoSingleLineText(label, Modifier.weight(1f).clickable(enabled = !busy) {
                if (i == 2) onDirectory() else {
                    github = i == 1
                    input = ""
                }
            }.padding(vertical = 14.dp), color = colors.primary, style = MiuixTheme.textStyles.body2)
        }
    }
    github?.let { clone ->
        Text(if (clone) "GitHub 仓库地址" else "本地项目名", style = MiuixTheme.textStyles.footnote1)
        BasicTextField(input, { input = it }, Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 10.dp),
            enabled = !busy, singleLine = true, textStyle = MiuixTheme.textStyles.body1.copy(color = colors.onSurface),
            decorationBox = { editor ->
                Box {
                    if (input.isEmpty()) NexoSingleLineText(if (clone) "https://github.com/owner/repo" else "输入项目名",
                        color = colors.onSurfaceVariantSummary)
                    editor()
                }
            })
        Text(if (clone) "克隆仓库" else "创建 Git 仓库",
            Modifier.fillMaxWidth().clickable(enabled = !busy && input.isNotBlank()) { onCreate(clone, input) }
                .padding(vertical = 12.dp), color = if (input.isBlank()) colors.onSurfaceVariantSummary else colors.primary)
    }
    if (busy) Text("准备项目中…", style = MiuixTheme.textStyles.footnote1)
}

@Composable
fun GithubCredentialChoices(
    credentials: List<Pair<String, String>>,
    selectedId: String?,
    busy: Boolean,
    onSelect: (String?) -> Unit,
) {
    Text("GitHub 凭据（可选）", style = MiuixTheme.textStyles.body2)
    if (credentials.isEmpty()) Text("凭据保险箱中没有 github.com 凭据。")
    credentials.forEach { (id, label) ->
        Text(
            if (id == selectedId) "$label · 已选择" else label,
            Modifier.fillMaxWidth().clickable(enabled = !busy) {
                onSelect(if (id == selectedId) null else id)
            }.padding(vertical = 12.dp),
            color = MiuixTheme.colorScheme.primary,
        )
    }
}
