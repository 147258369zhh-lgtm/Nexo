package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.terminal.InstallerShellRunner
import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend
import io.github.mangi.nexo.agent.terminal.TerminalEnvironment
import io.github.mangi.nexo.agent.terminal.shellQuote
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest

/**
 * 生成并部署 Ubuntu 内的 `/usr/local/bin/nexo` POSIX 包装脚本。
 * 通过本地回环 HTTP + 运行时 Bearer Token 调用宿主 [NexoCliBridgeServer]，
 * 默认输出结构化 `--json` 并按协议映射退出码（0/1/41/42/43/44）。
 */
object NexoCliScriptDeployer {
    const val GUEST_CLI_PATH: String = "/usr/local/bin/nexo"
    const val SCRIPT_VERSION: String = "7"
    // Exact POSIX payload bundled in 2026122104. Never identify a managed file by its comment alone.
    private const val STOCK_V5_BYTES = 12_987L
    private const val STOCK_V5_SHA256 = "e6ed64e21683bb33c4df278c6b74ae181408222f2fff44b28c7000dcba9cca8c"
    private const val STOCK_V6_BYTES = 16_219L
    private const val STOCK_V6_SHA256 = "a47767cf103ceea1ad30146a32bbbc38a83a899c4864c2f6f8a5cbc0378a2fe2"
    private const val VERSION_TAG: String = "# nexo-cli-version=$SCRIPT_VERSION"

    fun renderPosixScript(): String = """
#!/bin/sh
$VERSION_TAG
set -u
export LANG=C.UTF-8 LC_ALL=C.UTF-8

nexo_usage() {
  cat <<'NEXO_CLI_HELP'
usage: nexo [--timeout <sec>] <namespace> [action] [--key value | --flag] [args...]
namespaces (29):
  capabilities, memory, browser, artifact, notify, plugin, skill, mcp, llm, embed,
  speech, vision, bus, device, clipboard, share, schedule, app, intent,
  web, note, calendar, knowledge, control, workflow, automation, personal, mail, drive
local dev convention:
  NEXO_DEV_HOST=127.0.0.1  NEXO_DEV_PORT_RANGE=18000-18999  NEXO_OPENAI_BASE_URL=${'$'}{NEXO_CLI_URL}/v1
examples:
  nexo capabilities [--query q]
  nexo web search <query> [--limit 5] | fetch <url> [--max-chars 12000]
  nexo note search [query] | read <id> | create --title <t> --content <c>
  nexo calendar list | events [query] [--days 7] | read <id> | create --title <t> --start <time>
  nexo knowledge search <query> | read <doc_id> | tables | query <table> [q]
  nexo control list [--category c] | search <q> | get <id> | audit | execute <id> [--params '{}']
  nexo workflow status | plan | goal
  nexo automation list | dry-run <id> | trace <id> | enable <id> | disable <id> | run <id>
  nexo personal notifications|usage|activity|location|contacts|messages|calls|files|downloads|bills|todos|orders|memories|places [query]
  nexo mail accounts | inbox [account_id]
  nexo drive status [115|123] | list [115|123] [--folder-id <id>]
  nexo llm complete [--local] [--model <id>] [--system <text>] [--max-tokens <n>] [prompt]
  nexo llm models [--local]
  nexo embed [--local] [--file <path>] [text]
  nexo speech asr <audio-path> [--local|--cloud]
  nexo speech tts <text> --out /workspace/out.wav [--voice <id>]
  nexo vision ocr <image-path>
  nexo vision ask <image-path> <prompt>
  nexo bus list [--kind mail|cloud_drive|openapi|mcp_http|mcp_stdio]
  nexo bus call <registration_id> <tool> [--args '{"k":"v"}']
  nexo mcp list | status | bus | call <server_id> <tool> [--args '{}']
  nexo skill list | read <skill_id>
  nexo device status|network|battery|env|memory-apps|storage-apps|alarms|display|sound|flashlight|inspect-app|logcat|set-flashlight|set-volume|set-brightness|set-dnd|set-alarm|set-timer
  nexo clipboard get | set [text]
  nexo share <file-or-text> [--label <name>] [--intent]
  nexo memory search <query> [--limit 10]
  nexo memory append <text> [--scope <project:id|conversation:id|global>] [--topic <t>] [--domain <d>] [--tags a,b]
  nexo memory graph [query]
  nexo schedule list [--active-only]
  nexo browser inspect | open | tabs | click | type | scroll | screenshot | readable | text | console | network | wait | close
  nexo artifact list | get | route | register
  nexo notify list [--query q] [--limit 20]
  nexo notify <title> <body>
  nexo plugin list | reload | inspect | audit | invoke
  nexo app list [query] | launch <package_or_query>
  nexo intent open <https://...|geo:...|mailto:...|tel:...|deeplink>
NEXO_CLI_HELP
}

if [ "${'$'}#" -eq 0 ] || [ "${'$'}{1:-}" = "-h" ] || [ "${'$'}{1:-}" = "--help" ]; then
  nexo_usage
  exit 0
fi

if [ -z "${'$'}{NEXO_CLI_URL:-}" ] || [ -z "${'$'}{NEXO_CLI_TOKEN:-}" ]; then
  printf '{"ok":false,"exit_code":1,"error_code":"CLI_BRIDGE_UNAVAILABLE","message":"NEXO_CLI_URL or NEXO_CLI_TOKEN is not set"}\n'
  exit 1
fi

if command -v python3 >/dev/null 2>&1; then
  exec 3<&0
  exec python3 - "${'$'}@" <<'NEXO_CLI_PY'
import json
import os
import sys
import urllib.error
import urllib.request

args_in = sys.argv[1:]
timeout_override = None
cleaned = []
idx = 0
while idx < len(args_in):
    tok = args_in[idx]
    if tok == "--timeout" and idx + 1 < len(args_in):
        timeout_override = args_in[idx + 1]
        idx += 2
    elif tok.startswith("--timeout="):
        timeout_override = tok.split("=", 1)[1]
        idx += 1
    else:
        cleaned.append(tok)
        idx += 1

if not cleaned:
    sys.stdout.write('{"ok":false,"exit_code":1,"error_code":"MISSING_COMMAND","message":"Missing nexo namespace"}\n')
    sys.exit(1)

namespace = cleaned[0].strip().lower()
rest = cleaned[1:]
action = None
kv = {}
positional = []
json_output = True

NO_ACTION_NS = {"capabilities", "notify", "embed", "share"}
BOOLEAN_FLAGS = {"local", "cloud", "intent", "active-only", "active_only", "ready-only", "ready_only",
                 "trusted", "submit", "annotate", "full-page", "full_page", "errors-only", "errors_only",
                 "include-bodies", "include_bodies", "include-archived", "include_archived"}
KNOWN_ACTIONS = {
    "llm": {"complete", "models"},
    "embed": {"text", "compute"},
    "speech": {"asr", "tts"},
    "vision": {"ocr", "ask"},
    "bus": {"list", "call"},
    "mcp": {"list", "status", "bus", "call"},
    "device": {
        "status", "network", "battery", "env", "memory-apps", "storage-apps",
        "alarms", "display", "sound", "flashlight", "inspect-app", "logcat",
        "set-flashlight", "set-volume", "set-brightness", "set-dnd", "set-alarm", "set-timer",
    },
    "clipboard": {"get", "set"},
    "share": {"send"},
    "memory": {"search", "append", "graph"},
    "schedule": {"list"},
    "app": {"list", "launch"},
    "intent": {"open"},
    "web": {"search", "fetch"},
    "note": {"search", "read", "create"},
    "calendar": {"list", "events", "read", "create"},
    "knowledge": {"search", "read", "tables", "query"},
    "control": {"list", "search", "get", "audit", "execute"},
    "workflow": {"status", "plan", "goal"},
    "automation": {"list", "dry-run", "trace", "enable", "disable", "run"},
    "personal": {
        "notifications", "usage", "activity", "location", "contacts", "messages",
        "calls", "files", "downloads", "bills", "todos", "orders", "memories", "places",
    },
    "mail": {"accounts", "inbox"},
    "drive": {"status", "list"},
}

i = 0
while i < len(rest):
    tok = rest[i]
    if tok == "--json":
        json_output = True
        i += 1
    elif tok == "--text":
        json_output = False
        i += 1
    elif tok.startswith("--") and len(tok) > 2:
        key = tok[2:]
        if "=" in key:
            k, v = key.split("=", 1)
            kv[k] = v
            i += 1
        elif key in BOOLEAN_FLAGS:
            kv[key] = "true"
            i += 1
        elif i + 1 < len(rest) and not (rest[i + 1].startswith("--") and len(rest[i + 1]) > 2):
            kv[key] = rest[i + 1]
            i += 2
        else:
            kv[key] = "true"
            i += 1
    elif action is None and namespace not in NO_ACTION_NS:
        cand = tok.strip().lower()
        if namespace == "llm" and cand not in KNOWN_ACTIONS["llm"]:
            action = "complete"
            positional.append(tok)
        else:
            action = cand
        i += 1
    elif action is None and namespace == "notify" and tok.strip().lower() == "list":
        action = "list"
        i += 1
    elif action is None and namespace == "embed" and tok.strip().lower() in KNOWN_ACTIONS["embed"]:
        action = tok.strip().lower()
        i += 1
    else:
        positional.append(tok)
        i += 1

if action is None:
    defaults = {
        "capabilities": "list",
        "notify": "send",
        "llm": "complete",
        "embed": "text",
        "share": "send",
        "device": "status",
        "clipboard": "get",
        "bus": "list",
        "schedule": "list",
        "app": "list",
        "intent": "open",
        "web": "search",
        "note": "search",
        "calendar": "events",
        "knowledge": "tables",
        "control": "list",
        "workflow": "status",
        "automation": "list",
        "personal": "notifications",
        "mail": "accounts",
        "drive": "status",
    }
    action = defaults.get(namespace, "list")

STDIN_ELIGIBLE = {
    ("llm", "complete"),
    ("embed", "text"),
    ("embed", "compute"),
    ("clipboard", "set"),
    ("memory", "append"),
    ("share", "send"),
    ("note", "create"),
    ("workflow", "note-append"),
}
wants_stdin = "-" in positional or (
    (namespace, action) in STDIN_ELIGIBLE
    and not positional
    and not any(k in kv for k in ("prompt", "text", "content", "file", "path"))
)
if wants_stdin and not os.isatty(3):
    with os.fdopen(3, "rb") as original_stdin:
        piped = original_stdin.read(1572865)
    if len(piped) > 1572864:
        print(json.dumps({"ok": False, "exit_code": 1, "error_code": "CLI_STDIN_TOO_LARGE", "message": "stdin exceeds 1572864 bytes"}))
        sys.exit(1)
    if piped:
        kv["stdin"] = piped.decode("utf-8", errors="replace")
    positional = [p for p in positional if p != "-"]

default_timeout = 30
if namespace in ("llm", "speech", "vision"):
    default_timeout = 300
elif namespace in ("embed", "bus", "mcp", "browser", "plugin", "web", "mail", "drive", "automation"):
    default_timeout = 180

raw_timeout = timeout_override or os.environ.get("NEXO_CLI_TIMEOUT")
try:
    timeout_sec = max(1, min(600, int(raw_timeout))) if raw_timeout else default_timeout
except Exception:
    timeout_sec = default_timeout

payload = {
    "namespace": namespace,
    "action": action,
    "args": kv,
    "positional": positional,
    "json_output": json_output,
    "timeout_sec": timeout_sec,
}
url = os.environ["NEXO_CLI_URL"].rstrip("/") + "/v1/invoke"
token = os.environ["NEXO_CLI_TOKEN"]
req = urllib.request.Request(
    url,
    data=json.dumps(payload).encode("utf-8"),
    headers={
        "Content-Type": "application/json",
        "Authorization": "Bearer " + token,
        "X-Nexo-Timeout-Sec": str(timeout_sec),
    },
    method="POST",
)
try:
    with urllib.request.urlopen(req, timeout=timeout_sec + 5) as resp:
        body = resp.read().decode("utf-8", errors="replace")
        exit_header = resp.headers.get("X-Nexo-Exit-Code")
        code = int(exit_header) if exit_header and exit_header.isdigit() else 0
except urllib.error.HTTPError as err:
    body = err.read().decode("utf-8", errors="replace")
    exit_header = err.headers.get("X-Nexo-Exit-Code") if err.headers else None
    if exit_header and exit_header.isdigit():
        code = int(exit_header)
    else:
        try:
            code = int(json.loads(body).get("exit_code", 1))
        except Exception:
            code = 1
except Exception as exc:
    body = json.dumps({"ok": False, "exit_code": 1, "error_code": "CLI_BRIDGE_IO", "message": str(exc)})
    code = 1

sys.stdout.write(body.rstrip("\n") + "\n")
sys.exit(code)
NEXO_CLI_PY
fi

if ! command -v curl >/dev/null 2>&1; then
  printf '{"ok":false,"exit_code":1,"error_code":"CLI_CLIENT_MISSING","message":"Neither python3 nor curl is available"}\n'
  exit 1
fi

nexo_json_escape() {
  printf '%s' "${'$'}1" | LC_ALL=C od -An -v -tu1 | LC_ALL=C awk '{
    for (i = 1; i <= NF; i++) {
      n = ${'$'}i + 0
      if (n == 34) printf "%c%c", 92, 34
      else if (n == 92) printf "%c%c", 92, 92
      else if (n < 32) printf "%c%c%04x", 92, 117, n
      else printf "%c", n
    }
  }'
}

nexo_timeout="${'$'}{NEXO_CLI_TIMEOUT:-}"
if [ "${'$'}{1:-}" = "--timeout" ] && [ "${'$'}#" -ge 2 ]; then
  nexo_timeout="${'$'}2"
  shift 2
elif case "${'$'}{1:-}" in --timeout=*) true ;; *) false ;; esac; then
  nexo_timeout="${'$'}{1#--timeout=}"
  shift
fi

nexo_ns="${'$'}1"
shift
nexo_act=""
nexo_kv=""
nexo_pos=""
nexo_json_output=true
nexo_stdin_requested=false
nexo_has_input_arg=false
while [ "${'$'}#" -gt 0 ]; do
  case "${'$'}1" in
    --json) nexo_json_output=true; shift ;;
    --text) nexo_json_output=false; shift ;;
    --timeout)
      if [ "${'$'}#" -ge 2 ]; then nexo_timeout="${'$'}2"; shift 2; else shift; fi
      ;;
    --timeout=*)
      nexo_timeout="${'$'}{1#--timeout=}"
      shift
      ;;
    --local|--cloud|--intent|--active-only|--active_only|--ready-only|--ready_only|--trusted|--submit|--annotate|--full-page|--full_page|--errors-only|--errors_only|--include-bodies|--include_bodies|--include-archived|--include_archived)
      nexo_k=${'$'}{1#--}
      [ -z "${'$'}nexo_kv" ] || nexo_kv="${'$'}nexo_kv,"
      nexo_kv="${'$'}nexo_kv\"$(nexo_json_escape "${'$'}nexo_k")\":\"true\""
      shift
      ;;
    -)
      nexo_stdin_requested=true
      shift
      ;;
    --*=*)
      nexo_k=${'$'}{1#--}
      nexo_v=${'$'}{nexo_k#*=}
      nexo_k=${'$'}{nexo_k%%=*}
      case "${'$'}nexo_k" in prompt|text|content|file|path) nexo_has_input_arg=true ;; esac
      [ -z "${'$'}nexo_kv" ] || nexo_kv="${'$'}nexo_kv,"
      nexo_kv="${'$'}nexo_kv\"$(nexo_json_escape "${'$'}nexo_k")\":\"$(nexo_json_escape "${'$'}nexo_v")\""
      shift
      ;;
    --*)
      nexo_k=${'$'}{1#--}
      case "${'$'}nexo_k" in prompt|text|content|file|path) nexo_has_input_arg=true ;; esac
      shift
      if [ "${'$'}#" -gt 0 ]; then
        case "${'$'}1" in
          --*) nexo_v="true" ;;
          *) nexo_v="${'$'}1"; shift ;;
        esac
      else
        nexo_v="true"
      fi
      [ -z "${'$'}nexo_kv" ] || nexo_kv="${'$'}nexo_kv,"
      nexo_kv="${'$'}nexo_kv\"$(nexo_json_escape "${'$'}nexo_k")\":\"$(nexo_json_escape "${'$'}nexo_v")\""
      ;;
    *)
      case "${'$'}nexo_ns:${'$'}nexo_act:${'$'}1" in
        llm::complete|llm::models|embed::text|embed::compute|notify::list) nexo_act="${'$'}1"; shift; continue ;;
        llm::*) nexo_act=complete ;;
      esac
      if [ -z "${'$'}nexo_act" ] && [ "${'$'}nexo_ns" != "capabilities" ] && [ "${'$'}nexo_ns" != "notify" ] && [ "${'$'}nexo_ns" != "embed" ] && [ "${'$'}nexo_ns" != "share" ]; then
        nexo_act="${'$'}1"
      else
        [ -z "${'$'}nexo_pos" ] || nexo_pos="${'$'}nexo_pos,"
        nexo_pos="${'$'}nexo_pos\"$(nexo_json_escape "${'$'}1")\""
      fi
      shift
      ;;
  esac
done

if [ -z "${'$'}nexo_act" ]; then
  case "${'$'}nexo_ns" in
    notify|share) nexo_act="send" ;;
    llm) nexo_act="complete" ;;
    embed) nexo_act="text" ;;
    device|workflow|drive) nexo_act="status" ;;
    clipboard) nexo_act="get" ;;
    intent) nexo_act="open" ;;
    web|note) nexo_act="search" ;;
    calendar) nexo_act="events" ;;
    knowledge) nexo_act="tables" ;;
    personal) nexo_act="notifications" ;;
    mail) nexo_act="accounts" ;;
    *) nexo_act="list" ;;
  esac
fi

nexo_tmp_dir=$(mktemp -d "${'$'}{TMPDIR:-/tmp}/nexo-cli.XXXXXX") || exit 1
trap 'rm -rf "${'$'}nexo_tmp_dir"' EXIT HUP INT TERM
nexo_tmp_hdr="${'$'}nexo_tmp_dir/headers"
nexo_tmp_out="${'$'}nexo_tmp_dir/output"
nexo_tmp_body="${'$'}nexo_tmp_dir/body"
nexo_tmp_stdin="${'$'}nexo_tmp_dir/stdin"
if [ "${'$'}nexo_stdin_requested" = true ] || { [ -z "${'$'}nexo_pos" ] && [ "${'$'}nexo_has_input_arg" = false ] && case "${'$'}nexo_ns:${'$'}nexo_act" in llm:complete|embed:text|embed:compute|clipboard:set|memory:append|share:send|note:create|workflow:note-append) true ;; *) false ;; esac; }; then
  if [ ! -t 0 ]; then
    head -c 1572865 > "${'$'}nexo_tmp_stdin" || exit 1
    nexo_size=$(wc -c < "${'$'}nexo_tmp_stdin")
    if [ "${'$'}nexo_size" -gt 1572864 ]; then
      printf '{"ok":false,"exit_code":1,"error_code":"CLI_STDIN_TOO_LARGE","message":"stdin exceeds 1572864 bytes"}\n'
      exit 1
    fi
  fi
fi

case "${'$'}nexo_timeout" in
  ''|*[!0-9]*)
    case "${'$'}nexo_ns" in
      llm|speech|vision) nexo_timeout=300 ;;
      embed|bus|mcp|browser|plugin|web|mail|drive|automation) nexo_timeout=180 ;;
      *) nexo_timeout=30 ;;
    esac
    ;;
esac
nexo_timeout=$(printf '%s' "${'$'}nexo_timeout" | awk '{ n = ${'$'}0 + 0; if (n < 1) n = 1; if (n > 600) n = 600; printf "%.0f", n }')

printf '{"namespace":"%s","action":"%s","args":{%s' "$(nexo_json_escape "${'$'}nexo_ns")" "$(nexo_json_escape "${'$'}nexo_act")" "${'$'}nexo_kv" > "${'$'}nexo_tmp_body"
if [ -s "${'$'}nexo_tmp_stdin" ]; then
  [ -z "${'$'}nexo_kv" ] || printf ',' >> "${'$'}nexo_tmp_body"
  printf '"stdin":"' >> "${'$'}nexo_tmp_body"
  LC_ALL=C od -An -v -tu1 "${'$'}nexo_tmp_stdin" | LC_ALL=C awk '{
    for (i = 1; i <= NF; i++) {
      n = ${'$'}i + 0
      if (n == 34) printf "%c%c", 92, 34
      else if (n == 92) printf "%c%c", 92, 92
      else if (n < 32) printf "%c%c%04x", 92, 117, n
      else printf "%c", n
    }
  }' >> "${'$'}nexo_tmp_body"
  printf '"' >> "${'$'}nexo_tmp_body"
fi
printf '},"positional":[%s],"json_output":%s,"timeout_sec":%s}' "${'$'}nexo_pos" "${'$'}nexo_json_output" "${'$'}nexo_timeout" >> "${'$'}nexo_tmp_body"
printf 'Authorization: Bearer %s\n' "${'$'}NEXO_CLI_TOKEN" | curl -sS --max-time "$((nexo_timeout + 5))" -D "${'$'}nexo_tmp_hdr" -o "${'$'}nexo_tmp_out" \
  -H "Content-Type: application/json" \
  -H @- \
  -H "X-Nexo-Timeout-Sec: ${'$'}nexo_timeout" \
  -X POST --data-binary "@${'$'}nexo_tmp_body" "${'$'}{NEXO_CLI_URL%/}/v1/invoke" || {
    printf '{"ok":false,"exit_code":1,"error_code":"CLI_BRIDGE_IO","message":"curl request failed"}\n'
    exit 1
  }
cat "${'$'}nexo_tmp_out"
printf '\n'
nexo_code=$(awk 'tolower($1) == "x-nexo-exit-code:" {gsub("\r",""); print $2; exit}' "${'$'}nexo_tmp_hdr")
case "${'$'}nexo_code" in
  ''|*[!0-9]*) exit 1 ;;
  *) exit "${'$'}nexo_code" ;;
esac
""".trimIndent() + "\n"

    /** Upgrade only the previous stock script. No root fallback, writes to custom files, or partial copies. */
    @Synchronized
    internal fun upgradeBundledScript(rootfs: File): Boolean = runCatching {
        val target = File(rootfs, GUEST_CLI_PATH.removePrefix("/")).absoluteFile
        if (target.length() != STOCK_V5_BYTES && target.length() != STOCK_V6_BYTES) return false
        val bin = requireNotNull(target.parentFile)
        if (target.canonicalFile != target || !isStockScript(target)) return false
        val tmp = File.createTempFile(".nexo-cli-", ".tmp", bin)
        try {
            tmp.writeText(renderPosixScript())
            if (!tmp.setReadable(true, false) || !tmp.setExecutable(true, false)) return false
            if (target.canonicalFile != target || !isStockScript(target)) return false
            Files.move(tmp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            true
        } finally {
            tmp.delete()
        }
    }.getOrDefault(false)

    private fun isStockScript(target: File): Boolean {
        val path = target.toPath()
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return false
        val size = Files.size(path)
        if (size != STOCK_V5_BYTES && size != STOCK_V6_BYTES) return false
        val bytes = ByteArray(size.toInt())
        java.io.DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)).use {
            it.readFully(bytes)
            if (it.read() != -1) return false
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) } in setOf(STOCK_V5_SHA256, STOCK_V6_SHA256)
    }

    fun isUpToDate(rootfs: File): Boolean {
        val target = File(rootfs, GUEST_CLI_PATH.removePrefix("/"))
        if (!target.isFile) return false
        return runCatching {
            target.length() <= 128 * 1024 && target.bufferedReader().use {
                it.readLine() == "#!/bin/sh" && it.readLine() == VERSION_TAG
            }
        }.getOrDefault(false)
    }

    fun deployDirectly(rootfs: File): Boolean = runCatching {
        val binDir = File(rootfs, "usr/local/bin").apply { mkdirs() }
        val target = File(binDir, "nexo")
        val tmp = File(binDir, "nexo.tmp.${System.nanoTime()}")
        try {
            tmp.writeText(renderPosixScript())
            tmp.setReadable(true, false)
            tmp.setExecutable(true, false)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                target.setReadable(true, false)
                target.setExecutable(true, false)
            }
        } finally {
            tmp.delete()
        }
        true
    }.getOrDefault(false)

    suspend fun deployToRootfs(rootfs: File, backend: LinuxExecutionBackend): Boolean {
        if (deployDirectly(rootfs)) return true
        if (backend == LinuxExecutionBackend.PROOT) return false
        val script = renderPosixScript()
        val result = InstallerShellRunner.run(
            command = "mkdir -p /usr/local/bin && printf %s ${shellQuote(script)} > $GUEST_CLI_PATH && chmod 0755 $GUEST_CLI_PATH",
            timeoutSeconds = 20,
            environment = TerminalEnvironment.UBUNTU,
            linuxRootfsPath = rootfs.absolutePath,
            identity = "root",
            linuxBackend = backend,
        )
        return result.exitCode == 0
    }
}
