package io.github.mangi.nexo.agent.skill

import android.content.Context
import android.os.Looper
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.db.SkillRegistryEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File

private class RoomSkillRegistryStore(
    context: Context,
) : SkillRegistryStore {
    private val appContext = context.applicationContext

    // Room rejects synchronous access on the main thread. Existing synchronous callers
    // retain that compatibility bridge while background callers execute on their own thread.
    private fun <T> databaseCall(block: () -> T): T =
        if (Looper.myLooper() == Looper.getMainLooper()) runBlocking(Dispatchers.IO) { block() } else block()

    override fun readStrict(): LinkedHashMap<String, SkillRegistryEntry> = databaseCall {
        NexoDatabase.get(appContext)
            .skillDao()
            .registryEntriesBlocking()
            .associateTo(linkedMapOf()) { entity ->
                entity.skillId to SkillRegistryEntry(
                    enabled = entity.enabled,
                    source = entity.source.ifBlank { USER_SKILL_SOURCE },
                    installState = entity.installState.ifBlank { "installed" },
                )
            }
    }

    override fun write(entries: Map<String, SkillRegistryEntry>) {
        databaseCall {
            NexoDatabase.get(appContext)
                .skillDao()
                .replaceRegistryBlocking(
                    entries.toSortedMap().map { (skillId, value) ->
                        SkillRegistryEntity(
                            skillId = skillId,
                            enabled = value.enabled,
                            source = value.source,
                            installState = value.installState,
                        )
                    }
                )
        }
    }

    override fun set(skillId: String, entry: SkillRegistryEntry) {
        databaseCall {
            NexoDatabase.get(appContext)
                .skillDao()
                .upsertRegistryEntryBlocking(
                    SkillRegistryEntity(
                        skillId = skillId,
                        enabled = entry.enabled,
                        source = entry.source,
                        installState = entry.installState,
                    )
                )
        }
    }

    override fun remove(skillId: String) {
        databaseCall {
            NexoDatabase.get(appContext)
                .skillDao()
                .deleteRegistryEntryBlocking(skillId)
        }
    }
}

object SkillRuntime {
    @Volatile
    private var sharedIndexService: SkillIndexService? = null

    @androidx.annotation.VisibleForTesting
    internal fun resetForTests() { synchronized(this) { sharedIndexService = null } }

    fun skillsRoot(context: Context): File = File(context.filesDir, "skills")

    fun createIndexService(context: Context): SkillIndexService {
        sharedIndexService?.let { return it }
        return synchronized(this) {
            sharedIndexService ?: createIndexService(context, skillsRoot(context)).also { sharedIndexService = it }
        }
    }

    internal fun createIndexService(context: Context, skillsRoot: File): SkillIndexService =
        SkillIndexService(context.applicationContext, skillsRoot, RoomSkillRegistryStore(context))

    fun createLoader(context: Context): SkillLoader =
        SkillLoader(skillsRoot(context))

    fun createPackageInstaller(context: Context): SkillPackageInstaller =
        SkillPackageInstaller(
            skillsRoot = skillsRoot(context),
            indexService = createIndexService(context),
        )

    fun createResourceReader(context: Context): SkillResourceReader =
        SkillResourceReader(skillsRoot(context))

    internal fun createProvenanceStore(context: Context): SkillProvenanceStore =
        SkillProvenanceStore(context.applicationContext)
}

/** Assemble the version and export services with the same Room-backed index as the installer. */
internal fun SkillVersionService(context: Context) = SkillVersionService(
    index = SkillRuntime.createIndexService(context),
    installer = SkillRuntime.createPackageInstaller(context),
    provenanceStore = SkillRuntime.createProvenanceStore(context),
    store = SkillVersionStore(context.applicationContext),
    root = SkillRuntime.skillsRoot(context),
)

internal fun SkillPackageExportService(context: Context) = SkillPackageExportService(
    index = SkillRuntime.createIndexService(context),
    skillsRoot = SkillRuntime.skillsRoot(context),
)
