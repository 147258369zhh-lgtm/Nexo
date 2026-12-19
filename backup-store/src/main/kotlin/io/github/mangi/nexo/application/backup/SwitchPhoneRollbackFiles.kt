package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.data.repository.NexoBackupFileTree
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

object SwitchPhoneRollbackFiles {
    const val ROLLBACK_JOURNAL_NAME = "rollback-journal.json"
    private val json = NexoBackupJsonStreams.json
    private val sqliteSuffixes = listOf("", "-wal", "-shm", "-journal")

    @Serializable
    data class RollbackJournal(
        val touchedDatabases: List<String>,
        val originalDatabases: List<String>,
        val resourceUnits: List<String>,
        val originalResourceUnits: List<String>,
        // Missing in legacy journals. New captures record even an empty preference list.
        val expectedPreferences: List<String>? = null,
        val snapshotDigests: Map<String, String>? = null,
    )

    fun capture(
        context: Context,
        rollback: File,
        touchedDbs: List<String>,
        prefsToRollback: List<String>,
        resourceUnits: List<String>,
        beforeSnapshotUnitCopy: ((String) -> Unit)? = null,
    ): RollbackJournal {
        val dbBackupDir = File(rollback, "databases").apply { mkdirs() }
        val existingDbs = mutableListOf<String>()
        val digests = linkedMapOf<String, String>()
        touchedDbs.forEach { dbName ->
            val live = context.getDatabasePath(dbName)
            if (regularOrMissing(live)) {
                existingDbs += dbName
                sqliteSuffixes.forEach { suffix ->
                    val src = File("${live.path}$suffix")
                    if (regularOrMissing(src)) {
                        val dst = File(dbBackupDir, "$dbName$suffix")
                        copyAndSync(src, dst)
                        digests["databases/" + dst.name] = RollbackSnapshotDigest.of(dst)
                    }
                }
            }
        }
        val prevPrefs = prefsToRollback.map { LogicalPreferences.dumpSharedPreferences(context, it) }
        LogicalPreferences.validate(prevPrefs)
        File(rollback, "prefs.json").outputStream().use { output ->
            output.write(json.encodeToString(prevPrefs).encodeToByteArray())
            output.fd.sync()
        }

        digests["prefs.json"] = RollbackSnapshotDigest.of(File(rollback, "prefs.json"))
        val filesDir = context.filesDir
        val originalUnits = mutableListOf<String>()
        // Non-destructive copy during STATE_PENDING: live filesDir stays 100% intact until
        // STATE_APPLYING is durably persisted. If any copy fails or the process crashes mid-loop,
        // live user data was never moved or deleted.
        resourceUnits.forEach { rel ->
            val live = File(filesDir, rel)
            if (!Files.notExists(live.toPath(), NOFOLLOW_LINKS)) {
                NexoBackupFileTree.requireSafeParents(context.dataDir, live.toPath())
                beforeSnapshotUnitCopy?.invoke(rel)
                val dst = File(rollback, "files/$rel")
                copyTreeNoFollow(live, dst)
                digests["files/$rel"] = RollbackSnapshotDigest.of(dst)
                originalUnits += rel
            }
        }
        return RollbackJournal(
            touchedDatabases = touchedDbs,
            originalDatabases = existingDbs,
            resourceUnits = resourceUnits,
            originalResourceUnits = originalUnits,
            expectedPreferences = prevPrefs.map { it.name },
            snapshotDigests = digests,
        )
    }

    /**
     * Clears live target units strictly AFTER STATE_APPLYING and the rollback journal are durable,
     * so stale files from the previous installation do not bleed into the restored module trees.
     */
    fun clearLiveResourceUnits(context: Context, journal: RollbackJournal) {
        val filesDir = context.filesDir
        journal.resourceUnits.forEach { rel ->
            // The browser store needs live history for a field-level replacement.
            if (rel == SwitchPhoneBookmarks.RELATIVE_FILE) return@forEach
            val live = File(filesDir, rel)
            if (Files.exists(live.toPath(), NOFOLLOW_LINKS)) {
                NexoBackupFileTree.requireSafeParents(context.dataDir, live.toPath())
                NexoBackupFileTree.delete(live)
            }
        }
    }

    /**
     * Defensive recovery for an unjournaled `rollback/files` tree left under `STATE_PENDING`
     * (e.g., an interrupted pre-fix move): rescues only paths missing from live `filesDir` and
     * never overwrites existing live files.
     */
    fun rescueMissingLiveUnitsFromUnjournaledRollback(context: Context, rollback: File) {
        val rollbackFiles = File(rollback, "files")
        if (!Files.isDirectory(rollbackFiles.toPath(), NOFOLLOW_LINKS)) return
        val basePath = rollbackFiles.toPath().toAbsolutePath().normalize()
        val filesDir = context.filesDir
        Files.walkFileTree(basePath, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir == basePath) return FileVisitResult.CONTINUE
                if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                val rel = basePath.relativize(dir).toString().replace(File.separatorChar, '/')
                val live = File(filesDir, rel)
                NexoBackupFileTree.requireSafeParents(context.dataDir, live.toPath())
                if (!Files.exists(live.toPath(), NOFOLLOW_LINKS)) {
                    NexoBackupFileTree.moveReplacing(dir.toFile(), live)
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val rel = basePath.relativize(file).toString().replace(File.separatorChar, '/')
                val live = File(filesDir, rel)
                NexoBackupFileTree.requireSafeParents(context.dataDir, live.toPath())
                if (!Files.exists(live.toPath(), NOFOLLOW_LINKS)) {
                    NexoBackupFileTree.moveReplacing(file.toFile(), live)
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun rollbackFromJournal(
        context: Context,
        rollback: File,
        journalFile: File,
        allowedDatabases: Set<String>,
        archive: SwitchPhoneArchive,
        allowedPreferences: Set<String>,
        closeDatabases: () -> Unit,
    ) {
        val raw = NexoRestoreLock.readControl(journalFile) ?: throw IOException("缺少恢复回滚日志")
        val journal = json.decodeFromString<RollbackJournal>(raw)
        val dbBackupDir = File(rollback, "databases")
        require(journal.touchedDatabases.all { it in allowedDatabases })
        require(journal.touchedDatabases.containsAll(journal.originalDatabases))
        require(journal.resourceUnits.containsAll(journal.originalResourceUnits))
        // Validate every available snapshot before closing or replacing the first live database.
        val snapshots = journal.originalDatabases.associateWith { name ->
            NexoBackupFileTree.requireSafeParents(context.dataDir, File(dbBackupDir, name).toPath())
            sqliteSuffixes.filter { suffix -> regularOrMissing(File(dbBackupDir, "$name$suffix")) }
                .also { if ("" !in it) throw IOException("缺少数据库回滚快照") }
        }
        val prefsFile = File(rollback, "prefs.json")
        NexoBackupFileTree.requireSafeParents(context.dataDir, prefsFile.toPath())
        val previous = if (regularOrMissing(prefsFile)) {
            val text = prefsFile.readBytes().decodeToString(throwOnInvalidSequence = true)
            json.decodeFromString<List<LogicalPrefsSnapshot>>(text)
        } else {
            if (journal.expectedPreferences != null) throw IOException("缺少偏好设置回滚快照")
            emptyList() // Older journals may contain only database or file snapshots.
        }
        LogicalPreferences.validate(previous)
        val restoredNames = previous.mapTo(mutableSetOf()) { it.name }
        if (!allowedPreferences.containsAll(restoredNames)) throw IOException("偏好设置回滚范围无效")
        journal.expectedPreferences?.let { expected ->
            if (expected.size != restoredNames.size || expected.toSet() != restoredNames) {
                throw IOException("偏好设置回滚快照不完整")
            }
        }
        journal.resourceUnits.forEach { rel ->
            archive.normalizeArchiveEntry(rel)
            NexoBackupFileTree.requireSafeParents(context.dataDir, File(context.filesDir, rel).toPath())
            NexoBackupFileTree.requireSafeParents(context.dataDir, File(rollback, "files/$rel").toPath())
        }
        val originalUnits = journal.originalResourceUnits.toSet()
        val available = mutableSetOf<String>()
        for (rel in journal.resourceUnits) {
            val prev = File(rollback, "files/$rel")
            if (!Files.notExists(prev.toPath(), NOFOLLOW_LINKS)) {
                if (rel !in originalUnits) throw IOException("回滚资源与记录不匹配")
                available += rel
            } else if (rel in originalUnits) {
                // Earlier versions consumed a resource snapshot on a successful first pass.
                val live = File(context.filesDir, rel)
                if (journal.snapshotDigests != null || !Files.exists(live.toPath(), NOFOLLOW_LINKS)) {
                    throw IOException("缺少资源回滚快照")
                }
            }
        }
        journal.snapshotDigests?.let { expected ->
            val actual = linkedMapOf<String, String>()
            actual["prefs.json"] = RollbackSnapshotDigest.of(prefsFile)
            snapshots.forEach { (name, suffixes) ->
                suffixes.forEach { suffix ->
                    actual["databases/$name$suffix"] = RollbackSnapshotDigest.of(File(dbBackupDir, "$name$suffix"))
                }
            }
            available.forEach { rel ->
                actual["files/$rel"] = RollbackSnapshotDigest.of(File(rollback, "files/$rel"))
            }
            if (actual != expected) throw IOException("回滚快照缺失或损坏")
        }
        closeDatabases()
        journal.touchedDatabases.forEach { dbName ->
            val live = context.getDatabasePath(dbName)
            sqliteSuffixes.forEach { suffix ->
                Files.deleteIfExists(File("${live.path}$suffix").toPath())
            }
            snapshots[dbName].orEmpty().forEach { suffix ->
                live.parentFile?.mkdirs()
                copyAndSync(File(dbBackupDir, "$dbName$suffix"), File("${live.path}$suffix"))
            }
        }
        val filesDir = context.filesDir
        journal.resourceUnits.forEach { rel ->
            val live = File(filesDir, rel)
            val prev = File(rollback, "files/$rel")
            NexoBackupFileTree.requireSafeParents(context.dataDir, live.toPath())
            if (rel in available) {
                // Keep the original until all resource and preference writes have completed.
                NexoBackupFileTree.delete(live)
                copyTreeNoFollow(prev, live)
            } else if (rel !in originalUnits) {
                NexoBackupFileTree.delete(live)
            }
        }
        previous.forEach { LogicalPreferences.restoreSharedPreferences(context, it) }
    }

    private fun copyAndSync(source: File, target: File) {
        val length = Files.size(source.toPath())
        Files.newInputStream(source.toPath(), NOFOLLOW_LINKS).use { input ->
            target.outputStream().use { output ->
                if (input.copyTo(output) != length) throw IOException("数据库回滚快照大小发生变化")
                output.fd.sync()
            }
        }
    }

    private fun regularOrMissing(file: File): Boolean {
        val path = file.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) return false
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw IOException("恢复快照不是普通文件")
        return true
    }

    private fun copyTreeNoFollow(source: File, target: File) {
        val srcRoot = source.toPath()
        val dstRoot = target.toPath()
        val rootAttrs = Files.readAttributes(srcRoot, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (rootAttrs.isSymbolicLink) {
            target.parentFile?.mkdirs()
            Files.deleteIfExists(dstRoot)
            Files.createSymbolicLink(dstRoot, Files.readSymbolicLink(srcRoot))
            return
        }
        if (rootAttrs.isRegularFile) {
            target.parentFile?.mkdirs()
            Files.copy(srcRoot, dstRoot, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES, NOFOLLOW_LINKS)
            return
        }
        if (!rootAttrs.isDirectory) throw IOException("无法备份特殊文件")

        val dirModes = linkedMapOf<Path, Int>()
        Files.walkFileTree(srcRoot, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val relative = srcRoot.relativize(dir)
                val destDir = dstRoot.resolve(relative)
                if (attrs.isSymbolicLink) {
                    destDir.parent?.let { Files.createDirectories(it) }
                    Files.deleteIfExists(destDir)
                    Files.createSymbolicLink(destDir, Files.readSymbolicLink(dir))
                    return FileVisitResult.SKIP_SUBTREE
                }
                Files.createDirectories(destDir)
                NexoBackupFileTree.mode(dir)?.let { dirModes[destDir] = it }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val relative = srcRoot.relativize(file)
                val destFile = dstRoot.resolve(relative)
                destFile.parent?.let { Files.createDirectories(it) }
                if (attrs.isSymbolicLink) {
                    Files.deleteIfExists(destFile)
                    Files.createSymbolicLink(destFile, Files.readSymbolicLink(file))
                } else if (attrs.isRegularFile) {
                    Files.copy(file, destFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES, NOFOLLOW_LINKS)
                } else throw IOException("无法备份特殊文件")
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                val destDir = dstRoot.resolve(srcRoot.relativize(dir))
                dirModes.remove(destDir)?.let { mode ->
                    runCatching { NexoBackupFileTree.setMode(destDir, mode or 0x1c0) }
                }
                return FileVisitResult.CONTINUE
            }
        })
    }
}
