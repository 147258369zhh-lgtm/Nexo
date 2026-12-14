package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.screens.terminal.toolboxCategory
import io.github.mangi.nexo.ui.screens.terminal.toolboxTitleRes
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LinuxCapabilityCatalogTest {
    private val expanded = listOf(
        LinuxCapabilityCatalog.NETWORK_DIAGNOSTICS, LinuxCapabilityCatalog.NETWORK_SCAN,
        LinuxCapabilityCatalog.PACKET_ANALYSIS, LinuxCapabilityCatalog.WEB_SQLMAP,
        LinuxCapabilityCatalog.FILE_FORENSICS,
        LinuxCapabilityCatalog.SYSTEM_PERFORMANCE, LinuxCapabilityCatalog.DATABASE_CLIENTS,
        LinuxCapabilityCatalog.FILE_SYNC, LinuxCapabilityCatalog.VECTOR_GRAPHICS,
    )

    @Suppress("DEPRECATION")
    @Test fun profilesRespectConfiguredDistributionRepositories() {
        assertEquals(36, LinuxPackageProfiles.ALL.size)
        assertEquals(LinuxPackageProfiles.ALL.size, LinuxPackageProfiles.ALL.map { it.id }.distinct().size)
        assertTrue(LinuxPackageProfiles.ALL.containsAll(expanded))
        assertTrue(
            LinuxPackageProfiles.ALL.containsAll(
                listOf(
                    LinuxCapabilityCatalog.OFFICE_MODERN,
                    LinuxCapabilityCatalog.MEDIA_PRO,
                    LinuxCapabilityCatalog.DATA_MODERN,
                    LinuxCapabilityCatalog.DEV_CLI,
                    LinuxCapabilityCatalog.AI_WEB_SERVICE,
                    LinuxCapabilityCatalog.DOC_CONVERT,
                    LinuxCapabilityCatalog.CLOUD_GIT_SYNC,
                ),
            ),
        )
        assertEquals(setOf(LinuxDistribution.UBUNTU, LinuxDistribution.DEBIAN), LinuxCapabilityCatalog.WEB_SQLMAP.specs.keys)
        assertEquals(setOf(LinuxDistribution.UBUNTU, LinuxDistribution.DEBIAN), LinuxCapabilityCatalog.FILE_FORENSICS.specs.keys)
        assertTrue("Ubuntu/Debian uses bind9-dnsutils", LinuxCapabilityCatalog.NETWORK_DIAGNOSTICS.spec(LinuxDistribution.UBUNTU).packages.contains("bind9-dnsutils"))
        assertTrue("Ubuntu/Debian uses librsvg2-bin", LinuxCapabilityCatalog.VECTOR_GRAPHICS.spec(LinuxDistribution.UBUNTU).packages.contains("librsvg2-bin"))
    }

    @Test fun fourNewCuratedProfilesDeclareExpectedPackagesSetupScriptsAndPosixChecks() {
        val newProfiles = listOf(
            LinuxCapabilityCatalog.OFFICE_MODERN,
            LinuxCapabilityCatalog.MEDIA_PRO,
            LinuxCapabilityCatalog.DATA_MODERN,
            LinuxCapabilityCatalog.DEV_CLI,
        )
        newProfiles.forEach { profile ->
            assertEquals(LinuxPackageProfiles.PYTHON, profile.dependsOn)
            val spec = profile.spec(LinuxDistribution.UBUNTU)
            assertNotNull("Expected setupScript for ${profile.id}", spec.setupScript)
            assertTrue("Expected runtime checks for ${profile.id}", spec.checks.isNotEmpty())
            val probe = linuxProfileProbeScript(profile, LinuxDistribution.UBUNTU, writeMarker = true)
            assertTrue(probe.indexOf("command -v") < probe.indexOf("schema=2"))
            // No bash-only constructs inside setup or probe scripts
            assertFalse("No bash [[ in ${profile.id}", spec.setupScript!!.contains("[["))
            assertFalse("No bash [[ in probe for ${profile.id}", probe.contains("[["))
        }

        // office_modern: Typst pinned multi-arch + uv office packages
        val officeScript = LinuxCapabilityCatalog.OFFICE_MODERN.spec(LinuxDistribution.UBUNTU).setupScript!!
        assertTrue(officeScript.contains("typst-"))
        assertTrue(officeScript.contains("aarch64"))
        assertTrue(officeScript.contains("x86_64"))
        assertTrue(officeScript.contains("gh-proxy.com"))
        listOf("openpyxl", "python-docx", "python-pptx", "pymupdf", "markitdown", "pdfplumber").forEach { pkg ->
            assertTrue("office_modern missing $pkg", officeScript.contains(pkg))
        }
        assertTrue(LinuxCapabilityCatalog.OFFICE_MODERN.spec(LinuxDistribution.UBUNTU).checks.any { it.command == "typst" })

        // media_pro: sox + libsox-fmt-all + yt-dlp / gallery-dl / mutagen
        val mediaSpec = LinuxCapabilityCatalog.MEDIA_PRO.spec(LinuxDistribution.UBUNTU)
        assertTrue(mediaSpec.packages.containsAll(listOf("sox", "libsox-fmt-all")))
        listOf("yt-dlp", "gallery-dl", "mutagen").forEach { pkg ->
            assertTrue("media_pro missing $pkg", mediaSpec.setupScript!!.contains(pkg))
        }

        // data_modern: unified /opt/nexo/venv analytics + nexo-duckdb wrapper
        val dataScript = LinuxCapabilityCatalog.DATA_MODERN.spec(LinuxDistribution.UBUNTU).setupScript!!
        listOf("polars", "pyarrow", "duckdb", "xlsxwriter", "matplotlib", "altair", "vl-convert-python").forEach { pkg ->
            assertTrue("data_modern missing $pkg", dataScript.contains(pkg))
        }
        assertTrue(dataScript.contains("/usr/local/bin/nexo-duckdb"))
        assertTrue(LinuxCapabilityCatalog.DATA_MODERN.spec(LinuxDistribution.UBUNTU).checks.any { it.command == "nexo-duckdb" })

        // dev_cli: tmux, git-lfs, httpie, entr, gh, yq + sqlite-utils, datasette, sqlite-vec
        val devSpec = LinuxCapabilityCatalog.DEV_CLI.spec(LinuxDistribution.UBUNTU)
        assertTrue(devSpec.packages.containsAll(listOf("tmux", "git-lfs", "httpie", "entr", "gh", "yq")))
        listOf("sqlite-utils", "datasette", "sqlite-vec").forEach { pkg ->
            assertTrue("dev_cli missing $pkg", devSpec.setupScript!!.contains(pkg))
        }

        // Validate POSIX sh -n when running on a POSIX host
        if (File("/bin/sh").canExecute()) {
            newProfiles.forEach { profile ->
                val setup = profile.spec(LinuxDistribution.UBUNTU).setupScript!!
                val setupProc = ProcessBuilder("/bin/sh", "-n").start()
                setupProc.outputStream.use { it.write(setup.toByteArray()) }
                assertEquals("Invalid POSIX setupScript for ${profile.id}", 0, setupProc.waitFor())

                val probe = linuxProfileProbeScript(profile, LinuxDistribution.UBUNTU, writeMarker = true)
                val probeProc = ProcessBuilder("/bin/sh", "-n").start()
                probeProc.outputStream.use { it.write(probe.toByteArray()) }
                assertEquals("Invalid POSIX probeScript for ${profile.id}", 0, probeProc.waitFor())
            }
        }
    }

    @Test fun databaseProfileContainsClientsWithoutServerPackagesOrStartup() {
        LinuxCapabilityCatalog.DATABASE_CLIENTS.specs.forEach { (_, spec) ->
            assertNull(spec.setupScript)
            assertFalse(spec.packages.any { it == "redis" || it.endsWith("-server") || it == "postgresql" })
            assertTrue(spec.packages.contains("mariadb-client"))
            assertTrue(spec.packages.contains("redis-tools"))
            assertTrue(spec.checks.any { it.command == "redis-cli" })
        }
    }

    @Test fun securityAndUtilityReadinessOnlyUsesPassiveVersionOrHelpProbes() {
        val allowed = setOf(
            "dig -v", "mtr --version", "iperf3 --version", "traceroute --version", "nmap --version",
            "tcpdump --version", "tshark --version", "capinfos --version", "sqlmap --version",
            "foremost -V", "hyperfine --version", "sar -V", "iostat -V", "strace -V",
            "psql --version", "mariadb --version", "redis-cli --version", "rclone version", "rsync --version",
            "rsvg-convert --version",
            "nexo_help=$(binwalk --help) && printf '%s\\n' \"${'$'}nexo_help\" | sed '/^[[:space:]]*$/d'",
        )
        expanded.forEach { profile ->
            profile.specs.forEach { (distribution, spec) ->
                assertNull("No automatic task for ${profile.id}", spec.setupScript)
                assertTrue(spec.checks.isNotEmpty())
                spec.checks.forEach { check -> assertTrue("Unexpected active probe: ${check.versionCommand}", check.versionCommand in allowed) }
                val script = linuxProfileProbeScript(profile, distribution, writeMarker = true)
                assertTrue(script.indexOf("command -v") < script.indexOf("schema=2"))
            }
        }
    }

    @Test fun allProfilesHaveUniqueNonBlankIdsDisplayNamesAndDedicatedToolboxTitles() {
        val allVisible = LinuxPackageProfiles.ALL +
            LinuxPlaywrightProfile.profile +
            LinuxFridaClientProbe.profile(LinuxExecutionBackend.PROOT)

        assertEquals(allVisible.size, allVisible.map { it.id }.distinct().size)
        assertEquals(allVisible.size, allVisible.map { it.displayName }.distinct().size)

        val titleResIds = mutableSetOf<Int>()
        allVisible.forEach { profile ->
            assertTrue("Blank id", profile.id.isNotBlank())
            assertTrue("Blank displayName for ${profile.id}", profile.displayName.isNotBlank())
            assertNotEquals("displayName must not be generic 能力包 for ${profile.id}", "能力包", profile.displayName)
            val titleRes = profile.toolboxTitleRes()
            assertNotNull("Missing toolboxTitleRes mapping for ${profile.id}", titleRes)
            assertNotEquals("Profile ${profile.id} must never map to generic linux_toolbox_tools", R.string.linux_toolbox_tools, titleRes)
            assertTrue("Duplicate titleRes for ${profile.id}", titleResIds.add(titleRes!!))
        }

        // Verify exact category mapping for the 4 fixed packs, Playwright, and 3 new packs
        assertEquals(1, LinuxCapabilityCatalog.OFFICE_MODERN.toolboxCategory())
        assertEquals(1, LinuxCapabilityCatalog.MEDIA_PRO.toolboxCategory())
        assertEquals(2, LinuxCapabilityCatalog.DATA_MODERN.toolboxCategory())
        assertEquals(0, LinuxCapabilityCatalog.DEV_CLI.toolboxCategory())
        assertEquals(0, LinuxPlaywrightProfile.profile.toolboxCategory())
        assertEquals(0, LinuxCapabilityCatalog.AI_WEB_SERVICE.toolboxCategory())
        assertEquals(1, LinuxCapabilityCatalog.DOC_CONVERT.toolboxCategory())
        assertEquals(5, LinuxCapabilityCatalog.CLOUD_GIT_SYNC.toolboxCategory())

        // Unmapped future profile falls back to null titleRes (UI uses profile.displayName, never linux_toolbox_tools)
        val futureProfile = LinuxPackageProfile(
            id = "future_custom_pack",
            markerName = ".nexo-profile-future-ready",
            revision = 1,
            specs = emptyMap(),
            displayName = "未来自定义工具",
        )
        assertNull(futureProfile.toolboxTitleRes())
    }

    @Test fun threeNewCapabilityPacksDeclareExpectedPackagesScriptsAndPosixChecks() {
        val aiSpec = LinuxCapabilityCatalog.AI_WEB_SERVICE.spec(LinuxDistribution.UBUNTU)
        assertEquals(LinuxPackageProfiles.PYTHON, LinuxCapabilityCatalog.AI_WEB_SERVICE.dependsOn)
        assertNotNull(aiSpec.setupScript)
        assertFalse(aiSpec.setupScript!!.contains("[["))
        listOf("fastapi", "uvicorn", "jupyterlab").forEach { pkg ->
            assertTrue("ai_web_service missing $pkg", aiSpec.setupScript!!.contains(pkg))
        }
        assertTrue(aiSpec.checks.any { it.command == "uvicorn" })
        assertTrue(aiSpec.checks.any { it.command == "jupyter-lab" })

        val docSpec = LinuxCapabilityCatalog.DOC_CONVERT.spec(LinuxDistribution.UBUNTU)
        assertTrue(docSpec.packages.containsAll(listOf("pandoc", "poppler-utils", "python3-docx", "python3-markdown")))
        assertTrue(docSpec.checks.any { it.command == "pandoc" })
        assertTrue(docSpec.checks.any { it.command == "pdftotext" })

        val cloudSpec = LinuxCapabilityCatalog.CLOUD_GIT_SYNC.spec(LinuxDistribution.UBUNTU)
        assertTrue(cloudSpec.packages.containsAll(listOf("gh", "rclone", "git-lfs")))
        assertTrue(cloudSpec.checks.any { it.command == "gh" })
        assertTrue(cloudSpec.checks.any { it.command == "rclone" })
        assertTrue(cloudSpec.checks.any { it.command == "git-lfs" })

        listOf(
            LinuxCapabilityCatalog.AI_WEB_SERVICE,
            LinuxCapabilityCatalog.DOC_CONVERT,
            LinuxCapabilityCatalog.CLOUD_GIT_SYNC,
        ).forEach { profile ->
            val probe = linuxProfileProbeScript(profile, LinuxDistribution.UBUNTU, writeMarker = true)
            assertTrue(probe.indexOf("command -v") < probe.indexOf("schema=2"))
            assertFalse("No bash [[ in probe for ${profile.id}", probe.contains("[["))
        }
    }

    @Test fun mediaScientificAndPlaywrightProfilesAreValidForUbuntu2404() {
        // MEDIA: ImageMagick 6 on Ubuntu 24.04 requires /usr/local/bin/magick shim + single-thread ffmpeg probe
        val mediaSpec = LinuxCapabilityCatalog.MEDIA.spec(LinuxDistribution.UBUNTU)
        assertNotNull(mediaSpec.setupScript)
        assertTrue(mediaSpec.setupScript!!.contains("/usr/local/bin/magick"))
        assertTrue(mediaSpec.setupScript!!.contains("/usr/bin/convert"))
        assertTrue(mediaSpec.checks.any { it.command == "convert" })
        assertTrue(mediaSpec.checks.any { it.command == "magick" })
        assertTrue(linuxFfmpegTranscodeProbe().contains("-threads 1"))

        // SCIENTIFIC: jupyterlab does not exist in Ubuntu 24.04 APT; installed via uv into /opt/nexo/scientific
        val sciSpec = LinuxCapabilityCatalog.SCIENTIFIC.spec(LinuxDistribution.UBUNTU)
        assertFalse("Ubuntu 24.04 has no APT package named jupyterlab", "jupyterlab" in sciSpec.packages)
        assertTrue(sciSpec.packages.containsAll(listOf("python3", "python3-venv", "python3-numpy", "python3-pandas", "python3-scipy", "python3-matplotlib")))
        assertEquals(ManagedLinuxTool.UV, sciSpec.managedTool)
        assertNotNull(sciSpec.setupScript)
        assertTrue(sciSpec.setupScript!!.contains("/opt/nexo/scientific"))
        assertTrue(sciSpec.setupScript!!.contains("jupyterlab"))
        assertTrue(sciSpec.setupScript!!.contains("ipykernel install --prefix "))
        assertTrue(sciSpec.setupScript!!.contains("--name nexo-scientific"))
        assertEquals(3, LinuxCapabilityCatalog.SCIENTIFIC.revision)
        assertTrue(sciSpec.checks.any { it.command == "jupyter-lab" })
        assertTrue(sciSpec.checks.any {
            it.command == "/opt/nexo/scientific/bin/python" &&
                it.versionCommand.contains("import numpy, pandas, scipy, matplotlib, ipykernel")
        })
        assertTrue(sciSpec.checks.any { it.versionCommand.contains("kernels/nexo-scientific/kernel.json") })

        // PLAYWRIGHT: must not install Ubuntu 24.04 Snap stub 'chromium'; uses real lib*t64 deps + Playwright Chromium
        val pwSpec = LinuxPlaywrightProfile.profile.spec(LinuxDistribution.UBUNTU)
        assertFalse("Ubuntu 24.04 chromium APT package is a snap stub", "chromium" in pwSpec.packages)
        assertTrue(pwSpec.packages.containsAll(listOf("libnss3", "libgbm1", "libasound2t64", "libatk1.0-0t64")))
        assertNotNull(pwSpec.setupScript)
        assertTrue(pwSpec.setupScript!!.contains("PLAYWRIGHT_DOWNLOAD_HOST=https://registry.npmmirror.com/-/binary/playwright"))
        assertTrue(pwSpec.setupScript!!.contains("/usr/local/bin/chromium"))
        assertTrue(pwSpec.setupScript!!.contains("--executable-path /usr/local/bin/chromium"))
        assertTrue(pwSpec.checks.any { it.command == "node" && it.versionCommand.contains("/opt/nexo/playwright/smoke.cjs") })
    }
}
