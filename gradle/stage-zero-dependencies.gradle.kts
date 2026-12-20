import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.tasks.*

// Each subproject resolves its own variant. Only plain project paths cross the project boundary.
abstract class StageZeroCompileGraph : DefaultTask() {
    @get:Input abstract val visible: ListProperty<String>
    @get:OutputFile abstract val report: RegularFileProperty

    @TaskAction fun writeGraph() {
        report.get().asFile.writeText(visible.get().joinToString("\n"))
    }
}

abstract class CheckStageZeroDependencies : DefaultTask() {
    @get:Input abstract val modules: ListProperty<String>
    @get:Input abstract val direct: ListProperty<String>
    @get:Input abstract val exports: ListProperty<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val reports: ConfigurableFileCollection
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inventory: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val frozen: RegularFileProperty
    @get:Internal abstract val root: DirectoryProperty

    @TaskAction fun verify() {
        val watched = mapOf(
            "agent-model" to setOf("agent-android", "agent-roleplay"),
            "agent-media" to setOf("agent-projects", "agent-terminal", "agent-web"),
            "agent-connector" to setOf("agent-a2a"),
        )
        val files = sources.files.associateBy { it.relativeTo(root.get().asFile).invariantSeparatorsPath }
        // F2 and F6 retired the two original freezes. Inventory entries must still be real source paths.
        val expected = frozen.get().asFile.readLines().filter(String::isNotBlank).toSet()
        val frozenFiles = expected.filterTo(mutableSetOf()) { path ->
            val file = root.get().asFile.resolve(path)
            file.isFile && file.canonicalFile.startsWith(root.get().asFile.canonicalFile) &&
                path.substringBefore('/') in modules.get() && "/src/" in path
        }
        check(frozenFiles == expected) {
            "Frozen sources changed, added: ${frozenFiles - expected}, removed: ${expected - frozenFiles}"
        }

        val actual = exports.get().toMutableSet()
        fun collect(kind: String, edges: List<String>) {
            edges.forEach { edge ->
                val from = edge.substringBefore(' ')
                val to = edge.substringAfter(' ')
                if (to in watched[from].orEmpty()) actual.add("$kind $edge")
            }
        }
        collect("direct", direct.get())
        collect("visible", reports.files.flatMap { it.readLines() })
        // Index declarations by owner. Modules share packages, so package prefixes alone
        // cannot distinguish platform adapters from network and failure contracts.
        val declaration = Regex("""(?m)^(?:(?:internal|public|sealed|abstract|open|data|value|fun|enum|annotation|inline|const|lateinit|suspend|tailrec|operator|infix|actual|override|external)[ \t]+)*(?:class|interface|object|typealias|val|var|fun)\s+(?:<[^>\n]+>\s*)?(?:[\w.<>?]+\.)?([A-Za-z_]\w*)""")
        val packageName = Regex("""(?m)^package\s+([\w.]+)""")
        val words = Regex("""\b[A-Za-z_]\w*\b""")
        val comments = Regex("""(?s:/\*.*?\*/)|(?m:^[ \t]*//.*$)""")
        val code = files.filterKeys { it.endsWith(".kt") || it.endsWith(".java") }
            .mapValues { (_, file) -> comments.replace(file.readText(), "") }
        watched.forEach { (consumer, owners) ->
            owners.forEach { owner ->
                val symbols = mutableMapOf<String, MutableSet<String>>()
                code.filterKeys { it.startsWith("$owner/src/main/") }.values.forEach { body ->
                    val pkg = packageName.find(body)?.groupValues?.get(1).orEmpty()
                    declaration.findAll(body).forEach {
                        symbols.getOrPut(it.groupValues[1]) { mutableSetOf() }.add(pkg)
                    }
                }
                code.filterKeys { it.startsWith("$consumer/") }.forEach { (path, body) ->
                    val pkg = packageName.find(body)?.groupValues?.get(1)
                    words.findAll(body).map { it.value }.filter { it in symbols }.distinct().forEach { name ->
                        val packages = symbols.getValue(name)
                        if (name.first().isUpperCase() || packages.any { body.contains("$it.$name") } ||
                            (pkg in packages && Regex("""\b$name\s*\(""").containsMatchIn(body))) {
                            actual.add("use $consumer $owner $path $name")
                        }
                    }
                }
            }
        }
        val recorded = inventory.get().asFile.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.toSet()
        check(actual == recorded) {
            "Stage 0 dependency changes. New references are forbidden:\n" +
                (actual - recorded).sorted().joinToString("\n") +
                "\nRemove cleared entries from inventory:\n" + (recorded - actual).sorted().joinToString("\n")
        }
        logger.lifecycle("Stage 0: ${modules.get().size} modules, ${frozenFiles.size} frozen files, ${actual.count { it.startsWith("api ") }} project exports, " +
            "${actual.count { it.startsWith("direct ") }} remaining direct edges, ${actual.count { it.startsWith("visible ") }} compile exposures, " +
            "${actual.count { it.startsWith("use ") }} source references")
    }
}

val watchedConsumers = setOf("agent-model", "agent-media", "agent-connector")
val watchedOwners = setOf("agent-android", "agent-roleplay", "agent-projects", "agent-terminal", "agent-web", "agent-a2a")
val stageZero = tasks.register<CheckStageZeroDependencies>("checkNexoStageZeroDependencies") {
    group = "verification"
    description = "Check actual Gradle project exports, compile visibility and Stage 0 source boundaries."
    root.set(layout.projectDirectory)
    inventory.set(layout.projectDirectory.file("config/architecture/stage0-dependencies.txt"))
    frozen.set(layout.projectDirectory.file("config/architecture/stage0-frozen-files.txt"))
    modules.set(subprojects.map { it.name }.sorted())
    subprojects.filter { it.name in watchedConsumers || it.name in watchedOwners }.forEach {
        sources.from(it.fileTree("src"))
    }
}
subprojects {
    val consumer = name
    pluginManager.withPlugin("com.android.library") {
        afterEvaluate {
            val declared = listOfNotNull(configurations.findByName("api"), configurations.findByName("implementation"))
            val edges = declared.flatMap { config ->
                config.dependencies.withType(ProjectDependency::class.java).map { dep ->
                    config.name to "$consumer ${dep.path.removePrefix(":")}"
                }
            }
            val compileProjects = if (consumer in watchedConsumers) {
                configurations.getByName("debugCompileClasspath").incoming.resolutionResult.rootComponent.map { start ->
                    val seen = mutableSetOf<String>()
                    fun visit(node: org.gradle.api.artifacts.result.ResolvedComponentResult) {
                        node.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { dep ->
                            val id = dep.selected.id as? ProjectComponentIdentifier
                            if (id != null && seen.add(id.projectPath.removePrefix(":"))) visit(dep.selected)
                        }
                    }
                    visit(start)
                    seen.sorted().map { "$consumer $it" }
                }
            } else null
            val graph = compileProjects?.let { paths ->
                tasks.register<StageZeroCompileGraph>("stageZeroCompileGraph") {
                    visible.set(paths)
                    report.set(layout.buildDirectory.file("reports/stage0/visible-projects.txt"))
                }
            }
            stageZero.configure {
                direct.addAll(edges.map { it.second })
                exports.addAll(edges.filter { it.first == "api" }.map { "api ${it.second}" })
                if (graph != null) reports.from(graph.flatMap { it.report })
            }
        }
    }
}
tasks.named("checkNexoArchitecture") { dependsOn(stageZero) }
