package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class McpPortableConfigService(
    private val listServers: suspend () -> List<McpServerSetting>,
    private val addServer: suspend (McpServerSetting) -> McpServerSetting,
    private val deleteServer: suspend (String) -> Unit,
) {
    suspend fun importDocument(context: Context, uri: Uri): McpPortableImportResult {
        val input = context.contentResolver.openInputStream(uri) ?: error("无法读取所选文件")
        return importJson(readBoundedMcpConfig(input))
    }

    suspend fun exportDocument(context: Context, uri: Uri) {
        val json = exportJson()
        val output = context.contentResolver.openOutputStream(uri) ?: error("无法写入所选文件")
        output.bufferedWriter(Charsets.UTF_8).use { it.write(json) }
    }

    suspend fun exportJson(): String {
        return McpPortableCodec.encode(listServers())
    }

    suspend fun importJson(raw: String): McpPortableImportResult {
        val bundle = McpPortableCodec.decode(raw)
        val existing = listServers()
        val seenUrls = existing.mapTo(mutableSetOf()) { listOf(it.transportType, if (it.transportType == McpTransportType.STDIO) "" else it.url, it.stdioCommand, it.stdioArguments, it.executionTarget, it.linuxBackend, it.workingDirectory) }
        val unique = bundle.connections.filter { connection ->
            seenUrls.add(listOf(connection.transportType, connection.url, connection.stdioCommand, connection.stdioArguments, connection.executionTarget, connection.linuxBackend, connection.workingDirectory))
        }
        val added = mutableListOf<String>()
        try {
            unique.forEach { connection ->
                currentCoroutineContext().ensureActive()
                val server = McpServerSetting(
                    id = UUID.randomUUID().toString(),
                    name = connection.name,
                    url = connection.url,
                    transportType = connection.transportType,
                    stdioCommand = connection.stdioCommand,
                    stdioArguments = connection.stdioArguments,
                    launchCommand = connection.launchCommand,
                    workingDirectory = connection.workingDirectory,
                    executionTarget = connection.executionTarget,
                    linuxBackend = connection.linuxBackend,
                    enabled = connection.enabled,
                    protocolMode = connection.protocolMode,
                    authorizationType = connection.authorizationType,
                    enabledToolNames = connection.enabledToolNames,
                )
                // Record a committed insertion before resuming the cancellable portion of the import.
                withContext(NonCancellable) { added += addServer(server).id }
                currentCoroutineContext().ensureActive()
            }
        } catch (failure: Throwable) {
            val rollbackFailures = withContext(NonCancellable) {
                added.asReversed().count { id ->
                    try {
                        deleteServer(id)
                        false
                    } catch (rollback: Exception) {
                        if (rollback !== failure) failure.addSuppressed(rollback)
                        true
                    }
                }
            }
            if (failure is CancellationException || failure is InterruptedException ||
                failure is io.github.zhh_lgtm.nexo.run.RunStopSignal || failure is Error
            ) throw failure
            val suffix = if (rollbackFailures > 0) {
                "，其中 $rollbackFailures 个未能回滚"
            } else {
                "，已回滚本次新增连接"
            }
            throw McpPortableConfigException("MCP 导入失败$suffix", failure)
        }
        return McpPortableImportResult(
            imported = unique.size,
            skippedDuplicates = bundle.connections.size - unique.size,
            credentialRequired = unique.count { it.authorizationType != McpAuthorizationType.NONE },
        )
    }
}

internal fun readBoundedMcpConfig(input: InputStream): String {
    input.use { stream ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            if (output.size() + count > McpPortableCodec.MAX_BYTES) {
                error("MCP 配置文件超过 256 KiB 上限")
            }
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8.name())
    }
}
