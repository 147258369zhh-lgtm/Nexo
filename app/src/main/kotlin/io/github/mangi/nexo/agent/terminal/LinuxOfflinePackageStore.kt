package io.github.mangi.nexo.agent.terminal

import android.content.Context
import android.system.Os
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

internal data class LinuxOfflineManifest(
    val distribution: LinuxDistribution,
    val baseVersion: String? = null,
    val baseArtifactFile: String? = null,
    val commonToolsReady: Boolean = false,
    val commonToolsRevision: Int = 0,
    val installedProfiles: List<String> = emptyList(),
    val apkAnalysisInstalled: Boolean = false,
)

internal data class DebVerifyReport(
    val verifiedCount: Int,
    val rejectedCount: Int,
) {
    val usable: Boolean get() = verifiedCount > 0 && rejectedCount == 0
}

/**
 * 持久化本地校验包仓（位于 App 私有目录 filesDir/linux-environment/store，始终保持 App UID 属主）：
 * - rootfs/: 经 SHA-256 校验后的 Debian 13 ARM64 rootfs 归档
 * - tools/: 经 SHA-256 校验后的 Nexo 托管 SDK、JDK、Maven、Gradle、Rust、APK/Frida 归档
 * - apt/<distro>/debs/: 保留的已下载 .deb 软件包 + 离线 APT Packages 索引 + SHA-256 清单
 * - cache/{uv,npm,pip}: Python/Node 工具离线缓存
 * - snapshots/: 解释型语言（uv/npm）在线安装完成后的 SHA-256 校验离线快照
 * - state/: 已安装状态与校验清单，支持断网在 PRoot 与 Root chroot 间无缝切换与升级保数据
 */
internal object LinuxOfflinePackageStore {
    const val GUEST_STORE_PATH = "/nexo-pkg-store"
    private const val STORE_RELATIVE = "linux-environment/store"

    fun storeDir(context: Context): File {
        val primary = File(context.applicationContext.filesDir, STORE_RELATIVE)
        if (primary.exists() && (!primary.canRead() || !primary.canWrite())) {
            return File(context.applicationContext.filesDir, "linux-environment/store-user")
        }
        return primary
    }
    fun rootfsDir(context: Context): File = File(storeDir(context), "rootfs")
    fun toolsDir(context: Context): File = File(storeDir(context), "tools")
    fun fridaDir(context: Context): File = File(toolsDir(context), "frida")
    fun aptDebsDir(context: Context, distribution: LinuxDistribution): File =
        File(storeDir(context), "apt/${distribution.wireName}/debs")
    fun uvCacheDir(context: Context): File = File(storeDir(context), "cache/uv")
    fun npmCacheDir(context: Context): File = File(storeDir(context), "cache/npm")
    fun pipCacheDir(context: Context): File = File(storeDir(context), "cache/pip")
    fun snapshotsDir(context: Context): File = File(storeDir(context), "snapshots")
    fun stateDir(context: Context): File = File(storeDir(context), "state")

    fun rootfsFile(context: Context, artifact: VerifiedArtifact): File =
        File(rootfsDir(context), artifact.fileName)

    fun toolFile(context: Context, artifact: VerifiedArtifact): File =
        File(toolsDir(context), artifact.fileName)

    fun snapshotFile(context: Context, id: String): File =
        File(snapshotsDir(context), "$id.tar.gz")

    fun manifestFile(context: Context, distribution: LinuxDistribution): File =
        File(stateDir(context), "${distribution.wireName}-manifest.json")

    fun debsShaFile(context: Context, distribution: LinuxDistribution): File =
        File(stateDir(context), "${distribution.wireName}-debs-sha256.json")

    fun snapshotsShaFile(context: Context): File =
        File(stateDir(context), "snapshots-sha256.json")

    @Suppress("DEPRECATION")
    fun prepareStoreLayout(context: Context): File {
        val root = storeDir(context)
        listOf(
            root,
            rootfsDir(context),
            toolsDir(context),
            fridaDir(context),
            aptDebsDir(context, LinuxDistribution.UBUNTU),
            aptDebsDir(context, LinuxDistribution.DEBIAN),
            uvCacheDir(context),
            npmCacheDir(context),
            pipCacheDir(context),
            snapshotsDir(context),
            stateDir(context),
        ).forEach { dir ->
            dir.mkdirs()
            dir.setReadable(true, false)
            dir.setExecutable(true, false)
        }
        return root
    }

    /** 宿主 filesDir 属主（如 10549:10549），用于 Root 侧写入后还原权限，确保普通模式和撤销 Root 后仍可读写。 */
    fun appOwnerSpec(context: Context): String? = runCatching {
        val st = Os.stat(context.applicationContext.filesDir.absolutePath)
        "${st.st_uid}:${st.st_gid}"
    }.getOrNull()

    suspend fun restoreStoreOwnership(context: Context) {
        if (!TerminalRuntime.rootAvailable) return
        val owner = appOwnerSpec(context) ?: return
        val store = shellQuote(storeDir(context).absolutePath)
        val parentQuoted = shellQuote(context.applicationContext.filesDir.absolutePath)
        val script = """
            ${AndroidBusyBox.discoveryScript()}
            if [ -n "${'$'}nexo_busybox" ]; then
              "${'$'}nexo_busybox" find $store -user 0 -exec "${'$'}nexo_busybox" chown -h $owner {} + 2>/dev/null || true
              "${'$'}nexo_busybox" find $store -type d -exec "${'$'}nexo_busybox" chmod 0755 {} + 2>/dev/null || true
              "${'$'}nexo_busybox" find $store -type f -exec "${'$'}nexo_busybox" chmod 0644 {} + 2>/dev/null || true
            else
              chown -hR $owner $store 2>/dev/null || true
              chmod -R a+rX $store 2>/dev/null || true
            fi
            ${AndroidBusyBox.readSelinuxContextScript(parentQuoted, variable = "nexo_ctx")}
            ${AndroidBusyBox.applySelinuxContextScript(store, variable = "nexo_ctx")}
        """.trimIndent()
        InstallerShellRunner.run(script, 30, TerminalEnvironment.ANDROID, identity = "root")
    }

    suspend fun restoreWorkspaceOwnership(context: Context, workspacePath: String = TerminalRuntime.userWorkspacePath) {
        if (!TerminalRuntime.rootAvailable) return
        val owner = appOwnerSpec(context) ?: return
        if (owner == "0:0") return
        val uid = owner.substringBefore(':')
        val quoted = shellQuote(workspacePath)
        val parentQuoted = shellQuote(context.applicationContext.filesDir.absolutePath)
        val script = """
            ${AndroidBusyBox.discoveryScript()}
            if [ -d $quoted ]; then
              if [ -n "${'$'}nexo_busybox" ]; then
                "${'$'}nexo_busybox" find $quoted -user 0 -exec "${'$'}nexo_busybox" chown -h $owner {} + 2>/dev/null || true
                "${'$'}nexo_busybox" find $quoted -user $uid -type d ! -perm -0700 -exec "${'$'}nexo_busybox" chmod u+rwx {} + 2>/dev/null || true
              else
                chown -hR $owner $quoted 2>/dev/null || true
                chmod -R u+rwX $quoted 2>/dev/null || true
              fi
              ${AndroidBusyBox.readSelinuxContextScript(parentQuoted, variable = "nexo_ctx")}
              ${AndroidBusyBox.applySelinuxContextScript(quoted, variable = "nexo_ctx")}
            fi
        """.trimIndent()
        InstallerShellRunner.run(script, 30, TerminalEnvironment.ANDROID, identity = "root")
    }

    @Synchronized
    fun readManifest(context: Context, distribution: LinuxDistribution): LinuxOfflineManifest {
        val file = manifestFile(context, distribution)
        if (!file.isFile) return LinuxOfflineManifest(distribution)
        return runCatching {
            val json = JSONObject(file.readText())
            val profiles = buildList {
                val array = json.optJSONArray("installedProfiles") ?: JSONArray()
                for (i in 0 until array.length()) {
                    array.optString(i).takeIf(String::isNotBlank)?.let(::add)
                }
            }
            LinuxOfflineManifest(
                distribution = distribution,
                baseVersion = json.optString("baseVersion").takeIf { it.isNotBlank() && it != "null" },
                baseArtifactFile = json.optString("baseArtifactFile").takeIf { it.isNotBlank() && it != "null" },
                commonToolsReady = json.optBoolean("commonToolsReady", false),
                commonToolsRevision = json.optInt("commonToolsRevision", 0),
                installedProfiles = profiles,
                apkAnalysisInstalled = json.optBoolean("apkAnalysisInstalled", false),
            )
        }.getOrElse { LinuxOfflineManifest(distribution) }
    }

    @Synchronized
    fun writeManifest(context: Context, manifest: LinuxOfflineManifest) {
        prepareStoreLayout(context)
        val file = manifestFile(context, manifest.distribution)
        val json = JSONObject()
            .put("distribution", manifest.distribution.wireName)
            .put("baseVersion", manifest.baseVersion ?: JSONObject.NULL)
            .put("baseArtifactFile", manifest.baseArtifactFile ?: JSONObject.NULL)
            .put("commonToolsReady", manifest.commonToolsReady)
            .put("commonToolsRevision", manifest.commonToolsRevision)
            .put("installedProfiles", JSONArray(manifest.installedProfiles.distinct()))
            .put("apkAnalysisInstalled", manifest.apkAnalysisInstalled)
            .put("updatedAt", System.currentTimeMillis())
        atomicWriteText(file, json.toString())
    }

    @Synchronized
    fun recordBaseInstalled(
        context: Context,
        distribution: LinuxDistribution,
        version: String,
        artifactFile: String,
    ) {
        val current = readManifest(context, distribution)
        writeManifest(
            context,
            current.copy(
                baseVersion = version,
                baseArtifactFile = artifactFile,
            ),
        )
    }

    @Synchronized
    fun recordCommonToolsInstalled(
        context: Context,
        distribution: LinuxDistribution,
        revision: Int,
    ) {
        val current = readManifest(context, distribution)
        writeManifest(
            context,
            current.copy(
                commonToolsReady = true,
                commonToolsRevision = revision,
            ),
        )
    }

    @Synchronized
    fun recordProfileInstalled(context: Context, distribution: LinuxDistribution, profileId: String) {
        val current = readManifest(context, distribution)
        val updated = (current.installedProfiles + profileId).distinct()
        writeManifest(context, current.copy(installedProfiles = updated))
    }

    @Synchronized
    fun recordApkAnalysisInstalled(context: Context, distribution: LinuxDistribution) {
        val current = readManifest(context, distribution)
        writeManifest(context, current.copy(apkAnalysisInstalled = true))
    }

    /**
     * 扫描已有 rootfs 中已就绪的能力标记并合并进 manifest，确保升级或老安装不丢失已装工具。
     */
    suspend fun harvestFromRootfs(
        context: Context,
        distribution: LinuxDistribution,
        rootfs: File,
    ): LinuxOfflineManifest {
        prepareStoreLayout(context)
        val current = readManifest(context, distribution)
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)) return current

        val version = UbuntuEnvironmentInstaller.readInstalledVersion(rootfs) ?: current.baseVersion

        val commonMarker = File(rootfs, LinuxEnvironmentPaths.COMMON_TOOLS_MARKER)
        val commonReady = current.commonToolsReady || commonMarker.isFile
        val commonRevision = maxOf(
            current.commonToolsRevision,
            if (commonMarker.isFile) 1 else 0,
        )

        val discoveredProfiles = linkedSetOf<String>()
        discoveredProfiles.addAll(current.installedProfiles)
        val catalog = LinuxPackageProfiles.ALL +
            listOfNotNull(
                LinuxPlaywrightProfile.profile.takeIf { it.specs.containsKey(distribution) },
                LinuxFridaClientProbe.profile(LinuxEnvironmentPaths.backendOf(rootfs.absolutePath))
                    .takeIf { LinuxFridaClientProbe.supports(distribution) },
            )
        catalog.forEach { profile ->
            val marker = File(rootfs, profile.markerName)
            if (marker.isFile && marker.readText().contains("ready=true")) {
                discoveredProfiles += profile.id
            }
        }
        val apkReady = current.apkAnalysisInstalled || File(rootfs, LinuxEnvironmentPaths.APK_ANALYSIS_MARKER).isFile

        // 从已有 rootfs 回收 /var/cache/apt/archives 中的完整 .deb 包（不改动原 rootfs）
        run {
            val debTarget = aptDebsDir(context, distribution)
            val cacheDir = File(rootfs, "var/cache/apt/archives")
            val canReadDirectly = cacheDir.isDirectory && cacheDir.canRead()
            if (canReadDirectly) {
                cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".deb") && f.length() > 0 }?.forEach { deb ->
                    val dest = File(debTarget, deb.name)
                    if (!dest.exists() || dest.length() != deb.length()) {
                        runCatching { deb.copyTo(dest, overwrite = true) }
                    }
                }
            } else if (TerminalRuntime.rootAvailable) {
                val owner = appOwnerSpec(context)
                val copyScript = """
                    ${AndroidBusyBox.discoveryScript()}
                    if [ -d ${shellQuote(cacheDir.absolutePath)} ]; then
                      "${'$'}nexo_busybox" mkdir -p ${shellQuote(debTarget.absolutePath)}
                      for nexo_deb in ${shellQuote(cacheDir.absolutePath)}/*.deb; do
                        [ -f "${'$'}nexo_deb" ] || continue
                        nexo_name=${'$'}(basename "${'$'}nexo_deb")
                        if [ ! -e ${shellQuote(debTarget.absolutePath)}"/${'$'}nexo_name" ]; then
                          "${'$'}nexo_busybox" cp "${'$'}nexo_deb" ${shellQuote(debTarget.absolutePath)}"/${'$'}nexo_name" 2>/dev/null || true
                        fi
                      done
                      ${if (owner != null) "\"${'$'}nexo_busybox\" chown -R $owner ${shellQuote(debTarget.absolutePath)} 2>/dev/null || true" else ""}
                    fi
                """.trimIndent()
                InstallerShellRunner.run(copyScript, 60, TerminalEnvironment.ANDROID, identity = "root")
            }
            sealDebStore(context, distribution)
        }

        val merged = current.copy(
            baseVersion = version,
            commonToolsReady = commonReady,
            commonToolsRevision = commonRevision,
            installedProfiles = discoveredProfiles.toList(),
            apkAnalysisInstalled = apkReady,
        )
        writeManifest(context, merged)
        return merged
    }

    /** 为 Debian 本地 .deb 仓生成 SHA-256 密封清单；离线/Root 安装前凭此清单逐包验签。 */
    @Synchronized
    fun sealDebStore(context: Context, distribution: LinuxDistribution): Int {
        val debsDir = aptDebsDir(context, distribution)
        if (!debsDir.isDirectory) return 0
        val existing = readShaIndex(debsShaFile(context, distribution))
        val updated = JSONObject()
        var count = 0
        val debFiles = debsDir.listFiles { f -> f.isFile && f.name.endsWith(".deb") && f.length() > 0 }
            ?.sortedBy { it.name } ?: emptyList()
        debFiles.forEach { deb ->
            val prev = existing.optJSONObject(deb.name)
            val entry = if (prev != null && prev.optLong("size", -1L) == deb.length() &&
                prev.optString("sha256").length == 64
            ) {
                // Newly added files always get fresh digest; unchanged size preserves verified hash unless missing
                prev
            } else {
                JSONObject()
                    .put("size", deb.length())
                    .put("sha256", sha256OfFile(deb))
            }
            updated.put(deb.name, entry)
            count++
        }
        atomicWriteText(debsShaFile(context, distribution), updated.toString())
        return count
    }

    /** 逐包校验本地 .deb 仓的 SHA-256，剔除损坏或未登记文件，确保离线和 Root 模式只使用可信包。 */
    @Synchronized
    fun verifyDebStoreForOfflineInstall(context: Context, distribution: LinuxDistribution): DebVerifyReport {
        val debsDir = aptDebsDir(context, distribution)
        val shaFile = debsShaFile(context, distribution)
        if (!debsDir.isDirectory || !shaFile.isFile) return DebVerifyReport(0, 0)
        val index = readShaIndex(shaFile)
        var verified = 0
        var rejected = 0
        debsDir.listFiles { f -> f.isFile && f.name.endsWith(".deb") }?.forEach { deb ->
            val expected = index.optJSONObject(deb.name)
            val expectedSize = expected?.optLong("size", -1L) ?: -1L
            val expectedSha = expected?.optString("sha256").orEmpty()
            val ok = expected != null &&
                deb.length() == expectedSize &&
                expectedSha.length == 64 &&
                sha256OfFile(deb) == expectedSha
            if (ok) {
                verified++
            } else {
                rejected++
                AndroidAgentLogger.warn("Offline deb verification rejected file=${deb.name}")
                deb.delete()
            }
        }
        return DebVerifyReport(verified, rejected)
    }

    @Synchronized
    fun sealSnapshot(context: Context, id: String, archive: File) {
        if (!archive.isFile || archive.length() <= 0L) return
        prepareStoreLayout(context)
        val shaFile = snapshotsShaFile(context)
        val index = readShaIndex(shaFile)
        index.put(
            id,
            JSONObject()
                .put("fileName", archive.name)
                .put("size", archive.length())
                .put("sha256", sha256OfFile(archive)),
        )
        atomicWriteText(shaFile, index.toString())
    }

    @Synchronized
    fun verifySnapshot(context: Context, id: String, archive: File): Boolean {
        if (!archive.isFile || archive.length() <= 0L) return false
        val index = readShaIndex(snapshotsShaFile(context))
        val expected = index.optJSONObject(id) ?: return false
        return archive.length() == expected.optLong("size", -1L) &&
            expected.optString("sha256").let { it.length == 64 && it == sha256OfFile(archive) }
    }

    /**
     * 在 guest 内执行的 POSIX 脚本：将 /var/cache/apt/archives 中的 .deb 汇入本地仓并用 dpkg-deb 生成 Packages 索引。
     * 不依赖 dpkg-dev（dpkg-scanpackages），只用基础 Debian 自带工具即可工作。
     */
    fun exportGuestDebsAndIndexScript(
        storeGuestRoot: String = GUEST_STORE_PATH,
        distribution: LinuxDistribution = LinuxDistribution.UBUNTU,
    ): String = """
        nexo_deb_dir=${shellQuote("$storeGuestRoot/apt/${distribution.wireName}/debs")}
        mkdir -p "${'$'}nexo_deb_dir" 2>/dev/null || true
        if [ -d "${'$'}nexo_deb_dir" ]; then
          for nexo_deb in /var/cache/apt/archives/*.deb; do
            [ -f "${'$'}nexo_deb" ] || continue
            nexo_base=${'$'}(basename "${'$'}nexo_deb")
            if [ ! -s "${'$'}nexo_deb_dir/${'$'}nexo_base" ]; then
              cp -p "${'$'}nexo_deb" "${'$'}nexo_deb_dir/${'$'}nexo_base.tmp" 2>/dev/null && mv -f "${'$'}nexo_deb_dir/${'$'}nexo_base.tmp" "${'$'}nexo_deb_dir/${'$'}nexo_base" || rm -f "${'$'}nexo_deb_dir/${'$'}nexo_base.tmp"
            fi
          done
          ${rebuildAptPackagesIndexScript(storeGuestRoot, distribution)}
        fi
    """.trimIndent()

    fun rebuildAptPackagesIndexScript(
        storeGuestRoot: String = GUEST_STORE_PATH,
        distribution: LinuxDistribution = LinuxDistribution.UBUNTU,
    ): String = """
        nexo_deb_dir=${shellQuote("$storeGuestRoot/apt/${distribution.wireName}/debs")}
        if [ -d "${'$'}nexo_deb_dir" ]; then
          nexo_pkg_tmp="${'$'}nexo_deb_dir/Packages.tmp.$$"
          : > "${'$'}nexo_pkg_tmp"
          for nexo_deb in "${'$'}nexo_deb_dir"/*.deb; do
            [ -f "${'$'}nexo_deb" ] || continue
            nexo_base=${'$'}(basename "${'$'}nexo_deb")
            nexo_ctrl=${'$'}(dpkg-deb -f "${'$'}nexo_deb" 2>/dev/null) || continue
            nexo_size=${'$'}(wc -c < "${'$'}nexo_deb" | tr -d '[:space:]')
            nexo_sha=${'$'}(sha256sum "${'$'}nexo_deb" | awk '{print ${'$'}1}')
            [ -n "${'$'}nexo_ctrl" ] && [ -n "${'$'}nexo_size" ] && [ -n "${'$'}nexo_sha" ] || continue
            printf '%s\nFilename: ./%s\nSize: %s\nSHA256: %s\n\n' "${'$'}nexo_ctrl" "${'$'}nexo_base" "${'$'}nexo_size" "${'$'}nexo_sha" >> "${'$'}nexo_pkg_tmp"
          done
          mv -f "${'$'}nexo_pkg_tmp" "${'$'}nexo_deb_dir/Packages"
        fi
    """.trimIndent()

    private fun readShaIndex(file: File): JSONObject =
        runCatching { if (file.isFile) JSONObject(file.readText()) else JSONObject() }.getOrElse { JSONObject() }

    private fun atomicWriteText(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp.${System.nanoTime()}")
        try {
            tmp.writeText(text)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
            }
        } finally {
            tmp.delete()
        }
    }

    internal fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
