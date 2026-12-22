package io.github.mangi.nexo.ui.screens.plugin2

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalAppearanceSettings
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoTokenSwitch
import io.github.zhh_lgtm.nexo.ui.foundation.nexoTokenCardSurface
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoButtonCornerRadius
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoButtonMinHeight
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoCornerRadius
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoFieldCornerRadius
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import io.github.zhh_lgtm.nexo.ui.foundation.NexoPageLoadingIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Operations bound by the host to the plugin currently presenting this page. */
interface Plugin2DslHost {
    suspend fun loadDocument(): JSONObject
    suspend fun invokeHandler(handler: String, args: JSONObject): JSONObject
    suspend fun restoreDefault()
}

/**
 * Native Jetpack Compose JSON DSL v1 screen host for `contributes.screens` takeover.
 * Always renders an unavoidable top escape banner so the user can refresh or restore the default UI in one tap.
 */
@Composable
fun Plugin2DslPage(
    pluginName: String,
    host: Plugin2DslHost,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()

    var doc by remember(host) { mutableStateOf<JSONObject?>(null) }
    var errorText by remember(host) { mutableStateOf<String?>(null) }
    var loading by remember(host) { mutableStateOf(true) }
    var refreshKey by remember(host) { mutableStateOf(0) }
    val stateMap = remember(host) { mutableStateMapOf<String, Any?>() }

    suspend fun loadDocument() {
        loading = true
        errorText = null
        try {
            val loaded = host.loadDocument()
            doc = loaded
            stateMap.clear()
            applyPlugin2DslState(stateMap, loaded)
        } catch (t: Throwable) {
            errorText = t.message ?: "DSL 页面加载失败"
        } finally {
            loading = false
        }
    }

    LaunchedEffect(host, refreshKey) {
        loadDocument()
    }

    fun triggerAction(action: JSONObject) {
        val type = action.optString("type").trim()
        when (type) {
            "setState" -> {
                val key = action.optString("key")
                if (key.isNotBlank()) stateMap[key] = action.opt("value")
            }
            "increment" -> {
                val key = action.optString("key")
                val delta = action.optInt("delta", 1)
                val cur = (stateMap[key] as? Number)?.toInt() ?: stateMap[key]?.toString()?.toIntOrNull() ?: 0
                stateMap[key] = cur + delta
            }
            "invoke" -> {
                val handler = action.optString("handler")
                val payload = action.optJSONObject("payload") ?: JSONObject()
                val args = JSONObject().put("payload", payload).put("state", JSONObject(stateMap.toMap()))
                scope.launch {
                    runCatching { host.invokeHandler(handler, args) }
                        .onSuccess { out ->
                            applyPlugin2DslState(stateMap, out)
                            if (out.optJSONObject("root") != null) doc = out
                        }
                        .onFailure { errorText = it.message ?: "动作执行失败" }
                }
            }
            "restoreDefault" -> {
                scope.launch { host.restoreDefault() }
            }
        }
    }

    val themeTokens = LocalNexoThemeTokens.current
    val appearance = LocalAppearanceSettings.current
    val barButtonRadius = resolveNexoButtonCornerRadius(12.dp, appearance.cornerRadiusScale, appearance.buttonCornerScale)
    val barButtonHeight = resolveNexoButtonMinHeight(36.dp, appearance.buttonHeightScale)
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(themeTokens.surface.canvas),
    ) {
        // Persistent escape hatch bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(themeTokens.surface.cardElevated)
                .padding(horizontal = themeTokens.spacing.pageHorizontal, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            NexoSingleLineText(
                text = "「$pluginName」接管中",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                text = "刷新",
                cornerRadius = barButtonRadius,
                minHeight = barButtonHeight,
                onClick = { refreshKey++ },
            )
            Spacer(Modifier.width(6.dp))
            TextButton(
                text = "恢复默认",
                cornerRadius = barButtonRadius,
                minHeight = barButtonHeight,
                onClick = {
                    scope.launch { host.restoreDefault() }
                },
            )
        }
        NexoHairlineDivider()

        if (loading) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                NexoPageLoadingIndicator(size = 24.dp)
            }
            return@Column
        }

        errorText?.let { err ->
            Card(
                modifier = Modifier
                    .padding(themeTokens.spacing.pageHorizontal)
                    .nexoTokenCardSurface(cornerRadius = themeTokens.radius.card),
                cornerRadius = themeTokens.radius.card,
                colors = CardDefaults.defaultColors(Color.Transparent, MiuixTheme.colorScheme.onSurface),
            ) {
                Text(err, color = MiuixTheme.colorScheme.error, modifier = Modifier.padding(14.dp))
            }
        }

        val rootNode = doc?.optJSONObject("root")
        if (rootNode != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                RenderDslNode(
                    node = rootNode,
                    stateMap = stateMap,
                    onAction = ::triggerAction,
                )
            }
        }
    }
}

@Composable
private fun RenderDslNode(
    node: JSONObject,
    stateMap: MutableMap<String, Any?>,
    onAction: (JSONObject) -> Unit,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val appearance = LocalAppearanceSettings.current
    val type = node.optString("type").trim()
    val style = node.optJSONObject("style")
    val pad = style?.optDouble("padding", 0.0)?.toFloat()?.takeIf { !it.isNaN() && it > 0f }?.dp ?: 0.dp
    val gap = style?.optDouble("gap", 8.0)?.toFloat()?.takeIf { !it.isNaN() }?.dp ?: 8.dp
    val explicitRadius = style?.takeIf { it.has("radius") }?.optDouble("radius", Double.NaN)?.toFloat()?.takeIf { !it.isNaN() && it >= 0f }?.dp
    val cardRadius = explicitRadius?.let { resolveNexoCornerRadius(it, appearance.cornerRadiusScale) } ?: themeTokens.radius.card

    when (type) {
        "column" -> {
            Column(
                modifier = Modifier.fillMaxWidth().padding(pad),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                val children = node.optJSONArray("children") ?: JSONArray()
                for (i in 0 until children.length()) {
                    children.optJSONObject(i)?.let { RenderDslNode(it, stateMap, onAction) }
                }
            }
        }
        "row" -> {
            Row(
                modifier = Modifier.fillMaxWidth().padding(pad),
                horizontalArrangement = Arrangement.spacedBy(gap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val children = node.optJSONArray("children") ?: JSONArray()
                for (i in 0 until children.length()) {
                    children.optJSONObject(i)?.let { child ->
                        val w = child.optJSONObject("style")?.optDouble("weight", 0.0)?.toFloat() ?: 0f
                        Box(if (w > 0f) Modifier.weight(w) else Modifier) {
                            RenderDslNode(child, stateMap, onAction)
                        }
                    }
                }
            }
        }
        "card" -> {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .nexoTokenCardSurface(cornerRadius = cardRadius),
                cornerRadius = cardRadius,
                colors = CardDefaults.defaultColors(Color.Transparent, MiuixTheme.colorScheme.onSurface),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(if (pad > 0.dp) pad else 14.dp),
                    verticalArrangement = Arrangement.spacedBy(gap),
                ) {
                    val children = node.optJSONArray("children") ?: JSONArray()
                    for (i in 0 until children.length()) {
                        children.optJSONObject(i)?.let { RenderDslNode(it, stateMap, onAction) }
                    }
                }
            }
        }
        "text" -> {
            val fontSize = style?.optDouble("fontSize", 14.0)?.toFloat()?.takeIf { !it.isNaN() }?.sp ?: 14.sp
            val weightNum = style?.optInt("weight", 400) ?: 400
            val fg = parsePlugin2Color(
                style?.optString("foreground"),
                MiuixTheme.colorScheme.primary,
                MiuixTheme.colorScheme.surface,
                MiuixTheme.colorScheme.onSurface,
            ) ?: MiuixTheme.colorScheme.onSurface
            Text(
                text = resolvePlugin2DslText(node.optString("text"), stateMap),
                fontSize = fontSize,
                fontWeight = if (weightNum >= 600) FontWeight.SemiBold else FontWeight.Normal,
                color = fg,
            )
        }
        "badge" -> {
            val label = resolvePlugin2DslText(node.optString("text"), stateMap)
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.14f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MiuixTheme.colorScheme.primary)
            }
        }
        "button" -> {
            val label = resolvePlugin2DslText(node.optString("text", "确定"), stateMap)
            val onClick = node.optJSONObject("onClick")
            val btnRadius = resolveNexoButtonCornerRadius(16.dp, appearance.cornerRadiusScale, appearance.buttonCornerScale)
            val btnMinHeight = resolveNexoButtonMinHeight(ButtonDefaults.MinHeight, appearance.buttonHeightScale)
            Button(
                onClick = { onClick?.let(onAction) },
                cornerRadius = btnRadius,
                minHeight = btnMinHeight,
            ) {
                NexoSingleLineText(label)
            }
        }
        "textField" -> {
            val stateKey = node.optString("bindState").ifBlank { "input" }
            val currentVal = stateMap[stateKey]?.toString().orEmpty()
            val fieldRadius = resolveNexoFieldCornerRadius(14.dp, appearance.cornerRadiusScale, appearance.inputCornerScale)
            TextField(
                value = currentVal,
                onValueChange = { stateMap[stateKey] = it },
                label = node.optString("placeholder"),
                cornerRadius = fieldRadius,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        "switch" -> {
            val stateKey = node.optString("bindState").ifBlank { "enabled" }
            val checked = stateMap[stateKey] as? Boolean ?: stateMap[stateKey]?.toString()?.toBooleanStrictOrNull() ?: false
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    resolvePlugin2DslText(node.optString("text"), stateMap),
                    fontSize = 14.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                )
                NexoTokenSwitch(checked = checked, onCheckedChange = { stateMap[stateKey] = it })
            }
        }
        "divider" -> NexoHairlineDivider()
        "spacer" -> Spacer(Modifier.height(style?.optDouble("height", 8.0)?.toFloat()?.dp ?: 8.dp))
    }
}
