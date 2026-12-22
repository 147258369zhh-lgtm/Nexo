package io.github.mangi.nexo.agent.terminal

/** Package names are checked against official Ubuntu 24.04 (noble) & Debian arm64 indices. */
object LinuxCapabilityCatalog {
    private fun check(command: String, version: String = "$command --version") = LinuxPackageCheck(command, version)
    private fun spec(packages: String, vararg checks: LinuxPackageCheck) = LinuxPackageSpec(packages.split(' ').filter(String::isNotBlank), checks = checks.toList())
    @Suppress("DEPRECATION")
    private fun profile(id: String, name: String, description: String, spec: LinuxPackageSpec, dependency: LinuxPackageProfile? = null, large: Boolean = false, optional: Boolean = false, revision: Int = 1) = LinuxPackageProfile(
        id, ".nexo-profile-$id-ready", revision, mapOf(LinuxDistribution.UBUNTU to spec, LinuxDistribution.DEBIAN to spec), dependency,
        displayName = name, description = description, isLargeDownload = large, isOptional = optional,
    )
    val C_CPP = profile("c_cpp", "C / C++ 编译", "build-essential、GCC、CMake、Ninja 按需原生构建工具链", spec("build-essential gcc g++ make cmake ninja-build pkg-config libffi-dev libssl-dev zlib1g-dev", check("gcc"), check("g++"), check("cmake", linuxCppBuildSmokeProbe()), check("ninja")), revision = 3)
    /** Alias pointing to on-demand native build toolchain (`build-essential`). */
    val BUILD_ESSENTIAL: LinuxPackageProfile get() = C_CPP
    val GO = profile("go", "Go", "官方正式版 Go 工具链", LinuxPackageSpec(managedTool = ManagedLinuxTool.GO, checks = listOf(check("go", linuxGoSmokeProbe()))), revision = 2)
    val RUST = profile("rust", "Rust", "官方 stable Rust / Cargo 工具链", LinuxPackageSpec(packages = listOf("gcc", "g++", "libc6-dev", "binutils", "make", "pkg-config", "libssl-dev"), managedTool = ManagedLinuxTool.RUST, checks = listOf(check("rustc"), check("cargo"))), large = true, revision = 2)
    val JAVA = profile("java", "Java 开发", "包含 javac；Debian 官方正式 JDK", LinuxPackageSpec(managedTool = ManagedLinuxTool.JDK, checks = listOf(check("java", "java -version"), check("javac", linuxJavaCompileRunProbe()))), large = true, revision = 2)
    val JAVA_BUILD = profile("java_build", "Maven / Gradle", "官方最新正式 Maven / Gradle 构建工具", LinuxPackageSpec(managedTools = listOf(ManagedLinuxTool.MAVEN, ManagedLinuxTool.GRADLE), checks = listOf(check("mvn", "mvn -version"), check("gradle", linuxGradleOfflineSmokeProbe()))), JAVA, large = true, revision = 2)
    val NODE_DEV = profile("node_dev", "Node 开发", "最新正式 pnpm / TypeScript", LinuxPackageSpec(setupScript = "npm install -g --prefix /usr/local pnpm@latest typescript@latest", checks = listOf(check("pnpm"), check("tsc"))), LinuxPackageProfiles.NODE)
    val PYTHON_DEV = profile("python_dev", "Python 开发", "隔离安装最新 pytest / Ruff", LinuxPackageSpec(setupScript = "uv tool install --upgrade pytest\nuv tool install --upgrade ruff", checks = listOf(check("pytest"), check("ruff"))), LinuxPackageProfiles.PYTHON)
    val MEDIA = profile(
        "media",
        "媒体处理",
        "FFmpeg、MediaInfo、ImageMagick、ExifTool",
        LinuxPackageSpec(
            packages = listOf("ffmpeg", "imagemagick", "libimage-exiftool-perl", "mediainfo"),
            setupScript = linuxMediaMagickShimScript(),
            checks = listOf(
                check("ffmpeg", linuxFfmpegTranscodeProbe()),
                check("convert", "convert -version"),
                check("magick", "magick -version"),
                check("exiftool", "exiftool -ver"),
                check("mediainfo"),
            ),
        ),
        revision = 3,
    )
    val PDF = profile("pdf", "PDF / 文档", "Pandoc、Poppler、qpdf；TeX 和字体单独选择", spec("pandoc poppler-utils qpdf", check("pandoc"), check("pdftotext", "pdftotext -v"), check("qpdf")))
    private val fontChecks = arrayOf(
        check("fc-list", "fc-list --version"),
        check("fc-match", "fc-match -f '%{family}\\n' 'sans:lang=zh-cn' | grep -E 'Noto.*(CJK|SC)'"),
    )
    val PDF_FONTS = profile("pdf_fonts", "文档字体", "Noto 中文及通用字体，独立大包", spec("fonts-noto-core fonts-noto-cjk fontconfig", *fontChecks), large = true, optional = true, revision = 2)
    private val dataCheck = check("/usr/bin/python3", "/usr/bin/python3 -c 'import numpy,pandas; print(\"numpy=\"+numpy.__version__+\" pandas=\"+pandas.__version__)'")
    val DATA = profile("data", "数据处理", "发行版 NumPy / pandas，使用 /usr/bin/python3", spec("python3 python3-numpy python3-pandas", dataCheck))
    val DUCKDB = profile("duckdb", "DuckDB", "独立 Python 数据库环境（Debian 二进制 wheel）", LinuxPackageSpec(setupScript = "uv venv --allow-existing /opt/nexo/duckdb\nuv pip install --upgrade --only-binary :all: --python /opt/nexo/duckdb/bin/python duckdb\ninstall -d /usr/local/bin\ncat > /usr/local/bin/nexo-duckdb-python <<'NEXO_DUCKDB'\n#!/bin/sh\nexport MALLOC_ARENA_MAX=\"${'$'}{MALLOC_ARENA_MAX:-2}\"\nexec /opt/nexo/duckdb/bin/python \"$@\"\nNEXO_DUCKDB\nchmod 0755 /usr/local/bin/nexo-duckdb-python", checks = listOf(check("/usr/local/bin/nexo-duckdb-python", "/usr/local/bin/nexo-duckdb-python -c 'import tempfile, pathlib, duckdb; d=tempfile.TemporaryDirectory(); c=duckdb.connect(str(pathlib.Path(d.name)/\"probe.duckdb\")); result=c.execute(\"SELECT 42\").fetchone(); c.close(); assert result == (42,); d.cleanup(); print(duckdb.__version__)'"))), LinuxPackageProfiles.PYTHON, optional = true, revision = 2)
    val NGINX = profile("nginx", "Nginx", "网页服务工具；安装后不会自动启动服务", spec("nginx", check("nginx", "nginx -v")))
    val CADDY = profile("caddy", "Caddy", "网页服务工具；安装后不会自动启动服务", spec("caddy", check("caddy", "caddy version")))
    val SCIENTIFIC = profile(
        "scientific",
        "科研 / Jupyter",
        "JupyterLab、SciPy、Matplotlib（隔离科学计算环境），独立大包",
        LinuxPackageSpec(
            packages = listOf("python3", "python3-venv", "python3-numpy", "python3-pandas", "python3-scipy", "python3-matplotlib"),
            managedTool = ManagedLinuxTool.UV,
            setupScript = linuxScientificSetupScript(),
            checks = listOf(
                check("jupyter-lab", "jupyter-lab --version"),
                check(
                    "/opt/nexo/scientific/bin/python",
                    "/opt/nexo/scientific/bin/python -c 'import numpy, pandas, scipy, matplotlib, ipykernel; print(\"scipy=\"+scipy.__version__+\" matplotlib=\"+matplotlib.__version__)'",
                ),
                check(
                    "/opt/nexo/scientific/bin/python",
                    "/opt/nexo/scientific/bin/python -c 'import json, pathlib, sys; spec=json.loads(pathlib.Path(sys.prefix, \"share/jupyter/kernels/nexo-scientific/kernel.json\").read_text()); assert spec[\"argv\"][0] == sys.executable; print(\"kernel spec valid\")'",
                ),
            ),
        ),
        DATA,
        large = true,
        optional = true,
        revision = 3,
    )
    val OCR = profile("ocr", "OCR 文字识别", "Tesseract 英文与简体中文离线识别（基础环境已内置，支持一键修复更新）", spec("tesseract-ocr tesseract-ocr-eng tesseract-ocr-chi-sim", check("tesseract"), check("tesseract", "tesseract --list-langs | grep -F chi_sim")), large = false, optional = false)
    val TEX = profile("tex", "TeX 排版", "XeTeX 和扩展 LaTeX 包，按需大下载", spec("texlive-xetex texlive-latex-extra texlive-lang-chinese", check("xelatex"), check("xelatex", linuxTexSmokeProbe())), PDF_FONTS, large = true, optional = true, revision = 2)
    // Probes below only print versions/help; installation never scans hosts or opens capture devices.
    // Root/raw sockets/ptrace remain Android-kernel requirements when the user later runs a tool.
    val NETWORK_DIAGNOSTICS = profile(
        "network_diagnostics", "网络诊断", "DNS、路由与吞吐诊断；部分运行方式需要 Root 或内核支持",
        spec("bind9-dnsutils mtr-tiny iperf3 traceroute", check("dig", "dig -v"), check("mtr"), check("iperf3"), check("traceroute")),
    )
    val NETWORK_SCAN = profile(
        "network_scan", "网络扫描", "Nmap 授权网络的端口与服务检测；原始套接字扫描需要 Root 或内核支持",
        spec("nmap", check("nmap")), optional = true,
    )
    val PACKET_ANALYSIS = profile(
        "packet_analysis", "抓包 / 离线分析", "tcpdump、TShark、capinfos；离线分析可用，实时抓包需要 Root 和网卡权限",
        spec("tcpdump tshark wireshark-common", check("tcpdump"), check("tshark"), check("capinfos")), optional = true,
    )
    val WEB_SQLMAP = profile(
        "web_sqlmap", "网页检测 · SQLMap", "授权网页的 SQL 注入检测；仅提供安装与版本检查",
        spec("sqlmap", check("sqlmap")), optional = true,
    )
    val FILE_FORENSICS = profile(
        "file_forensics", "文件取证", "Binwalk 文件结构识别、Foremost 文件恢复；处理已有文件或镜像",
        spec("binwalk foremost", check("binwalk", "nexo_help=$(binwalk --help) && printf '%s\\n' \"${'$'}nexo_help\" | sed '/^[[:space:]]*$/d'"), check("foremost", "foremost -V")), optional = true,
    )
    val SYSTEM_PERFORMANCE = profile(
        "system_performance", "系统性能分析", "Hyperfine、sysstat、strace；进程跟踪和统计受 Android 内核及权限限制",
        spec("hyperfine sysstat strace", check("hyperfine"), check("sar", "sar -V"), check("iostat", "iostat -V"), check("strace", "strace -V")),
    )
    val DATABASE_CLIENTS = profile(
        "database_clients", "数据库客户端", "PostgreSQL、MariaDB、Redis 客户端，不安装数据库服务",
        spec("postgresql-client mariadb-client redis-tools", check("psql"), check("mariadb"), check("redis-cli")),
    )
    val FILE_SYNC = profile(
        "file_sync", "文件同步", "rclone、rsync 的本地与远程文件同步工具",
        spec("rclone rsync", check("rclone", "rclone version"), check("rsync")),
    )
    val VECTOR_GRAPHICS = profile(
        "vector_graphics", "SVG 矢量转换", "rsvg-convert 命令行 SVG 渲染与格式转换，无需图形桌面",
        spec("librsvg2-bin", check("rsvg-convert")), optional = true,
    )
    val OFFICE_MODERN = profile(
        id = "office_modern",
        name = "现代办公 · Typst",
        description = "Typst 与办公解析",
        spec = LinuxPackageSpec(
            setupScript = linuxOfficeModernSetupScript(),
            checks = listOf(
                check("typst", "typst --version"),
                check(
                    "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python",
                    "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python -c 'import openpyxl, docx, pptx, fitz, markitdown, pdfplumber; print(\"openpyxl=\"+openpyxl.__version__+\" pdfplumber=\"+pdfplumber.__version__)'",
                ),
            ),
        ),
        dependency = LinuxPackageProfiles.PYTHON,
        optional = true,
        revision = 1,
    )
    val MEDIA_PRO = profile(
        id = "media_pro",
        name = "全网媒体采集",
        description = "音视频下载与处理",
        spec = LinuxPackageSpec(
            packages = listOf("sox", "libsox-fmt-all"),
            setupScript = linuxMediaProSetupScript(),
            checks = listOf(
                check("sox", "sox --version"),
                check("yt-dlp", "yt-dlp --version"),
                check("gallery-dl", "gallery-dl --version"),
                check(
                    "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python",
                    "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python -c 'import mutagen; print(\"mutagen=\"+mutagen.version_string)'",
                ),
            ),
        ),
        dependency = LinuxPackageProfiles.PYTHON,
        optional = true,
        revision = 1,
    )
    val DATA_MODERN = profile(
        id = "data_modern",
        name = "现代数据分析",
        description = "Polars 与出图",
        spec = LinuxPackageSpec(
            setupScript = linuxDataModernSetupScript(),
            checks = listOf(
                check("nexo-duckdb", "nexo-duckdb --version"),
                check(
                    "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python",
                    "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python -c 'import polars, pyarrow, duckdb, xlsxwriter, matplotlib, altair, vl_convert; print(\"polars=\"+polars.__version__+\" duckdb=\"+duckdb.__version__+\" altair=\"+altair.__version__)'",
                ),
            ),
        ),
        dependency = LinuxPackageProfiles.PYTHON,
        optional = true,
        revision = 1,
    )
    val DEV_CLI = profile(
        id = "dev_cli",
        name = "开发效率与知识库",
        description = "tmux、gh 与检索",
        spec = LinuxPackageSpec(
            packages = listOf("tmux", "git-lfs", "httpie", "entr", "gh", "yq"),
            setupScript = linuxDevCliSetupScript(),
            checks = listOf(
                check("tmux", "tmux -V"),
                check("git-lfs", "git-lfs --version"),
                check("http", "http --version"),
                check("entr", "dpkg-query -W -f='entr \${Version}\\n' entr"),
                check("gh", "gh --version"),
                check("yq", "yq --version"),
                check("sqlite-utils", "sqlite-utils --version"),
                check("datasette", "datasette --version"),
                check(
                    "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python",
                    "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python -c 'import sqlite_vec; print(\"sqlite_vec=\"+getattr(sqlite_vec, \"__version__\", \"0.1\"))'",
                ),
            ),
        ),
        dependency = LinuxPackageProfiles.PYTHON,
        optional = true,
        revision = 1,
    )
    val AI_WEB_SERVICE = profile(
        id = "ai_web_service",
        name = "AI 与 Web 服务",
        description = "FastAPI、Uvicorn 与 JupyterLab 本地服务套件",
        spec = LinuxPackageSpec(
            setupScript = linuxAiWebServiceSetupScript(),
            checks = listOf(
                check("uvicorn", "uvicorn --version"),
                check("jupyter-lab", "jupyter-lab --version"),
                check(
                    "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python",
                    "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python -c 'import fastapi, uvicorn, jupyterlab; print(\"fastapi=\"+fastapi.__version__+\" uvicorn=\"+uvicorn.__version__)'",
                ),
            ),
        ),
        dependency = LinuxPackageProfiles.PYTHON,
        optional = true,
        revision = 1,
    )
    val DOC_CONVERT = profile(
        id = "doc_convert",
        name = "文档格式互转",
        description = "Pandoc、Markdown、DOCX 与 PDF 互转工具",
        spec = spec(
            "pandoc poppler-utils python3-docx python3-markdown",
            check("pandoc"),
            check("pdftotext", "pdftotext -v"),
            check(
                "/usr/bin/python3",
                "/usr/bin/python3 -c 'import docx, markdown; print(\"docx=\"+docx.__version__+\" markdown=\"+markdown.__version__)'",
            ),
        ),
        optional = true,
        revision = 1,
    )
    val CLOUD_GIT_SYNC = profile(
        id = "cloud_git_sync",
        name = "云同步与 Git 效率",
        description = "GitHub CLI (gh)、rclone 云盘同步与 Git LFS",
        spec = LinuxPackageSpec(
            packages = listOf("gh", "rclone", "git-lfs"),
            setupScript = "git lfs install --system >/dev/null 2>&1 || true",
            checks = listOf(
                check("gh", "gh --version"),
                check("rclone", "rclone version"),
                check("git-lfs", "git-lfs --version"),
            ),
        ),
        optional = true,
        revision = 1,
    )
    val ALL = listOf(C_CPP, GO, RUST, JAVA, JAVA_BUILD, NODE_DEV, PYTHON_DEV, MEDIA, PDF, PDF_FONTS, DATA, DUCKDB, NGINX, CADDY, SCIENTIFIC, OCR, TEX,
        NETWORK_DIAGNOSTICS, NETWORK_SCAN, PACKET_ANALYSIS, WEB_SQLMAP, FILE_FORENSICS, SYSTEM_PERFORMANCE, DATABASE_CLIENTS, FILE_SYNC, VECTOR_GRAPHICS,
        OFFICE_MODERN, MEDIA_PRO, DATA_MODERN, DEV_CLI, AI_WEB_SERVICE, DOC_CONVERT, CLOUD_GIT_SYNC)

    internal const val TYPST_PRIMARY_VERSION = "0.14.2"
    internal const val TYPST_FALLBACK_VERSION = "0.13.1"

    internal fun linuxOfficeModernSetupScript(): String = """
        set -e
        nexo_venv=${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}
        nexo_store_typst=${LinuxOfflinePackageStore.GUEST_STORE_PATH}/tools/typst
        nexo_arch=${'$'}(uname -m)
        case "${'$'}nexo_arch" in
          aarch64|arm64) nexo_typst_arch="aarch64" ;;
          x86_64|amd64) nexo_typst_arch="x86_64" ;;
          *) echo "Unsupported architecture for Typst: ${'$'}nexo_arch" >&2; exit 70 ;;
        esac
        nexo_typst_ready=0
        if command -v typst >/dev/null 2>&1 && typst --version >/dev/null 2>&1; then
          nexo_typst_ready=1
        fi
        if [ "${'$'}nexo_typst_ready" = 0 ]; then
          nexo_tmp=${'$'}(mktemp -d /tmp/nexo-typst.XXXXXX)
          trap 'rm -rf "${'$'}nexo_tmp"' EXIT
          for nexo_ver in $TYPST_PRIMARY_VERSION $TYPST_FALLBACK_VERSION; do
            nexo_file="typst-${'$'}nexo_typst_arch-unknown-linux-musl.tar.xz"
            nexo_cached="${'$'}nexo_store_typst/typst-v${'$'}nexo_ver-${'$'}nexo_typst_arch.tar.xz"
            nexo_archive="${'$'}nexo_tmp/${'$'}nexo_file"
            nexo_downloaded=0
            if [ -s "${'$'}nexo_cached" ] && tar -tJf "${'$'}nexo_cached" >/dev/null 2>&1; then
              cp "${'$'}nexo_cached" "${'$'}nexo_archive"
              nexo_downloaded=1
            fi
            if [ "${'$'}nexo_downloaded" = 0 ] && [ "${'$'}{UV_OFFLINE:-0}" != 1 ]; then
              nexo_official="https://github.com/typst/typst/releases/download/v${'$'}nexo_ver/${'$'}nexo_file"
              for nexo_url in "https://mirror.nju.edu.cn/github-release/typst/typst/v${'$'}nexo_ver/${'$'}nexo_file" "https://gh-proxy.com/${'$'}nexo_official" "${'$'}nexo_official"; do
                if curl -fSL --connect-timeout 15 --max-time 180 --retry 2 -o "${'$'}nexo_archive" "${'$'}nexo_url" 2>/dev/null && tar -tJf "${'$'}nexo_archive" >/dev/null 2>&1; then
                  nexo_downloaded=1
                  break
                fi
                rm -f "${'$'}nexo_archive"
              done
            fi
            if [ "${'$'}nexo_downloaded" = 1 ]; then
              mkdir -p "${'$'}nexo_tmp/extract" "/opt/nexo/typst/v${'$'}nexo_ver" /usr/local/bin
              tar -xJf "${'$'}nexo_archive" -C "${'$'}nexo_tmp/extract" --strip-components=1
              if [ -x "${'$'}nexo_tmp/extract/typst" ]; then
                cp "${'$'}nexo_tmp/extract/typst" "/opt/nexo/typst/v${'$'}nexo_ver/typst"
                chmod 0755 "/opt/nexo/typst/v${'$'}nexo_ver/typst"
                ln -sfn "/opt/nexo/typst/v${'$'}nexo_ver/typst" /usr/local/bin/typst.tmp
                mv -f /usr/local/bin/typst.tmp /usr/local/bin/typst
                if [ -d ${LinuxOfflinePackageStore.GUEST_STORE_PATH}/tools ] && [ -w ${LinuxOfflinePackageStore.GUEST_STORE_PATH}/tools ]; then
                  mkdir -p "${'$'}nexo_store_typst" 2>/dev/null || true
                  cp "${'$'}nexo_archive" "${'$'}nexo_cached" 2>/dev/null || true
                fi
                nexo_typst_ready=1
                break
              fi
            fi
          done
          if [ "${'$'}nexo_typst_ready" = 0 ] && command -v nexo-apt >/dev/null 2>&1; then
            nexo-apt install typst >/dev/null 2>&1 && nexo_typst_ready=1 || true
          fi
          [ "${'$'}nexo_typst_ready" = 1 ] || { echo "Typst installation failed" >&2; exit 71; }
        fi
        uv venv --allow-existing --seed "${'$'}nexo_venv"
        uv pip install --upgrade --python "${'$'}nexo_venv/bin/python" openpyxl python-docx python-pptx pymupdf markitdown pdfplumber
    """.trimIndent()

    internal fun linuxMediaProSetupScript(): String = """
        set -e
        nexo_venv=${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}
        uv venv --allow-existing --seed "${'$'}nexo_venv"
        uv pip install --upgrade --python "${'$'}nexo_venv/bin/python" yt-dlp gallery-dl mutagen
        install -d /usr/local/bin
        ln -sfn "${'$'}nexo_venv/bin/yt-dlp" /usr/local/bin/yt-dlp
        ln -sfn "${'$'}nexo_venv/bin/gallery-dl" /usr/local/bin/gallery-dl
    """.trimIndent()

    internal fun linuxDataModernSetupScript(): String = """
        set -e
        nexo_venv=${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}
        uv venv --allow-existing --seed "${'$'}nexo_venv"
        uv pip install --upgrade --only-binary :all: --python "${'$'}nexo_venv/bin/python" polars pyarrow duckdb xlsxwriter matplotlib altair vl-convert-python || \
          uv pip install --upgrade --python "${'$'}nexo_venv/bin/python" polars pyarrow duckdb xlsxwriter matplotlib altair vl-convert-python
        install -d /usr/local/bin
        cat > /usr/local/bin/nexo-duckdb <<'NEXO_DUCKDB_CLI'
#!/bin/sh
export MALLOC_ARENA_MAX="${'$'}{MALLOC_ARENA_MAX:-2}"
exec ${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python - "${'$'}@" <<'NEXO_DUCKDB_PY'
import json
import sys
import duckdb

args = sys.argv[1:]
if "--version" in args or "-v" in args:
    print("v" + duckdb.__version__)
    sys.exit(0)
db_path = ":memory:"
sql = None
i = 0
while i < len(args):
    if args[i] in ("-c", "--command") and i + 1 < len(args):
        sql = args[i + 1]
        i += 2
    elif not args[i].startswith("-") and db_path == ":memory:":
        db_path = args[i]
        i += 1
    else:
        i += 1
if sql is None and not sys.stdin.isatty():
    sql = sys.stdin.read()
if not sql or not sql.strip():
    print("usage: nexo-duckdb [db_path] -c 'SELECT ...' | --version")
    sys.exit(0)
con = duckdb.connect(db_path)
rel = con.execute(sql)
if rel.description:
    cols = [d[0] for d in rel.description]
    rows = [dict(zip(cols, row)) for row in rel.fetchall()]
    print(json.dumps(rows, ensure_ascii=False, default=str))
con.close()
NEXO_DUCKDB_PY
NEXO_DUCKDB_CLI
        chmod 0755 /usr/local/bin/nexo-duckdb
        if [ ! -e /usr/local/bin/duckdb ]; then
          ln -sfn /usr/local/bin/nexo-duckdb /usr/local/bin/duckdb
        fi
    """.trimIndent()

    internal fun linuxDevCliSetupScript(): String = """
        set -e
        nexo_venv=${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}
        uv venv --allow-existing --seed "${'$'}nexo_venv"
        uv pip install --upgrade --python "${'$'}nexo_venv/bin/python" sqlite-utils datasette sqlite-vec
        install -d /usr/local/bin
        ln -sfn "${'$'}nexo_venv/bin/sqlite-utils" /usr/local/bin/sqlite-utils
        ln -sfn "${'$'}nexo_venv/bin/datasette" /usr/local/bin/datasette
        git lfs install --system >/dev/null 2>&1 || true
    """.trimIndent()

    internal fun linuxAiWebServiceSetupScript(): String = """
        set -e
        nexo_venv=${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}
        uv venv --allow-existing --seed "${'$'}nexo_venv"
        uv pip install --upgrade --python "${'$'}nexo_venv/bin/python" fastapi uvicorn jupyterlab
        install -d /usr/local/bin
        ln -sfn "${'$'}nexo_venv/bin/uvicorn" /usr/local/bin/uvicorn
        ln -sfn "${'$'}nexo_venv/bin/jupyter-lab" /usr/local/bin/jupyter-lab
    """.trimIndent()

    internal fun linuxMediaMagickShimScript(): String = """
        set -e
        install -d /usr/local/bin
        if [ ! -x /usr/bin/magick ]; then
          cat > /usr/local/bin/magick <<'NEXO_MAGICK_SHIM'
#!/bin/sh
case "${'$'}{1:-}" in
  convert|identify|mogrify|montage|compare|composite|conjure|stream|display|animate|import)
    nexo_sub="${'$'}1"
    shift
    exec "/usr/bin/${'$'}nexo_sub" "${'$'}@"
    ;;
  *)
    exec /usr/bin/convert "${'$'}@"
    ;;
esac
NEXO_MAGICK_SHIM
          chmod 0755 /usr/local/bin/magick
        fi
    """.trimIndent()

    internal fun linuxScientificSetupScript(): String = """
        set -e
        nexo_sci=/opt/nexo/scientific
        install -d /opt/nexo /usr/local/bin
        uv venv --allow-existing --system-site-packages --python /usr/bin/python3 "${'$'}nexo_sci"
        uv pip install --upgrade --python "${'$'}nexo_sci/bin/python" jupyterlab ipykernel
        "${'$'}nexo_sci/bin/python" -m ipykernel install --prefix "${'$'}nexo_sci" --name nexo-scientific --display-name "Nexo Scientific Python"
        ln -sfn "${'$'}nexo_sci/bin/jupyter-lab" /usr/local/bin/jupyter-lab
        ln -sfn "${'$'}nexo_sci/bin/jupyter" /usr/local/bin/jupyter
        if [ -x "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python" ]; then
          uv pip install --upgrade --only-binary :all: --python "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/python" numpy pandas scipy matplotlib jupyterlab >/dev/null 2>&1 || true
        fi
    """.trimIndent()
}
