buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        // 内置 Kotlin 与 Compose 编译插件共用版本目录，避免编译器版本不一致。
        classpath(libs.kotlin.gradle.plugin)
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
}

abstract class CheckNexoArchitecture : org.gradle.api.DefaultTask() {
    @get:org.gradle.api.tasks.InputFiles
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val sourceFiles: org.gradle.api.file.ConfigurableFileCollection

    @get:org.gradle.api.tasks.InputFiles
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val featureFiles: org.gradle.api.file.ConfigurableFileCollection

    @get:org.gradle.api.tasks.InputFiles
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val platformFiles: org.gradle.api.file.ConfigurableFileCollection

    @get:org.gradle.api.tasks.InputFiles
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val presentationFiles: org.gradle.api.file.ConfigurableFileCollection

    @get:org.gradle.api.tasks.InputFiles
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val moduleBuildFiles: org.gradle.api.file.ConfigurableFileCollection

    @get:org.gradle.api.tasks.InputDirectory
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val appSourceRoot: org.gradle.api.file.DirectoryProperty

    @get:org.gradle.api.tasks.InputDirectory
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val metricsSourceRoot: org.gradle.api.file.DirectoryProperty

    @get:org.gradle.api.tasks.InputDirectory
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val metricsStoreSourceRoot: org.gradle.api.file.DirectoryProperty

    @get:org.gradle.api.tasks.InputFiles
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val allMainKotlinFiles: org.gradle.api.file.ConfigurableFileCollection

    @get:org.gradle.api.tasks.InputFiles
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val otherKotlinSources: org.gradle.api.file.ConfigurableFileCollection

    @get:org.gradle.api.tasks.InputFile
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val appManifestFile: org.gradle.api.file.RegularFileProperty

    @get:org.gradle.api.tasks.InputFile
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val processOwnershipFile: org.gradle.api.file.RegularFileProperty

    @get:org.gradle.api.tasks.InputFiles
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val retiredSurfaceGuardFiles: org.gradle.api.file.ConfigurableFileCollection

    @get:org.gradle.api.tasks.InputFile
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val oversizeBaselineFile: org.gradle.api.file.RegularFileProperty

    @get:org.gradle.api.tasks.InputFile
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val scopeBaselineFile: org.gradle.api.file.RegularFileProperty

    @get:org.gradle.api.tasks.InputFile
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val dataAgentBaselineFile: org.gradle.api.file.RegularFileProperty

    @get:org.gradle.api.tasks.InputFile
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val uiStorageBaselineFile: org.gradle.api.file.RegularFileProperty

    companion object {
        val moduleDependencyPolicy = mapOf(
            "app" to setOf(
                "kernel-api", "application-api", "run-metrics", "ui-metrics", "ui-foundation", "ui-plugins",
                "metrics-store", "media-store", "core-store", "agent-runtime-host", "system-hooks", "data-database", "core-runtime", "backup-store", "agent-automation",
                "ui-chat", "ui-settings", "ui-markdown", "ui-providers", "ui-automation", "ui-terminal", "ui-capabilities", "ui-browser", "agent-memory",
                "agent-voice", "agent-workspace", "agent-run", "agent-approval", "tool-permissions", "agent-android", "agent-browser",
                "agent-model", "agent-gateway", "agent-workflow", "agent-subagent", "agent-local-model", "agent-settings", "agent-knowledge", "agent-control", "agent-meeting", "agent-capability", "agent-voice-android", "agent-runtime-core", "agent-skill", "agent-plugin2", "agent-a2a", "agent-mcp", "agent-device", "agent-terminal", "agent-web", "agent-context", "agent-connector", "agent-accessibility", "agent-network", "agent-media", "agent-projects", "agent-roleplay", "a2a-store", "agent-phone", "agent-cloud", "agent-learning", "agent-tasks", "agent-virtualdisplay", "agent-cli", "plugin-runtime",
            ),
            "kernel-api" to emptySet(),
            "application-api" to setOf("kernel-api"),
            "run-metrics" to emptySet(),
            "metrics-store" to setOf("run-metrics"),
            "media-store" to emptySet(),
            "core-store" to setOf("core-runtime", "application-api"),
            "agent-runtime-host" to setOf("agent-runtime-core", "core-runtime", "data-database", "agent-media", "backup-store", "agent-control", "agent-workflow"),
            "system-hooks" to setOf("kernel-api", "agent-runtime-core", "agent-android", "core-runtime", "agent-model", "agent-accessibility", "agent-phone", "agent-virtualdisplay", "agent-media"),
            "data-database" to setOf("kernel-api", "core-store", "metrics-store", "agent-automation", "agent-learning", "agent-skill", "core-runtime", "agent-knowledge", "agent-runtime-core", "agent-run", "media-store", "agent-projects", "a2a-store", "agent-roleplay", "agent-workflow"),
            "core-runtime" to setOf("kernel-api", "agent-android"),
            "backup-store" to setOf("kernel-api", "application-api", "core-store", "agent-settings", "agent-learning", "agent-roleplay"),
            "agent-automation" to setOf("kernel-api", "agent-memory"),
            "tool-permissions" to emptySet(),
            "agent-memory" to emptySet(),
            "agent-voice" to setOf("application-api"),
            "agent-workspace" to setOf("application-api"),
            "agent-run" to setOf("kernel-api"),
            "agent-approval" to setOf("kernel-api", "tool-permissions"),
            "agent-android" to emptySet(),
            "agent-browser" to setOf("agent-android", "agent-run", "core-runtime"),
            "agent-model" to setOf("application-api", "run-metrics", "core-store", "agent-approval", "agent-run", "agent-network"),
            "agent-gateway" to setOf("agent-model"),
            "agent-workflow" to setOf("agent-run", "agent-model"),
            "agent-subagent" to setOf("agent-run", "agent-model"),
            "agent-local-model" to setOf("agent-model", "agent-run", "agent-network", "agent-runtime-core", "core-runtime"),
            "agent-settings" to setOf("agent-model", "agent-voice-android", "agent-web", "agent-cloud", "agent-subagent"),
            "agent-knowledge" to setOf("agent-learning", "agent-terminal", "agent-model", "agent-network"),
            "agent-control" to setOf("application-api", "agent-runtime-core", "agent-capability", "agent-connector", "agent-run", "agent-settings", "agent-learning", "agent-subagent", "agent-local-model", "agent-media"),
            "agent-meeting" to setOf("agent-automation", "agent-runtime-core", "agent-subagent", "agent-media", "agent-settings"),
            "agent-capability" to setOf("agent-model", "agent-skill", "agent-mcp", "agent-connector", "tool-permissions", "agent-network", "agent-device", "core-runtime", "agent-a2a", "agent-workflow"),
            "agent-voice-android" to setOf("agent-voice", "agent-model", "agent-cloud", "core-runtime", "agent-media"),
            "agent-runtime-core" to setOf("agent-run", "agent-model", "agent-approval", "agent-media", "agent-workflow", "agent-browser", "agent-terminal", "agent-cloud", "agent-subagent", "core-runtime"),
            "agent-skill" to setOf("agent-model", "core-runtime", "agent-learning", "agent-runtime-core", "agent-terminal"),
            "agent-plugin2" to setOf("agent-model", "plugin-runtime", "agent-terminal", "agent-skill", "core-runtime", "agent-web", "agent-media", "agent-network"),
            "agent-a2a" to setOf("agent-model", "agent-approval", "agent-network", "agent-runtime-core", "a2a-store"),
            "agent-mcp" to setOf("agent-model", "agent-approval", "agent-network", "agent-terminal"),
            "agent-device" to setOf("kernel-api", "core-runtime", "agent-run"),
            "agent-terminal" to setOf("agent-workspace", "core-runtime", "agent-model", "agent-device", "agent-network"),
            "agent-web" to setOf("agent-run"),
            "agent-context" to setOf("agent-model", "agent-memory", "agent-roleplay"),
            "agent-connector" to setOf("agent-web", "agent-run", "agent-network", "core-runtime"),
            "agent-accessibility" to setOf("core-runtime"),
            "agent-network" to setOf("core-runtime", "agent-browser", "agent-run"),
            "a2a-store" to setOf("core-runtime"),
            "agent-roleplay" to setOf("core-store", "agent-memory"),
            "agent-projects" to setOf("core-store", "agent-workspace", "agent-run"),
            "agent-media" to setOf("agent-model", "media-store", "agent-workspace"),
            "agent-phone" to setOf("agent-context", "agent-device", "core-runtime", "agent-runtime-core", "agent-terminal", "agent-virtualdisplay", "agent-accessibility", "agent-media", "agent-model"),
            "agent-cloud" to setOf("agent-model", "agent-media", "agent-terminal"),
            "agent-learning" to setOf("agent-memory", "agent-model", "kernel-api"),
            "agent-tasks" to setOf("agent-automation", "core-runtime", "agent-run", "agent-approval", "agent-a2a", "core-store"),
            "agent-virtualdisplay" to setOf("kernel-api", "core-runtime", "agent-device", "agent-terminal", "agent-accessibility", "agent-run"),
            "agent-cli" to setOf("kernel-api", "agent-memory", "agent-media", "agent-approval", "agent-run"),
            "plugin-runtime" to emptySet(),
            "ui-foundation" to setOf("application-api"),
            "ui-settings" to setOf("application-api", "ui-foundation"),
            "ui-chat" to setOf("ui-foundation"),
            "ui-markdown" to emptySet(),
            "ui-metrics" to setOf("run-metrics", "ui-foundation"),
            "ui-plugins" to setOf("ui-foundation"),
            "ui-providers" to setOf("ui-foundation"),
            "ui-automation" to setOf("ui-foundation"),
            "ui-terminal" to setOf("application-api", "ui-foundation"),
            "ui-capabilities" to setOf("ui-foundation"),
            "ui-browser" to setOf("ui-foundation"),
        )
    }

    @get:org.gradle.api.tasks.Internal
    abstract val repoRootDir: org.gradle.api.file.DirectoryProperty

    private fun stripKotlinStringsAndComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            val next = if (i + 1 < n) source[i + 1] else '\u0000'
            when {
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < n && source[i] != '\n') i++
                }
                c == '/' && next == '*' -> {
                    var depth = 1
                    i += 2
                    while (i < n && depth > 0) {
                        if (source[i] == '/' && i + 1 < n && source[i + 1] == '*') {
                            depth++
                            i += 2
                        } else if (source[i] == '*' && i + 1 < n && source[i + 1] == '/') {
                            depth--
                            i += 2
                        } else {
                            if (source[i] == '\n') out.append('\n')
                            i++
                        }
                    }
                }
                c == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"' -> {
                    i += 3
                    out.append("   ")
                    while (i < n) {
                        if (source[i] == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"') {
                            while (i + 3 < n && source[i + 3] == '"') i++
                            i += 3
                            break
                        }
                        if (source[i] == '\n') out.append('\n')
                        i++
                    }
                }
                c == '"' -> {
                    i++
                    out.append(' ')
                    while (i < n) {
                        if (source[i] == '\\' && i + 1 < n) {
                            i += 2
                        } else if (source[i] == '"') {
                            i++
                            break
                        } else {
                            if (source[i] == '\n') out.append('\n')
                            i++
                        }
                    }
                }
                c == '\'' -> {
                    i++
                    out.append(' ')
                    while (i < n) {
                        if (source[i] == '\\' && i + 1 < n) {
                            i += 2
                        } else if (source[i] == '\'') {
                            i++
                            break
                        } else {
                            if (source[i] == '\n') out.append('\n')
                            i++
                        }
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun parseRatchetBaseline(file: java.io.File): Map<String, Int> {
        check(file.isFile) { "Missing architecture ratchet baseline: ${file.absolutePath}" }
        val entries = linkedMapOf<String, Int>()
        file.readLines().forEachIndexed { index, raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachIndexed
            val eq = trimmed.lastIndexOf('=')
            check(eq > 0 && eq < trimmed.length - 1) {
                "Invalid baseline entry at ${file.name}:${index + 1}: $raw"
            }
            val key = trimmed.substring(0, eq).trim()
            val limit = trimmed.substring(eq + 1).trim().toIntOrNull()
            check(limit != null && limit >= 0) {
                "Invalid numeric baseline limit at ${file.name}:${index + 1}: $raw"
            }
            check(entries.put(key, limit) == null) {
                "Duplicate baseline entry at ${file.name}:${index + 1}: $key"
            }
        }
        return entries
    }

    @org.gradle.api.tasks.TaskAction
    fun checkArchitecture() {
        val expectedModules = moduleDependencyPolicy.keys
        val buildFilesByModule = moduleBuildFiles.files.associateBy { it.parentFile.name }
        val declaredModules = buildFilesByModule.keys
        check(declaredModules == expectedModules) {
            "Architecture policy must cover every Gradle module. " +
                "Missing=${(declaredModules - expectedModules).sorted()}, " +
                "unknown=${(expectedModules - declaredModules).sorted()}"
        }
        val projectDependency = Regex("""project\s*\(\s*":([^"]+)"\s*\)""")
        val dependencyViolations = expectedModules.sorted().flatMap { module ->
            val actual = projectDependency.findAll(buildFilesByModule.getValue(module).readText())
                .map { it.groupValues[1] }
                .toSet()
            val allowed = moduleDependencyPolicy.getValue(module)
            if (actual == allowed) emptyList() else listOf(
                "$module: declared project dependencies ${actual.sorted()} do not match " +
                    "the architecture policy ${allowed.sorted()}"
            )
        }
        check(dependencyViolations.isEmpty()) {
            "Gradle module dependency policy violated:\n${dependencyViolations.joinToString("\n")}"
        }

        val forbiddenPrefixes = listOf(
            "android.",
            "androidx.",
            "io.github.mangi.nexo.",
            "top.yukonga.miuix.",
        )
        val violations = sourceFiles.files.asSequence()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                file.readLines().asSequence().mapIndexedNotNull { index, line ->
                    val imported = line.trim().removePrefix("import ").takeIf { line.trim().startsWith("import ") }
                    if (imported != null && forbiddenPrefixes.any(imported::startsWith)) {
                        "${file.absolutePath}:${index + 1}: $imported"
                    } else {
                        null
                    }
                }
            }
            .toList()
        check(violations.isEmpty()) {
            "Nexo API modules contain forbidden dependencies:\n${violations.joinToString("\n")}"
        }

        val hostReference = Regex("""\b(?:io\.github\.mangi\.(?:nexo|eta)|android|androidx|top\.yukonga\.miuix)\.""")
        val directProject = Regex("""\bproject\s*\(\s*":([^"\s]+)"\s*\)""")
        val permittedProjects = mapOf(
            "agent-memory" to emptySet<String>(),
            "agent-voice" to setOf("application-api"),
            "agent-workspace" to setOf("application-api"),
            "agent-run" to setOf("kernel-api"),
            "agent-approval" to setOf("kernel-api", "tool-permissions"),
            "tool-permissions" to emptySet<String>(),
        )
        val featureViolations = featureFiles.files.flatMap { file ->
            if (file.name == "build.gradle.kts") {
                val allowed = permittedProjects.getValue(file.parentFile.name)
                directProject.findAll(file.readText()).map { it.groupValues[1] }.filterNot { it in allowed }
                    .map { "${file.parentFile.name}: invalid project dependency $it" }.toList()
            } else {
                file.readLines().mapIndexedNotNull { index, line ->
                    val code = line.trim()
                    if (hostReference.containsMatchIn(code) &&
                        (code.startsWith("import ") || code.startsWith("package "))) {
                        "${file.absolutePath}:${index + 1}: $code"
                    } else null
                }
            }
        }
        check(featureViolations.isEmpty()) {
            "Nexo feature cores must not depend on host/platform code or unapproved modules:\n" +
                featureViolations.joinToString("\n")
        }
        val presentationReference = Regex("""\bio\.github\.(?:mangi|zhh_lgtm)\.nexo\.ui\.""")
        val platformProjects = mapOf(
            "plugin-runtime" to emptySet<String>(),
            "agent-android" to emptySet<String>(),
            "agent-browser" to setOf("agent-android", "agent-run", "core-runtime"),
        "agent-model" to setOf("application-api", "run-metrics", "core-store", "agent-approval", "agent-run", "agent-network"),
        "agent-gateway" to setOf("agent-model"),
        "agent-workflow" to setOf("agent-run", "agent-model"),
        "agent-subagent" to setOf("agent-run", "agent-model"),
        "agent-local-model" to setOf("agent-model", "agent-run", "agent-network", "agent-runtime-core", "core-runtime"),
        "agent-settings" to setOf("agent-model", "agent-voice-android", "agent-web", "agent-cloud", "agent-subagent"),
        "agent-knowledge" to setOf("agent-learning", "agent-terminal", "agent-model", "agent-network"),
        "agent-control" to setOf("application-api", "agent-runtime-core", "agent-capability", "agent-connector", "agent-run", "agent-settings", "agent-learning", "agent-subagent", "agent-local-model", "agent-media"),
        "agent-meeting" to setOf("agent-automation", "agent-runtime-core", "agent-subagent", "agent-media", "agent-settings"),
        "agent-capability" to setOf("agent-model", "agent-skill", "agent-mcp", "agent-connector", "tool-permissions", "agent-network", "agent-device", "core-runtime", "agent-a2a", "agent-workflow"),
        "agent-voice-android" to setOf("agent-voice", "agent-model", "agent-cloud", "core-runtime", "agent-media"),
        "agent-runtime-core" to setOf("agent-run", "agent-model", "agent-approval", "agent-media", "agent-workflow", "agent-browser", "agent-terminal", "agent-cloud", "agent-subagent", "core-runtime"),
        "agent-skill" to setOf("agent-model", "core-runtime", "agent-learning", "agent-runtime-core", "agent-terminal"),
        "agent-plugin2" to setOf("agent-model", "plugin-runtime", "agent-terminal", "agent-skill", "core-runtime", "agent-web", "agent-media", "agent-network"),
        "agent-a2a" to setOf("agent-model", "agent-approval", "agent-network", "agent-runtime-core", "a2a-store"),
        "agent-mcp" to setOf("agent-model", "agent-approval", "agent-network", "agent-terminal"),
        "agent-device" to setOf("kernel-api", "core-runtime", "agent-run"),
        "agent-terminal" to setOf("agent-workspace", "core-runtime", "agent-model", "agent-device", "agent-network"),
        "agent-web" to setOf("agent-run"),
        "agent-context" to setOf("agent-model", "agent-memory", "agent-roleplay"),
        "agent-connector" to setOf("agent-web", "agent-run", "agent-network", "core-runtime"),
        "agent-accessibility" to setOf("core-runtime"),
        "agent-network" to setOf("core-runtime", "agent-browser", "agent-run"),
        "a2a-store" to setOf("core-runtime"),
        "agent-roleplay" to setOf("core-store", "agent-memory"),
        "agent-projects" to setOf("core-store", "agent-workspace", "agent-run"),
        "agent-media" to setOf("agent-model", "media-store", "agent-workspace"),
        "agent-phone" to setOf("agent-context", "agent-device", "core-runtime", "agent-runtime-core", "agent-terminal", "agent-virtualdisplay", "agent-accessibility", "agent-media", "agent-model"),
        "agent-cloud" to setOf("agent-model", "agent-media", "agent-terminal"),
        "agent-learning" to setOf("agent-memory", "agent-model", "kernel-api"),
        "agent-tasks" to setOf("agent-automation", "core-runtime", "agent-run", "agent-approval", "agent-a2a", "core-store"),
        "agent-virtualdisplay" to setOf("kernel-api", "core-runtime", "agent-device", "agent-terminal", "agent-accessibility", "agent-run"),
        "agent-cli" to setOf("kernel-api", "agent-memory", "agent-media", "agent-approval", "agent-run"),
        "media-store" to emptySet(),
        "core-store" to setOf("core-runtime", "application-api"),
        "agent-runtime-host" to setOf("agent-runtime-core", "core-runtime", "data-database", "agent-media", "backup-store", "agent-control", "agent-workflow"),
        "system-hooks" to setOf("kernel-api", "agent-runtime-core", "agent-android", "core-runtime", "agent-model", "agent-accessibility", "agent-phone", "agent-virtualdisplay", "agent-media"),
        "data-database" to setOf("kernel-api", "core-store", "metrics-store", "agent-automation", "agent-learning", "agent-skill", "core-runtime", "agent-knowledge", "agent-runtime-core", "agent-run", "media-store", "agent-projects", "a2a-store", "agent-roleplay", "agent-workflow"),
        "core-runtime" to setOf("kernel-api", "agent-android"),
            "backup-store" to setOf("kernel-api", "application-api", "core-store", "agent-settings", "agent-learning", "agent-roleplay"),
        "agent-automation" to setOf("kernel-api", "agent-memory"),
        )
        val platformViolations = platformFiles.files.flatMap { file ->
            if (file.name == "build.gradle.kts") {
                val allowed = platformProjects.getValue(file.parentFile.name)
                directProject.findAll(file.readText()).map { it.groupValues[1] }.filterNot { it in allowed }
                    .map { "${file.parentFile.name}: invalid platform dependency $it" }.toList()
            } else {
                file.readLines().mapIndexedNotNull { index, line ->
                    val code = line.trim()
                    if (presentationReference.containsMatchIn(code)) {
                        "${file.absolutePath}:${index + 1}: platform integration must not depend on UI: $code"
                    } else null
                }
            }
        }
        check(platformViolations.isEmpty()) {
            "Nexo Android host integrations must not depend on presentation or unapproved modules:\n" +
                platformViolations.joinToString("\n")
        }

        val platformPackageViolations = platformFiles.files.filter { it.extension == "kt" && it.path.contains("${java.io.File.separator}agent-android${java.io.File.separator}") }
            .filter { file -> file.readLines().any { it.trim().startsWith("package io.github.zhh_lgtm.nexo.toolpermissions") } }
            .map { "${it.name}: agent-android must not split package io.github.zhh_lgtm.nexo.toolpermissions" }
        check(platformPackageViolations.isEmpty()) {
            "Split package detected between agent-android and tool-permissions:\n" + platformPackageViolations.joinToString("\n")
        }

        val presentationProjects = mapOf(
            "ui-metrics" to setOf("run-metrics", "ui-foundation"),
            "ui-foundation" to setOf("application-api"),
            "ui-settings" to setOf("application-api", "ui-foundation"),
            "ui-plugins" to setOf("ui-foundation"),
            "ui-chat" to setOf("ui-foundation"),
            "ui-markdown" to emptySet<String>(),
            "ui-providers" to setOf("ui-foundation"),
            "ui-automation" to setOf("ui-foundation"),
            "ui-terminal" to setOf("application-api", "ui-foundation"),
            "ui-capabilities" to setOf("ui-foundation"),
            "ui-browser" to setOf("ui-foundation"),
        )
        val forbiddenPresentationImport = Regex("""^\s*import\s+io\.github\.(?:mangi\.nexo|zhh_lgtm\.nexo\.(?:agent(?:[a-z_]+)?|run|memory|voice|approval|toolpermissions|plugins?))\.""")
        val uiModuleViolations = presentationFiles.files.flatMap { file ->
            if (file.name == "build.gradle.kts") {
                val allowed = presentationProjects.getValue(file.parentFile.name)
                directProject.findAll(file.readText()).map { it.groupValues[1] }.filterNot { it in allowed }
                    .map { "${file.parentFile.name}: invalid project dependency $it" }.toList()
            } else {
                file.readLines().mapIndexedNotNull { index, line ->
                    if (forbiddenPresentationImport.containsMatchIn(line)) "${file.absolutePath}:${index + 1}: $line" else null
                }
            }
        }
        check(uiModuleViolations.isEmpty()) {
            "Nexo presentation modules must not depend on app, data, or Agent implementations:\n" +
                uiModuleViolations.joinToString("\n")
        }
        val appRoot = appSourceRoot.get().asFile
        val metricsRoot = metricsSourceRoot.get().asFile
        val hostOrPlatformImport = Regex("""^\s*import\s+(?:io\.github\.mangi\.(?:nexo|eta)\.|android\.|androidx\.(?!room\.(?:ColumnInfo|Ignore)\b))""")
        val metricsViolations = metricsRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> file.readLines().asSequence()
                .filter { hostOrPlatformImport.containsMatchIn(it) }
                .map { "${file.relativeTo(metricsRoot)}: $it" } }
            .toList()
        check(metricsViolations.isEmpty()) { "Run metrics core must not depend on host/platform code: $metricsViolations" }
        val metricsStoreRoot = metricsStoreSourceRoot.get().asFile
        val metricsStoreHostImports = Regex("""^\s*import\s+(?:io\.github\.mangi\.nexo\.|io\.github\.zhh_lgtm\.nexo\.(?!metrics\.)|android\.(?!x)|androidx\.(?!room\.))""")
        val metricsStoreViolations = metricsStoreRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> file.readLines().asSequence()
                .filter { metricsStoreHostImports.containsMatchIn(it) }
                .map { "${file.relativeTo(metricsStoreRoot)}: $it" } }
            .toList()
        check(metricsStoreViolations.isEmpty()) {
            "Metrics storage contracts must depend only on Room and run-metrics: $metricsStoreViolations"
        }
        val metricsStorage = Regex("""\b(?:AgentRunMetricsStore|AgentMetricsDatabase|NexoMetricsDatabase|AgentMetricsDao|AgentMetricsExport|AgentTokenPriceStore)\b""")
        val metricsUiViolations = appRoot.resolve("ui").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { metricsStorage.containsMatchIn(it.readText()) }.map { it.relativeTo(appRoot) }.toList()
        check(metricsUiViolations.isEmpty()) { "UI must access run metrics through application ports: $metricsUiViolations" }

        val forbiddenFeatureImports = appRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                val relative = file.relativeTo(appRoot).invariantSeparatorsPath
                // appSourceRoot already points at io/github/mangi/nexo, not src/main/kotlin.
                val sourceSection = relative.substringBefore('/')
                if (sourceSection !in setOf("application", "data", "fork", "agent", "storage")) emptySequence()
                else file.readLines().asSequence().mapIndexedNotNull { index, line ->
                    if (presentationReference.containsMatchIn(line)) {
                        "${file.absolutePath}:${index + 1}: ${line.trim()}"
                    } else null
                }
            }
            .toList()
        check(forbiddenFeatureImports.isEmpty()) {
            "Application, data, storage and Agent code must not reference presentation implementations:\n" +
                forbiddenFeatureImports.joinToString("\n")
        }

        // UI across the entire app must go through application ports for database/DAO/transaction access.
        val storageAccess = Regex("""\b(?:NexoDatabase|NexoCoreDatabase|NexoRunDatabase|NexoAutomationDatabase|NexoMetricsDatabase|DatabaseRegistry|MeetingDatabase|AgentTaskDatabase|ConversationDao|conversationDao|withTransaction)\b""")
        // Source-level guard: even alias or member imports name the repository at the import site.
        val directModelRepository = Regex("""\bLocalModelRepository\b""")
        val allUiViolations = appRoot.resolve("ui").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                file.readLines().asSequence().mapIndexedNotNull { index, line ->
                    if (storageAccess.containsMatchIn(line)) "${file.relativeTo(appRoot)}:${index + 1}: ${line.trim()}" else null
                }
            }.toList()
        val presentationViolations = listOf("ui/app", "ui/screens/localmodel", "ui/screens/conversations").asSequence().flatMap { path ->
            appRoot.resolve(path).walkTopDown().filter { it.isFile && it.extension == "kt" }
        }.flatMap { file ->
            file.readLines().asSequence().mapIndexedNotNull { index, line ->
                if (directModelRepository.containsMatchIn(line)) {
                    "${file.relativeTo(appRoot)}:${index + 1}: ${line.trim()}"
                } else null
            }
        }.toList() + allUiViolations
        check(presentationViolations.isEmpty()) {
            "UI must access databases/DAOs and protected model repositories through application services:\n" + presentationViolations.joinToString("\n")
        }
        val settingsPlugin = Regex("""\b(?:Plugin2Store|Plugin2ScreenEntry|Plugin2SlotHost|Plugin2ScreenHost|settingsTakeoverFlow)\b""")
        val settingsSources = presentationFiles.files.filter {
            it.extension == "kt" && "/ui-settings/src/" in it.invariantSeparatorsPath
        }
        check(settingsSources.any { it.name == "SettingsScreen.kt" }) { "Missing ui-settings screen" }
        val settingsHosts = listOf(
            "ui/SettingsHost.kt", "ui/SettingsHostSlots.kt",
            "ui/app/AgentSettingsDestinations.kt", "ui/app/AgentRootController.kt",
        ).map { appRoot.resolve(it) }
        (settingsSources + settingsHosts).forEach { file ->
            check(!settingsPlugin.containsMatchIn(file.readText())) {
                "$file: settings navigation and content belong to the app, never a plugin slot"
            }
        }
        val forbiddenMutations = Regex("""(?:AgentRunMetricsStore\s*\.\s*clear\s*\(|AutomationRepository\s*\([^)]*\)\s*\.\s*(?:save|setEnabled|delete)\s*\()""")
        val directMutations = appRoot.resolve("ui/screens").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { forbiddenMutations.containsMatchIn(it.readText()) }.map { it.relativeTo(appRoot) }.toList()
        check(directMutations.isEmpty()) { "Task and metrics mutations must go through application services: $directMutations" }
        val automationEditor = appRoot.resolve("ui/screens/tasks/AutomationCenterScreen.kt")
        val directEditorAccess = Regex("""\b(?:AgentTaskDatabase|A2ADatabase|ProjectRepository|MeetingRepository|RuntimeConfigRepository|AgentModelClient|SkillRuntime|AgentBoundaryStore|agentTaskDao|triggerDao)\b""")
        check(!directEditorAccess.containsMatchIn(automationEditor.readText())) {
            "Automation editor reads, setup checks and actions must go through application services"
        }

        val repoRoot = repoRootDir.get().asFile
        val mainKtFiles = allMainKotlinFiles.files.asSequence()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.relativeTo(repoRoot).invariantSeparatorsPath }
            .toList()

        val legacyIcons = Regex("""material[-.]icons[-.]extended|androidx\.compose\.material\.icons\b""")
        (moduleBuildFiles.files + retiredSurfaceGuardFiles.files + otherKotlinSources.files).filter(File::isFile).forEach { file ->
            check(!legacyIcons.containsMatchIn(file.readText())) {
                "$file: use the NexoIcons facade from :ui-foundation"
            }
        }
        val scopes = parseRatchetBaseline(scopeBaselineFile.get().asFile)
        val scopeConstructor = Regex("""\bCoroutineScope\s*\(""")
        val httpConstructor = Regex("""\bOkHttpClient\s*(?:\.\s*Builder\s*)?\(""")
        val httpOwner = "agent-network/src/main/kotlin/io/github/mangi/nexo/agent/network/NexoHttpClient.kt"
        val transportViolations = mutableListOf<String>()
        val channelFactory = "agent-android/src/main/kotlin/io/github/mangi/nexo/core/notification/NexoNotificationChannels.kt"
        val channelCreation = Regex("""\bNotificationChannel\s*(?:\(|as\b)|::\s*NotificationChannel\b""")
        val platformPrompts = Regex("""\bAlertDialog\b|\bToast\s*\.\s*makeText\b""")
        for (file in mainKtFiles) {
            val path = file.relativeTo(repoRoot).invariantSeparatorsPath
            val text = file.readText()
            check(!legacyIcons.containsMatchIn(text)) { "$path: use NexoIcons from :ui-foundation" }
            check(path == channelFactory || !channelCreation.containsMatchIn(text)) {
                "$path: use NexoNotificationChannels.ensure instead of private notification channels"
            }
            check(!platformPrompts.containsMatchIn(text)) { "$path: use NexoFloatingDialog / NexoNotice from :ui-foundation" }
            val chatStream = file.name in setOf("AgentChatBody.kt", "ChatMessageItem.kt", "SearchSuggestionsView.kt") ||
                file.name.startsWith("ChatRichBlock") || (path.startsWith("ui-chat/") &&
                    (file.name.startsWith("Chat") || file.name.startsWith("AgentTimeline")))
            if (chatStream) {
                check(!Regex("""\bandroid\.webkit\.WebView\b|\b\w*WebView\s*\(""").containsMatchIn(text)) {
                    "$path: live WebViews are forbidden in chat lists. Open the dedicated artifact canvas."
                }
            }
            val actual = scopeConstructor.findAll(text).count()
            if (actual > (scopes[path] ?: 0)) transportViolations += "$path: new unmanaged CoroutineScope ($actual)"
            val created = httpConstructor.findAll(text).count()
            if (created != (if (path == httpOwner) 1 else 0)) {
                transportViolations += "$path: derive clients from NexoHttpClient.base"
            }
            if (Regex("""import\s+okhttp3\.OkHttpClient(?:\.Builder)?\s+as\s+|import\s+okhttp3\.OkHttpClient\.Builder\b""").containsMatchIn(text)) {
                transportViolations += "$path: direct OkHttp constructor aliases are prohibited"
            }
        }
        check(transportViolations.isEmpty()) { transportViolations.joinToString("\n") }

        // 1. Only NexoApp.kt may call SettingsDataStore.init(...) across all main Kotlin sources.
        val allowedSettingsInitPath = "app/src/main/kotlin/io/github/mangi/nexo/NexoApp.kt"
        val settingsInitCall = Regex("""\bSettingsDataStore\s*\.\s*init\s*\(""")
        val settingsInitViolations = mainKtFiles.mapNotNull { file ->
            val rel = file.relativeTo(repoRoot).invariantSeparatorsPath
            val stripped = stripKotlinStringsAndComments(file.readText())
            if (rel != allowedSettingsInitPath && settingsInitCall.containsMatchIn(stripped)) {
                "$rel calls SettingsDataStore.init(...) outside $allowedSettingsInitPath"
            } else {
                null
            }
        }
        check(settingsInitViolations.isEmpty()) {
            "Only $allowedSettingsInitPath may call SettingsDataStore.init(...):\n" +
                settingsInitViolations.joinToString("\n")
        }

        // 2. fork/a2a/ runs in the isolated :a2a process and must not reference main-process repositories/stores/DBs.
        val forbiddenA2ARefs = Regex(
            """\b(?:SettingsDataStore|ProviderRepository|RuntimeConfigRepository|AgentMemoryRepository|McpServerRepository|LocalModelRepository|AgentRunMetricsStore|NexoDatabase|NexoCoreDatabase|NexoRunDatabase|NexoAutomationDatabase|NexoMetricsDatabase|DatabaseRegistry|MeetingDatabase|AgentTaskDatabase|LearningDatabase|RoleplayDatabase|AgentMetricsDatabase)\b|\bio\.github\.mangi\.nexo\.data\.(?:db|datastore|repository)\.|\bio\.github\.mangi\.nexo\.storage\.""",
        )
        val a2aViolations = mainKtFiles.asSequence()
            .filter { "/fork/a2a/" in it.relativeTo(repoRoot).invariantSeparatorsPath }
            .flatMap { file ->
                val rel = file.relativeTo(repoRoot).invariantSeparatorsPath
                val stripped = stripKotlinStringsAndComments(file.readText())
                forbiddenA2ARefs.findAll(stripped).map { match -> "$rel: forbidden reference ${match.value}" }
            }
            .toList()
        check(a2aViolations.isEmpty()) {
            "Isolated :a2a sources under fork/a2a/ must not reference main-process repositories, DataStore, or databases:\n" +
                a2aViolations.joinToString("\n")
        }

        // 3. AndroidManifest.xml secondary process whitelist (12 declared secondary processes including :a2a).
        val allowedManifestProcesses = setOf(
            ":gguf",
            ":mnn",
            ":litert",
            ":embedding",
            ":plugin2_sandbox",
            ":plugin_login",
            ":restore",
            ":artwork",
            ":voice",
            ":recognition",
            ":a2a",
            ":accessibility",
        )
        val manifestText = appManifestFile.get().asFile.readText()
            .replace(Regex("""<!--.*?-->""", setOf(RegexOption.DOT_MATCHES_ALL)), "")
        val declaredProcesses = Regex("""android:process\s*=\s*"([^"]+)"""")
            .findAll(manifestText)
            .map { it.groupValues[1].trim() }
            .toSet()
        val unexpectedProcesses = (declaredProcesses - allowedManifestProcesses).sorted()
        check(unexpectedProcesses.isEmpty()) {
            "AndroidManifest.xml declares unapproved android:process names: $unexpectedProcesses " +
                "(allowed: ${allowedManifestProcesses.sorted()})"
        }
        val ownershipText = processOwnershipFile.get().asFile.readText()
        val ownershipSecondarySuffixes = Regex("""suffix\s*=\s*"(:[^"]+)"""")
            .findAll(ownershipText)
            .map { it.groupValues[1].trim() }
            .toSet()
        check(ownershipSecondarySuffixes == allowedManifestProcesses) {
            "ProcessOwnership secondary suffixes ($ownershipSecondarySuffixes) must match allowedManifestProcesses ($allowedManifestProcesses)"
        }

        // 4. Oversize file ratchet (>1,000 lines across */src/main/kotlin/**/*.kt): no new oversized files and no baseline growth.
        val oversizeBaseline = parseRatchetBaseline(oversizeBaselineFile.get().asFile)
        val oversizeViolations = mainKtFiles.mapNotNull { file ->
            val rel = file.relativeTo(repoRoot).invariantSeparatorsPath
            val lineCount = file.readLines().size
            val limit = oversizeBaseline[rel]
            when {
                limit == null && lineCount > 1000 ->
                    "$rel: $lineCount lines exceeds 1000-line limit (new oversized file)"
                limit != null && lineCount > limit ->
                    "$rel: grew from baseline $limit to $lineCount lines (oversized files may only shrink)"
                else -> null
            }
        }
        check(oversizeViolations.isEmpty()) {
            "Oversized Kotlin file guardrail violated (update only by shrinking files):\n" +
                oversizeViolations.joinToString("\n")
        }

        // 5. data -> agent ratchet (existing references may only shrink; no new files).
        val dataAgentBaseline = parseRatchetBaseline(dataAgentBaselineFile.get().asFile)
        val dataAgentPattern = Regex("""\bio\.github\.(?:mangi|zhh_lgtm)\.nexo\.agent\.""")
        val dataAgentViolations = appRoot.resolve("data").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .mapNotNull { file ->
                val rel = file.relativeTo(repoRoot).invariantSeparatorsPath
                val count = dataAgentPattern.findAll(stripKotlinStringsAndComments(file.readText())).count()
                if (count == 0) return@mapNotNull null
                val limit = dataAgentBaseline[rel]
                when {
                    limit == null -> "$rel: $count new data -> agent references (forbidden)"
                    count > limit -> "$rel: data -> agent references grew from $limit to $count"
                    else -> null
                }
            }
            .sorted()
            .toList()
        check(dataAgentViolations.isEmpty()) {
            "data -> agent reverse dependency ratchet violated:\n" +
                dataAgentViolations.joinToString("\n")
        }

        // 6. Extended ui -> db/SettingsDataStore ratchet (existing references may only shrink; no new files).
        val uiStorageBaseline = parseRatchetBaseline(uiStorageBaselineFile.get().asFile)
        val uiStoragePattern = Regex(
            """\bio\.github\.mangi\.nexo\.data\.(?:db|datastore)\b|\bSettingsDataStore\b|\bDatabaseRegistry\b|\b(?:Nexo|NexoCore|NexoRun|NexoAutomation|NexoMetrics|Meeting|AgentTask|Learning|A2A|Roleplay|AgentMetrics)Database\b|\b[A-Za-z0-9_]*Dao\b""",
        )
        val uiStorageViolations = appRoot.resolve("ui").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .mapNotNull { file ->
                val rel = file.relativeTo(repoRoot).invariantSeparatorsPath
                val count = uiStoragePattern.findAll(stripKotlinStringsAndComments(file.readText())).count()
                if (count == 0) return@mapNotNull null
                val limit = uiStorageBaseline[rel]
                when {
                    limit == null -> "$rel: $count new ui -> db/SettingsDataStore references (forbidden)"
                    count > limit -> "$rel: ui -> db/SettingsDataStore references grew from $limit to $count"
                    else -> null
                }
            }
            .sorted()
            .toList()
        check(uiStorageViolations.isEmpty()) {
            "ui -> db/SettingsDataStore guardrail ratchet violated:\n" +
                uiStorageViolations.joinToString("\n")
        }

        // 7. Anti-resurrection guard for Stage 1 retired subsystems (Operit/ToolPkg+WAMR, DSH, WakeWord/Voiceprint, Alpine).
        // QuickJsNativeRuntime, operit_quickjs.h, and A2AInboundRuntimeOutcome redaction regex are intentionally preserved.
        val retiredDirectories = listOf(
            "app/src/main/kotlin/io/github/mangi/nexo/agent/packages",
            "app/src/test/kotlin/io/github/mangi/nexo/agent/packages",
            "app/src/main/kotlin/io/github/mangi/nexo/agent/dsh",
            "app/src/test/kotlin/io/github/mangi/nexo/agent/dsh",
        )
        val retiredDirViolations = retiredDirectories.filter { repoRoot.resolve(it).exists() }
            .map { "$it: retired subsystem directory must not exist" }
        val retiredCodePattern = Regex(
            """\b(?:io\.github\.mangi\.nexo\.agent\.(?:packages|dsh)|PackageSandboxService|ToolPkgWasmNative|toolpkgwasm|org\.hjson|HostKind\.DSH|DshSlotCatalog|ConnectorKind\.DSH|BackgroundWakeWordService|VoiceprintProfileStore|LocalSpeakerModel|AlpineEnvironmentInstaller|LinuxDistribution\.ALPINE)\b""",
        )
        val retiredCodeViolations = mainKtFiles.flatMap { file ->
            val rel = file.relativeTo(repoRoot).invariantSeparatorsPath
            val pathViolations = if ("agent/packages/" in rel || "agent/dsh/" in rel) {
                listOf("$rel: retired package path")
            } else {
                emptyList()
            }
            val stripped = stripKotlinStringsAndComments(file.readText())
            pathViolations + retiredCodePattern.findAll(stripped).map { match ->
                "$rel: forbidden retired symbol ${match.value}"
            }.toList()
        }
        val retiredBuildAndManifestPattern = Regex(
            """\b(?:agent\.packages|agent\.dsh|PackageSandboxService|ToolPkgWasmNative|toolpkgwasm|org\.hjson|BackgroundWakeWordService|VoiceprintProfileStore|LocalSpeakerModel|AlpineEnvironmentInstaller)\b""",
        )
        val retiredGuardFileViolations = (retiredSurfaceGuardFiles.files + appManifestFile.get().asFile)
            .filter { it.isFile }
            .sortedBy { it.relativeTo(repoRoot).invariantSeparatorsPath }
            .flatMap { file ->
                val rel = file.relativeTo(repoRoot).invariantSeparatorsPath
                val content = if (file.extension == "xml") {
                    file.readText().replace(Regex("""<!--.*?-->""", setOf(RegexOption.DOT_MATCHES_ALL)), "")
                } else {
                    file.readText()
                }
                retiredBuildAndManifestPattern.findAll(content).map { match ->
                    "$rel: forbidden retired reference ${match.value}"
                }.toList()
            }
        val allResurrectionViolations = retiredDirViolations + retiredCodeViolations + retiredGuardFileViolations
        check(allResurrectionViolations.isEmpty()) {
            "Retired Stage 1 subsystem reference detected (anti-resurrection gate):\n" +
                allResurrectionViolations.joinToString("\n")
        }
    }
}

val nexoFeatureModules = listOf("agent-memory", "agent-voice", "agent-workspace", "agent-run", "agent-approval", "tool-permissions")
val nexoPresentationModules = listOf("ui-metrics", "ui-foundation", "ui-plugins", "ui-chat", "ui-settings", "ui-markdown", "ui-providers", "ui-automation", "ui-terminal", "ui-capabilities", "ui-browser")

tasks.register<CheckNexoArchitecture>("checkNexoArchitecture") {
    group = "verification"
    description = "Checks contract dependencies and selected application/presentation boundaries."
    sourceFiles.from(
        fileTree(layout.projectDirectory.dir("kernel-api/src/main/kotlin")) { include("**/*.kt") },
        fileTree(layout.projectDirectory.dir("application-api/src/main/kotlin")) { include("**/*.kt") },
    )
    nexoFeatureModules.forEach { name ->
        featureFiles.from(
            fileTree(layout.projectDirectory.dir("$name/src/main/kotlin")) { include("**/*.kt") },
            layout.projectDirectory.file("$name/build.gradle.kts"),
        )
    }
    platformFiles.from(
        fileTree(layout.projectDirectory.dir("agent-android/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-android/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-browser/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-browser/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-model/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-model/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-gateway/src/main/kotlin")) { include("**/*.kt") },
        fileTree(layout.projectDirectory.dir("agent-gateway/src/main/java")) { include("**/*.java") },
        layout.projectDirectory.file("agent-gateway/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-workflow/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-workflow/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-subagent/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-subagent/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-local-model/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-local-model/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-settings/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-settings/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-knowledge/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-knowledge/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-control/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-control/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-meeting/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-meeting/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-capability/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-capability/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-voice-android/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-voice-android/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-runtime-core/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-runtime-core/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-skill/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-skill/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-plugin2/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-plugin2/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-a2a/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-a2a/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-mcp/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-mcp/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-device/src/main/kotlin")) { include("**/*.kt") },
        fileTree(layout.projectDirectory.dir("agent-device/src/main/java")) { include("**/*.java") },
        layout.projectDirectory.file("agent-device/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-terminal/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-terminal/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-web/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-web/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-context/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-context/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-connector/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-connector/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-accessibility/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-accessibility/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-network/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-network/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("a2a-store/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("a2a-store/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-roleplay/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-roleplay/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-projects/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-projects/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-media/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-media/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-phone/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-phone/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-cloud/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-cloud/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-learning/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-learning/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-tasks/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-tasks/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-virtualdisplay/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-virtualdisplay/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-cli/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-cli/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("media-store/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("media-store/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("core-store/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("core-store/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-runtime-host/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-runtime-host/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("system-hooks/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("system-hooks/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("data-database/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("data-database/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("core-runtime/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("core-runtime/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("backup-store/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("backup-store/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("agent-automation/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("agent-automation/build.gradle.kts"),
        fileTree(layout.projectDirectory.dir("plugin-runtime/src/main/kotlin")) { include("**/*.kt") },
        layout.projectDirectory.file("plugin-runtime/build.gradle.kts"),
    )
    metricsSourceRoot.set(layout.projectDirectory.dir("run-metrics/src/main/kotlin"))
    metricsStoreSourceRoot.set(layout.projectDirectory.dir("metrics-store/src/main/kotlin"))
    nexoPresentationModules.forEach { name ->
        presentationFiles.from(
            fileTree(layout.projectDirectory.dir("$name/src/main/kotlin")) { include("**/*.kt") },
            layout.projectDirectory.file("$name/build.gradle.kts"),
        )
    }
    appSourceRoot.set(layout.projectDirectory.dir("app/src/main/kotlin/io/github/mangi/nexo"))
    subprojects.forEach { sub ->
        otherKotlinSources.from(fileTree(sub.layout.projectDirectory.dir("src")) {
            include("**/*.kt")
            exclude("main/kotlin/**")
        })
        val mainKotlin = sub.layout.projectDirectory.dir("src/main/kotlin")
        if (mainKotlin.asFile.isDirectory) {
            allMainKotlinFiles.from(fileTree(mainKotlin) { include("**/*.kt") })
        }
    }
    appManifestFile.set(layout.projectDirectory.file("app/src/main/AndroidManifest.xml"))
    processOwnershipFile.set(layout.projectDirectory.file("kernel-api/src/main/kotlin/io/github/zhh_lgtm/nexo/kernel/api/ProcessOwnership.kt"))
    retiredSurfaceGuardFiles.from(
        layout.projectDirectory.file("app/build.gradle.kts"),
        layout.projectDirectory.file("plugin-runtime/src/main/cpp/CMakeLists.txt"),
        layout.projectDirectory.file("plugin-runtime/consumer-rules.pro"),
        layout.projectDirectory.file("gradle/libs.versions.toml"),
    )
    subprojects.forEach { sub ->
        moduleBuildFiles.from(sub.layout.projectDirectory.file("build.gradle.kts"))
    }
    oversizeBaselineFile.set(layout.projectDirectory.file("config/architecture/oversize-baseline.txt"))
    scopeBaselineFile.set(layout.projectDirectory.file("config/architecture/coroutine-scopes.txt"))
    dataAgentBaselineFile.set(layout.projectDirectory.file("config/architecture/data-agent-baseline.txt"))
    uiStorageBaselineFile.set(layout.projectDirectory.file("config/architecture/ui-storage-baseline.txt"))
    repoRootDir.set(layout.projectDirectory)
}

apply(from = "gradle/stage-zero-dependencies.gradle.kts")

// Kotlin files in separate modules can generate the same JVM class, even for a typealias.
abstract class CheckNexoRuntimeClasses : org.gradle.api.DefaultTask() {
    @get:org.gradle.api.tasks.Classpath
    abstract val runtimeJars: org.gradle.api.file.ConfigurableFileCollection

    @get:org.gradle.api.tasks.Input
    abstract val expectedModules: org.gradle.api.provider.Property<Int>

    @org.gradle.api.tasks.TaskAction
    fun verify() {
        val jars = runtimeJars.files.filter { it.extension == "jar" }
        check(jars.size == expectedModules.get()) {
            "Expected ${expectedModules.get()} Nexo debug runtime jars, found ${jars.size}"
        }
        val owners = mutableMapOf<String, File>()
        val duplicates = mutableListOf<String>()
        for (jar in jars) {
            java.util.zip.ZipFile(jar).use { archive ->
                for (entry in archive.entries()) {
                    if (!entry.name.endsWith(".class")) continue
                    val previous = owners.putIfAbsent(entry.name, jar) ?: continue
                    duplicates += "${entry.name} in $previous and $jar"
                }
            }
        }
        check(duplicates.isEmpty()) { "Duplicate Nexo runtime classes:\n" + duplicates.joinToString("\n") }
        logger.lifecycle("Checked ${owners.size} classes in ${jars.size} Nexo debug runtime jars")
    }
}

tasks.register<CheckNexoRuntimeClasses>("checkNexoRuntimeClasses") {
    group = "verification"
    description = "Detects duplicate JVM classes across Nexo debug module outputs."
    expectedModules.set(subprojects.size)
    subprojects.forEach { module ->
        val taskName = if (module.name == "app") "bundleDebugClassesToRuntimeJar" else "bundleLibRuntimeToJarDebug"
        runtimeJars.from(module.tasks.named(taskName))
    }
}

tasks.register("checkNexoBaseline") {
    dependsOn("checkNexoRuntimeClasses")
    group = "verification"
    description = "Runs Nexo architecture, API contracts, module tests, native host tests and Kotlin compilation."
    dependsOn(nexoFeatureModules.map { ":$it:testDebugUnitTest" })
    dependsOn(":agent-model:testDebugUnitTest", ":agent-gateway:testDebugUnitTest", ":agent-workflow:testDebugUnitTest", ":agent-subagent:testDebugUnitTest", ":agent-local-model:testDebugUnitTest", ":agent-settings:testDebugUnitTest", ":agent-knowledge:testDebugUnitTest", ":agent-control:testDebugUnitTest", ":agent-meeting:testDebugUnitTest", ":agent-capability:testDebugUnitTest", ":agent-voice-android:testDebugUnitTest", ":agent-runtime-core:testDebugUnitTest", ":agent-skill:testDebugUnitTest", ":agent-plugin2:testDebugUnitTest", ":agent-a2a:testDebugUnitTest", ":agent-mcp:testDebugUnitTest", ":agent-device:testDebugUnitTest", ":agent-terminal:testDebugUnitTest", ":agent-web:testDebugUnitTest", ":agent-context:testDebugUnitTest", ":agent-connector:testDebugUnitTest", ":agent-accessibility:testDebugUnitTest", ":agent-network:testDebugUnitTest", ":agent-media:testDebugUnitTest", ":agent-projects:testDebugUnitTest", ":agent-roleplay:testDebugUnitTest", ":a2a-store:testDebugUnitTest", ":agent-phone:testDebugUnitTest", ":agent-cloud:testDebugUnitTest", ":agent-learning:testDebugUnitTest", ":agent-tasks:testDebugUnitTest", ":agent-virtualdisplay:testDebugUnitTest", ":agent-cli:testDebugUnitTest", ":agent-android:testDebugUnitTest", ":agent-browser:testDebugUnitTest",
        ":media-store:testDebugUnitTest", ":core-store:testDebugUnitTest", ":agent-runtime-host:testDebugUnitTest", ":system-hooks:testDebugUnitTest", ":data-database:testDebugUnitTest", ":core-runtime:testDebugUnitTest", ":backup-store:testDebugUnitTest", ":agent-automation:testDebugUnitTest", ":plugin-runtime:testDebugUnitTest")
    dependsOn(nexoPresentationModules.map { ":$it:testDebugUnitTest" })
    dependsOn("checkNexoArchitecture", ":kernel-api:testDebugUnitTest", ":application-api:testDebugUnitTest",
        ":run-metrics:testDebugUnitTest", ":app:testDebugUnitTest", ":app:compileDebugKotlin",
        ":app:testEmbeddedMagpieHost", ":app:testEmbeddedTsnetHost", ":app:testEmbeddedAdbHost")
}
