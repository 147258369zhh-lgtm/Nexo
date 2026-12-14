package io.github.mangi.nexo.agent.terminal

import java.io.File

internal data class LinuxPackageCheck(val command: String, val versionCommand: String)
internal data class LinuxPackageProfileStatus(val ready: Boolean, val installedVersion: String?, val checkedAt: Long) {
    companion object {
        fun read(marker: File, revision: Int): LinuxPackageProfileStatus = runCatching {
            val fields = marker.readLines().mapNotNull { line -> line.indexOf('=').takeIf { it > 0 }?.let { line.take(it) to line.substring(it + 1) } }.toMap()
            val ready = fields["schema"] == "2" && fields["profile"] == revision.toString() && fields["ready"] == "true" && !fields["version"].isNullOrBlank()
            LinuxPackageProfileStatus(ready, fields["version"], fields["checkedAt"]?.toLongOrNull() ?: 0)
        }.getOrDefault(LinuxPackageProfileStatus(false, null, 0))
        fun fromProbe(exitCode: Int, output: String): LinuxPackageProfileStatus {
            val lines = output.lineSequence().toList()
            if (lines.any(::isLegacyLinuxPackageLine)) {
                return LinuxPackageProfileStatus(false, null, System.currentTimeMillis())
            }
            val version = lines.filter { it.startsWith("NEXO_VERSION=") }
                .map { it.removePrefix("NEXO_VERSION=") }.joinToString("; ").takeIf(String::isNotBlank)
            return LinuxPackageProfileStatus(exitCode == 0 && version != null, version, System.currentTimeMillis())
        }
    }
}

internal fun linuxProfileChecks(profile: LinuxPackageProfile, distribution: LinuxDistribution): List<LinuxPackageCheck> {
    val declared = profile.spec(distribution).checks
    if (declared.isNotEmpty()) return declared
    return when (profile.id) {
        "python" -> listOf(
            LinuxPackageCheck("uv", "uv --version"),
            LinuxPackageCheck("python3", "python3 --version"),
        )
        "node" -> listOf(
            LinuxPackageCheck("node", "node --version"),
            LinuxPackageCheck("npm", "npm --version"),
        )
        "ssh" -> listOf(LinuxPackageCheck("ssh", "ssh -V"), LinuxPackageCheck("sshd", "sshd -V"))
        "kimi" -> listOf(LinuxPackageCheck("kimi", "kimi --version"), LinuxPackageCheck("kimi", "kimi web --help"))
        else -> emptyList()
    }
}

/** Skip warnings before a dotted version; commands without versions retain their first nonblank evidence. */
internal fun linuxProfileVersionEvidenceScript(): String =
    "awk 'first == \"\" && /[^[:space:]]/ { first = ${'$'}0 } " +
        "/[0-9]+[.][0-9]+/ { print; found = 1; exit } " +
        "END { if (!found && first != \"\") print first }'"

/** Each required command and its version/import probe must succeed before writing a marker. */
internal fun linuxProfileProbeScript(
    profile: LinuxPackageProfile,
    distribution: LinuxDistribution,
    writeMarker: Boolean = false,
    markerPath: String = "/${profile.markerName}",
): String = buildString {
    append("set -e\nexport LANG=C.UTF-8 LC_ALL=C.UTF-8\n")
    val checks = linuxProfileChecks(profile, distribution)
    if (checks.isEmpty()) { append("exit 64\n"); return@buildString }
    append("nexo_versions=\n")
    checks.forEachIndexed { index, check ->
        append("command -v ").append(shellQuote(check.command)).append(" >/dev/null || { printf 'NEXO_ERROR=Missing command: %s\\n' ").append(shellQuote(check.command)).append("; exit 72; }\n")
        append("nexo_version=$( ").append(check.versionCommand).append(" 2>&1 ) || { printf 'NEXO_ERROR=Probe failed: %s\\n%s\\n' ").append(shellQuote(check.command)).append(" \"${'$'}nexo_version\"; exit 73; }\n")
        append("[ -n \"${'$'}nexo_version\" ] || exit 73\n")
        append("nexo_version=$(printf '%s\\n' \"${'$'}nexo_version\" | ").append(linuxProfileVersionEvidenceScript()).append(" | tr '\\r\\n' '  ' | cut -c1-240)\n")
        append("[ -n \"${'$'}nexo_version\" ] || exit 73\n")
        append("printf 'NEXO_VERSION=%s: %s\\n' ").append(shellQuote(check.command)).append(" \"${'$'}nexo_version\"\n")
        if (index > 0) append("nexo_versions=\"${'$'}nexo_versions; \"\n")
        append("nexo_versions=\"${'$'}{nexo_versions}").append(check.command).append(": ${'$'}nexo_version\"\n")
    }
    if (writeMarker) {
        append("nexo_marker_tmp=$(mktemp /tmp/nexo-profile.XXXXXX)\n")
        append("trap 'rm -f \"${'$'}nexo_marker_tmp\"' EXIT\n")
        append("printf 'schema=2\\nprofile=${profile.revision}\\nready=true\\ncheckedAt=%s000\\nversion=%s\\n' \"$(date +%s)\" \"${'$'}nexo_versions\" > \"${'$'}nexo_marker_tmp\"\n")
        append("chmod 0644 \"${'$'}nexo_marker_tmp\"\nmv \"${'$'}nexo_marker_tmp\" ").append(shellQuote(markerPath)).append('\n')
    }
}

/** Compile and load a minimal C shared library with standalone Python + ctypes offline. */
internal fun linuxPythonNativeProbe(): String = """
    (
      set -e
      command -v cc >/dev/null 2>&1 || exit 73
      command -v pkg-config >/dev/null 2>&1 || exit 73
      nexo_ver=${'$'}(python3 --version)
      nexo_py_dir=${'$'}(mktemp -d /tmp/nexo-py.XXXXXX) || exit 74
      trap 'rm -rf "${'$'}nexo_py_dir"' EXIT
      printf '%s\n' 'int nexo_add(int a, int b) { return a + b; }' > "${'$'}nexo_py_dir/mod.c"
      cc -shared -fPIC "${'$'}nexo_py_dir/mod.c" -o "${'$'}nexo_py_dir/libnexo.so"
      NEXO_LIB="${'$'}nexo_py_dir/libnexo.so" python3 -c 'import os, ctypes; lib=ctypes.CDLL(os.environ["NEXO_LIB"]); assert lib.nexo_add(20, 22) == 42'
      printf '%s\n' "${'$'}nexo_ver"
    )
""".trimIndent()

/** Verify Node.js native addon toolchain (g++/make/python3) alongside runtime execution. */
internal fun linuxNodeNativeToolchainProbe(): String = """
    (
      set -e
      command -v python3 >/dev/null 2>&1
      command -v make >/dev/null 2>&1
      command -v pkg-config >/dev/null 2>&1
      g++ --version | head -n 1
      node -e 'if (Buffer.from("nexo").toString("hex") !== "6e65786f") process.exit(1);'
    )
""".trimIndent()

/** Verify C++ compilation via CMake + Ninja + g++ and execute the built binary. */
internal fun linuxCppBuildSmokeProbe(): String = """
    (
      set -e
      nexo_ver=${'$'}(cmake --version | head -n 1)
      nexo_cpp_dir=${'$'}(mktemp -d /tmp/nexo-cpp.XXXXXX) || exit 74
      trap 'rm -rf "${'$'}nexo_cpp_dir"' EXIT
      printf '%s\n' 'cmake_minimum_required(VERSION 3.16)' 'project(nexo_smoke CXX)' 'add_executable(nexo_smoke main.cpp)' > "${'$'}nexo_cpp_dir/CMakeLists.txt"
      printf '%s\n' '#include <iostream>' 'int main() { std::cout << "nexo_cpp_ok"; return 0; }' > "${'$'}nexo_cpp_dir/main.cpp"
      cmake -S "${'$'}nexo_cpp_dir" -B "${'$'}nexo_cpp_dir/build" -G Ninja >/dev/null 2>&1
      cmake --build "${'$'}nexo_cpp_dir/build" >/dev/null 2>&1
      nexo_out=${'$'}("${'$'}nexo_cpp_dir/build/nexo_smoke")
      [ "${'$'}nexo_out" = 'nexo_cpp_ok' ]
      printf '%s\n' "${'$'}nexo_ver"
    )
""".trimIndent()

/** Verify Go compilation and execution cleanly offline. */
internal fun linuxGoSmokeProbe(): String = """
    (
      set -e
      nexo_ver=${'$'}(go version)
      nexo_go_dir=${'$'}(mktemp -d /tmp/nexo-go.XXXXXX) || exit 74
      trap 'rm -rf "${'$'}nexo_go_dir"' EXIT
      printf '%s\n' 'package main' 'import "fmt"' 'func main() { fmt.Print("nexo_go_ok") }' > "${'$'}nexo_go_dir/main.go"
      GOCACHE="${'$'}nexo_go_dir/cache" GOPATH="${'$'}nexo_go_dir/path" go build -o "${'$'}nexo_go_dir/smoke" "${'$'}nexo_go_dir/main.go"
      nexo_out=${'$'}("${'$'}nexo_go_dir/smoke")
      [ "${'$'}nexo_out" = 'nexo_go_ok' ]
      printf '%s\n' "${'$'}nexo_ver"
    )
""".trimIndent()

/** Verify javac compilation and java execution cleanly offline. */
internal fun linuxJavaCompileRunProbe(): String = """
    (
      set -e
      nexo_ver=${'$'}(javac -version 2>&1)
      nexo_j_dir=${'$'}(mktemp -d /tmp/nexo-java.XXXXXX) || exit 74
      trap 'rm -rf "${'$'}nexo_j_dir"' EXIT
      printf '%s\n' 'public class NexoSmoke { public static void main(String[] args) { System.out.print("nexo_java_ok"); } }' > "${'$'}nexo_j_dir/NexoSmoke.java"
      javac "${'$'}nexo_j_dir/NexoSmoke.java"
      nexo_out=${'$'}(java -cp "${'$'}nexo_j_dir" NexoSmoke)
      [ "${'$'}nexo_out" = 'nexo_java_ok' ]
      printf '%s\n' "${'$'}nexo_ver"
    )
""".trimIndent()

/** Verify Gradle execution (task execution without daemon) alongside version. */
internal fun linuxGradleOfflineSmokeProbe(): String = """
    (
      set -e
      nexo_ver=${'$'}(gradle --version --no-daemon 2>&1 | awk '/^Gradle /{print; exit}')
      [ -n "${'$'}nexo_ver" ] || exit 73
      nexo_g_dir=${'$'}(mktemp -d /tmp/nexo-gradle.XXXXXX) || exit 74
      trap 'rm -rf "${'$'}nexo_g_dir"' EXIT
      printf '%s\n' 'tasks.register("nexoProbe") { doLast { println("nexo_gradle_ok") } }' > "${'$'}nexo_g_dir/build.gradle"
      GRADLE_USER_HOME="${'$'}nexo_g_dir/home" gradle -p "${'$'}nexo_g_dir" --no-daemon --offline -q nexoProbe | grep -Fq 'nexo_gradle_ok'
      printf '%s\n' "${'$'}nexo_ver"
    )
""".trimIndent()

/** Verify FFmpeg actually transcodes video+audio streams into a valid MP4 verified by ffprobe. */
internal fun linuxFfmpegTranscodeProbe(): String = """
    (
      set -e
      nexo_ver=${'$'}(ffmpeg -version 2>&1 | head -n 1)
      nexo_av_dir=${'$'}(mktemp -d /tmp/nexo-ffmpeg.XXXXXX) || exit 74
      trap 'rm -rf "${'$'}nexo_av_dir"' EXIT
      ffmpeg -y -hide_banner -threads 1 -v error -f lavfi -i testsrc=duration=0.4:size=64x64:rate=10 -f lavfi -i sine=frequency=440:duration=0.4 \
        -threads 1 -c:v mpeg4 -c:a aac -shortest "${'$'}nexo_av_dir/out.mp4" >/dev/null 2>&1
      [ -s "${'$'}nexo_av_dir/out.mp4" ]
      ffprobe -v error -show_entries stream=codec_type -of csv=p=0 "${'$'}nexo_av_dir/out.mp4" | grep -Fq 'video'
      printf '%s\n' "${'$'}nexo_ver"
    )
""".trimIndent()

/** A version command alone does not establish that formats, Chinese macros and fonts work. */
internal fun linuxTexSmokeProbe(): String = """
    (
      nexo_tex_dir=${'$'}(mktemp -d /tmp/nexo-tex.XXXXXX) || exit 74
      trap 'rm -rf "${'$'}nexo_tex_dir"' EXIT
      printf '%s\n' '\documentclass{article}' '\usepackage{fontspec}' '\usepackage{xeCJK}' '\setCJKmainfont{Noto Sans CJK SC}' '\begin{document}Nexo 中文\end{document}' > "${'$'}nexo_tex_dir/probe.tex"
      if xelatex -no-shell-escape -interaction=nonstopmode -halt-on-error -output-directory "${'$'}nexo_tex_dir" "${'$'}nexo_tex_dir/probe.tex" > "${'$'}nexo_tex_dir/output.log" 2>&1; then
        [ -s "${'$'}nexo_tex_dir/probe.pdf" ] || exit 75
        printf 'Chinese XeLaTeX PDF verified\n'
      else
        tail -n 16 "${'$'}nexo_tex_dir/output.log"
        exit 75
      fi
    )
""".trimIndent()
