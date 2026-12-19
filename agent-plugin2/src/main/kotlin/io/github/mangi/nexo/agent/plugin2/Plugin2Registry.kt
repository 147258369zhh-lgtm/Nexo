package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONObject

/** Shared disk format. A write must start from a complete, unambiguous inventory. */
internal object Plugin2Registry {
    fun read(context: Context, strict: Boolean = true): List<Plugin2Record> {
        val root = File(context.filesDir, "plugin2")
        val file = File(root, "registry.json")
        require(!Files.isSymbolicLink(root.toPath()))
        if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
        val rows = JSONObject(file.readText(Charsets.UTF_8)).getJSONArray("plugins")
        val installed = File(root, "installed")
        val approvals = File(context.noBackupFilesDir, Plugin2Store.APPROVALS_DIRECTORY)
        val directoryClaims = mutableListOf<String>()
        val records = buildList {
            for (index in 0 until rows.length()) {
                try {
                    val row = rows.getJSONObject(index)
                    val id = row.getString("id")
                    directoryClaims.add(id)
                    if (row.has("enabled")) row.getBoolean("enabled")
                    val dir = row.getString("installDir")
                    val parent = ownedDirectory(installed, id)
                    val candidate = File(dir)
                    require(!Files.isSymbolicLink(candidate.toPath()) && candidate.canonicalFile.parentFile == parent.canonicalFile)
                    val manifest = File(candidate, "plugin.json")
                    require(Files.isRegularFile(manifest.toPath(), LinkOption.NOFOLLOW_LINKS))
                    add(decodeRecord(row, dir, manifest.readText(Charsets.UTF_8), approvals))
                } catch (error: Exception) {
                    if (strict) throw error
                    AndroidAgentLogger.warn("Plugin record unavailable: " + error.javaClass.simpleName)
                }
            }
        }
        val conflicts = conflicts(records.map { it.manifest }, directoryClaims)
        if (strict) require(conflicts.isEmpty()) { "PLUGIN2_STORAGE_OWNER_CONFLICT" }
        if (conflicts.isEmpty()) return records
        AndroidAgentLogger.warn("Ambiguous plugin storage owners excluded")
        return records.filterNot { it.id in conflicts }
    }

    fun ownedDirectory(root: File, id: String): File {
        require(Plugin2ManifestParser.isValidId(id))
        return checkedChild(root, safeFolderName(id))
    }

    /** Check each segment before mkdir, canonicalization or opening a database. */
    fun checkedChild(parent: File, name: String): File {
        require(name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name)
        val child = File(parent, name)
        require(!Files.isSymbolicLink(parent.toPath()) && !Files.isSymbolicLink(child.toPath()))
        return child
    }

    fun deleteTree(directory: File) {
        if (Files.notExists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(directory.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
        }
    }

    fun checkOwners(manifests: List<Plugin2Manifest>) {
        require(conflicts(manifests).isEmpty()) { "PLUGIN2_STORAGE_OWNER_CONFLICT" }
    }

    // Legacy substitution is not injective. Never rename or choose a winner for an existing collision.
    private fun conflicts(
        manifests: List<Plugin2Manifest>,
        directoryClaims: List<String> = manifests.map { it.id },
    ): Set<String> {
        val owners = mutableMapOf<String, String>()
        val ambiguous = mutableSetOf<String>()
        fun claim(key: String, id: String) {
            val existing = owners.putIfAbsent(key, id) ?: return
            ambiguous.add(existing)
            ambiguous.add(id)
        }
        for (id in directoryClaims) claim("dir:" + safeFolderName(id), id)
        for (manifest in manifests) {
            val id = manifest.id
            for (provider in manifest.contributes.providers) {
                claim("provider:" + Plugin2Store.providerStorageId(id, provider.id), id)
            }
        }
        return ambiguous
    }


    fun write(rootDir: File, registryFile: File, records: List<Plugin2Record>) {
        val arr = JSONArray()
        records.forEach { r ->
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("version", r.version)
                    .put("enabled", r.enabled)
                    .put("sourceKind", r.sourceKind)
                    .put("sourcePath", r.sourcePath)
                    .put("installDir", r.installDir)
                    .put("installedAt", r.installedAt)
                    .put("updatedAt", r.updatedAt)
                    .put("consecutiveFailures", r.consecutiveFailures)
                    .put("trippedReason", r.trippedReason ?: "")
                    .put("trustTier", r.trustTier.wireValue)
                    .put("auditDigest", r.auditDigest),
            )
        }
        val pending = File.createTempFile("registry-", ".new", rootDir)
        try {
            FileOutputStream(pending).use { output ->
                output.write(JSONObject().put("plugins", arr).toString(2).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            Files.move(pending.toPath(), registryFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            pending.delete()
        }
    }

    private fun decodeRecord(obj: JSONObject, installDir: String, raw: String,
        approvals: File,
    ): Plugin2Record {
        val root = JSONObject(raw)
        val manifest = Plugin2ManifestParser.parse(root)
        require(manifest.id == obj.getString("id") && manifest.version == obj.getString("version"))
        val kind = obj.optString("sourceKind", "dev")
        val source = obj.optString("sourcePath", installDir)
        val resolvedTier = PluginTrustTier.resolveFromSourceKind(kind)
        val storedTier = obj.optString("trustTier").takeIf(String::isNotBlank)?.let(PluginTrustTier::fromWireValue)
        val trustTier = if (storedTier == PluginTrustTier.THIRD_PARTY_IMPORTED) PluginTrustTier.THIRD_PARTY_IMPORTED else resolvedTier
        val requiresApproval = manifest.requiresApprovalForUiOrPrivileged() || trustTier.isThirdParty
        val approved = !requiresApproval ||
            Files.isRegularFile(scopedApprovalFile(approvals, manifest, kind, source, root).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
            Files.isRegularFile(legacyApprovalFile(approvals, manifest.id, installDir, raw).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
        return Plugin2Record(
            id = manifest.id, version = manifest.version, enabled = obj.optBoolean("enabled", true), approved = approved,
            sourceKind = kind, sourcePath = source, installDir = installDir,
            installedAt = obj.optLong("installedAt", 0L), updatedAt = obj.optLong("updatedAt", 0L),
            consecutiveFailures = obj.optInt("consecutiveFailures", 0),
            trippedReason = obj.optString("trippedReason").takeIf(String::isNotBlank), manifest = manifest,
            trustTier = trustTier, auditDigest = obj.optString("auditDigest"),
        )
    }

    fun scopedApprovalFile(directory: File, manifest: Plugin2Manifest, kind: String, source: String, root: JSONObject): File {
        val permissions = manifest.declaredPermissions().toSet().intersect(MiniAppPermissions.EXPLICIT_CONSENT_REQUIRED)
        val scope = JSONObject().put("permissions", JSONArray(permissions.sorted()))
        for (key in listOf("runtime", "login", "network", "triggers", "watchers", "requires")) {
            root.opt(key)?.let { scope.put(key, it) }
        }
        val contributes = root.getJSONObject("contributes")
        for (key in listOf("tools", "commands", "providers", "hooks", "screens", "uiEntries", "configPage", "styleTokens")) {
            contributes.opt(key)?.let { scope.put(key, it) }
        }
        if (!scope.has("triggers")) contributes.opt("triggers")?.let { scope.put("triggers", it) }
        if (!scope.has("watchers")) contributes.opt("watchers")?.let { scope.put("watchers", it) }
        val origin = if (kind == "github") githubProjectLocation(source) else source
        val identity = JSONArray().put(manifest.id).put(kind).put(origin).put(scope)
        return File(directory, "v2-" + sha256(canonicalJson(identity)))
    }

    private fun canonicalJson(value: Any): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { key ->
            JSONObject.quote(key) + ":" + canonicalJson(value.get(key))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonicalJson(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    fun legacyApprovalFile(directory: File, id: String, dir: String,
        raw: String = File(dir, "plugin.json").readText(Charsets.UTF_8),
    ): File = File(directory, sha256("$id\u0000$dir\u0000$raw"))

    fun sha256(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).toHexString()
    fun safeFolderName(id: String): String = id.replace(Regex("[^A-Za-z0-9._-]"), "_")

    fun githubProjectLocation(source: String): String =
        source.replaceFirst(Regex("/tree/[0-9a-fA-F]{40,64}(?=/|$)"), "/tree")

}
