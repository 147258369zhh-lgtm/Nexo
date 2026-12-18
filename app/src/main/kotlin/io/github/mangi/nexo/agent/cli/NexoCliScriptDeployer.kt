package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.terminal.InstallerShellRunner
import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend
import io.github.mangi.nexo.agent.terminal.TerminalEnvironment
import io.github.mangi.nexo.agent.terminal.shellQuote
import java.io.File

/**
 * 生成并部署 Ubuntu 内的 `/usr/local/bin/nexo` POSIX 包装脚本。
 * 通过本地回环 HTTP + 运行时 Bearer Token 调用宿主 [NexoCliBridgeServer]，
 * 默认输出结构化 `--json` 并按协议映射退出码（0/1/41/42/43/44）。
 */
internal object NexoCliScriptDeployer {
    const val GUEST_CLI_PATH: String = "/usr/local/bin/nexo"
    const val SCRIPT_VERSION: String = "4"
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
  nexo workflow status | plan | goal | notepad | note-append <text>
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
    "workflow": {"status", "plan", "goal", "notepad", "note-append"},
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
if wants_stdin and not sys.stdin.isatty():
    piped = sys.stdin.read(1572864)
    if piped:
        kv["stdin"] = piped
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
  printf '%s' "${'$'}1" | sed 's/\\/\\\\/g; s/"/\\"/g' | tr '\n' ' '
}

nexo_timeout=""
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
while [ "${'$'}#" -gt 0 ]; do
  case "${'$'}1" in
    --json|--text) shift ;;
    --timeout)
      if [ "${'$'}#" -ge 2 ]; then nexo_timeout="${'$'}2"; shift 2; else shift; fi
      ;;
    --timeout=*)
      nexo_timeout="${'$'}{1#--timeout=}"
      shift
      ;;
    --*=*)
      nexo_k=${'$'}{1#--}
      nexo_v=${'$'}{nexo_k#*=}
      nexo_k=${'$'}{nexo_k%%=*}
      [ -z "${'$'}nexo_kv" ] || nexo_kv="${'$'}nexo_kv,"
      nexo_kv="${'$'}nexo_kv\"$(nexo_json_escape "${'$'}nexo_k")\":\"$(nexo_json_escape "${'$'}nexo_v")\""
      shift
      ;;
    --*)
      nexo_k=${'$'}{1#--}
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

case "${'$'}nexo_timeout" in
  ''|*[!0-9]*)
    case "${'$'}nexo_ns" in
      llm|speech|vision) nexo_timeout=300 ;;
      embed|bus|mcp|browser|plugin|web|mail|drive|automation) nexo_timeout=180 ;;
      *) nexo_timeout=30 ;;
    esac
    ;;
esac

nexo_body="{\"namespace\":\"$(nexo_json_escape "${'$'}nexo_ns")\",\"action\":\"$(nexo_json_escape "${'$'}nexo_act")\",\"args\":{${'$'}nexo_kv},\"positional\":[${'$'}nexo_pos],\"json_output\":true,\"timeout_sec\":${'$'}nexo_timeout}"
nexo_tmp_hdr=$(mktemp /tmp/nexo-cli-hdr.XXXXXX)
nexo_tmp_out=$(mktemp /tmp/nexo-cli-out.XXXXXX)
trap 'rm -f "${'$'}nexo_tmp_hdr" "${'$'}nexo_tmp_out"' EXIT
curl -sS --max-time "$((nexo_timeout + 5))" -D "${'$'}nexo_tmp_hdr" -o "${'$'}nexo_tmp_out" \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer ${'$'}NEXO_CLI_TOKEN" \
  -H "X-Nexo-Timeout-Sec: ${'$'}nexo_timeout" \
  -X POST --data "${'$'}nexo_body" "${'$'}{NEXO_CLI_URL%/}/v1/invoke" || {
    printf '{"ok":false,"exit_code":1,"error_code":"CLI_BRIDGE_IO","message":"curl request failed"}\n'
    exit 1
  }
cat "${'$'}nexo_tmp_out"
printf '\n'
nexo_code=$(awk 'BEGIN{IGNORECASE=1} /^X-Nexo-Exit-Code:/ {gsub("\r",""); print $2; exit}' "${'$'}nexo_tmp_hdr")
case "${'$'}nexo_code" in
  ''|*[!0-9]*) exit 1 ;;
  *) exit "${'$'}nexo_code" ;;
esac
""".trimIndent() + "\n"

    fun isUpToDate(rootfs: File): Boolean {
        val target = File(rootfs, GUEST_CLI_PATH.removePrefix("/"))
        if (!target.isFile) return false
        return runCatching { target.readText().contains(VERSION_TAG) }.getOrDefault(false)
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
