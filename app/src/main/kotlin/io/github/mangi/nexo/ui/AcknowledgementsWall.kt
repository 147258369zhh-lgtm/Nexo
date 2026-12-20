package io.github.mangi.nexo.ui

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.animation.ValueAnimator
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.*
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val wallNames = listOf("野草", "ca ca", "远方")
internal data class WallProject(val name: String, val repo: String, val license: String, val asset: String? = null)
internal val wallCredits = linkedMapOf(
    R.string.about_wall_sources to listOf(
        WallProject("Eta", "Mangi-11/Eta", "Upstream"),
        WallProject("Eta-por", "Oo0520/Eta-por", "Reference"),
        WallProject("Pi", "earendil-works/pi", "Reference"),
        WallProject("OmniBot", "omnimind-ai/OmniBot", "Reference"),
    ),
    R.string.about_wall_design to listOf(
        WallProject("Miuix", "compose-miuix-ui/miuix", "Apache-2.0"),
        WallProject("Glasmio", "NEORUAA/Glasmio", "Liquid Glass"),
        WallProject("COUI", "suqi8/coui", "ColorOS"),
        WallProject("AI Edge Gallery", "google-ai-edge/gallery", "Apache-2.0"),
        WallProject("Material Icons", "google/material-design-icons", "Apache-2.0"),
        WallProject("Lobe Icons", "lobehub/lobe-icons", "MIT"),
    ),
    R.string.about_wall_engine to listOf(
        WallProject("IRIDIS", "WWRJ3321/IRIDIS", "Apache-2.0", "IRIDIS-Apache-2.0.txt"),
        WallProject("llama.cpp", "ggml-org/llama.cpp", "MIT", "llama.cpp-MIT.txt"),
        WallProject("MNN", "alibaba/MNN", "Apache-2.0"),
        WallProject("sherpa-onnx", "k2-fsa/sherpa-onnx", "Apache-2.0", "sherpa-onnx-Apache-2.0.txt"),
        WallProject("Magpie", "yetone/magpie", "MIT"),
        WallProject("Operit", "AAswordman/Operit", "LGPL-3.0"),
        WallProject("PRoot", "termux/proot", "GPL-2.0+ · GPL-3.0+", "proot-5.1.107.92.txt"),
        WallProject("libandroid-shmem", "termux/libandroid-shmem", "BSD-3-Clause", "libandroid-shmem-0.7.txt"),
        WallProject("Android Wireless Debug", "xswl369/android-wireless-debug", "Apache-2.0", "android-wireless-debug-Apache-2.0.txt"),
        WallProject("Conscrypt", "google/conscrypt", "Apache-2.0", "conscrypt-Apache-2.0.txt"),
    ),
    R.string.about_wall_libraries to listOf(
        WallProject("OPPO Sans", "", "OPPO Sans 4.0", "OPPO_SANS_4_0_LICENSE.txt"),
        WallProject("HarmonyOS Sans", "", "HarmonyOS Sans", "HARMONYOS_SANS_LICENSE_NOTICE.txt"),
        WallProject("JetBrains Mono", "JetBrains/JetBrainsMono", "OFL-1.1", "jetbrains-mono-OFL.txt"),
        WallProject("models.dev", "anomalyco/models.dev", "MIT", "models-dev-MIT.txt"),
        WallProject("KaTeX", "KaTeX/KaTeX", "MIT"),
        WallProject("Mermaid", "mermaid-js/mermaid", "MIT"),
        WallProject("DexKit", "LuckyPray/DexKit", "Apache-2.0 · LGPL-3.0"),
    ),
)

@Composable
internal fun AcknowledgementsWall(onBack: () -> Unit) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val project = wallCredits.values.flatten().firstOrNull { it.name == selected }
    val back = { if (selected != null) selected = null else onBack() }
    EntryBackHandler(onBack = back)
    fun open(p: WallProject) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/${p.repo}"))) }
            .onFailure { NexoNotice.show(context, R.string.about_wall_unavailable, NexoNotice.SHORT) }
    }
    if (project != null) {
        val fallback = stringResource(R.string.about_wall_unavailable)
        val content by produceState("", project) {
            value = withContext(Dispatchers.IO) {
                runCatching { context.assets.open("licenses/${project.asset}").bufferedReader().use { it.readText() } }
                    .getOrDefault(fallback)
            }
        }
        MiuixScaffoldPage(title = project.name, onBack = back) {
            if (project.repo.isNotBlank()) item {
                NexoSettingsGroup {
                    NexoSettingsArrowPreference(title = stringResource(R.string.about_wall_repository),
                        summary = project.repo, onClick = { open(project) })
                }
            }
            item { NexoSettingsSectionTitle(project.license) }
            items(content.chunked(3000)) { chunk ->
                SelectionContainer { Text(chunk, style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurface, modifier = Modifier.padding(horizontal = 20.dp)) }
            }
        }
        return
    }
    MiuixScaffoldPage(title = stringResource(R.string.about_wall_title), onBack = back) {
        item(key = "contributors") { WallSignatures() }
        wallCredits.forEach { (title, group) ->
            item(key = title) {
                NexoSettingsSectionTitle(stringResource(title))
                NexoSettingsGroup {
                    group.forEach { credit ->
                        NexoSettingsArrowPreference(title = credit.name,
                            summary = if (credit.asset != null) credit.license + "  ·  " + stringResource(R.string.about_wall_license)
                                else credit.license,
                            onClick = { if (credit.asset == null) open(credit) else selected = credit.name })
                    }
                }
            }
        }
    }
}

@Composable
private fun WallSignatures() {
    val theme = LocalNexoThemeTokens.current
    val glass = theme.isGlass
    val dark = theme.isDark
    val palette = if (dark) listOf(Color(0xFF88EBDA), Color(0xFFA3C9FF), Color(0xFFE3BAFF))
        else listOf(Color(0xFF007466), Color(0xFF285BC6), Color(0xFF6C37B2))
    val colors = MiuixTheme.colorScheme
    var enlarged by rememberSaveable { mutableStateOf(false) }
    var finished by rememberSaveable { mutableStateOf(false) }
    val canAnimate = ValueAnimator.areAnimatorsEnabled() && ValueAnimator.getDurationScale() >= 1f
    val phase = remember { Animatable(if (canAnimate && !finished) 0f else 1f) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, canAnimate) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!canAnimate) phase.snapTo(1f)
            else if (phase.value < 1f) {
                phase.animateTo(1f, tween(((1f - phase.value) * 4800).toInt(), easing = LinearEasing))
            }
            finished = true
        }
    }
    val description = "NEXO · " + wallNames.joinToString(" · ")
    val action = stringResource(R.string.about_wall_expand)
    val stamp = remember(dark, enlarged) { SignatureStamp(palette, dark, enlarged) }
    Column(Modifier.padding(horizontal = theme.spacing.pageHorizontal, vertical = 8.dp)
        .clip(smoothShape(26.dp)).background(colors.surfaceContainer)
        .background(Brush.linearGradient(palette.map { it.copy(alpha = if (glass) .14f else .07f) }))
        .padding(top = 22.dp, bottom = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.about_wall_contributors), style = MiuixTheme.textStyles.footnote1,
            fontWeight = FontWeight.SemiBold, color = colors.onSurfaceVariantSummary)
        Canvas(Modifier.fillMaxWidth().aspectRatio(stamp.aspectRatio)
            .semantics { contentDescription = description }.clickable(onClickLabel = action) { enlarged = !enlarged }) {
            drawIntoCanvas {
                stamp.draw(it.nativeCanvas, size.width, size.height, phase.value, 14.sp.toPx())
            }
        }
    }
}
