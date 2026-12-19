package io.github.mangi.nexo.hook.aimemory

import android.content.ContentProvider
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import android.os.Binder
import android.os.Bundle
import io.github.mangi.nexo.agent.tool.ColorOsMemoryDatabaseQuery
import io.github.mangi.nexo.core.ColorOsMemoryBridgeProtocol
import io.github.mangi.nexo.core.DexKitTargets
import io.github.mangi.nexo.core.HookInstallation
import io.github.mangi.nexo.core.HookRegistrar
import io.github.mangi.nexo.core.HookSupport
import io.github.mangi.nexo.core.ModuleLogger
import io.github.mangi.nexo.core.isPlaintextColorOsMemoryDatabase
import io.github.mangi.nexo.core.safeLogType
import io.github.libxposed.api.XposedModule
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import java.io.File
import org.json.JSONObject

internal object ColorOsMemoryHooks {
    fun install(
        module: XposedModule,
        rootLogger: ModuleLogger,
        classLoader: ClassLoader,
        applicationInfo: ApplicationInfo,
    ): HookInstallation {
        val hooks = HookRegistrar(module, rootLogger, "ColorOsMemory")
        val installation = hooks.install {
            val providerClass = HookSupport.findClassOrNull(
                classLoader,
                ColorOsMemoryBridgeProtocol.PROVIDER_CLASS,
            )
            if (providerClass == null) {
                hooks.missing(
                    id = "coloros-memory.provider-call",
                    description = "小布记忆 DataShareProvider.call",
                    detail = "未找到小布记忆 DataShareProvider，跳过系统记忆桥接",
                )
                return@install
            }
            val callMethod = HookSupport.findMethod(
                providerClass,
                "call",
                String::class.java,
                String::class.java,
                Bundle::class.java,
            )
            if (callMethod == null) {
                hooks.missing(
                    id = "coloros-memory.provider-call",
                    description = "小布记忆 DataShareProvider.call",
                    detail = "未找到 DataShareProvider.call(String,String,Bundle)",
                )
                return@install
            }
            val hostDatabase = DexKitTargets(
                applicationInfo.sourceDir,
                classLoader,
                hooks.logger,
                File(applicationInfo.dataDir, "cache/nexo-dexkit"),
                moduleNativeLibraryDirectory = module.moduleApplicationInfo.nativeLibraryDir,
                moduleApkPath = module.moduleApplicationInfo.sourceDir,
            ).use { ColorOsMemoryHostDatabase.resolve(classLoader, it, hooks.logger) }
            if (hostDatabase == null) {
                hooks.missing(
                    id = "coloros-memory.database-connection",
                    description = "小布记忆加密数据库连接",
                    detail = "小布记忆加密连接未就绪，请检查前面的 DexKit 加载与目标定位日志",
                )
            }
            hooks.interceptGuarded(
                moduleId = HookModuleId.COLOROS_BREENO_MEMORY_SYNC,
                id = "coloros-memory.provider-call",
                executable = callMethod,
                description = "小布记忆进程内只读查询桥",
            ) { chain ->
                val method = chain.args.getOrNull(0) as? String
                if (method != ColorOsMemoryBridgeProtocol.METHOD) {
                    return@interceptGuarded chain.proceed()
                }
                handleBridgeCall(
                    provider = chain.thisObject as? ContentProvider,
                    encodedRequest = chain.args.getOrNull(1) as? String,
                    hostDatabase = hostDatabase,
                    logger = hooks.logger,
                )
            }
        }
        hooks.reportTelemetry(moduleId = HookModuleId.COLOROS_BREENO_MEMORY_SYNC)
        return installation
    }

    private fun handleBridgeCall(
        provider: ContentProvider?,
        encodedRequest: String?,
        hostDatabase: ColorOsMemoryHostDatabase?,
        logger: ModuleLogger,
    ): Bundle {
        if (Binder.getCallingUid() != ROOT_UID) {
            return response(error("COLOROS_MEMORY_HOOK_CALLER_REJECTED", "系统记忆查询调用方无权限"))
        }
        val request = encodedRequest
            ?.let(ColorOsMemoryBridgeProtocol::decodeRequest)
            ?: return response(error("COLOROS_MEMORY_HOOK_REQUEST_INVALID", "系统记忆查询参数无效"))
        val context = provider?.context
            ?: return response(error("COLOROS_MEMORY_HOOK_CONTEXT_UNAVAILABLE", "小布记忆上下文不可用"))
        val databaseFile = context.getDatabasePath(ColorOsMemoryBridgeProtocol.DATABASE_NAME)
        if (!databaseFile.isFile) {
            return response(error("COLOROS_MEMORY_DATABASE_MISSING", "小布记忆数据库不存在"))
        }
        val identity = Binder.clearCallingIdentity()
        val content = try {
            if (isPlaintextColorOsMemoryDatabase(databaseFile)) {
                SQLiteDatabase.openDatabase(
                    databaseFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                ).use { database ->
                    ColorOsMemoryDatabaseQuery.execute(database, request.operation, request.args)
                }
            } else if (hostDatabase == null) {
                error("COLOROS_MEMORY_HOST_DATABASE_UNAVAILABLE", "当前加密记忆数据库连接暂不受支持")
            } else {
                val database = hostDatabase.current(databaseFile)
                if (database == null) {
                    error("COLOROS_MEMORY_DATABASE_NOT_READY", "小布记忆数据库尚未就绪，请打开小布记忆后重试")
                } else {
                    ColorOsMemoryDatabaseQuery.execute(database, request.operation, request.args)
                }
            }
        } catch (exception: Exception) {
            logger.warnThrottled("coloros_memory_query_failed") {
                "小布记忆进程内查询失败: type=${exception.safeLogType()}"
            }
            error("COLOROS_MEMORY_HOOK_QUERY_FAILED", "小布记忆进程内查询失败")
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        return response(content)
    }

    private fun response(content: String): Bundle {
        val encoded = runCatching { ColorOsMemoryBridgeProtocol.encodeResponse(content) }
            .getOrElse {
                ColorOsMemoryBridgeProtocol.encodeResponse(
                    error("COLOROS_MEMORY_HOOK_RESULT_TOO_LARGE", "系统记忆查询结果过大"),
                )
            }
        return Bundle().apply {
            putString(ColorOsMemoryBridgeProtocol.RESULT_KEY, encoded)
        }
    }

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private const val ROOT_UID = 0
}
