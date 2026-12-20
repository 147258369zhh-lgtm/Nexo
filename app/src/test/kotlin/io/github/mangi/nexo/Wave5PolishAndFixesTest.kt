package io.github.mangi.nexo

import io.github.mangi.nexo.agent.network.NexoGlobalTailscaleManager
import io.github.mangi.nexo.agent.terminal.LinuxCapabilityCatalog
import io.github.mangi.nexo.agent.terminal.ProotCommandBuilder
import io.github.mangi.nexo.agent.terminal.RootlessLinuxInstaller
import io.github.mangi.nexo.agent.terminal.UbuntuEnvironmentScripts
import io.github.mangi.nexo.data.model.AppearanceFontFamily
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.AppearanceSkin
import io.github.mangi.nexo.ui.defaultSettingsSearchEntries
import io.github.zhh_lgtm.nexo.ui.foundation.NEXO_COMPOSER_FIXED_CORNER_RADIUS_DP
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoThemeTokens
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Wave5PolishAndFixesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun composerCornerRadiusRemainsFixedAcrossGlobalCardRadiusScale() {
        val compact = resolveNexoThemeTokens(AppearanceSkin.CLASSIC, isDark = false, cornerRadiusScale = 0.55f)
        val normal = resolveNexoThemeTokens(AppearanceSkin.LIQUID_GLASS, isDark = false, cornerRadiusScale = 1.00f)
        val round = resolveNexoThemeTokens(AppearanceSkin.LIQUID_GLASS, isDark = true, cornerRadiusScale = 1.50f)

        assertEquals(NEXO_COMPOSER_FIXED_CORNER_RADIUS_DP, compact.radius.composer.value, 0.001f)
        assertEquals(NEXO_COMPOSER_FIXED_CORNER_RADIUS_DP, normal.radius.composer.value, 0.001f)
        assertEquals(NEXO_COMPOSER_FIXED_CORNER_RADIUS_DP, round.radius.composer.value, 0.001f)
        // Card radius still responds to global slider while composer stays fixed at ~77% (20dp).
        assertTrue(round.radius.card.value > compact.radius.card.value * 2f)
    }

    @Test
    fun defaultFontUsesLegalBundledOppoSansAndLegacyPresetsMigrate() {
        val defaults = AppearanceSettings()
        assertEquals(AppearanceFontFamily.OPPO_SANS, defaults.fontFamily)
        assertEquals(AppearanceFontFamily.OPPO_SANS, AppearanceFontFamily.fromPersistedValue("oppo_sans"))
        assertEquals(AppearanceFontFamily.OPPO_SANS, AppearanceFontFamily.fromPersistedValue("sans_clean_square"))
        assertEquals(AppearanceFontFamily.HARMONYOS_SANS, AppearanceFontFamily.fromPersistedValue("harmonyos_sans"))
        assertEquals(AppearanceFontFamily.HARMONYOS_SANS, AppearanceFontFamily.fromPersistedValue("sans_geometric_std"))
        assertEquals(AppearanceFontFamily.SYSTEM, AppearanceFontFamily.fromPersistedValue("system"))
    }

    @Test
    fun settingsCatalogRemovesMuseAndMovesMetricsToAgentsExtensions() {
        val catalog = defaultSettingsSearchEntries()
        assertTrue(catalog.none { it.title.contains("Muse", ignoreCase = true) })
        assertTrue(catalog.none { it.keywords.contains("muse", ignoreCase = true) })

        val metricsEntry = catalog.firstOrNull { it.title == "运行统计与费用" }
        assertEquals("智能体与扩展", metricsEntry?.group)
    }

    @Test
    fun rootlessProotHardeningAndOcrCliInventoryAreConfigured() {
        val nativeDir = tempFolder.newFolder("jni")
        File(nativeDir, "libproot_exec.so").writeText("")
        File(nativeDir, "libproot_loader.so").writeText("")
        val ws = tempFolder.newFolder("ws")
        val tmp = tempFolder.newFolder("tmp")

        val payload = ProotCommandBuilder.payload(
            rootfsPath = "/data/rootfs",
            command = "echo ok",
            nativeDirectory = nativeDir,
            workspace = "/data/local/ws",
            inputsWorkspace = "/data/local/inputs",
            tempDirectory = File("/data/local/tmp"),
        )
        assertTrue(payload.contains("PROOT_NO_SECCOMP=1"))
        assertTrue(RootlessLinuxInstaller.ROOTLESS_DPKG_CONF.contains("force-unsafe-io"))
        assertTrue(RootlessLinuxInstaller.ROOTLESS_APT_CONF.contains("Acquire::Retries \"4\""))

        val aptScript = UbuntuEnvironmentScripts.aptMirrorScript()
        assertTrue(aptScript.contains("nexo_apt_clear_stale_locks"))
        assertTrue(aptScript.contains("--force-unsafe-io"))
        assertTrue(aptScript.contains("Acquire::Retries=4"))

        assertFalse(LinuxCapabilityCatalog.OCR.isOptional)
        assertFalse("build-essential" in UbuntuEnvironmentScripts.AGENT_PACKAGES)
        assertTrue(
            UbuntuEnvironmentScripts.AGENT_PACKAGES.containsAll(
                listOf("tesseract-ocr", "tesseract-ocr-chi-sim", "poppler-utils", "bat", "fzf", "htop", "nano", "tmux"),
            ),
        )
    }

    @Test
    fun tailscaleDaemonEnvironmentPreservesAndroidCertsAndOptionalProxy() {
        val env = NexoGlobalTailscaleManager.buildDaemonEnvironment(
            stateDirPath = "/data/user/0/app/files/tsnet",
            cacheDirPath = "/data/user/0/app/cache/tsnet-tmp",
            authToken = "tok123",
            authKey = null,
            systemProxyUrl = "http://127.0.0.1:7890",
        )
        assertEquals("/system", env["ANDROID_ROOT"])
        assertEquals("64MiB", env["GOMEMLIMIT"])
        assertEquals("50", env["GOGC"])
        assertTrue(env["SSL_CERT_DIR"].orEmpty().contains("/apex/com.android.conscrypt/cacerts"))
        assertEquals("http://127.0.0.1:7890", env["HTTPS_PROXY"])
        assertTrue(env["NO_PROXY"].orEmpty().contains("127.0.0.1"))
    }
}
