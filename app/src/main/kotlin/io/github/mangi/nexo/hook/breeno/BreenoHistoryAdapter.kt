package io.github.mangi.nexo.hook.breeno

import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.core.HookSupport
import io.github.mangi.nexo.core.ModuleLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.core.toSafeLogToken
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure reflection adapter for Breeno room/history queries, record insertion, and reflective invocation.
 */
internal object BreenoHistoryAdapter {
    private const val KOTLIN_FUNCTION1_CLASS = "kotlin.jvm.functions.Function1"
    private const val KOTLIN_UNIT_CLASS = "kotlin.Unit"
    private const val BREENO_DEFAULT_AGENT_NAME = "default"
    private const val AI_CHAT_TYPE_ANSWER = 2
    private const val RECORD_TYPE_QUERY = "Q"
    private const val RECORD_TYPE_ANSWER = "A"

    fun currentRoomId(classLoader: ClassLoader, targets: BreenoTargets?): String =
        singletonInstance(classLoader, BreenoTargets.ROOM_MANAGER)
            ?.let { manager -> targets?.currentRoomId?.invoke(manager) as? String }
            .orEmpty()

    fun currentAgentName(classLoader: ClassLoader, targets: BreenoTargets?): String =
        singletonInstance(classLoader, BreenoTargets.ROOM_MANAGER)
            ?.let { manager -> targets?.currentAgentName?.invoke(manager) as? String }
            .orEmpty()

    fun currentBreenoThinkingEnabledOverride(classLoader: ClassLoader, targets: BreenoTargets?): Boolean? =
        singletonInstance(classLoader, BreenoTargets.FAST_MODE_MANAGER)
            ?.let { manager -> targets?.fastModeEnabled?.invoke(manager) as? Boolean }
            ?.let { fastModeEnabled -> !fastModeEnabled }

    fun currentBreenoHistory(
        classLoader: ClassLoader,
        targets: BreenoTargets?,
        roomId: String,
        currentRecordId: String,
        currentContent: String,
    ): List<ConversationMessage> {
        if (roomId.isBlank()) return emptyList()
        return runCatching {
            val dataCenter = singletonInstance(classLoader, BreenoTargets.DATA_CENTER)
                ?: return@runCatching emptyList()
            val beans = targets?.historyList?.invoke(dataCenter, roomId, false) as? Iterable<*>
                ?: return@runCatching emptyList()
            BreenoConversationHistory.build(
                entries = beans.mapNotNull { bean ->
                    bean ?: return@mapNotNull null
                    val clientResult = HookSupport.invokeNoArgs(bean, "getClientResult")
                    if (BreenoRequestImages.isMultiImageClientResult(clientResult)) return@mapNotNull null
                    BreenoConversationHistory.Entry(
                        chatType = invokeInt(bean, "getChatType") ?: return@mapNotNull null,
                        recordId = invokeString(bean, "getRecordId").orEmpty(),
                        content = invokeString(bean, "getContent").orEmpty(),
                    )
                },
                currentRecordId = currentRecordId,
                currentContent = currentContent,
            )
        }.getOrDefault(emptyList())
    }

    fun persistChatHistory(
        logger: ModuleLogger,
        classLoader: ClassLoader,
        targets: BreenoTargets?,
        request: BreenoTextRequest,
        response: io.github.mangi.nexo.agent.model.AgentModelResponse.Text,
        onFinished: (Boolean) -> Unit = {},
    ) {
        runCatching {
            val roomId = request.roomId.ifBlank { currentRoomId(classLoader, targets) }
            if (roomId.isBlank()) {
                logger.warnThrottled("breeno_history_room_missing") { "Breeno: 跳过历史写入，roomId 为空" }
                onFinished(false)
                return
            }
            val recordId = request.recordId
                .ifBlank { request.originalRecordId }
                .ifBlank { BreenoHookTrackers.newCompactId() }
            val agentName = currentAgentName(classLoader, targets).ifBlank { BREENO_DEFAULT_AGENT_NAME }
            val repository = singletonInstance(classLoader, BreenoTargets.REPOSITORY)
                ?: error("AIChatRepository.INSTANCE is null")
            val queryRecord = newInsertRecord(
                classLoader = classLoader,
                recordId = recordId,
                content = request.text,
                type = RECORD_TYPE_QUERY,
                payload = request.queryPayload,
                clientResult = request.queryClientResult,
            )
            val answerRecord = newInsertRecord(
                classLoader = classLoader,
                recordId = recordId,
                content = response.content,
                type = RECORD_TYPE_ANSWER,
                payload = buildHistoryPayloadJson(response, request.copy(recordId = recordId, roomId = roomId)),
                clientResult = null,
            )
            insertHistoryRecord(classLoader, targets, repository, roomId, agentName, queryRecord, logger, "query") { queryResult ->
                runCatching {
                    insertHistoryRecord(classLoader, targets, repository, roomId, agentName, answerRecord, logger, "answer") { answerResult ->
                        if (answerResult.saved && answerResult.uniqueId != null) {
                            updateInjectedAnswerUniqueId(classLoader, targets, roomId, response.content, answerResult.uniqueId)
                        }
                        val historySaved = queryResult.saved && answerResult.saved
                        if (historySaved) {
                            logger.debug { "Breeno history persisted" }
                        } else {
                            logger.warnThrottled("breeno_history_persist_rejected") { "Breeno: 服务端未完整保存历史记录" }
                        }
                        onFinished(historySaved)
                    }
                }.onFailure { throwable ->
                    logger.warnThrottled("breeno_history_answer_dispatch_failed") {
                        "Breeno: 提交回答历史失败，type=${throwable.safeLogType()}"
                    }
                    onFinished(false)
                }
            }
            logger.debug { "Breeno history persist requested" }
        }.onFailure { throwable ->
            logger.warnThrottled("breeno_history_persist_failed") {
                "Breeno: 写入历史记录失败，type=${throwable.safeLogType()}"
            }
            onFinished(false)
        }
    }

    fun serializeForBreenoHistory(targets: BreenoTargets?, value: Any?): String? {
        if (value == null) return null
        return runCatching {
            requireNotNull(targets?.serializeHistory).invoke(null, value) as? String
        }.getOrNull()
    }

    fun singletonInstance(classLoader: ClassLoader, className: String): Any? = runCatching {
        Class.forName(className, false, classLoader)
            .getDeclaredField("INSTANCE")
            .apply { isAccessible = true }
            .get(null)
    }.getOrNull()

    fun invokeString(target: Any?, methodName: String): String? =
        HookSupport.invokeNoArgs(target ?: return null, methodName) as? String

    fun invokeInt(target: Any?, methodName: String): Int? =
        (HookSupport.invokeNoArgs(target ?: return null, methodName) as? Number)?.toInt()

    fun hasClientLocalData(bean: Any?, key: String): Boolean = runCatching {
        bean != null && invokeCompatible(bean, "getClientLocalData", key) != null
    }.getOrDefault(false)

    fun invokeCompatible(target: Any, methodName: String, vararg args: Any?): Any? {
        val method = findCompatibleMethod(target.javaClass, methodName, args)
            ?: error("Method not found: ${target.javaClass.name}.$methodName/${args.size}")
        return method.invoke(target, *args)
    }

    private fun insertHistoryRecord(
        classLoader: ClassLoader,
        targets: BreenoTargets?,
        repository: Any,
        roomId: String,
        agentName: String,
        record: Any,
        logger: ModuleLogger,
        label: String,
        onResult: (BreenoHistoryInsertResult) -> Unit,
    ) {
        requireNotNull(targets?.insertHistory).invoke(
            repository,
            roomId,
            agentName,
            record,
            newHistoryCallback(classLoader, logger, label, onResult),
        )
    }

    private fun buildHistoryPayloadJson(
        response: io.github.mangi.nexo.agent.model.AgentModelResponse.Text,
        request: BreenoTextRequest,
    ): String = JSONObject()
        .put(
            "uiDirectives",
            JSONArray().put(
                BreenoDirectiveAdapter.buildStreamTextCardJson(
                    headerId = BreenoHookTrackers.newCompactId(),
                    content = response.content,
                    reasoningContent = response.reasoningContent,
                    reasoningState = if (response.reasoningContent.isNotBlank()) {
                        BreenoDirectiveAdapter.breenoReasoningState()
                    } else {
                        null
                    },
                    request = request,
                    isFinal = true,
                    type = 2,
                ),
            ),
        )
        .toString()

    private fun newInsertRecord(
        classLoader: ClassLoader,
        recordId: String,
        content: String,
        type: String,
        payload: String?,
        clientResult: String?,
    ): Any {
        val insertRecordClass = Class.forName(BreenoTargets.INSERT_RECORD, false, classLoader)
        return insertRecordClass.getDeclaredConstructor().newInstance().also { record ->
            invokeCompatible(record, "setRecordId", recordId)
            invokeCompatible(record, "setOriginRecordId", recordId)
            invokeCompatible(record, "setContent", content)
            invokeCompatible(record, "setType", type)
            invokeCompatible(record, "setCancelFlag", false)
            if (payload != null) invokeCompatible(record, "setPayload", payload)
            if (clientResult != null) invokeCompatible(record, "setClientResult", clientResult)
        }
    }

    private fun newHistoryCallback(
        classLoader: ClassLoader,
        logger: ModuleLogger,
        label: String,
        onResult: (BreenoHistoryInsertResult) -> Unit,
    ): Any {
        val functionClass = Class.forName(KOTLIN_FUNCTION1_CLASS, false, classLoader)
        val unit = Class.forName(KOTLIN_UNIT_CLASS, false, classLoader)
            .getDeclaredField("INSTANCE")
            .apply { isAccessible = true }
            .get(null)
        return Proxy.newProxyInstance(classLoader, arrayOf(functionClass)) { proxy, method, args ->
            when (method.name) {
                "invoke" -> {
                    val result = args?.firstOrNull()
                    val insertResult = parseHistoryInsertResult(result)
                    logger.debug {
                        "Breeno history callback[$label]: saved=${insertResult.saved}, " +
                            "resultType=${result?.javaClass?.simpleName.toSafeLogToken()}"
                    }
                    onResult(insertResult)
                    unit
                }
                "toString" -> "BreenoHistoryCallback($label)"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> null
            }
        }
    }

    private fun parseHistoryInsertResult(result: Any?): BreenoHistoryInsertResult = runCatching {
        val response = result?.let { uniqueBreenoInstanceMethod(it.javaClass, "java.lang.Object")?.invoke(it) }
            ?: return@runCatching BreenoHistoryInsertResult.FAILED
        val saved = invokeCompatible(response, "isSuccess") as? Boolean ?: false
        BreenoHistoryInsertResult(
            saved = saved,
            uniqueId = if (saved) invokeCompatible(response, "getData") as? String else null,
        )
    }.getOrDefault(BreenoHistoryInsertResult.FAILED)

    private fun updateInjectedAnswerUniqueId(
        classLoader: ClassLoader,
        targets: BreenoTargets?,
        roomId: String,
        content: String,
        uniqueId: String,
    ) {
        if (uniqueId.isBlank()) return
        val dataCenter = singletonInstance(classLoader, BreenoTargets.DATA_CENTER) ?: return
        val beans = targets?.historyList?.invoke(dataCenter, roomId, false) as? List<*> ?: return
        val bean = beans.lastOrNull() ?: return
        if (invokeInt(bean, "getChatType") != AI_CHAT_TYPE_ANSWER) return
        if (invokeString(bean, "getContent").orEmpty() != content) return
        invokeCompatible(bean, "setUniqueId", uniqueId)
    }

    private fun findCompatibleMethod(clazz: Class<*>, methodName: String, args: Array<out Any?>): Method? {
        var current: Class<*>? = clazz
        while (current != null) {
            current.declaredMethods.firstOrNull { method ->
                method.name == methodName &&
                    method.parameterTypes.size == args.size &&
                    method.parameterTypes.zip(args).all { (type, arg) ->
                        arg == null || type.wrapPrimitive().isAssignableFrom(arg.javaClass)
                    }
            }?.let { method ->
                method.isAccessible = true
                return method
            }
            current = current.superclass
        }
        return null
    }

    private fun Class<*>.wrapPrimitive(): Class<*> = when (this) {
        Boolean::class.javaPrimitiveType -> Boolean::class.javaObjectType
        Int::class.javaPrimitiveType -> Int::class.javaObjectType
        Long::class.javaPrimitiveType -> Long::class.javaObjectType
        Float::class.javaPrimitiveType -> Float::class.javaObjectType
        Double::class.javaPrimitiveType -> Double::class.javaObjectType
        Byte::class.javaPrimitiveType -> Byte::class.javaObjectType
        Short::class.javaPrimitiveType -> Short::class.javaObjectType
        Char::class.javaPrimitiveType -> Char::class.javaObjectType
        else -> this
    }
}
