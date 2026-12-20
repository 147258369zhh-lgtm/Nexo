package io.github.mangi.nexo.ui

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.components.LanguagePreference
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.mangi.nexo.ui.navigation.AppRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Direct-access screen for App Language and Navigation Gestures.
 */
@Composable
internal fun LanguageAndGesturesScreen(
    onBack: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onNavigate: (AppRoute) -> Unit = {},
) {
    val appearance = LocalAppearanceSettings.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val saveFailedMessage = stringResource(R.string.appearance_save_failed)

    fun saveAppearance(transform: (AppearanceSettings) -> AppearanceSettings) {
        val pending = AppearanceSettingsRepository.saveAppearanceChange(transform)
        scope.launch {
            try {
                pending.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                NexoNotice.show(context, saveFailedMessage, NexoNotice.SHORT)
            }
        }
    }

    MiuixScaffoldPage(title = "语言与导航手势", onBack = onBack) {
        item(key = "section_language") {
            NexoSettingsSectionTitle(stringResource(R.string.settings_language))
            NexoSettingsGroup {
                LanguagePreference(
                    startAction = { NexoIconTile(NexoIcons.Language, tone = NexoIconTone.MODEL) },
                )
            }
        }
        item(key = "section_navigation_gestures") {
            NexoSettingsSectionTitle(stringResource(R.string.appearance_gesture_group))
            NexoSettingsGroup {
                NexoSettingsSwitchPreference(
                    title = stringResource(R.string.appearance_swipe_dismiss),
                    checked = appearance.swipeDismissEnabled,
                    startAction = { NexoIconTile(NexoIcons.SwipeUp, tone = NexoIconTone.TOOL) },
                    onCheckedChange = { enabled ->
                        saveAppearance { it.copy(swipeDismissEnabled = enabled) }
                    },
                )
                NexoSettingsSwitchPreference(
                    title = stringResource(R.string.appearance_predictive_back),
                    checked = appearance.predictiveBackEnabled,
                    startAction = { NexoIconTile(NexoIcons.SwipeUp, tone = NexoIconTone.AUTOMATION) },
                    onCheckedChange = { enabled ->
                        saveAppearance { it.copy(predictiveBackEnabled = enabled) }
                    },
                )
            }
        }
    }
}
