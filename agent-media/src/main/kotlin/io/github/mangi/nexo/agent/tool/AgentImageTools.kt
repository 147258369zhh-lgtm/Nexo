package io.github.mangi.nexo.agent.tool

import android.content.Context
import android.net.Uri
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.device.BoundedFileCopy
import io.github.mangi.nexo.agent.device.DeviceToolContract
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.agent.media.MAX_AGENT_IMAGE_BYTES
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import org.json.JSONObject

/** 读取用户已明确指定的单张图片，并以临时视觉附件交给当前模型回合。 */
class AgentImageTools(
    private val context: Context,
    private val root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
) {
    fun readImage(args: JSONObject): AgentToolProtocol.ToolResult {
        val source = ToolImageSource.parse(args.opt("path"))
            ?: return sensitive(error("IMAGE_PATH_DENIED", "图片路径必须是绝对路径、file URI 或已授权的 content URI"))
        val temporaryFile = runCatching {
            File.createTempFile("nexo-read-image-", ".img", imageCacheDirectory())
        }.getOrElse {
            return sensitive(error("IMAGE_TEMPORARY_FILE_FAILED", "无法创建图片临时文件"))
        }
        return try {
            val staged = copyAsApp(source, temporaryFile)
            if (!staged) {
                if (!rootAvailable()) {
                    return sensitive(error("IMAGE_ACCESS_DENIED", "Nexo 无法读取此图片；请先通过文件选择器导入或授予读取权限"))
                }
                val copyResult = root.execute(
                    source.copyCommand(temporaryFile),
                    timeoutMillis = READ_TIMEOUT_MS,
                    maxOutputBytes = 8 * 1024,
                )
                if (!copyResult.ok) return sensitive(copyFailure(copyResult))
            }
            val image = AgentImageCodec.fromToolFile(
                file = temporaryFile,
                source = "tool_read_image",
            ) ?: return sensitive(error("IMAGE_UNSUPPORTED", "文件不是可识别的图片"))
            sensitive(
                content = JSONObject()
                    .put("ok", true)
                    .put("tool", "read_image")
                    .put("path", source.path)
                    .put("image_attached", true)
                    .toString(),
                images = listOf(image),
            )
        } catch (_: BoundedFileCopy.TooLargeException) {
            sensitive(error("IMAGE_TOO_LARGE", "图片超过大小限制"))
        } finally {
            temporaryFile.delete()
        }
    }

    private fun copyAsApp(source: ToolImageSource, destination: File): Boolean = try {
        val input = if (source.isContentUri) {
            context.contentResolver.openInputStream(Uri.parse(source.path))
        } else {
            File(source.path).takeIf { it.isFile && it.canRead() }?.inputStream()
        }
        if (input == null) {
            false
        } else {
            input.use { sourceStream ->
                destination.outputStream().use { target ->
                    BoundedFileCopy.copy(sourceStream, target, MAX_IMAGE_FILE_BYTES)
                }
            }
            true
        }
    } catch (tooLarge: BoundedFileCopy.TooLargeException) {
        throw tooLarge
    } catch (interrupted: InterruptedIOException) {
        throw interrupted
    } catch (_: SecurityException) {
        false
    } catch (_: IOException) {
        false
    }

    private fun imageCacheDirectory(): File =
        context.externalCacheDir
            ?.takeIf { it.isDirectory || it.mkdirs() }
            ?: context.cacheDir

    private fun copyFailure(result: BoundedRootCommandExecutor.Result): String = when (result.exitCode) {
        21 -> error("IMAGE_SOURCE_UNAVAILABLE", "图片源文件不存在或当前不可读")
        22 -> error("IMAGE_TOO_LARGE", "图片超过大小限制")
        23 -> error("IMAGE_STAGE_FAILED", "Root 无法将图片复制到 Nexo 临时缓存")
        else -> error("IMAGE_UNAVAILABLE", "图片读取失败")
    }

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private fun sensitive(
        content: String,
        images: List<AgentToolProtocol.ModelImage> = emptyList(),
    ) = AgentToolProtocol.ToolResult(content = content, images = images, sensitive = true)

    private companion object {
        const val READ_TIMEOUT_MS = 15_000L
    }
}

private const val MAX_IMAGE_FILE_BYTES = MAX_AGENT_IMAGE_BYTES.toLong()

/** Bound the actual bytes written even when a file changes after inspection. */
internal class ToolImageSource private constructor(val path: String, val isContentUri: Boolean) {
    fun copyCommand(destination: File): String {
        val source = DeviceToolContract.quote(path)
        val target = DeviceToolContract.quote(destination.absolutePath)
        val limit = MAX_IMAGE_FILE_BYTES + 1L
        val read = if (isContentUri) {
            "set -o pipefail || exit 23; content read --uri $source 2>/dev/null | head -c $limit > $target"
        } else {
            "[ -f $source ] || exit 21; head -c $limit < $source > $target"
        }
        return "$read; status=$?; " +
            "size=$(stat -c %s $target) || exit 23; " +
            "[ \"\$size\" -le $MAX_IMAGE_FILE_BYTES ] || exit 22; " +
            "[ \"\$status\" -eq 0 ] || exit 23"
    }

    companion object {
        fun parse(raw: Any?): ToolImageSource? {
            if (raw !is String || '\u0000' in raw || raw.codePointCount(0, raw.length) > 1_024) return null
            if (raw.startsWith("content://")) {
                val authority = raw.removePrefix("content://").takeWhile { it != '/' && it != '?' && it != '#' }
                return if (authority.isBlank()) null else ToolImageSource(raw, true)
            }
            val path = raw.removePrefix("file://")
            return if (path.startsWith('/')) ToolImageSource(path, false) else null
        }
    }
}
