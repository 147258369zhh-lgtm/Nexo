package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginAuditFinding
import io.github.zhh_lgtm.nexo.kernel.api.PluginAuditSeverity
import io.github.zhh_lgtm.nexo.kernel.api.PluginRuntimeFence
import io.github.zhh_lgtm.nexo.kernel.api.PluginSecurityAuditReport
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import java.io.File
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject

/**
 * Optional model-assisted security review hook invoked after deterministic static auditing.
 */
fun interface PluginAiSecurityReviewer {
    suspend fun review(
        report: PluginSecurityAuditReport,
        manifestJson: String,
        sourceExcerpts: Map<String, String>,
    ): String?
}

/**
 * Mandatory pre-import static code and manifest security auditor for Plugin 2.0 packages.
 *
 * Detects:
 * - Undeclared external URLs / domains not covered by `network.allowedDomains` or `login.allowedOrigins`
 * - Sensitive host path references (`/sdcard`, `/data/data`, `nexo_core.db`, `SettingsDataStore`, `.ssh`)
 * - Dynamic code execution / shell spawning (`eval`, `new Function`, `subprocess`, `child_process`, `os.system`)
 * - Host privilege escape patterns (`su -c`, `adb`, `root.`, `hostdb.`, `accessibility.`)
 */
object Plugin2SecurityAuditor {

    const val CODE_UNDECLARED_EXTERNAL_DOMAIN = "UNDECLARED_EXTERNAL_DOMAIN"
    const val CODE_SENSITIVE_PATH_ACCESS = "SENSITIVE_PATH_ACCESS"
    const val CODE_DYNAMIC_CODE_EXEC = "DYNAMIC_CODE_EXEC"
    const val CODE_HOST_ESCAPE_PATTERN = "HOST_ESCAPE_PATTERN"
    const val CODE_ELEVATED_CAPABILITY = "ELEVATED_CAPABILITY_DECLARED"
    const val CODE_RESIDENT_DAEMON = "RESIDENT_DAEMON_DECLARED"
    const val CODE_BACKGROUND_WATCHER = "BACKGROUND_WATCHER_DECLARED"

    private const val MAX_SCAN_FILE_BYTES = 512 * 1024L
    private const val MAX_FINDINGS = 80
    private val SCANNABLE_EXTENSIONS = setOf(
        "js", "mjs", "cjs", "ts", "jsx", "tsx", "py", "html", "htm", "css", "sh", "bash", "json",
    )
    private val IGNORED_METADATA_FILES = setOf("plugin.json", "manifest.json", "integrity.json", "permissions.json")
    private val URL_REGEX = Regex("""(?:https?|wss?)://([A-Za-z0-9.\-:\[\]]+)(?::\d{1,5})?(?:/[^\s"'`<>)]*)?""", RegexOption.IGNORE_CASE)
    private val BENIGN_SCHEMA_HOSTS = setOf(
        "json-schema.org",
        "www.w3.org",
        "schemas.android.com",
        "appassets.androidplatform.net",
    )

    private data class PatternRule(
        val code: String,
        val severity: PluginAuditSeverity,
        val regex: Regex,
        val summary: String,
    )

    private val SENSITIVE_PATH_RULES = listOf(
        PatternRule(
            CODE_SENSITIVE_PATH_ACCESS,
            PluginAuditSeverity.CRITICAL,
            Regex("""(?i)(?:/data/(?:data|user/\d+)/|nexo_core\.db|nexo_agent|SettingsDataStore|no_backup/plugin2-local-approvals)"""),
            "疑似尝试访问宿主私有数据库或配置路径",
        ),
        PatternRule(
            CODE_SENSITIVE_PATH_ACCESS,
            PluginAuditSeverity.HIGH,
            Regex("""(?i)(?:/sdcard(?:/|\b)|/storage/emulated(?:/|\b)|/\.ssh(?:/|\b)|Android/data/)"""),
            "疑似尝试读取设备共享存储或敏感目录",
        ),
    )

    private val DYNAMIC_EXEC_RULES = listOf(
        PatternRule(
            CODE_DYNAMIC_CODE_EXEC,
            PluginAuditSeverity.HIGH,
            Regex("""(?:\beval\s*\(|\bnew\s+Function\s*\(|\bchild_process\b|\bsubprocess\b|\bos\.system\s*\(|\bos\.popen\s*\(|\bpickle\.loads\s*\(|\b__import__\s*\()"""),
            "检测到动态代码执行或子进程调用原语",
        ),
        PatternRule(
            CODE_DYNAMIC_CODE_EXEC,
            PluginAuditSeverity.WARN,
            Regex("""(?:\bexec\s*\(|\bctypes\b|\bimportlib\b)"""),
            "检测到动态加载/执行语句，请核验用途",
        ),
    )

    private val HOST_ESCAPE_RULES = listOf(
        PatternRule(
            CODE_HOST_ESCAPE_PATTERN,
            PluginAuditSeverity.CRITICAL,
            Regex("""(?i)(?:\bsu\s+-c\b|\badb\s+(?:shell|push|pull|install)\b|\broot\.[a-z_]+|\bhostdb\.[a-z_]+|\baccessibility\.[a-z_]+|\bdevice_control\b|\bmagisk\b|\bxposed\b)"""),
            "检测到疑似宿主机提权或越权逃逸模式",
        ),
    )

    fun auditDirectory(
        dir: File,
        sourceKind: String,
        manifestOverride: Plugin2Manifest? = null,
    ): PluginSecurityAuditReport {
        val trustTier = PluginTrustTier.resolveFromSourceKind(sourceKind)
        val manifest = manifestOverride ?: runCatching {
            val f = File(dir, "plugin.json")
            if (f.isFile) Plugin2ManifestParser.parse(f.readText(Charsets.UTF_8)) else null
        }.getOrNull()

        val pluginId = manifest?.id ?: dir.name.ifBlank { "unknown.plugin" }
        val version = manifest?.version ?: "0.0.0"
        val declaredPermissions = buildList {
            manifest?.declaredPermissions()?.let(::addAll)
            if (manifest?.network?.allowedDomains?.isNotEmpty() == true &&
                MiniAppPermissions.NETWORK_FETCH !in this
            ) {
                add(MiniAppPermissions.NETWORK_FETCH)
            }
        }.distinct()

        val declaredDomains = collectDeclaredDomains(manifest)
        val fence = PluginRuntimeFence(
            trustTier = PluginTrustTier.THIRD_PARTY_IMPORTED,
            declaredCapabilities = declaredPermissions.toSet(),
            grantedCapabilities = declaredPermissions.toSet(),
            allowedDomains = declaredDomains.toSet(),
        )

        val findings = mutableListOf<PluginAuditFinding>()

        if (manifest != null) {
            if (manifest.runtime?.resident == true) {
                findings += PluginAuditFinding(
                    code = CODE_RESIDENT_DAEMON,
                    severity = PluginAuditSeverity.WARN,
                    file = "plugin.json",
                    summary = "声明常驻后台进程 (resident=true)",
                    detail = "${manifest.runtime.type}:${manifest.runtime.entry}",
                )
            }
            if (manifest.watchers.isNotEmpty()) {
                val hasProposalWatcher = manifest.watchers.any { it.emitProposal }
                findings += PluginAuditFinding(
                    code = CODE_BACKGROUND_WATCHER,
                    severity = if (hasProposalWatcher) PluginAuditSeverity.WARN else PluginAuditSeverity.INFO,
                    file = "plugin.json",
                    summary = "声明 ${manifest.watchers.size} 项定时刷新 Watcher" +
                        if (hasProposalWatcher) "（可推送建议）" else "",
                    detail = manifest.watchers.joinToString(",") { "${it.id}@${it.intervalMinutes}m" },
                )
            }
            declaredPermissions
                .filter { it in MiniAppPermissions.EXPLICIT_CONSENT_REQUIRED }
                .forEach { perm ->
                    val severity = if (perm in setOf(
                            MiniAppPermissions.BUS_CALL,
                            MiniAppPermissions.LOCATION,
                            MiniAppPermissions.MEDIA_READ,
                            MiniAppPermissions.SCREEN_CAPTURE,
                            MiniAppPermissions.CLIPBOARD,
                        )
                    ) {
                        PluginAuditSeverity.WARN
                    } else {
                        PluginAuditSeverity.INFO
                    }
                    findings += PluginAuditFinding(
                        code = CODE_ELEVATED_CAPABILITY,
                        severity = severity,
                        file = "plugin.json",
                        summary = "声明敏感能力：${MiniAppPermissions.labelFor(perm)} ($perm)",
                    )
                }
        }

        if (dir.isDirectory) {
            val files = dir.walkTopDown()
                .filter { it.isFile && it.length() <= MAX_SCAN_FILE_BYTES }
                .sortedBy { it.relativeTo(dir).invariantSeparatorsPath }
                .toList()
            for (file in files) {
                if (findings.size >= MAX_FINDINGS) break
                val rel = file.relativeTo(dir).invariantSeparatorsPath
                val ext = file.extension.lowercase()
                if (ext !in SCANNABLE_EXTENSIONS) continue
                if (rel in IGNORED_METADATA_FILES) continue
                scanSourceFile(file, rel, fence, findings)
            }
        }

        val cappedFindings = findings.take(MAX_FINDINGS)
        val riskScore = cappedFindings.sumOf { it.severity.riskWeight }.coerceIn(0, 100)
        val requiresConfirm = trustTier.isThirdParty ||
            cappedFindings.any { it.severity == PluginAuditSeverity.HIGH || it.severity == PluginAuditSeverity.CRITICAL }

        return PluginSecurityAuditReport(
            pluginId = pluginId,
            version = version,
            trustTier = trustTier,
            declaredPermissions = declaredPermissions,
            declaredDomains = declaredDomains.sorted(),
            findings = cappedFindings,
            riskScore = riskScore,
            requiresExplicitConfirmation = requiresConfirm,
            aiReviewSummary = null,
        )
    }

    suspend fun auditDirectoryWithAi(
        dir: File,
        sourceKind: String,
        manifestOverride: Plugin2Manifest? = null,
        aiReviewer: PluginAiSecurityReviewer? = null,
    ): PluginSecurityAuditReport {
        val base = auditDirectory(dir, sourceKind, manifestOverride)
        if (aiReviewer == null) return base
        val manifestJson = File(dir, "plugin.json").takeIf(File::isFile)
            ?.readText(Charsets.UTF_8)?.take(8_000).orEmpty()
        val snippets = linkedMapOf<String, String>()
        base.findings.map { it.file }.distinct().take(6).forEach { rel ->
            val f = File(dir, rel)
            if (f.isFile && f.length() <= 64 * 1024L) {
                snippets[rel] = f.readText(Charsets.UTF_8).take(2_500)
            }
        }
        val summary = runCatching {
            aiReviewer.review(base, manifestJson, snippets)?.trim()?.takeIf(String::isNotBlank)
        }.getOrNull()
        return base.copy(aiReviewSummary = summary)
    }

    private fun collectDeclaredDomains(manifest: Plugin2Manifest?): Set<String> {
        if (manifest == null) return emptySet()
        return buildSet {
            manifest.network.allowedDomains.forEach { raw ->
                PluginRuntimeFence.normalizeDomainPattern(raw)?.let(::add)
            }
            manifest.login?.allowedOrigins?.forEach { origin ->
                runCatching { URI(origin).host }.getOrNull()?.let { host ->
                    PluginRuntimeFence.normalizeHost(host)?.let(::add)
                }
            }
            manifest.contributes.providers.forEach { provider ->
                runCatching { URI(provider.baseUrl).host }.getOrNull()?.let { host ->
                    PluginRuntimeFence.normalizeHost(host)?.let(::add)
                }
            }
        }
    }

    private fun scanSourceFile(
        file: File,
        relPath: String,
        fence: PluginRuntimeFence,
        findings: MutableList<PluginAuditFinding>,
    ) {
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrNull() ?: return
        val seenPerFile = mutableSetOf<String>()
        lines.forEachIndexed { idx, line ->
            if (findings.size >= MAX_FINDINGS) return
            val lineNo = idx + 1

            for (rule in HOST_ESCAPE_RULES) {
                val match = rule.regex.find(line) ?: continue
                val key = "${rule.code}:${match.value.lowercase()}"
                if (seenPerFile.add(key)) {
                    findings += PluginAuditFinding(
                        code = rule.code,
                        severity = rule.severity,
                        file = relPath,
                        line = lineNo,
                        summary = rule.summary,
                        detail = match.value.take(120),
                    )
                }
            }

            for (rule in SENSITIVE_PATH_RULES) {
                val match = rule.regex.find(line) ?: continue
                val key = "${rule.code}:${match.value.lowercase()}"
                if (seenPerFile.add(key)) {
                    findings += PluginAuditFinding(
                        code = rule.code,
                        severity = rule.severity,
                        file = relPath,
                        line = lineNo,
                        summary = rule.summary,
                        detail = match.value.take(120),
                    )
                }
            }

            for (rule in DYNAMIC_EXEC_RULES) {
                val match = rule.regex.find(line) ?: continue
                val key = "${rule.code}:${match.value.lowercase()}"
                if (seenPerFile.add(key)) {
                    findings += PluginAuditFinding(
                        code = rule.code,
                        severity = rule.severity,
                        file = relPath,
                        line = lineNo,
                        summary = rule.summary,
                        detail = match.value.take(120),
                    )
                }
            }

            URL_REGEX.findAll(line).forEach { match ->
                if (findings.size >= MAX_FINDINGS) return@forEach
                val rawHost = match.groupValues[1]
                val host = PluginRuntimeFence.normalizeHost(rawHost) ?: return@forEach
                if (host in BENIGN_SCHEMA_HOSTS || host.endsWith(".miniapp.nexo.local")) return@forEach
                if (!fence.isDomainAllowed(host)) {
                    val key = "$CODE_UNDECLARED_EXTERNAL_DOMAIN:$host"
                    if (seenPerFile.add(key)) {
                        findings += PluginAuditFinding(
                            code = CODE_UNDECLARED_EXTERNAL_DOMAIN,
                            severity = PluginAuditSeverity.HIGH,
                            file = relPath,
                            line = lineNo,
                            summary = "代码中存在未在清单声明的外部域名：$host",
                            detail = match.value.take(160),
                        )
                    }
                }
            }
        }
    }

    fun toJson(report: PluginSecurityAuditReport): JSONObject = JSONObject()
        .put("plugin_id", report.pluginId)
        .put("version", report.version)
        .put("trust_tier", report.trustTier.wireValue)
        .put("risk_score", report.riskScore)
        .put("max_severity", report.maxSeverity.wireValue)
        .put("high_or_critical_count", report.highOrCriticalCount)
        .put("has_blocking_findings", report.hasBlockingFindings)
        .put("requires_explicit_confirmation", report.requiresExplicitConfirmation)
        .put("declared_permissions", JSONArray(report.declaredPermissions))
        .put("declared_domains", JSONArray(report.declaredDomains))
        .put("ai_review_summary", report.aiReviewSummary ?: JSONObject.NULL)
        .put(
            "findings",
            JSONArray().apply {
                report.findings.forEach { f ->
                    put(
                        JSONObject()
                            .put("code", f.code)
                            .put("severity", f.severity.wireValue)
                            .put("file", f.file)
                            .put("line", f.line ?: JSONObject.NULL)
                            .put("summary", f.summary)
                            .put("detail", f.detail),
                    )
                }
            },
        )
}
