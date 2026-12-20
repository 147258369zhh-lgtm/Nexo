package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginThemeSkin
import io.github.zhh_lgtm.nexo.kernel.api.PluginThemeTokens
import java.util.Locale
import org.json.JSONObject

/**
 * Shared Classic + Liquid Glass (Stage 7 ready) CSS variable injector for Plugin 2.0 WebViews.
 * Lives in `agent/plugin2/` so both [Plugin2PageInspection] and `ui/screens/plugin2/Plugin2PageHost`
 * consume the exact same `:root` design tokens with zero `agent -> ui` coupling.
 */
object PluginThemeCssInjector {

    fun cssVariablesMap(
        tokens: PluginThemeTokens,
        safeTopPx: Int = 0,
        safeBottomPx: Int = 0,
        accentHex: String? = null,
    ): Map<String, String> {
        val radiusSm = (tokens.radiusPx - 6).coerceAtLeast(6)
        val radiusLg = (tokens.radiusPx + 4).coerceAtMost(32)
        val glassSaturate = if (tokens.skin == PluginThemeSkin.LIQUID_GLASS) "1.45" else "1"
        val shadow = if (tokens.isDark) {
            "0 4px 16px rgba(0,0,0,0.34)"
        } else {
            "0 2px 10px rgba(15,23,42,0.06)"
        }
        val safeAccent = accentHex?.trim()?.takeIf { HEX_COLOR_PATTERN.matches(it) } ?: tokens.primaryHex
        return linkedMapOf(
            "--nexo-bg" to tokens.bgHex,
            "--nexo-surface" to tokens.surfaceHex,
            "--nexo-surface-2" to tokens.surface2Hex,
            "--nexo-border" to tokens.borderRgba,
            "--nexo-text" to tokens.textHex,
            "--nexo-muted" to tokens.mutedHex,
            "--nexo-primary" to tokens.primaryHex,
            "--nexo-accent" to safeAccent,
            "--nexo-primary-fg" to tokens.primaryFgHex,
            "--nexo-safe-top" to "${safeTopPx.coerceIn(0, 240)}px",
            "--nexo-safe-bottom" to "${safeBottomPx.coerceIn(0, 240)}px",
            "--nexo-radius" to "${tokens.radiusPx}px",
            "--nexo-radius-sm" to "${radiusSm}px",
            "--nexo-radius-lg" to "${radiusLg}px",
            "--nexo-hairline" to "0.5px",
            "--nexo-skin" to tokens.skin.wireValue,
            "--nexo-glass-blur" to "${tokens.glassBlurPx}px",
            "--nexo-glass-bg" to tokens.glassBgRgba,
            "--nexo-glass-border" to tokens.glassBorderRgba,
            "--nexo-glass-opacity" to formatOpacity(tokens.glassOpacity),
            "--nexo-glass-highlight" to tokens.glassHighlightRgba,
            "--nexo-glass-saturate" to glassSaturate,
            "--nexo-shadow" to shadow,
        )
    }

    /**
     * Renders a `:root` CSS block injected ahead of `/__nexo/theme.css`.
     * When Liquid Glass is active, includes a FOUC-free pre-JS glass rule scoped with
     * `:root:not([data-nexo-skin="classic"])` so first paint is already translucent glass
     * while still allowing live zero-reload switching back to Classic.
     */
    fun renderRootCss(
        tokens: PluginThemeTokens,
        safeTopPx: Int = 0,
        safeBottomPx: Int = 0,
        accentHex: String? = null,
    ): String {
        val scheme = if (tokens.isDark) "dark" else "light"
        val vars = cssVariablesMap(tokens, safeTopPx = safeTopPx, safeBottomPx = safeBottomPx, accentHex = accentHex)
        return buildString {
            appendLine(":root {")
            appendLine("  color-scheme: $scheme;")
            vars.forEach { (key, value) ->
                appendLine("  $key: $value;")
            }
            append("}")
            if (tokens.skin == PluginThemeSkin.LIQUID_GLASS) {
                appendLine()
                appendLine(":root:not([data-nexo-skin=\"classic\"]) .nexo-glass,")
                appendLine(":root:not([data-nexo-skin=\"classic\"]) .nexo-card {")
                appendLine("  background: var(--nexo-glass-bg);")
                appendLine("  border-color: var(--nexo-glass-border);")
                appendLine("  box-shadow: inset 0 0.5px 0 var(--nexo-glass-highlight), var(--nexo-shadow);")
                appendLine("  backdrop-filter: blur(var(--nexo-glass-blur)) saturate(var(--nexo-glass-saturate));")
                appendLine("  -webkit-backdrop-filter: blur(var(--nexo-glass-blur)) saturate(var(--nexo-glass-saturate));")
                append("}")
            }
        }
    }

    /**
     * Renders an XSS-safe JavaScript snippet that live-updates all `--nexo-*` CSS variables
     * and dispatches `nexo:theme-changed` without reloading the plugin WebView.
     */
    fun liveUpdateScript(
        tokens: PluginThemeTokens,
        safeTopPx: Int = 0,
        safeBottomPx: Int = 0,
        accentHex: String? = null,
    ): String {
        val varsJson = JSONObject()
        cssVariablesMap(tokens, safeTopPx = safeTopPx, safeBottomPx = safeBottomPx, accentHex = accentHex)
            .forEach { (key, value) -> varsJson.put(key, value) }
        val detailJson = JSONObject()
            .put("skin", tokens.skin.wireValue)
            .put("isDark", tokens.isDark)
            .put("variables", varsJson)
        val scheme = if (tokens.isDark) "dark" else "light"
        return buildString {
            append("(function(){try{")
            append("var r=document.documentElement;")
            append("if(!r)return;")
            append("var d=").append(detailJson.toString()).append(";")
            append("r.style.colorScheme=").append(JSONObject.quote(scheme)).append(";")
            append("r.dataset.nexoSkin=").append(JSONObject.quote(tokens.skin.wireValue)).append(";")
            append("r.dataset.nexoDark=").append(JSONObject.quote(tokens.isDark.toString())).append(";")
            append("var v=d.variables;for(var k in v){if(Object.prototype.hasOwnProperty.call(v,k)){r.style.setProperty(k,String(v[k]));}}")
            append("window.dispatchEvent(new CustomEvent('nexo:theme-changed',{detail:d}));")
            append("}catch(_){}})();")
        }
    }

    fun fromArgbColors(
        skin: PluginThemeSkin,
        isDark: Boolean,
        bgArgb: Int,
        surfaceArgb: Int,
        surface2Argb: Int,
        borderArgb: Int,
        textArgb: Int,
        mutedArgb: Int,
        primaryArgb: Int,
        primaryFgArgb: Int,
        radiusPx: Int = if (skin == PluginThemeSkin.LIQUID_GLASS) 18 else 14,
        glassBlurPx: Int = if (skin == PluginThemeSkin.LIQUID_GLASS) 22 else 0,
        glassBgArgb: Int? = null,
        glassBorderArgb: Int? = null,
        glassOpacity: Float = if (skin == PluginThemeSkin.LIQUID_GLASS) 0.72f else 1.0f,
        glassHighlightArgb: Int? = null,
    ): PluginThemeTokens {
        val defaultGlass = PluginThemeTokens.defaultLiquidGlass(isDark)
        return PluginThemeTokens(
            skin = skin,
            isDark = isDark,
            bgHex = argbToHex(bgArgb),
            surfaceHex = argbToHex(surfaceArgb),
            surface2Hex = argbToHex(surface2Argb),
            borderRgba = argbToRgba(borderArgb),
            textHex = argbToHex(textArgb),
            mutedHex = argbToHex(mutedArgb),
            primaryHex = argbToHex(primaryArgb),
            primaryFgHex = argbToHex(primaryFgArgb),
            radiusPx = radiusPx.coerceIn(0, 64),
            glassBlurPx = if (skin == PluginThemeSkin.LIQUID_GLASS) glassBlurPx.coerceIn(0, 80) else 0,
            glassBgRgba = glassBgArgb?.let(::argbToRgba) ?: defaultGlass.glassBgRgba,
            glassBorderRgba = glassBorderArgb?.let(::argbToRgba) ?: defaultGlass.glassBorderRgba,
            glassOpacity = if (skin == PluginThemeSkin.LIQUID_GLASS) glassOpacity.coerceIn(0.0f, 1.0f) else 1.0f,
            glassHighlightRgba = glassHighlightArgb?.let(::argbToRgba) ?: defaultGlass.glassHighlightRgba,
        )
    }

    fun argbToHex(argb: Int): String = String.format(Locale.US, "#%06X", argb and 0xFFFFFF)

    fun argbToRgba(argb: Int): String {
        val alpha = ((argb ushr 24) and 0xFF) / 255.0f
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return String.format(Locale.US, "rgba(%d,%d,%d,%.2f)", r, g, b, alpha)
    }

    private val HEX_COLOR_PATTERN = Regex("^#(?:[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$")

    private fun formatOpacity(value: Float): String = String.format(Locale.US, "%.2f", value.coerceIn(0f, 1f))
}
