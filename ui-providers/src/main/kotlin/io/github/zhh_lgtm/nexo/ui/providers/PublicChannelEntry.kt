package io.github.zhh_lgtm.nexo.ui.providers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoPrompt
import io.github.zhh_lgtm.nexo.ui.foundation.NexoPromptDialog
import top.yukonga.miuix.kmp.basic.Text

@Composable
fun PublicChannelEntry(name: String, description: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(name)
        Text(description)
    }
}

@Composable
fun PublicChannelConfirmation(name: String, onDismiss: () -> Unit, onConfirm: () -> Unit, enabling: Boolean = false) {
    NexoPromptDialog(
        prompt = NexoPrompt(
            title = "${if (enabling) "启用" else "添加"} $name",
            message = "对话、工具结果及其他发送给模型的内容会传给公共服务商。上游声明可能记录提示词用于服务改进，请勿发送敏感信息。确认后将拉取模型目录。",
            options = listOf(if (enabling) "确认启用" else "确认添加"),
            cancelLabel = "取消",
            select = {},
        ),
        resolve = { choice -> if (choice == 0) onConfirm() else onDismiss() },
    )
}
