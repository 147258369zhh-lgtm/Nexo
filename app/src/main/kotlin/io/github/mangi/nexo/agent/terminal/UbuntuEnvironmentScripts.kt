package io.github.mangi.nexo.agent.terminal

import java.io.File

/**
 * Ubuntu 24.04 LTS (`noble`) 的纯脚本与官方归档元数据生成器：
 * - 官方 Canonical SHA-256 校验包（直连国内镜像与官方源，无 gh-proxy）；
 * - 完整四组件 (`main restricted universe multiverse`) DEB822 源与 `nexo-apt` 脚本；
 * - 默认 `C.UTF-8`、`uv` 全局 `/opt/nexo/venv` + PyPI 镜像、npm 镜像配置。
 */
internal object UbuntuEnvironmentScripts {
    const val UBUNTU_VERSION: String = "24.04.5"
    const val UBUNTU_SUITE: String = "noble"
    const val DEFAULT_PYPI_INDEX: String = "https://pypi.tuna.tsinghua.edu.cn/simple"
    const val DEFAULT_NPM_REGISTRY: String = "https://registry.npmmirror.com"
    const val APT_REPAIR_FAILED_EXIT_CODE: Int = 72

    val AGENT_PACKAGES: List<String> = listOf(
        "7zip", "aria2", "bash", "bat", "bc", "bind9-dnsutils", "binutils", "ca-certificates",
        "coreutils", "curl", "diffutils", "dos2unix", "fd-find", "file", "findutils", "fzf",
        "gawk", "git", "gnupg", "grep", "gzip", "htop", "iproute2", "jq", "less", "libatomic1",
        "lsof", "nano", "ncdu", "netcat-openbsd", "openssl", "openssh-client", "patch", "patchelf",
        "poppler-utils", "procps", "ripgrep", "rsync", "sed", "sqlite3", "tar",
        "tesseract-ocr", "tesseract-ocr-eng", "tesseract-ocr-chi-sim", "tmux", "tree", "unzip",
        "util-linux", "vim-tiny", "wget", "xmlstarlet", "xxd", "xz-utils", "zip", "zstd",
    )

    fun defaultAptMirrors(abis: List<String> = listOf("arm64-v8a")): List<DebianAptMirror> =
        UbuntuMirrorProber.BUILTIN_MIRRORS.map { mirror ->
            val url = mirror.aptBaseUrlForAbis(abis)
            DebianAptMirror(mirror.id, url, url)
        }

    fun deb822SourcesText(baseUrl: String): String = """
        Types: deb
        URIs: ${baseUrl.trimEnd('/')}
        Suites: $UBUNTU_SUITE $UBUNTU_SUITE-updates $UBUNTU_SUITE-backports $UBUNTU_SUITE-security
        Components: main restricted universe multiverse
        Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
    """.trimIndent() + "\n"

    fun nexoEnvProfileScript(): String = """
        export LANG=C.UTF-8
        export LC_ALL=C.UTF-8
        export VIRTUAL_ENV=${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}
        export UV_DEFAULT_INDEX="$DEFAULT_PYPI_INDEX"
        export PIP_INDEX_URL="$DEFAULT_PYPI_INDEX"
        export npm_config_registry="$DEFAULT_NPM_REGISTRY"
        case ":${'$'}PATH:" in
          *":${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin:"*) ;;
          *) export PATH="${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin:${'$'}PATH" ;;
        esac
    """.trimIndent() + "\n"

    fun etcEnvironmentText(): String = """
        LANG=C.UTF-8
        LC_ALL=C.UTF-8
        VIRTUAL_ENV=${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}
        UV_DEFAULT_INDEX=$DEFAULT_PYPI_INDEX
        PIP_INDEX_URL=$DEFAULT_PYPI_INDEX
        npm_config_registry=$DEFAULT_NPM_REGISTRY
        PATH=${ProotCommandBuilder.DEFAULT_LINUX_PATH}
    """.trimIndent() + "\n"

    fun pipConfText(indexUrl: String = DEFAULT_PYPI_INDEX): String =
        "[global]\nindex-url = $indexUrl\n"

    fun uvTomlText(indexUrl: String = DEFAULT_PYPI_INDEX): String =
        "[[index]]\nurl = \"$indexUrl\"\ndefault = true\n"

    fun npmrcText(registryUrl: String = DEFAULT_NPM_REGISTRY): String =
        "registry=$registryUrl\n"

    fun uvGlobalVenvBootstrapScript(
        pythonMirrors: List<String> = emptyList(),
        offlineOnly: Boolean = false,
    ): String = buildString {
        appendLine("set -e")
        appendLine("export LANG=C.UTF-8 LC_ALL=C.UTF-8")
        appendLine("export UV_PYTHON_INSTALL_DIR=/opt/nexo/python")
        appendLine("export UV_PYTHON_BIN_DIR=/usr/local/bin")
        appendLine("export UV_PYTHON_INSTALL_BIN=1")
        appendLine("export UV_DEFAULT_INDEX=${shellQuote(DEFAULT_PYPI_INDEX)}")
        val allMirrors = (pythonMirrors + listOf(
            "https://mirror.nju.edu.cn/github-release/astral-sh/python-build-standalone",
            "https://gh-proxy.com/https://github.com/astral-sh/python-build-standalone/releases/download",
        )).distinct()
        if (offlineOnly) {
            appendLine("UV_OFFLINE=1 uv python install --default || true")
        } else {
            appendLine("nexo_py_ready=0")
            appendLine("if uv python find >/dev/null 2>&1; then nexo_py_ready=1; fi")
            allMirrors.forEach { mirror ->
                appendLine("if [ \"${'$'}nexo_py_ready\" = 0 ] && UV_PYTHON_INSTALL_MIRROR=${shellQuote(mirror)} uv python install --default; then nexo_py_ready=1; fi")
            }
            appendLine("if [ \"${'$'}nexo_py_ready\" = 0 ] && uv python install --default; then nexo_py_ready=1; fi")
        }
        appendLine("mkdir -p /opt/nexo")
        appendLine("if [ \"${'$'}{nexo_py_ready:-0}\" = 1 ] || uv python find >/dev/null 2>&1; then")
        appendLine("  uv venv --allow-existing --seed ${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}")
        appendLine("elif [ -x /usr/bin/python3 ]; then")
        appendLine("  uv venv --allow-existing --seed --python /usr/bin/python3 ${ProotCommandBuilder.DEFAULT_GLOBAL_VENV} || true")
        appendLine("fi")
    }

    fun readInstalledVersion(rootfs: File): String? {
        val osRelease = File(rootfs, "etc/os-release")
        if (osRelease.isFile) {
            val parsed = runCatching {
                val lines = osRelease.readLines()
                val pretty = lines.firstOrNull { it.startsWith("PRETTY_NAME=") }
                    ?.substringAfter('=')?.trim()?.trim('"')
                val versionId = lines.firstOrNull { it.startsWith("VERSION_ID=") }
                    ?.substringAfter('=')?.trim()?.trim('"')
                val precise = pretty?.let { Regex("""\b([0-9]+\.[0-9]+(?:\.[0-9]+)?)\b""").find(it)?.groupValues?.get(1) }
                precise ?: versionId?.takeIf { it.matches(Regex("[0-9]+(?:\\.[0-9]+){0,2}")) }
            }.getOrNull()
            if (!parsed.isNullOrBlank()) return parsed
        }
        return runCatching {
            File(rootfs, "etc/debian_version").readText().trim()
                .takeIf { it.matches(Regex("[0-9]+(?:\\.[0-9]+){0,2}")) }
        }.getOrNull()
    }

    fun aptMirrorScript(
        customMirrors: List<DebianAptMirror> = emptyList(),
        abis: List<String> = listOf("arm64-v8a"),
    ): String = "#!/bin/sh\n${aptMirrorScriptBody(customMirrors, abis)}"

    private fun aptMirrorScriptBody(
        customMirrors: List<DebianAptMirror>,
        abis: List<String>,
    ): String {
        val mirrors = (customMirrors + defaultAptMirrors(abis)).distinctBy { it.id }
        val mirrorCases = mirrors.joinToString("\n") { mirror ->
            "${mirror.id}) nexo_apt_uri=${shellQuote(mirror.archiveBaseUrl.trimEnd('/'))} ;;"
        }
        val rebuildIndex = LinuxOfflinePackageStore.rebuildAptPackagesIndexScript(
            distribution = LinuxDistribution.UBUNTU,
        )
        val exportDebs = LinuxOfflinePackageStore.exportGuestDebsAndIndexScript(
            distribution = LinuxDistribution.UBUNTU,
        )
        val offlineRepo = "${LinuxOfflinePackageStore.GUEST_STORE_PATH}/apt/ubuntu/debs"
        return """
            set -u
            export LANG=C.UTF-8 LC_ALL=C.UTF-8 DEBIAN_FRONTEND=noninteractive
            export JAVA_TOOL_OPTIONS="${'$'}{JAVA_TOOL_OPTIONS:--Xmx512m -Xms32m -XX:MaxMetaspaceSize=192m -XX:+UseSerialGC}"
            mkdir -p /etc/dpkg/dpkg.cfg.d /etc/apt/apt.conf.d 2>/dev/null || true
            if [ ! -f /etc/dpkg/dpkg.cfg.d/99nexo-rootless ]; then
              printf 'force-unsafe-io\n' > /etc/dpkg/dpkg.cfg.d/99nexo-rootless 2>/dev/null || true
            fi
            nexo_apt_clear_stale_locks() {
              if ! pgrep -x apt-get >/dev/null 2>&1 && ! pgrep -x dpkg >/dev/null 2>&1; then
                rm -f /var/lib/dpkg/lock /var/lib/dpkg/lock-frontend /var/lib/apt/lists/lock /var/cache/apt/archives/lock 2>/dev/null || true
              fi
            }
            nexo_apt() {
              apt-get \
                -o APT::Sandbox::User=root \
                -o APT::Cache-Start=100000000 \
                -o Acquire::Retries=4 \
                -o Acquire::http::Timeout=25 \
                -o Acquire::https::Timeout=25 \
                -o Acquire::http::Pipeline-Depth=0 \
                -o APT::Keep-Downloaded-Packages=true \
                -o Dpkg::Options::=--force-confdef \
                -o Dpkg::Options::=--force-confold \
                -o Dpkg::Options::=--force-unsafe-io \
                "${'$'}@"
            }
            nexo_apt_write_sources() {
              nexo_use_http=${'$'}{2:-0}
              case "${'$'}1" in
                $mirrorCases
                *) return 64 ;;
              esac
              nexo_effective_uri="${'$'}nexo_apt_uri"
              if [ "${'$'}nexo_use_http" = 1 ]; then
                nexo_effective_uri=${'$'}(printf '%s' "${'$'}nexo_apt_uri" | sed 's|^https://|http://|')
              fi
              rm -f /etc/apt/sources.list /etc/apt/sources.list.d/ubuntu.sources
              mkdir -p /etc/apt/sources.list.d
              printf 'Types: deb\nURIs: %s\nSuites: %s\nComponents: main restricted universe multiverse\nSigned-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n' \
                "${'$'}nexo_effective_uri" "$UBUNTU_SUITE $UBUNTU_SUITE-updates $UBUNTU_SUITE-backports $UBUNTU_SUITE-security" > /etc/apt/sources.list.d/nexo-ubuntu.sources
            }
            nexo_apt_bootstrap_ca() {
              [ -s /etc/ssl/certs/ca-certificates.crt ] && return 0
              nexo_apt_write_sources "${'$'}1" 1 || return 1
              nexo_apt --error-on=any update || nexo_apt -o Acquire::ForceIPv4=true --error-on=any update || return 1
              nexo_apt install -y --no-install-recommends ca-certificates || return 1
            }
            nexo_apt_healthy() {
              nexo_audit=${'$'}(dpkg --audit) || return 1
              if [ -n "${'$'}nexo_audit" ]; then
                printf '%s\n' "${'$'}nexo_audit" >&2
                return 1
              fi
              nexo_apt check
            }
            nexo_apt_repair() {
              nexo_apt_clear_stale_locks
              nexo_apt_healthy && return 0
              if dpkg --force-confdef --force-confold --force-unsafe-io --configure -a && nexo_apt_healthy; then return 0; fi
              nexo_apt --fix-broken --no-remove install -y --no-install-recommends || return 1
              dpkg --force-confdef --force-confold --force-unsafe-io --configure -a && nexo_apt_healthy
            }
            nexo_apt_install_offline() {
              [ -d ${shellQuote(offlineRepo)} ] || return 1
              $rebuildIndex
              [ -s ${shellQuote("$offlineRepo/Packages")} ] || return 1
              nexo_off_list=${'$'}(mktemp /tmp/nexo-offline-apt.XXXXXX.list)
              nexo_off_lists=${'$'}(mktemp -d /tmp/nexo-offline-lists.XXXXXX)
              mkdir -p "${'$'}nexo_off_lists/partial"
              printf 'deb [trusted=yes] file://%s ./\n' ${shellQuote(offlineRepo)} > "${'$'}nexo_off_list"
              nexo_off_rc=0
              nexo_apt -o Dir::Etc::sourcelist="${'$'}nexo_off_list" -o Dir::Etc::sourceparts=- -o Dir::State::lists="${'$'}nexo_off_lists" -o Acquire::Check-Valid-Until=false update || nexo_off_rc=1
              if [ "${'$'}nexo_off_rc" = 0 ]; then
                nexo_apt -o Dir::Etc::sourcelist="${'$'}nexo_off_list" -o Dir::Etc::sourceparts=- -o Dir::State::lists="${'$'}nexo_off_lists" -o Acquire::Check-Valid-Until=false --no-download --allow-unauthenticated install -y --no-install-recommends "${'$'}@" || nexo_off_rc=1
              fi
              rm -rf "${'$'}nexo_off_list" "${'$'}nexo_off_lists"
              [ "${'$'}nexo_off_rc" = 0 ] || return 1
              nexo_apt_healthy || return $APT_REPAIR_FAILED_EXIT_CODE
            }
            nexo_offline_only=0
            case "${'$'}{1:-}" in
              install)
                nexo_action=install; shift
                if [ "${'$'}{1:-}" = "--offline" ]; then nexo_offline_only=1; shift; fi
                [ "${'$'}#" -gt 0 ] || exit 64
                ;;
              update) nexo_action=update ;;
              upgrade) nexo_action=upgrade ;;
              *) echo 'usage: nexo-apt install [--offline] PACKAGE... | update | upgrade' >&2; exit 64 ;;
            esac
            if [ "${'$'}nexo_offline_only" = 1 ]; then
              nexo_apt_install_offline "${'$'}@" && exit 0
              exit 1
            fi
            nexo_apt_clear_stale_locks
            for nexo_apt_mirror in ${mirrors.joinToString(" ") { it.id }}; do
              nexo_apt_bootstrap_ca "${'$'}nexo_apt_mirror" || true
              nexo_apt_write_sources "${'$'}nexo_apt_mirror" 0 || exit 65
              nexo_apt_ipv4=
              if ! nexo_apt --error-on=any update; then
                nexo_apt_ipv4="-o Acquire::ForceIPv4=true"
                nexo_apt ${'$'}nexo_apt_ipv4 --error-on=any update || continue
              fi
              [ "${'$'}nexo_action" != update ] || exit 0
              nexo_apt_repair || continue
              if [ "${'$'}nexo_action" = upgrade ]; then
                if nexo_apt ${'$'}nexo_apt_ipv4 dist-upgrade --no-remove -y && nexo_apt_healthy; then
                  $exportDebs
                  exit 0
                fi
                nexo_apt_repair || true
                continue
              fi
              if nexo_apt ${'$'}nexo_apt_ipv4 install -y --no-install-recommends "${'$'}@"; then
                if nexo_apt_healthy || nexo_apt_repair; then
                  $exportDebs
                  exit 0
                fi
              fi
              nexo_apt_repair || true
            done
            if [ "${'$'}nexo_action" = install ]; then
              nexo_apt_install_offline "${'$'}@" && exit 0
            fi
            exit 1
        """.trimIndent()
    }

    fun artifactForAbis(
        abis: List<String>,
        customRootfsUrls: List<String> = emptyList(),
    ): VerifiedArtifact? = abis.firstNotNullOfOrNull { abi ->
        when (abi) {
            "arm64-v8a" -> ubuntuArtifact(
                id = "ubuntu-base-$UBUNTU_VERSION-arm64",
                fileName = "ubuntu-base-$UBUNTU_VERSION-base-arm64.tar.gz",
                arch = "arm64",
                sha256 = "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2",
                sizeBytes = 29_936_675L,
                customUrls = customRootfsUrls,
            )
            "x86_64" -> ubuntuArtifact(
                id = "ubuntu-base-$UBUNTU_VERSION-amd64",
                fileName = "ubuntu-base-$UBUNTU_VERSION-base-amd64.tar.gz",
                arch = "amd64",
                sha256 = "e77b6f10c2590cef872b33ee9f635a0e3fd1f57fb074c0e52b5c7f56147a0c86",
                sizeBytes = 30_028_293L,
                customUrls = customRootfsUrls,
            )
            else -> null
        }
    }

    private fun ubuntuArtifact(
        id: String,
        fileName: String,
        arch: String,
        sha256: String,
        sizeBytes: Long,
        customUrls: List<String>,
    ): VerifiedArtifact {
        val officialUrl = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/$fileName"
        val versionedOfficialUrl = "https://cdimage.ubuntu.com/ubuntu-base/releases/$UBUNTU_VERSION/release/$fileName"
        val directMirrors = UbuntuMirrorProber.BUILTIN_MIRRORS
            .filterNot { it.id == "official" }
            .map { "${it.rootfsReleaseBaseUrl.trimEnd('/')}/$fileName" }
        val versionedMirrors = UbuntuMirrorProber.BUILTIN_MIRRORS
            .filterNot { it.id == "official" }
            .mapNotNull { mirror ->
                val base = mirror.rootfsReleaseBaseUrl.trimEnd('/')
                if (base.contains("/24.04/")) "${base.replace("/24.04/", "/$UBUNTU_VERSION/")}/$fileName" else null
            }
        val expandedCustom = customUrls.map {
            LinuxSourceSettings.expand(it, UBUNTU_VERSION, fileName, arch, officialUrl)
        }
        return VerifiedArtifact(
            id = id,
            version = UBUNTU_VERSION,
            fileName = fileName,
            url = officialUrl,
            sha256 = sha256,
            sizeBytes = sizeBytes,
            preferredUrls = (expandedCustom + directMirrors).distinct(),
            fallbackUrls = (listOf(versionedOfficialUrl) + versionedMirrors).distinct(),
        )
    }
}
