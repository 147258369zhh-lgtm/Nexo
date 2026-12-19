package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import java.io.OutputStream
import org.json.JSONArray
import org.json.JSONObject

private val mcpEnvironmentName = Regex("[A-Za-z][A-Za-z0-9_]{0,79}")
private val managedEnvironmentNames = setOf(
    "PATH", "IFS", "ENV", "BASH_ENV", "SHELLOPTS", "BASHOPTS", "HOME", "SHELL", "TMPDIR", "CDPATH",
    "NODE_OPTIONS", "NODE_PATH", "PYTHONPATH", "PYTHONHOME", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS",
    "RUBYOPT", "PERL5OPT", "GCONV_PATH", "GLIBC_TUNABLES",
)

fun isAllowedMcpEnvironmentName(name: String): Boolean = name.matches(mcpEnvironmentName) &&
    name.uppercase() !in managedEnvironmentNames &&
    listOf("LD_", "DYLD_", "NEXO_", "PROOT_", "NPM_CONFIG_", "UV_").none { name.startsWith(it, ignoreCase = true) }

fun mcpStdioCredentialBinding(server: McpServerSetting): String {
    require(server.transportType == McpTransportType.STDIO && server.authorizationType == McpAuthorizationType.STDIO_ENV &&
        server.url.isBlank() && server.launchCommand.isBlank() && server.stdioCommand.isNotBlank()) { "本地 MCP 配置无效" }
    validateMcpExecutionBinding(server)
    return JSONObject().put("command", server.stdioCommand).put("args", JSONArray(server.stdioArguments))
        .put("directory", server.workingDirectory).put("target", server.executionTarget).put("backend", server.linuxBackend).toString()
}

fun validateMcpStdioEnvironment(server: McpServerSetting, credential: McpCredential.StdioEnvironment) {
    mcpStdioCredentialBinding(server)
    val values = credential.values
    require(values.size <= 16 && values.keys.all(::isAllowedMcpEnvironmentName) &&
        values.values.all { it.length <= 8192 && it.none(Char::isISOControl) && Charsets.UTF_8.newEncoder().canEncode(it) } &&
        values.values.sumOf { it.toByteArray(Charsets.UTF_8).size } <= 24576) { "本地 MCP 环境变量无效" }
}

/** Consume the credential prelude inside the guest, before the target owns stdin. Never place values in shell argv. */
fun mcpStdioLaunchScript(names: Set<String>, quotedCommand: String): String = buildString {
    require(names.all(::isAllowedMcpEnvironmentName))
    append("set +x\n")
    for (name in names) {
        append("IFS= read -r ").append(name).append(" || exit 74\nexport ").append(name).append('\n')
    }
    append("exec ").append(quotedCommand)
}

fun writeMcpStdioEnvironment(output: OutputStream, values: Map<String, String>) {
    if (values.isEmpty()) return
    for (value in values.values) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        try { output.write(bytes); output.write(10) } finally { bytes.fill(0) }
    }
    output.flush()
}
