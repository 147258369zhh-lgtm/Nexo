package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.zhh_lgtm.nexo.application.api.AppearanceAccentColor
import io.github.zhh_lgtm.nexo.application.api.AppearanceFontFamily
import io.github.zhh_lgtm.nexo.application.api.AppearanceGlassStyle
import io.github.zhh_lgtm.nexo.application.api.AppearanceIconStyle
import io.github.zhh_lgtm.nexo.application.api.AppearancePaletteStyle
import io.github.zhh_lgtm.nexo.application.api.AppearancePerformanceMode
import io.github.zhh_lgtm.nexo.application.api.AppearanceSettings
import io.github.zhh_lgtm.nexo.application.api.AppearanceSkin
import io.github.zhh_lgtm.nexo.application.api.AppearanceThemeMode
import io.github.zhh_lgtm.nexo.application.api.AppearanceTopBarBlurStyle
import io.github.zhh_lgtm.nexo.application.api.MessageTypographySettings
import io.github.zhh_lgtm.nexo.application.api.normalizeInterfaceScale
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.optBooleanOrNull(key: String): Boolean? =
    if (has(key) && !isNull(key)) getBoolean(key) else null

private fun JSONObject.optDoubleOrNull(key: String): Double? =
    if (has(key) && !isNull(key)) getDouble(key) else null

fun AppearanceSettings.toControlJson(): JSONObject = JSONObject()
    .put("skin", skin.persistedValue)
    .put("themeMode", themeMode.persistedValue)
    .put("monetEnabled", monetEnabled)
    .put("paletteStyle", paletteStyle.persistedValue)
    .put("accentColor", accentColor.persistedValue)
    .put("pureBlackEnabled", pureBlackEnabled)
    .put("blurEnabled", blurEnabled)
    .put("topBarBlurStyle", topBarBlurStyle.persistedValue)
    .put("swipeDismissEnabled", swipeDismissEnabled)
    .put("predictiveBackEnabled", predictiveBackEnabled)
    .put("interfaceScale", interfaceScale.toString().toDouble())
    .put("fontFamily", fontFamily.persistedValue)
    .put("glassStyle", glassStyle.persistedValue)
    .put("glassOpacityMultiplier", glassOpacityMultiplier.toString().toDouble())
    .put("glassBlurMultiplier", glassBlurMultiplier.toString().toDouble())
    .put("glassRefractionEnabled", glassRefractionEnabled)
    .put("glassBorderIntensity", glassBorderIntensity.toString().toDouble())
    .put("atmosphereIntensity", atmosphereIntensity.toString().toDouble())
    .put("cornerRadiusScale", cornerRadiusScale.toString().toDouble())
    .put("surfaceShadowEnabled", surfaceShadowEnabled)
    .put("performanceMode", performanceMode.persistedValue)
    .put("pressFeedbackEnabled", pressFeedbackEnabled)
    .put("homeModeSwipeEnabled", homeModeSwipeEnabled)
    .put("homeModeSwipeThresholdDp", homeModeSwipeThresholdDp.toString().toDouble())
    .put("customAccentEnabled", customAccentEnabled)
    .put("customAccentHue", customAccentHue.toString().toDouble())
    .put("customAccentSaturation", customAccentSaturation.toString().toDouble())
    .put("customAccentLightness", customAccentLightness.toString().toDouble())
    .put("iconStyle", iconStyle.persistedValue)
    .put("iconVibrancy", iconVibrancy.toString().toDouble())
    .put("cardSpacingScale", cardSpacingScale.toString().toDouble())
    .put("dividerAlphaScale", dividerAlphaScale.toString().toDouble())
    .put("fontWeightOffset", fontWeightOffset)
    .put("bounceIntensity", bounceIntensity.toString().toDouble())
    .put("diySnapshot", JSONObject(appearanceJsonCodec.encodeToString(normalized())))
    .put("messageTypography", JSONObject(appearanceJsonCodec.encodeToString(messageTypography.normalized())))

private fun JSONObject.toAppearanceSettings(): AppearanceSettings {
    val base = optJSONObject("diySnapshot")?.let { raw ->
        runCatching { appearanceJsonCodec.decodeFromString<AppearanceSettings>(raw.toString()) }.getOrNull()
    } ?: AppearanceSettings()
    return base.copy(
        skin = optString("skin").takeIf(String::isNotBlank)?.let(AppearanceSkin::fromPersistedValue) ?: base.skin,
        themeMode = optString("themeMode").takeIf(String::isNotBlank)?.let(AppearanceThemeMode::fromPersistedValue) ?: base.themeMode,
        monetEnabled = optBoolean("monetEnabled", base.monetEnabled),
        paletteStyle = optString("paletteStyle").takeIf(String::isNotBlank)?.let(AppearancePaletteStyle::fromPersistedValue) ?: base.paletteStyle,
        accentColor = optString("accentColor").takeIf(String::isNotBlank)?.let(AppearanceAccentColor::fromPersistedValue) ?: base.accentColor,
        pureBlackEnabled = optBoolean("pureBlackEnabled", base.pureBlackEnabled),
        blurEnabled = optBoolean("blurEnabled", base.blurEnabled),
        topBarBlurStyle = optString("topBarBlurStyle").takeIf(String::isNotBlank)?.let(AppearanceTopBarBlurStyle::fromPersistedValue) ?: base.topBarBlurStyle,
        swipeDismissEnabled = optBoolean("swipeDismissEnabled", base.swipeDismissEnabled),
        predictiveBackEnabled = optBoolean("predictiveBackEnabled", base.predictiveBackEnabled),
        interfaceScale = optDoubleOrNull("interfaceScale")?.toFloat() ?: base.interfaceScale,
        fontFamily = optString("fontFamily").takeIf(String::isNotBlank)?.let(AppearanceFontFamily::fromPersistedValue) ?: base.fontFamily,
        glassStyle = optString("glassStyle").takeIf(String::isNotBlank)?.let(AppearanceGlassStyle::fromPersistedValue) ?: base.glassStyle,
        glassOpacityMultiplier = optDoubleOrNull("glassOpacityMultiplier")?.toFloat() ?: base.glassOpacityMultiplier,
        glassBlurMultiplier = optDoubleOrNull("glassBlurMultiplier")?.toFloat() ?: base.glassBlurMultiplier,
        glassRefractionEnabled = optBoolean("glassRefractionEnabled", base.glassRefractionEnabled),
        glassBorderIntensity = optDoubleOrNull("glassBorderIntensity")?.toFloat() ?: base.glassBorderIntensity,
        atmosphereIntensity = optDoubleOrNull("atmosphereIntensity")?.toFloat() ?: base.atmosphereIntensity,
        cornerRadiusScale = optDoubleOrNull("cornerRadiusScale")?.toFloat() ?: base.cornerRadiusScale,
        surfaceShadowEnabled = optBoolean("surfaceShadowEnabled", base.surfaceShadowEnabled),
        performanceMode = optString("performanceMode").takeIf(String::isNotBlank)?.let(AppearancePerformanceMode::fromPersistedValue) ?: base.performanceMode,
        pressFeedbackEnabled = optBoolean("pressFeedbackEnabled", base.pressFeedbackEnabled),
        homeModeSwipeEnabled = optBoolean("homeModeSwipeEnabled", base.homeModeSwipeEnabled),
        homeModeSwipeThresholdDp = optDoubleOrNull("homeModeSwipeThresholdDp")?.toFloat() ?: base.homeModeSwipeThresholdDp,
        customAccentEnabled = optBoolean("customAccentEnabled", base.customAccentEnabled),
        customAccentHue = optDoubleOrNull("customAccentHue")?.toFloat() ?: base.customAccentHue,
        customAccentSaturation = optDoubleOrNull("customAccentSaturation")?.toFloat() ?: base.customAccentSaturation,
        customAccentLightness = optDoubleOrNull("customAccentLightness")?.toFloat() ?: base.customAccentLightness,
        iconStyle = optString("iconStyle").takeIf(String::isNotBlank)?.let(AppearanceIconStyle::fromPersistedValue) ?: base.iconStyle,
        iconVibrancy = optDoubleOrNull("iconVibrancy")?.toFloat() ?: base.iconVibrancy,
        cardSpacingScale = optDoubleOrNull("cardSpacingScale")?.toFloat() ?: base.cardSpacingScale,
        dividerAlphaScale = optDoubleOrNull("dividerAlphaScale")?.toFloat() ?: base.dividerAlphaScale,
        fontWeightOffset = optInt("fontWeightOffset", base.fontWeightOffset),
        bounceIntensity = optDoubleOrNull("bounceIntensity")?.toFloat() ?: base.bounceIntensity,
        messageTypography = optJSONObject("messageTypography")?.toMessageTypographyOrNull() ?: base.messageTypography,
    ).normalized()
}

private fun JSONObject.toMessageTypographyOrNull(): MessageTypographySettings? =
    runCatching { appearanceJsonCodec.decodeFromString<MessageTypographySettings>(toString()).normalized() }.getOrNull()

private val appearanceJsonCodec = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

class AppearanceControlProvider(
    private val storage: SettingsStorage,
) : NexoControlProvider {
    override val providerId = "appearance_settings"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.appearance",
                    title = "外观与字体",
                    category = "设置",
                    summary = "修改皮肤、主题、配色、字体、模糊、手势和界面缩放，并支持完整回滚",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("skin", JSONObject().put("type", "string").put("enum", JSONArray(AppearanceSkin.entries.map { it.persistedValue })))
                                .put("themeMode", JSONObject().put("type", "string").put("enum", JSONArray(listOf("system", "light", "dark"))))
                                .put("monetEnabled", JSONObject().put("type", "boolean"))
                                .put("paletteStyle", JSONObject().put("type", "string"))
                                .put("accentColor", JSONObject().put("type", "string"))
                                .put("pureBlackEnabled", JSONObject().put("type", "boolean"))
                                .put("blurEnabled", JSONObject().put("type", "boolean"))
                                .put("topBarBlurStyle", JSONObject().put("type", "string"))
                                .put("swipeDismissEnabled", JSONObject().put("type", "boolean"))
                                .put("predictiveBackEnabled", JSONObject().put("type", "boolean"))
                                .put("interfaceScale", JSONObject().put("type", "number").put("minimum", 0.79).put("maximum", 1.11))
                                .put("fontFamily", JSONObject().put("type", "string").put("enum", JSONArray(AppearanceFontFamily.entries.map { it.persistedValue })))
                                .put("glassStyle", JSONObject().put("type", "string").put("enum", JSONArray(AppearanceGlassStyle.entries.map { it.persistedValue })))
                                .put("glassOpacityMultiplier", JSONObject().put("type", "number").put("minimum", 0.19).put("maximum", 1.81))
                                .put("glassBlurMultiplier", JSONObject().put("type", "number").put("minimum", 0.0).put("maximum", 2.21))
                                .put("glassRefractionEnabled", JSONObject().put("type", "boolean"))
                                .put("glassBorderIntensity", JSONObject().put("type", "number").put("minimum", 0.0).put("maximum", 2.01))
                                .put("atmosphereIntensity", JSONObject().put("type", "number").put("minimum", 0.0).put("maximum", 1.81))
                                .put("cornerRadiusScale", JSONObject().put("type", "number").put("minimum", 0.54).put("maximum", 1.51))
                                .put("surfaceShadowEnabled", JSONObject().put("type", "boolean"))
                                .put("performanceMode", JSONObject().put("type", "string").put("enum", JSONArray(AppearancePerformanceMode.entries.map { it.persistedValue })))
                                .put("pressFeedbackEnabled", JSONObject().put("type", "boolean"))
                                .put("homeModeSwipeEnabled", JSONObject().put("type", "boolean"))
                                .put("homeModeSwipeThresholdDp", JSONObject().put("type", "number").put("minimum", 31.9).put("maximum", 96.1))
                                .put("customAccentEnabled", JSONObject().put("type", "boolean"))
                                .put("customAccentHue", JSONObject().put("type", "number").put("minimum", 0.0).put("maximum", 360.0))
                                .put("customAccentSaturation", JSONObject().put("type", "number").put("minimum", 0.14).put("maximum", 1.01))
                                .put("customAccentLightness", JSONObject().put("type", "number").put("minimum", 0.24).put("maximum", 0.81))
                                .put("iconStyle", JSONObject().put("type", "string").put("enum", JSONArray(AppearanceIconStyle.entries.map { it.persistedValue })))
                                .put("iconVibrancy", JSONObject().put("type", "number").put("minimum", 0.59).put("maximum", 1.51))
                                .put("cardSpacingScale", JSONObject().put("type", "number").put("minimum", 0.59).put("maximum", 1.61))
                                .put("dividerAlphaScale", JSONObject().put("type", "number").put("minimum", 0.0).put("maximum", 1.81))
                                .put("fontWeightOffset", JSONObject().put("type", "integer").put("minimum", -150).put("maximum", 250))
                                .put("bounceIntensity", JSONObject().put("type", "number").put("minimum", 0.0).put("maximum", 1.61))
                                .put("diySnapshot", JSONObject().put("type", "object"))
                                .put("messageTypography", JSONObject().put("type", "object")),
                        )
                        .put("additionalProperties", false),
                    canRead = true,
                ),
                read = { storage.settings().appearance.toControlJson() },
                rollback = { _, before ->
                    val appearance = before.toAppearanceSettings()
                    storage.setAppearanceSettings(appearance)
                    appearance.toControlJson().put("rolledBack", true)
                },
                execute = { _, parameters ->
                    require(parameters.length() > 0) { "至少指定一个外观设置" }
                    val current = storage.settings().appearance
                    val updated = current.copy(
                        skin = parameters.optString("skin").takeIf(String::isNotBlank)?.let {
                            AppearanceSkin.fromPersistedValue(it)
                        } ?: current.skin,
                        themeMode = parameters.optString("themeMode").takeIf(String::isNotBlank)?.let {
                            AppearanceThemeMode.fromPersistedValue(it)
                        } ?: current.themeMode,
                        monetEnabled = parameters.optBooleanOrNull("monetEnabled") ?: current.monetEnabled,
                        paletteStyle = parameters.optString("paletteStyle").takeIf(String::isNotBlank)?.let {
                            AppearancePaletteStyle.fromPersistedValue(it)
                        } ?: current.paletteStyle,
                        accentColor = parameters.optString("accentColor").takeIf(String::isNotBlank)?.let {
                            AppearanceAccentColor.fromPersistedValue(it)
                        } ?: current.accentColor,
                        pureBlackEnabled = parameters.optBooleanOrNull("pureBlackEnabled") ?: current.pureBlackEnabled,
                        blurEnabled = parameters.optBooleanOrNull("blurEnabled") ?: current.blurEnabled,
                        topBarBlurStyle = parameters.optString("topBarBlurStyle").takeIf(String::isNotBlank)?.let {
                            AppearanceTopBarBlurStyle.fromPersistedValue(it)
                        } ?: current.topBarBlurStyle,
                        swipeDismissEnabled = parameters.optBooleanOrNull("swipeDismissEnabled") ?: current.swipeDismissEnabled,
                        predictiveBackEnabled = parameters.optBooleanOrNull("predictiveBackEnabled") ?: current.predictiveBackEnabled,
                        interfaceScale = parameters.optDoubleOrNull("interfaceScale")?.toFloat()?.let(::normalizeInterfaceScale)
                            ?: current.interfaceScale,
                        fontFamily = parameters.optString("fontFamily").takeIf(String::isNotBlank)?.let {
                            AppearanceFontFamily.fromPersistedValue(it)
                        } ?: current.fontFamily,
                        glassStyle = parameters.optString("glassStyle").takeIf(String::isNotBlank)?.let {
                            AppearanceGlassStyle.fromPersistedValue(it)
                        } ?: current.glassStyle,
                        glassOpacityMultiplier = parameters.optDoubleOrNull("glassOpacityMultiplier")?.toFloat()
                            ?: current.glassOpacityMultiplier,
                        glassBlurMultiplier = parameters.optDoubleOrNull("glassBlurMultiplier")?.toFloat()
                            ?: current.glassBlurMultiplier,
                        glassRefractionEnabled = parameters.optBooleanOrNull("glassRefractionEnabled")
                            ?: current.glassRefractionEnabled,
                        glassBorderIntensity = parameters.optDoubleOrNull("glassBorderIntensity")?.toFloat()
                            ?: current.glassBorderIntensity,
                        atmosphereIntensity = parameters.optDoubleOrNull("atmosphereIntensity")?.toFloat()
                            ?: current.atmosphereIntensity,
                        cornerRadiusScale = parameters.optDoubleOrNull("cornerRadiusScale")?.toFloat()
                            ?: current.cornerRadiusScale,
                        surfaceShadowEnabled = parameters.optBooleanOrNull("surfaceShadowEnabled")
                            ?: current.surfaceShadowEnabled,
                        performanceMode = parameters.optString("performanceMode").takeIf(String::isNotBlank)?.let {
                            AppearancePerformanceMode.fromPersistedValue(it)
                        } ?: current.performanceMode,
                        pressFeedbackEnabled = parameters.optBooleanOrNull("pressFeedbackEnabled")
                            ?: current.pressFeedbackEnabled,
                        homeModeSwipeEnabled = parameters.optBooleanOrNull("homeModeSwipeEnabled")
                            ?: current.homeModeSwipeEnabled,
                        homeModeSwipeThresholdDp = parameters.optDoubleOrNull("homeModeSwipeThresholdDp")?.toFloat()
                            ?: current.homeModeSwipeThresholdDp,
                        customAccentEnabled = parameters.optBooleanOrNull("customAccentEnabled")
                            ?: current.customAccentEnabled,
                        customAccentHue = parameters.optDoubleOrNull("customAccentHue")?.toFloat()
                            ?: current.customAccentHue,
                        customAccentSaturation = parameters.optDoubleOrNull("customAccentSaturation")?.toFloat()
                            ?: current.customAccentSaturation,
                        customAccentLightness = parameters.optDoubleOrNull("customAccentLightness")?.toFloat()
                            ?: current.customAccentLightness,
                        iconStyle = parameters.optString("iconStyle").takeIf(String::isNotBlank)?.let {
                            AppearanceIconStyle.fromPersistedValue(it)
                        } ?: current.iconStyle,
                        iconVibrancy = parameters.optDoubleOrNull("iconVibrancy")?.toFloat()
                            ?: current.iconVibrancy,
                        cardSpacingScale = parameters.optDoubleOrNull("cardSpacingScale")?.toFloat()
                            ?: current.cardSpacingScale,
                        dividerAlphaScale = parameters.optDoubleOrNull("dividerAlphaScale")?.toFloat()
                            ?: current.dividerAlphaScale,
                        fontWeightOffset = if (parameters.has("fontWeightOffset") && !parameters.isNull("fontWeightOffset")) {
                            parameters.getInt("fontWeightOffset")
                        } else {
                            current.fontWeightOffset
                        },
                        bounceIntensity = parameters.optDoubleOrNull("bounceIntensity")?.toFloat()
                            ?: current.bounceIntensity,
                        messageTypography = parameters.optJSONObject("messageTypography")?.toMessageTypographyOrNull()
                            ?: current.messageTypography,
                    ).normalized()
                    storage.setAppearanceSettings(updated)
                    updated.toControlJson()
                },
            ),
        )
    }
}
