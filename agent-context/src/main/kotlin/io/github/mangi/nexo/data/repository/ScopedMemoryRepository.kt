package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScopeType
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.io.path.deleteRecursively

/** The write lock makes clearing the scope tree exclusive with all scoped reads and writes.
 *  Each individual file uses AgentMemoryStore's revision lock, shared across store instances.
 */
abstract class ScopedMemoryRepository {
    private val lifecycle = ReentrantReadWriteLock()
    private var root: File? = null

    fun init(context: Context) = lifecycle.write {
        if (root == null) root = context.applicationContext.filesDir
    }

    protected fun resetStores(context: Context) = lifecycle.write {
        root = context.applicationContext.filesDir
    }

    fun snapshot(): AgentMemorySnapshot = snapshot(AgentMemoryScope.GLOBAL)

    fun snapshot(scope: AgentMemoryScope): AgentMemorySnapshot = lifecycle.read { store(scope).snapshot() }

    fun read(
        query: String? = null,
        startLine: Int = 1,
        maxChars: Int = AgentMemoryStore.DEFAULT_READ_CHARS,
    ): AgentMemoryReadResult = read(AgentMemoryScope.GLOBAL, query, startLine, maxChars)

    fun read(
        scope: AgentMemoryScope,
        query: String? = null,
        startLine: Int = 1,
        maxChars: Int = AgentMemoryStore.DEFAULT_READ_CHARS,
    ): AgentMemoryReadResult = lifecycle.read { store(scope).read(query, startLine, maxChars) }

    fun mutate(mutation: AgentMemoryMutation): AgentMemoryWriteResult = mutate(AgentMemoryScope.GLOBAL, mutation)

    fun mutate(scope: AgentMemoryScope, mutation: AgentMemoryMutation): AgentMemoryWriteResult =
        lifecycle.read { store(scope).mutate(mutation) }

    fun replaceAll(content: String): AgentMemorySnapshot = replaceAll(AgentMemoryScope.GLOBAL, content)

    fun replaceAll(scope: AgentMemoryScope, content: String): AgentMemorySnapshot =
        lifecycle.read { store(scope).replaceAll(content) }

    fun replaceAllIfRevision(scope: AgentMemoryScope, content: String, revision: String): AgentMemoryWriteResult =
        lifecycle.read { store(scope).replaceAllIfRevision(content, revision) }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun clearScopedScopes() = lifecycle.write {
        scopesDirectory().toPath().deleteRecursively()
    }

    fun listScopes(): List<AgentMemoryScope> = lifecycle.read {
        val scopes = scopesDirectory()
        if (!Files.isDirectory(scopes.toPath(), NOFOLLOW_LINKS)) return@read emptyList()
        buildList {
            for (type in AgentMemoryScopeType.entries) {
                if (type == AgentMemoryScopeType.GLOBAL) continue
                val directory = File(scopes, type.path)
                if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) continue
                for (entry in directory.listFiles().orEmpty()) {
                    if (!Files.isDirectory(entry.toPath(), NOFOLLOW_LINKS)) continue
                    if (Files.isRegularFile(File(entry, "MEMORY.md").toPath(), NOFOLLOW_LINKS)) {
                        AgentMemoryScope.fromPath(type.path, entry.name)?.let { add(it) }
                    }
                }
            }
        }
    }

    fun combinedSnapshot(scopes: List<AgentMemoryScope>): AgentMemorySnapshot = lifecycle.read {
        val distinct = scopes.distinctBy { it.key }
        if (distinct.isEmpty()) return@read store(AgentMemoryScope.GLOBAL).snapshot()
        val pieces = distinct.mapNotNull { scope ->
            val content = store(scope).snapshot().content.trim()
            content.takeIf { it.isNotEmpty() }?.let { "<!-- nexo-memory-scope:${scope.key} -->\n$it" }
        }
        val content = pieces.joinToString("\n\n")
        val bytes = content.toByteArray(Charsets.UTF_8)
        val revision = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        AgentMemorySnapshot(content, revision, bytes.size, if (content.isEmpty()) 0 else content.split('\n').size)
    }

    private fun filesDir(): File = checkNotNull(root) {
        "AgentMemoryRepository.init(context) must be called in Application.onCreate()"
    }

    private fun File.checkedChild(name: String): File = File(this, name).also {
        if (Files.isSymbolicLink(it.toPath())) throw AgentMemoryException("MEMORY_PATH_INVALID", "记忆文件路径无效")
    }

    private fun scopesDirectory(): File = filesDir().checkedChild("memory").checkedChild("scopes")

    private fun store(scope: AgentMemoryScope): AgentMemoryStore {
        if (scope.type == AgentMemoryScopeType.GLOBAL) return AgentMemoryStore(filesDir())
        return AgentMemoryStore(scopesDirectory().checkedChild(scope.type.path), checkNotNull(scope.id))
    }
}
