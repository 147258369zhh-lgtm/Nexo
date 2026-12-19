package io.github.mangi.nexo.ui.screens.mcp

import io.github.mangi.nexo.agent.mcp.ConnectorAuth
import io.github.mangi.nexo.agent.mcp.ConnectorCatalog
import io.github.mangi.nexo.agent.mcp.ConnectorCatalogEntry
import io.github.mangi.nexo.agent.mcp.McpPresetAuth
import io.github.mangi.nexo.agent.mcp.McpWorkshopPreset
import io.github.mangi.nexo.agent.mcp.McpWorkshopPresets
import io.github.mangi.nexo.agent.mcp.StdioPreset
import io.github.mangi.nexo.agent.mcp.StdioPresets
import io.github.mangi.nexo.agent.connector.CloudDrive115
import io.github.mangi.nexo.agent.connector.CloudDrive123
import io.github.mangi.nexo.agent.connector.CloudDriveReadOnly
import io.github.mangi.nexo.agent.connector.MailDirectory
import io.github.mangi.nexo.agent.connector.MailLogin
import io.github.mangi.nexo.agent.mcp.McpHttpAuthorization
import io.github.mangi.nexo.agent.terminal.LinuxPlaywrightProfile
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Exercises the JVM catalog models only: no Compose, account, repository, discovery or process calls. */
class ConnectorOfflineEvidenceTest {
    @Test
    fun checksMetadataAndEmitsDeterministicEvidenceForEveryId() {
        val entries = ConnectorCatalog.parse(asset(ConnectorCatalog.assetPath))
        val recipes = StdioPresets.parse(asset(StdioPresets.assetPath))
        val mail = MailDirectory.providers.associateBy { it.id }
        // Resolve the existing native classes without constructing the cloud clients.
        val drives = mapOf("pan115" to CloudDrive115::class, "pan123" to CloudDrive123::class)
        check(entries.size == 185 && entries.map { it.category }.distinct().size == 9)
        check(MailDirectory.providers.size == mail.size)
        check(entries.idsWith(ConnectorAuth.COMMAND) == recipes.keys)
        check(entries.idsWith(ConnectorAuth.EMAIL) == mail.keys)
        check(entries.idsWith(ConnectorAuth.CLOUD_DRIVE) == drives.keys)
        check(entries.idsWith(ConnectorAuth.HEADERS) + entries.idsWith(ConnectorAuth.URL_KEY) == credentialNames.keys)
        check(entries.idsWith(ConnectorAuth.PUBLIC) == setOf("aihot"))
        check(entries.idsWith(ConnectorAuth.MANUAL) == setOf("lexiang"))
        check(entries.idsWith(ConnectorAuth.CUSTOM) == setOf("custom"))
        check(McpWorkshopPresets.all.size == McpWorkshopPresets.byId.size)
        check(McpWorkshopPresets.byId.keys.all { id -> entries.any { it.id == id && it.endpoint != null } })

        val rows = entries.sortedBy { it.id }.map { entry ->
            try {
                check(entry.mark.isNotBlank() && entry.mark.length in 1..6 &&
                    entry.mark.none { it.isISOControl() || it == '\uFFFD' }) { "invalid icon mark" }
                check(entry.tint.matches(Regex("#[0-9A-F]{6}"))) { "invalid icon tint" }
                val preset = entry.toRemotePreset()
                val url = entry.endpoint
                if (url != null) check(ConnectorCatalog.isPlainProviderEndpoint(url)) { "invalid catalog HTTPS URL" }
                check(entry.isNonMcp == (entry.id in mail || entry.id in drives)) { "native setup routing mismatch" }
                val install = when (entry.auth) {
                    ConnectorAuth.COMMAND -> {
                        check(url == null && preset == null) { "local recipe must not produce a remote draft" }
                        stdio(entry, recipes.getValue(entry.id))
                    }
                    ConnectorAuth.EMAIL -> {
                        check(url == null && preset == null) { "mail must not produce a remote draft" }
                        val setup = mail.getValue(entry.id)
                        check(setup.imap != setup.smtp && listOf(setup.imap, setup.smtp).all {
                            it.none { char -> char == '/' || char == ':' } && ConnectorCatalog.isPlainProviderEndpoint("https://$it")
                        }) { "invalid mail host metadata" }
                        check(setup.smtpPort in setOf(465, 587) && setup.login.isNotEmpty() &&
                            setup.login.distinct().size == setup.login.size) { "invalid mail setup metadata" }
                        check((entry.id != "outlook_mail") || (setup.login.toList() == listOf(MailLogin.TOKEN)))
                        Install("native_mail", setup.login.joinToString("|") { it.name },
                            "imap=${setup.imap}; smtp=${setup.smtp}:${setup.smtpPort}", "excluded_mail_account")
                    }
                    ConnectorAuth.CLOUD_DRIVE -> {
                        check(url == null && preset == null) { "drive must not produce a remote draft" }
                        val setup = when (entry.id) {
                            "pan115" -> "APP_ID+QR_GRANT"
                            "pan123" -> "CLIENT_ID+CLIENT_SECRET"
                            else -> error("Unknown cloud drive")
                        }
                        val adapter = drives.getValue(entry.id)
                        check(CloudDriveReadOnly::class.java.isAssignableFrom(adapter.java)) { "unexpected cloud drive adapter" }
                        Install("native_drive", setup, "adapter=${adapter.simpleName}", "excluded_drive_account")
                    }
                    ConnectorAuth.MANUAL -> {
                        check(preset == null && url == "https://mcp.lexiang-app.com/mcp")
                        Install("manual_prefill", "MANUAL", "no preset; supply company_from and bearer token", "excluded_manual_setup")
                    }
                    ConnectorAuth.CUSTOM -> {
                        check(preset == null && url == null)
                        Install("custom", "USER_CONFIGURED", "no preset; user supplies connection", "excluded_no_catalog_endpoint")
                    }
                    else -> remote(entry, checkNotNull(preset) { "missing remote preset" })
                }
                listOf(entry.id, entry.category.name, entry.auth.name, install.kind, install.auth, entry.mark, entry.tint,
                    if (url == null) "not_applicable" else "valid_https_syntax", url.orEmpty(), install.details, install.live)
                    .joinToString("\t") { cell ->
                        check(cell.none(Char::isISOControl)) { "invalid evidence cell" }
                        cell
                    }
            } catch (failure: IllegalStateException) {
                throw AssertionError("Nexo connector ${entry.id}: ${failure.message}", failure)
            }
        }
        check(rows.size == 185)
        check(rows.count { it.endsWith("\tcandidate_discovery_only_not_run") } == 1)
        val header = "id\tcategory\tcatalog_auth\tinstall_kind\tsetup_auth\ticon_mark\ticon_tint\turl_check\tcatalog_url\tinstall_metadata\tlive_disposition"
        System.getProperty("nexo.connector.evidence.output")?.let { output ->
            File(output).writeText((listOf(header) + rows).joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        }
    }

    @Test
    fun discoveryCandidateRequiresExactReviewedIdAndEndpointWithoutCredentials() {
        val entries = ConnectorCatalog.parse(asset(ConnectorCatalog.assetPath))
        val publicEntry = entries.single { it.id == "aihot" }
        val publicPreset = requireNotNull(publicEntry.toRemotePreset())
        assertTrue(isDiscoveryCandidate(publicEntry, publicPreset))
        check(!isDiscoveryCandidate(publicEntry.copy(id = "new_public"), publicPreset.copy(id = "new_public")))
        check(!isDiscoveryCandidate(publicEntry.copy(endpoint = "https://unreviewed.invalid/mcp"), publicPreset))
        check(!isDiscoveryCandidate(publicEntry, publicPreset.copy(endpoint = "$AIHOT_ENDPOINT/other")))
        check(!isDiscoveryCandidate(publicEntry, publicPreset.copy(auth = McpPresetAuth.BEARER)))
        check(!isDiscoveryCandidate(publicEntry.copy(auth = ConnectorAuth.URL_KEY), publicPreset))
        val context7 = entries.single { it.id == "context7" }
        val context7Preset = requireNotNull(context7.toRemotePreset())
        check(context7.auth == ConnectorAuth.BEARER && context7Preset.auth == McpPresetAuth.BEARER)
        check(!isDiscoveryCandidate(context7, context7Preset))
    }

    private fun remote(entry: ConnectorCatalogEntry, preset: McpWorkshopPreset): Install {
        val expected = when (entry.auth) {
            ConnectorAuth.OAUTH -> if (entry.id == "tencent_meeting") McpPresetAuth.BEARER else McpPresetAuth.BROWSER_OAUTH
            ConnectorAuth.BEARER -> McpPresetAuth.BEARER
            ConnectorAuth.HEADERS -> McpPresetAuth.HEADERS
            ConnectorAuth.URL_KEY -> McpPresetAuth.URL_KEY
            ConnectorAuth.PUBLIC -> McpPresetAuth.PUBLIC
            else -> error("unexpected remote auth")
        }
        check(entry.endpoint != null && preset.endpoint == entry.endpoint && preset.id == entry.id) { "remote preset identity or URL drift" }
        check(preset.auth == expected && preset.credentialNames == credentialNames[entry.id].orEmpty()) { "remote auth or field names drift" }
        val auth = when (expected) {
            McpPresetAuth.PUBLIC -> McpAuthorizationType.NONE
            McpPresetAuth.BROWSER_OAUTH -> McpAuthorizationType.OAUTH
            McpPresetAuth.BEARER -> McpAuthorizationType.BEARER
            McpPresetAuth.HEADERS -> McpAuthorizationType.HEADERS
            McpPresetAuth.URL_KEY -> McpAuthorizationType.URL_KEY
        }
        val draft = preset.draft()
        checkEmptyDisabledDraft(entry.id, draft)
        check(draft.transportType == McpTransportType.HTTP && draft.url == preset.endpoint &&
            draft.authorizationType == auth && draft.stdioCommand.isEmpty() && draft.stdioArguments.isEmpty()) {
            "remote draft does not match reviewed setup"
        }
        // Pure authorization construction only; no request is built or sent.
        if (auth == McpAuthorizationType.NONE) McpHttpAuthorization.create(draft, null, null)
        else assertThrows("${entry.id}: credentialed draft accepted missing auth", IllegalArgumentException::class.java) {
            McpHttpAuthorization.create(draft, null, null)
        }
        val metadata = buildString {
            append("disabled HTTP draft")
            if (preset.credentialNames.isNotEmpty()) append("; fields=${preset.credentialNames.joinToString(",")}")
            if (entry.id == "tencent_meeting") append("; official personal-token handoff, not DCR")
        }
        val live = when {
            isDiscoveryCandidate(entry, preset) -> "candidate_discovery_only_not_run"
            entry.id == "context7" -> "excluded_nexo_bearer"
            else -> "excluded_credentialed_remote"
        }
        return Install("remote_mcp_draft", draft.authorizationType, metadata, live)
    }

    private fun stdio(entry: ConnectorCatalogEntry, recipe: StdioPreset): Install {
        val projectFixture = "catalog_fixture_project"
        check(recipe.needsProjectId == (entry.id == "apifox")) { "project ID binding drift" }
        if (recipe.needsProjectId) assertThrows(IllegalArgumentException::class.java) { recipe.draft(entry, "debian", "") }
        val playwright = entry.id == "playwright"
        val targets = listOf("debian")
        assertThrows(IllegalArgumentException::class.java) { recipe.draft(entry, "android", "") }
        val expectedArguments = if (playwright) emptyList() else recipe.arguments.map {
            if (it == "--project-id=PROJECT_ID") "--project-id=$projectFixture" else it
        }
        val command = if (playwright) LinuxPlaywrightProfile.COMMAND else recipe.runner
        val auth = if (recipe.environmentNames.isEmpty()) McpAuthorizationType.NONE else McpAuthorizationType.STDIO_ENV
        for (target in targets) {
            val draft = recipe.draft(entry, target, if (recipe.needsProjectId) projectFixture else "")
            checkEmptyDisabledDraft(entry.id, draft)
            check(draft.transportType == McpTransportType.STDIO && draft.authorizationType == auth && draft.url.isEmpty() &&
                draft.linuxBackend == "proot" && draft.executionTarget == target && draft.stdioCommand == command &&
                draft.stdioArguments == expectedArguments) { "STDIO draft drift for $target" }
        }
        val details = buildString {
            append("disabled PRoot/${targets.joinToString("|")}; runner=$command")
            if (playwright) append("; prepared package=${LinuxPlaywrightProfile.PACKAGE}")
            else append("; argv=${recipe.arguments.joinToString(" ")}")
            if (recipe.required.isNotEmpty()) append("; required_env=${recipe.required.joinToString(",")}")
            if (recipe.optional.isNotEmpty()) append("; optional_env=${recipe.optional.joinToString(",")}")
            if (recipe.defaults.isNotEmpty()) append("; default_env=${recipe.defaults.keys.sorted().joinToString(",")}")
        }
        return Install("proot_stdio_recipe", auth, details, "excluded_local_recipe")
    }

    private fun checkEmptyDisabledDraft(id: String, draft: McpServerSetting) {
        check(draft.id == "nexo-mcp-$id" && !draft.enabled && draft.tools.isEmpty() && draft.enabledToolNames.isEmpty() &&
            draft.launchCommand.isEmpty() && draft.workingDirectory.isEmpty() && draft.lastHealthyAt == null &&
            draft.lastCheckedAt == null && draft.lastRefreshedAt == null) { "draft is not inert and undiscovered" }
    }

    private fun isDiscoveryCandidate(entry: ConnectorCatalogEntry, preset: McpWorkshopPreset): Boolean =
        entry.id == "aihot" && preset.id == entry.id && entry.auth == ConnectorAuth.PUBLIC &&
            entry.endpoint == AIHOT_ENDPOINT && preset.endpoint == AIHOT_ENDPOINT && preset.auth == McpPresetAuth.PUBLIC &&
            preset.credentialNames.isEmpty() && preset.draft().authorizationType == McpAuthorizationType.NONE

    private fun List<ConnectorCatalogEntry>.idsWith(auth: ConnectorAuth) = filter { it.auth == auth }.map { it.id }.toSet()

    private fun asset(path: String): String = listOf(File("src/main/assets", path), File("app/src/main/assets", path))
        .first(File::isFile).readText(Charsets.UTF_8)

    private data class Install(val kind: String, val auth: String, val details: String, val live: String)

    private companion object {
        const val AIHOT_ENDPOINT = "https://aihot.news/api/mcp"
        val credentialNames = mapOf(
            "wps365" to listOf("Authorization"), "juhe" to listOf("Authorization"), "wenjuan" to listOf("API-Key"),
            "tuniu" to listOf("apiKey"), "feishu_project" to listOf("X-Mcp-Token"), "modao" to listOf("modao-token"),
            "tianyancha" to listOf("Authorization"),
            "tencent_websearch" to listOf("TENCENTCLOUD_SECRET_ID", "TENCENTCLOUD_SECRET_KEY", "source"),
            "amap" to listOf("key"), "tencent_lbs" to listOf("key"), "baidu_map" to listOf("ak"),
            "patsnap" to listOf("apikey"), "didi" to listOf("key"),
        )
    }
}

