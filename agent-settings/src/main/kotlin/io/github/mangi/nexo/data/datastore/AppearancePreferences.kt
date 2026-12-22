package io.github.mangi.nexo.data.datastore

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.zhh_lgtm.nexo.application.api.AppearanceAccentColor
import io.github.zhh_lgtm.nexo.application.api.AppearanceFontFamily
import io.github.zhh_lgtm.nexo.application.api.AppearanceGlassStyle
import io.github.zhh_lgtm.nexo.application.api.AppearanceIconStyle
import io.github.zhh_lgtm.nexo.application.api.AppearancePaletteStyle
import io.github.zhh_lgtm.nexo.application.api.AppearancePerformanceMode
import io.github.zhh_lgtm.nexo.application.api.AppearanceSettings
import io.github.zhh_lgtm.nexo.application.api.MessageTypographySettings
import io.github.zhh_lgtm.nexo.application.api.AppearanceSkin
import io.github.zhh_lgtm.nexo.application.api.AppearanceThemeMode
import io.github.zhh_lgtm.nexo.application.api.AppearanceTopBarBlurStyle

private val APPEARANCE_THEME_MODE = stringPreferencesKey("appearance_theme_mode")
private val APPEARANCE_SKIN = stringPreferencesKey("appearance_skin")
private val APPEARANCE_MONET_ENABLED = booleanPreferencesKey("appearance_monet_enabled")
private val APPEARANCE_PALETTE_STYLE = stringPreferencesKey("appearance_palette_style")
private val APPEARANCE_ACCENT_COLOR = stringPreferencesKey("appearance_accent_color")
private val APPEARANCE_PURE_BLACK_ENABLED = booleanPreferencesKey("appearance_pure_black_enabled")
private val APPEARANCE_BLUR_ENABLED = booleanPreferencesKey("appearance_blur_enabled")
private val APPEARANCE_TOP_BAR_BLUR_STYLE = stringPreferencesKey("appearance_top_bar_blur_style")
private val APPEARANCE_SWIPE_DISMISS_ENABLED =
    booleanPreferencesKey("appearance_swipe_dismiss_enabled")
private val APPEARANCE_PREDICTIVE_BACK_ENABLED =
    booleanPreferencesKey("appearance_predictive_back_enabled")
private val APPEARANCE_INTERFACE_SCALE = floatPreferencesKey("appearance_interface_scale")
private val APPEARANCE_FONT_FAMILY = stringPreferencesKey("appearance_font_family")
private val APPEARANCE_GLASS_STYLE = stringPreferencesKey("appearance_glass_style")
private val APPEARANCE_GLASS_OPACITY_MULTIPLIER = floatPreferencesKey("appearance_glass_opacity_multiplier")
private val APPEARANCE_GLASS_BLUR_MULTIPLIER = floatPreferencesKey("appearance_glass_blur_multiplier")
private val APPEARANCE_GLASS_REFRACTION_ENABLED = booleanPreferencesKey("appearance_glass_refraction_enabled")
private val APPEARANCE_GLASS_BORDER_INTENSITY = floatPreferencesKey("appearance_glass_border_intensity")
private val APPEARANCE_ATMOSPHERE_INTENSITY = floatPreferencesKey("appearance_atmosphere_intensity")
private val APPEARANCE_CORNER_RADIUS_SCALE = floatPreferencesKey("appearance_corner_radius_scale")
private val APPEARANCE_SURFACE_SHADOW_ENABLED = booleanPreferencesKey("appearance_surface_shadow_enabled")
private val APPEARANCE_PERFORMANCE_MODE = stringPreferencesKey("appearance_performance_mode")
private val APPEARANCE_PRESS_FEEDBACK_ENABLED = booleanPreferencesKey("appearance_press_feedback_enabled")
private val APPEARANCE_HOME_MODE_SWIPE_ENABLED = booleanPreferencesKey("appearance_home_mode_swipe_enabled")
private val APPEARANCE_HOME_MODE_SWIPE_THRESHOLD_DP = floatPreferencesKey("appearance_home_mode_swipe_threshold_dp")
private val APPEARANCE_CUSTOM_ACCENT_ENABLED = booleanPreferencesKey("appearance_custom_accent_enabled")
private val APPEARANCE_CUSTOM_ACCENT_HUE = floatPreferencesKey("appearance_custom_accent_hue")
private val APPEARANCE_CUSTOM_ACCENT_SATURATION = floatPreferencesKey("appearance_custom_accent_saturation")
private val APPEARANCE_CUSTOM_ACCENT_LIGHTNESS = floatPreferencesKey("appearance_custom_accent_lightness")
private val APPEARANCE_ICON_STYLE = stringPreferencesKey("appearance_icon_style")
private val APPEARANCE_ICON_VIBRANCY = floatPreferencesKey("appearance_icon_vibrancy")
private val APPEARANCE_CARD_SPACING_SCALE = floatPreferencesKey("appearance_card_spacing_scale")
private val APPEARANCE_DIVIDER_ALPHA_SCALE = floatPreferencesKey("appearance_divider_alpha_scale")
private val APPEARANCE_FONT_WEIGHT_OFFSET = intPreferencesKey("appearance_font_weight_offset")
private val APPEARANCE_BOUNCE_INTENSITY = floatPreferencesKey("appearance_bounce_intensity")
private val APPEARANCE_DIY_SNAPSHOT_JSON = stringPreferencesKey("appearance_diy_snapshot_v2")
private val MESSAGE_TYPOGRAPHY = stringPreferencesKey("message_typography_v1")
private val APPEARANCE_DEFAULT_SKIN_VERSION = intPreferencesKey("appearance_default_skin_version")

internal class AppearanceJsonCache {
    private var appearanceRaw: String? = null
    private var appearanceDecoded: AppearanceSettings? = null
    private var typographyRaw: String? = null
    private var typographyDecoded: MessageTypographySettings? = null

    @Synchronized
    fun appearance(raw: String): AppearanceSettings? {
        if (appearanceRaw != raw) {
            appearanceRaw = raw
            appearanceDecoded = decodeAppearance(raw)
        }
        return appearanceDecoded
    }

    @Synchronized
    fun typography(raw: String): MessageTypographySettings? {
        if (typographyRaw != raw) {
            typographyRaw = raw
            typographyDecoded = runCatching {
                settingsJson.decodeFromString<MessageTypographySettings>(raw).normalized()
            }.getOrNull()
        }
        return typographyDecoded
    }
}

private fun decodeAppearance(raw: String): AppearanceSettings? {
    val migratedRaw = raw
        .replace("\"iconStyle\":\"GLASS_BADGE\"", "\"iconStyle\":\"DUOTONE\"")
        .replace("\"iconStyle\":\"SOLID_BADGE\"", "\"iconStyle\":\"DUOTONE\"")
        .replace("\"iconStyle\":\"MINIMAL\"", "\"iconStyle\":\"DUOTONE\"")
        .replace("\"iconStyle\":\"DOPAMINE_CLASH\"", "\"iconStyle\":\"CLASSIC_WARM_HARMONY\"")
        .replace("\"iconStyle\":\"NEON_PRISM\"", "\"iconStyle\":\"CLASSIC_CRYSTAL_RELIEF\"")
        .replace("\"iconStyle\":\"CANDY_POP\"", "\"iconStyle\":\"CLASSIC_CRYSTAL_RELIEF\"")
        .replace("\"NOTO_SERIF_SC\"", "\"OPPO_SANS\"")
        .replace("\"FANGSONG_GB2312\"", "\"OPPO_SANS\"")
        .replace("\"KAITI_GB2312\"", "\"OPPO_SANS\"")
        .replace("\"YOUYUAN\"", "\"OPPO_SANS\"")
        .replace("\"HUMANIST\"", "\"HARMONYOS_SANS\"")
        .replace("\"EDITORIAL\"", "\"OPPO_SANS\"")
    return runCatching { settingsJson.decodeFromString<AppearanceSettings>(migratedRaw) }.getOrNull()
}

internal fun Preferences.toAppearanceSettings(cache: AppearanceJsonCache): AppearanceSettings {
    val base = this[APPEARANCE_DIY_SNAPSHOT_JSON]?.let(cache::appearance) ?: AppearanceSettings()
    return base.copy(
        skin = if (this[APPEARANCE_SKIN] == null && (this[APPEARANCE_DEFAULT_SKIN_VERSION] ?: 0) < CURRENT_APPEARANCE_DEFAULT_SKIN_VERSION) {
            AppearanceSkin.CLASSIC
        } else AppearanceSkin.fromPersistedValue(this[APPEARANCE_SKIN] ?: base.skin.persistedValue),
        themeMode = AppearanceThemeMode.fromPersistedValue(this[APPEARANCE_THEME_MODE] ?: base.themeMode.persistedValue),
        monetEnabled = this[APPEARANCE_MONET_ENABLED] ?: base.monetEnabled,
        paletteStyle = AppearancePaletteStyle.fromPersistedValue(this[APPEARANCE_PALETTE_STYLE] ?: base.paletteStyle.persistedValue),
        accentColor = AppearanceAccentColor.fromPersistedValue(this[APPEARANCE_ACCENT_COLOR] ?: base.accentColor.persistedValue),
        pureBlackEnabled = this[APPEARANCE_PURE_BLACK_ENABLED] ?: base.pureBlackEnabled,
        blurEnabled = this[APPEARANCE_BLUR_ENABLED] ?: base.blurEnabled,
        topBarBlurStyle = AppearanceTopBarBlurStyle.fromPersistedValue(
            this[APPEARANCE_TOP_BAR_BLUR_STYLE] ?: base.topBarBlurStyle.persistedValue,
        ),
        swipeDismissEnabled = this[APPEARANCE_SWIPE_DISMISS_ENABLED] ?: base.swipeDismissEnabled,
        predictiveBackEnabled = this[APPEARANCE_PREDICTIVE_BACK_ENABLED] ?: base.predictiveBackEnabled,
        interfaceScale = this[APPEARANCE_INTERFACE_SCALE] ?: base.interfaceScale,
        fontFamily = AppearanceFontFamily.fromPersistedValue(this[APPEARANCE_FONT_FAMILY] ?: base.fontFamily.persistedValue),
        glassStyle = AppearanceGlassStyle.fromPersistedValue(this[APPEARANCE_GLASS_STYLE] ?: base.glassStyle.persistedValue),
        glassOpacityMultiplier = this[APPEARANCE_GLASS_OPACITY_MULTIPLIER] ?: base.glassOpacityMultiplier,
        glassBlurMultiplier = this[APPEARANCE_GLASS_BLUR_MULTIPLIER] ?: base.glassBlurMultiplier,
        glassRefractionEnabled = this[APPEARANCE_GLASS_REFRACTION_ENABLED] ?: base.glassRefractionEnabled,
        glassBorderIntensity = this[APPEARANCE_GLASS_BORDER_INTENSITY] ?: base.glassBorderIntensity,
        atmosphereIntensity = this[APPEARANCE_ATMOSPHERE_INTENSITY] ?: base.atmosphereIntensity,
        cornerRadiusScale = this[APPEARANCE_CORNER_RADIUS_SCALE] ?: base.cornerRadiusScale,
        surfaceShadowEnabled = this[APPEARANCE_SURFACE_SHADOW_ENABLED] ?: base.surfaceShadowEnabled,
        performanceMode = AppearancePerformanceMode.fromPersistedValue(this[APPEARANCE_PERFORMANCE_MODE] ?: base.performanceMode.persistedValue),
        pressFeedbackEnabled = this[APPEARANCE_PRESS_FEEDBACK_ENABLED] ?: base.pressFeedbackEnabled,
        homeModeSwipeEnabled = this[APPEARANCE_HOME_MODE_SWIPE_ENABLED] ?: base.homeModeSwipeEnabled,
        homeModeSwipeThresholdDp = this[APPEARANCE_HOME_MODE_SWIPE_THRESHOLD_DP] ?: base.homeModeSwipeThresholdDp,
        customAccentEnabled = this[APPEARANCE_CUSTOM_ACCENT_ENABLED] ?: base.customAccentEnabled,
        customAccentHue = this[APPEARANCE_CUSTOM_ACCENT_HUE] ?: base.customAccentHue,
        customAccentSaturation = this[APPEARANCE_CUSTOM_ACCENT_SATURATION] ?: base.customAccentSaturation,
        customAccentLightness = this[APPEARANCE_CUSTOM_ACCENT_LIGHTNESS] ?: base.customAccentLightness,
        iconStyle = AppearanceIconStyle.fromPersistedValue(this[APPEARANCE_ICON_STYLE] ?: base.iconStyle.persistedValue),
        iconVibrancy = this[APPEARANCE_ICON_VIBRANCY] ?: base.iconVibrancy,
        cardSpacingScale = this[APPEARANCE_CARD_SPACING_SCALE] ?: base.cardSpacingScale,
        dividerAlphaScale = this[APPEARANCE_DIVIDER_ALPHA_SCALE] ?: base.dividerAlphaScale,
        fontWeightOffset = this[APPEARANCE_FONT_WEIGHT_OFFSET] ?: base.fontWeightOffset,
        bounceIntensity = this[APPEARANCE_BOUNCE_INTENSITY] ?: base.bounceIntensity,
        messageTypography = this[MESSAGE_TYPOGRAPHY]?.let(cache::typography) ?: base.messageTypography,
    ).normalized()
}

internal fun MutablePreferences.putAppearance(settings: AppearanceSettings) {
    val normalized = settings.normalized()
    this[APPEARANCE_DIY_SNAPSHOT_JSON] = settingsJson.encodeToString(normalized)
    this[APPEARANCE_SKIN] = normalized.skin.persistedValue
    this[APPEARANCE_THEME_MODE] = normalized.themeMode.persistedValue
    this[APPEARANCE_MONET_ENABLED] = normalized.monetEnabled
    this[APPEARANCE_PALETTE_STYLE] = normalized.paletteStyle.persistedValue
    this[APPEARANCE_ACCENT_COLOR] = normalized.accentColor.persistedValue
    this[APPEARANCE_PURE_BLACK_ENABLED] = normalized.pureBlackEnabled
    this[APPEARANCE_BLUR_ENABLED] = normalized.blurEnabled
    this[APPEARANCE_TOP_BAR_BLUR_STYLE] = normalized.topBarBlurStyle.persistedValue
    this[APPEARANCE_SWIPE_DISMISS_ENABLED] = normalized.swipeDismissEnabled
    this[APPEARANCE_PREDICTIVE_BACK_ENABLED] = normalized.predictiveBackEnabled
    this[APPEARANCE_INTERFACE_SCALE] = normalized.interfaceScale
    this[APPEARANCE_FONT_FAMILY] = normalized.fontFamily.persistedValue
    this[APPEARANCE_GLASS_STYLE] = normalized.glassStyle.persistedValue
    this[APPEARANCE_GLASS_OPACITY_MULTIPLIER] = normalized.glassOpacityMultiplier
    this[APPEARANCE_GLASS_BLUR_MULTIPLIER] = normalized.glassBlurMultiplier
    this[APPEARANCE_GLASS_REFRACTION_ENABLED] = normalized.glassRefractionEnabled
    this[APPEARANCE_GLASS_BORDER_INTENSITY] = normalized.glassBorderIntensity
    this[APPEARANCE_ATMOSPHERE_INTENSITY] = normalized.atmosphereIntensity
    this[APPEARANCE_CORNER_RADIUS_SCALE] = normalized.cornerRadiusScale
    this[APPEARANCE_SURFACE_SHADOW_ENABLED] = normalized.surfaceShadowEnabled
    this[APPEARANCE_PERFORMANCE_MODE] = normalized.performanceMode.persistedValue
    this[APPEARANCE_PRESS_FEEDBACK_ENABLED] = normalized.pressFeedbackEnabled
    this[APPEARANCE_HOME_MODE_SWIPE_ENABLED] = normalized.homeModeSwipeEnabled
    this[APPEARANCE_HOME_MODE_SWIPE_THRESHOLD_DP] = normalized.homeModeSwipeThresholdDp
    this[APPEARANCE_CUSTOM_ACCENT_ENABLED] = normalized.customAccentEnabled
    this[APPEARANCE_CUSTOM_ACCENT_HUE] = normalized.customAccentHue
    this[APPEARANCE_CUSTOM_ACCENT_SATURATION] = normalized.customAccentSaturation
    this[APPEARANCE_CUSTOM_ACCENT_LIGHTNESS] = normalized.customAccentLightness
    this[APPEARANCE_ICON_STYLE] = normalized.iconStyle.persistedValue
    this[APPEARANCE_ICON_VIBRANCY] = normalized.iconVibrancy
    this[APPEARANCE_CARD_SPACING_SCALE] = normalized.cardSpacingScale
    this[APPEARANCE_DIVIDER_ALPHA_SCALE] = normalized.dividerAlphaScale
    this[APPEARANCE_FONT_WEIGHT_OFFSET] = normalized.fontWeightOffset
    this[APPEARANCE_BOUNCE_INTENSITY] = normalized.bounceIntensity
    this[MESSAGE_TYPOGRAPHY] = settingsJson.encodeToString(normalized.messageTypography.normalized())
    this[APPEARANCE_DEFAULT_SKIN_VERSION] = CURRENT_APPEARANCE_DEFAULT_SKIN_VERSION
}

private const val CURRENT_APPEARANCE_DEFAULT_SKIN_VERSION = 2
