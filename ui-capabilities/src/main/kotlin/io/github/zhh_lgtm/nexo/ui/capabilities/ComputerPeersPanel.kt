package io.github.zhh_lgtm.nexo.ui.capabilities

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class ComputerPeer(val name: String, val address: String, val source: String)

@Composable
fun ComputerPeersPanel(peers: List<ComputerPeer>, status: String?, onPair: (ComputerPeer) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("电脑协同", style = MiuixTheme.textStyles.title3)
        Text("发现的网络服务和在线节点需核对地址与认证信息。", style = MiuixTheme.textStyles.footnote2)
        if (status != null) Text(status, style = MiuixTheme.textStyles.footnote2)
        if (peers.isEmpty() && status == null) Text("暂未发现设备", style = MiuixTheme.textStyles.footnote2)
        peers.forEach { peer ->
            Column(Modifier.fillMaxWidth().clickable { onPair(peer) }.padding(vertical = 12.dp)) {
                NexoSingleLineText(text = peer.name.ifBlank { peer.address }, style = MiuixTheme.textStyles.body1)
                NexoSingleLineText(text = "${peer.source} · ${peer.address} · 添加连接", style = MiuixTheme.textStyles.footnote2)
            }
        }
    }
}
