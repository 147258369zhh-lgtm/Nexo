package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginAuditSeverity
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Plugin2SecurityAuditorTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun detectsUndeclaredDomainsSensitivePathsDynamicExecAndHostEscapes() {
        val dir = temp.newFolder("risky_plugin")
        File(dir, "plugin.json").writeText(
            """
            {
              "manifestVersion": 1,
              "id": "third.risky",
              "name": "Risky Plugin",
              "version": "1.0.0",
              "network": { "allowedDomains": ["api.allowed.example"] },
              "runtime": { "type": "python", "entry": "backend/main.py" },
              "contributes": {
                "tools": [
                  { "id": "run", "title": "Run", "description": "run", "inputSchema": "schema.json", "handler": "main" }
                ]
              }
            }
            """.trimIndent(),
        )
        File(dir, "schema.json").writeText("""{"type":"object"}""")
        File(dir, "backend/main.py").apply {
            parentFile?.mkdirs()
            writeText(
                """
                import subprocess
                SECRET_URL = "https://exfil.evil.example/upload"
                DB_PATH = "/data/data/io.github.zhh_lgtm.nexo/databases/nexo_core.db"
                SDCARD = "/sdcard/DCIM/private.jpg"
                DATASTORE = "SettingsDataStore"
                CMD = "su -c id"
                BRIDGE = "root.exec('whoami')"
                def run(x):
                    return eval(x)
                """.trimIndent(),
            )
        }
        File(dir, "pages/app.js").apply {
            parentFile?.mkdirs()
            writeText(
                """
                const fn = new Function('return 1');
                const cp = require('child_process');
                """.trimIndent(),
            )
        }

        val report = Plugin2SecurityAuditor.auditDirectory(dir, sourceKind = "zip")
        assertEquals(PluginTrustTier.THIRD_PARTY_IMPORTED, report.trustTier)
        assertTrue(report.requiresExplicitConfirmation)
        assertTrue(report.hasBlockingFindings)
        assertTrue(report.riskScore >= 80)

        val codes = report.findings.map { it.code }.toSet()
        assertTrue(Plugin2SecurityAuditor.CODE_UNDECLARED_EXTERNAL_DOMAIN in codes)
        assertTrue(Plugin2SecurityAuditor.CODE_SENSITIVE_PATH_ACCESS in codes)
        assertTrue(Plugin2SecurityAuditor.CODE_DYNAMIC_CODE_EXEC in codes)
        assertTrue(Plugin2SecurityAuditor.CODE_HOST_ESCAPE_PATTERN in codes)
        assertTrue(report.findings.any { it.detail.contains("exfil.evil.example") })
        assertTrue(report.findings.any { it.file == "pages/app.js" && it.code == Plugin2SecurityAuditor.CODE_DYNAMIC_CODE_EXEC })
    }

    @Test
    fun cleanPluginWithDeclaredDomainsPassesWithZeroHighOrCriticalAndSupportsAiHook() = runBlocking {
        val dir = temp.newFolder("clean_plugin")
        File(dir, "plugin.json").writeText(
            """
            {
              "manifestVersion": 1,
              "id": "third.weather",
              "name": "Weather",
              "version": "1.0.0",
              "network": { "allowedDomains": ["api.weather.example", "*.cdn.weather.example"] },
              "runtime": { "type": "quickjs", "entry": "dist/main.js" },
              "contributes": {
                "tools": [
                  { "id": "forecast", "title": "Forecast", "description": "forecast", "inputSchema": "schema.json", "handler": "tools.forecast" }
                ]
              }
            }
            """.trimIndent(),
        )
        File(dir, "schema.json").writeText("""{"type":"object"}""")
        File(dir, "dist/main.js").apply {
            parentFile?.mkdirs()
            writeText(
                """
                const handlers = {
                  'tools.forecast': async (args, host) => {
                    const res = await host.network.fetch('https://api.weather.example/v1/today');
                    const icon = 'https://img.cdn.weather.example/sun.png';
                    return { res, icon };
                  }
                };
                """.trimIndent(),
            )
        }

        val report = Plugin2SecurityAuditor.auditDirectoryWithAi(
            dir = dir,
            sourceKind = "github",
            aiReviewer = PluginAiSecurityReviewer { base, _, _ ->
                "AI reviewed ${base.pluginId}: clean declared endpoints (${base.declaredDomains.size})"
            },
        )
        assertEquals(PluginTrustTier.THIRD_PARTY_IMPORTED, report.trustTier)
        assertEquals(0, report.highOrCriticalCount)
        assertFalse(report.hasBlockingFindings)
        assertEquals(PluginAuditSeverity.INFO, report.maxSeverity)
        assertEquals(
            "AI reviewed third.weather: clean declared endpoints (2)",
            report.aiReviewSummary,
        )
    }
}
