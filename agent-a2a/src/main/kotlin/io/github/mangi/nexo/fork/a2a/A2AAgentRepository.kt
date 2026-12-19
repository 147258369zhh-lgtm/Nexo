package io.github.mangi.nexo.fork.a2a

import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Persists remote agents and tasks while keeping credentials and artifacts quarantined by default. */
class A2AAgentRepository(
    private val client: A2AHttpClient,
    private val dao: A2ADao,
    private val secretStore: A2ASecretStore,
    private val clock: () -> Long,
    private val idFactory: () -> String,
    private val boundPeer: A2AAgentEntity?,
    private val recipientCurrent: () -> Boolean,
) {
    fun observeAgents() = dao.observeAgents()
    fun observeTasks() = dao.observeTasks()
    fun observeEvents(localTaskId: String) = dao.observeEvents(localTaskId)
    fun observeArtifacts(localTaskId: String) = dao.observeArtifacts(localTaskId)

    suspend fun discoverAndAddAgent(
        displayName: String,
        cardUrl: String,
        bearerToken: String? = null,
        endpointOverride: String? = null,
    ): A2AAgentEntity {
        val id = stableId("agent", cardUrl)
        val existing = dao.agent(id)
        val card = client.discoverAgentCard(cardUrl, bearerToken)
        val selectedInterface = card.supportedInterfaces.firstOrNull {
            it.protocolVersion == A2A_PROTOCOL_VERSION && it.protocolBinding.equals("JSONRPC", ignoreCase = true)
        } ?: throw A2AProtocolException("Agent Card has no JSON-RPC interface for A2A 1.0")
        val interfaceUrl = resolveAgentEndpoint(cardUrl, selectedInterface.url, endpointOverride)
        val now = clock()
        val entity = A2AAgentEntity(
            id = id,
            displayName = displayName.trim().ifBlank { card.name },
            cardUrl = cardUrl,
            endpointUrl = interfaceUrl,
            tenant = selectedInterface.tenant,
            protocolVersion = A2A_PROTOCOL_VERSION,
            authSecretAlias = existing?.authSecretAlias,
            trustState = "MANUAL_ALLOWLIST",
            cardJson = storedAgentCard(card, interfaceUrl.takeIf { !endpointOverride.isNullOrBlank() }, displayName.isNotBlank()),
            enabled = existing?.enabled ?: true,
            discoveredAt = now,
            updatedAt = now,
        )
        return saveConnection(existing, entity, bearerToken)
    }

    suspend fun refreshAgentCard(agentId: String): A2AAgentEntity {
        val current = dao.agent(agentId) ?: throw A2AProtocolException("Unknown A2A agent")
        val token = credential(current)
        val card = client.discoverAgentCard(current.cardUrl, token)
        val selectedInterface = card.supportedInterfaces.firstOrNull {
            it.protocolVersion == A2A_PROTOCOL_VERSION && it.protocolBinding.equals("JSONRPC", ignoreCase = true)
        } ?: throw A2AProtocolException("Agent Card has no JSON-RPC interface for A2A 1.0")
        val previousCard = runCatching { A2A_JSON.parseToJsonElement(current.cardJson).jsonObject }.getOrNull()
        val manualEndpoint = current.approvedEndpointOverride(previousCard)
        val endpoint = resolveAgentEndpoint(current.cardUrl, selectedInterface.url, manualEndpoint)
        val namedByUser = current.hasLocalName(previousCard)
        val updated = current.copy(
            displayName = if (namedByUser) current.displayName else card.name,
            endpointUrl = endpoint,
            tenant = selectedInterface.tenant,
            cardJson = storedAgentCard(card, endpoint.takeIf { manualEndpoint != null }, namedByUser),
            discoveredAt = clock(),
            updatedAt = clock(),
        )
        return saveConnection(current, updated)
    }

    /** Repairs an existing pairing in place, retaining task ownership and the saved credential. */
    suspend fun updateAgentConnection(
        agentId: String,
        displayName: String,
        endpointOverride: String?,
        bearerToken: String? = null,
    ): A2AAgentEntity {
        val current = dao.agent(agentId) ?: throw A2AProtocolException("Unknown A2A agent")
        val card = A2A_JSON.decodeFromString<A2AAgentCard>(current.cardJson)
        val declaredEndpoint = card.supportedInterfaces.firstOrNull {
            it.protocolVersion == A2A_PROTOCOL_VERSION && it.protocolBinding.equals("JSONRPC", ignoreCase = true)
        }?.url ?: throw A2AProtocolException("Agent Card has no JSON-RPC interface for A2A 1.0")
        val endpoint = resolveAgentEndpoint(current.cardUrl, declaredEndpoint, endpointOverride)
        val name = displayName.trim()
        val namedByUser = name.isNotEmpty() && (name != current.displayName || current.hasLocalName(A2A_JSON.parseToJsonElement(current.cardJson).jsonObject))
        val updated = current.copy(
            displayName = name.ifBlank { card.name },
            endpointUrl = endpoint,
            cardJson = storedAgentCard(card, endpoint.takeIf { !endpointOverride.isNullOrBlank() }, namedByUser),
            updatedAt = clock(),
        )
        return saveConnection(current, updated, bearerToken)
    }

    private suspend fun saveConnection(previous: A2AAgentEntity?, updated: A2AAgentEntity, token: String? = null): A2AAgentEntity =
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val newAlias = token?.takeIf(String::isNotBlank)?.let { secretStore.save("agent-${UUID.randomUUID()}", it) }
            val replacement = if (newAlias == null) updated else updated.copy(authSecretAlias = newAlias)
            try {
                if (!dao.saveAgentIfCurrent(previous, replacement)) throw A2AProtocolException("连接已变化，请重新读取后重试")
            } catch (failure: Exception) {
                secretStore.delete(newAlias)
                throw failure
            }
            if (newAlias != null) secretStore.delete(previous?.authSecretAlias)
            replacement
        }

    suspend fun removeAgent(agentId: String) {
        val current = dao.agent(agentId) ?: return
        dao.deleteAgent(agentId)
        secretStore.delete(current.authSecretAlias)
    }

    suspend fun setAgentEnabled(agentId: String, enabled: Boolean) {
        if (dao.agent(agentId) == null) throw A2AProtocolException("Unknown A2A agent")
        dao.setAgentEnabled(agentId, enabled, clock())
    }

    suspend fun sendMessage(
        agentId: String,
        message: A2AMessage,
        clientTaskId: String? = null,
        returnImmediately: Boolean = false,
        preventReplay: Boolean = false,
        onTaskReceived: suspend (A2ATask) -> Unit = {},
    ): A2ASendMessageResponse {
        require(message.role == A2ARole.USER) { "Messages sent to a remote agent must use ROLE_USER" }
        val agent = enabledAgent(agentId)
        val token = credential(agent)
        val continuation = message.taskId != null
        if (!continuation && clientTaskId != null) dao.task(clientTaskId)?.requireReceiptOwner(agentId, null)
        if (continuation) {
            val current = clientTaskId?.let { dao.task(it) }
                ?: throw A2AProtocolException("Continuation requires a known local A2A task")
            require(current.agentId == agentId && current.remoteTaskId == message.taskId) { "Continuation belongs to a different peer or task" }
            require(message.contextId == current.remoteContextId) { "Continuation context does not match the task" }
        }
        val reservedId = if (preventReplay && !continuation) clientTaskId ?: stableId("request", "$agentId:${message.messageId}") else null
        if (preventReplay && continuation) {
            val inserted = dao.insertEvent(A2AEventEntity(
                localTaskId = requireNotNull(clientTaskId), eventKey = "outbound:${message.messageId}",
                kind = "send_intent", payloadJson = "{}", receivedAt = clock(),
            ))
            if (inserted == -1L) throw A2AProtocolException("A2A message already registered; inspect its task instead of replaying")
        } else if (reservedId != null) {
            val now = clock()
            val inserted = dao.insertTaskIfAbsent(A2ATaskEntity(
                localId = reservedId, agentId = agentId, remoteTaskId = null, remoteContextId = message.contextId,
                state = A2ATaskState.SUBMITTED.name, cancelRequestedAt = null, cancelUnconfirmed = false,
                lastEventKey = null, errorCode = "SEND_UNCONFIRMED",
                errorMessage = "尚未取得远端回执，请勿自动重复派发", createdAt = now, updatedAt = now,
            ))
            if (inserted == -1L) throw A2AProtocolException("A2A request already registered; inspect its task instead of replaying")
        }
        val request = A2ASendMessageRequest(
                message = message,
                tenant = agent.tenant,
                configuration = if (returnImmediately) {
                    A2ASendMessageConfiguration(returnImmediately = true)
                } else {
                    null
                },
        )
        // Some peers (including Hermes) wait for completion despite returnImmediately. Their
        // stream exposes a durable task handle first. Keep draining it: some peers incorrectly
        // fail work on disconnect, even though disconnect is not a CancelTask request.
        val streaming = runCatching {
            A2A_JSON.parseToJsonElement(agent.cardJson).jsonObject["capabilities"]
                ?.jsonObject?.get("streaming")?.jsonPrimitive?.booleanOrNull == true
        }.getOrDefault(false)
        if (boundPeer != null) requireCurrent(agent)
        val response = if (returnImmediately && streaming) {
            var receivedTask: A2ATask? = null
            try {
                val terminal = client.sendStreamingMessage(agent.endpointUrl, request, token).onEach { event ->
                    val expectedId = receivedTask?.id ?: message.taskId
                    val eventId = event.task?.id ?: event.statusUpdate?.taskId ?: event.artifactUpdate?.taskId ?: event.message?.taskId
                    if (expectedId != null && eventId != null && eventId != expectedId) {
                        throw A2AProtocolException("Stream changed its task id")
                    }
                    val task = event.task ?: event.statusUpdate?.let {
                        (receivedTask ?: A2ATask(it.taskId, it.status, it.contextId)).copy(status = it.status)
                    } ?: event.artifactUpdate?.let {
                        receivedTask ?: A2ATask(it.taskId, A2ATaskStatus(A2ATaskState.WORKING), it.contextId)
                    }
                    if (task != null) {
                        val firstReceipt = receivedTask == null
                        receivedTask = task
                        val localId = persistTask(agent.id, task, reservedId ?: clientTaskId)
                        if (event.artifactUpdate != null) applyStreamEvent(agent.id, localId, event)
                        if (firstReceipt) onTaskReceived(task)
                    }
                }.first { event ->
                    event.message != null || receivedTask?.status?.state?.let { it.isTerminal || it.isInterrupted } == true
                }
                if (terminal.message != null) A2ASendMessageResponse(message = terminal.message)
                else {
                    requireCurrent(agent)
                    A2ASendMessageResponse(task = client.getTask(agent.endpointUrl,
                        A2AGetTaskRequest(requireNotNull(receivedTask).id, tenant = agent.tenant), token))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val task = receivedTask
                if (task != null) {
                    // A known receipt can be followed safely; a transport failure never resends it.
                    A2ASendMessageResponse(task = task)
                } else {
                    if ((failure as? A2AProtocolException)?.rpcErrorCode != -32601) throw failure
                    requireCurrent(agent)
                    client.sendMessage(agent.endpointUrl, request, token)
                }
            }
        } else client.sendMessage(agent.endpointUrl, request, token)
        response.task?.let { task -> persistTask(agent.id, task, reservedId ?: clientTaskId) }
        response.message?.let { remoteMessage ->
            val now = clock()
            val localId = reservedId ?: clientTaskId ?: stableId("direct", "${agent.id}:${message.messageId}")
            val existing = dao.task(localId)
            existing?.requireReceiptOwner(agent.id, remoteMessage.taskId)
            val task = A2ATaskEntity(
                localId = localId,
                agentId = agent.id,
                remoteTaskId = existing?.remoteTaskId,
                remoteContextId = remoteMessage.contextId ?: existing?.remoteContextId,
                state = A2ATaskState.COMPLETED.name,
                cancelRequestedAt = existing?.cancelRequestedAt,
                cancelUnconfirmed = false,
                lastEventKey = existing?.lastEventKey,
                errorCode = null,
                errorMessage = null,
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            )
            dao.upsertTask(task)
            recordEvent(
                localTaskId = localId,
                kind = "message",
                eventKey = "message:${remoteMessage.messageId}",
                payload = A2AStreamResponse(message = remoteMessage),
            )
        }
        return response
    }

    suspend fun getTask(agentId: String, localTaskId: String): A2ATask {
        val agent = enabledAgent(agentId)
        val local = dao.task(localTaskId) ?: throw A2AProtocolException("Unknown local A2A task")
        require(local.agentId == agentId) { "A2A task belongs to a different peer" }
        val remoteId = local.remoteTaskId ?: throw A2AProtocolException("Task is not backed by a remote task")
        if (boundPeer != null) requireCurrent(agent)
        val task = client.getTask(
            endpointUrl = agent.endpointUrl,
            request = A2AGetTaskRequest(id = remoteId, tenant = agent.tenant),
            bearerToken = credential(agent),
        )
        persistTask(agent.id, task, localTaskId)
        return task
    }

    suspend fun cancelTask(agentId: String, localTaskId: String): A2ATask {
        val agent = enabledAgent(agentId)
        val local = dao.task(localTaskId) ?: throw A2AProtocolException("Unknown local A2A task")
        require(local.agentId == agentId) { "A2A task belongs to a different peer" }
        val remoteId = local.remoteTaskId ?: throw A2AProtocolException("Task is not backed by a remote task")
        val token = credential(agent)
        if (boundPeer != null) requireCurrent(agent)
        dao.markCancelRequested(localTaskId, clock())
        return try {
            val task = client.cancelTask(
                endpointUrl = agent.endpointUrl,
                request = A2ACancelTaskRequest(id = remoteId),
                bearerToken = token,
            )
            persistTask(agent.id, task, localTaskId)
            task
        } catch (error: Exception) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { dao.markCancelUnconfirmed(
                localId = localTaskId,
                errorCode = "CANCEL_UNCONFIRMED",
                message = error.message ?: error.javaClass.simpleName,
                updatedAt = clock(),
            ) }
            throw error
        }
    }

    suspend fun applyStreamEvent(agentId: String, localTaskId: String, event: A2AStreamResponse) {
        val agent = enabledAgent(agentId)
        val local = dao.task(localTaskId) ?: throw A2AProtocolException("Unknown local A2A task")
        val eventId = event.task?.id ?: event.statusUpdate?.taskId ?: event.artifactUpdate?.taskId ?: event.message?.taskId
        local.requireReceiptOwner(agent.id, eventId)
        val task = event.task
        val message = event.message
        val statusUpdate = event.statusUpdate
        val artifactUpdate = event.artifactUpdate
        when {
            task != null -> persistTask(agent.id, task, localTaskId)
            message != null -> recordEvent(
                localTaskId,
                kind = "message",
                eventKey = "message:${message.messageId}",
                payload = event,
            )
            statusUpdate != null -> {
                val update = statusUpdate
                val key = "status:${update.taskId}:${stableId("status", event.toString())}"
                dao.updateTaskState(
                    localId = localTaskId,
                    state = update.status.state.name,
                    eventKey = key,
                    errorCode = if (update.status.state == A2ATaskState.FAILED) "REMOTE_FAILED" else null,
                    errorMessage = update.status.message?.parts?.joinToString("\n") { part -> part.text.orEmpty() }
                        ?.takeIf(String::isNotBlank),
                    updatedAt = clock(),
                )
                recordEvent(localTaskId, "status", key, event)
            }
            artifactUpdate != null -> {
                val update = artifactUpdate
                val key = "artifact:${update.taskId}:${update.artifact.artifactId}:${stableId("chunk", event.toString())}"
                recordEvent(localTaskId, "artifact", key, event)
                persistArtifact(localTaskId, update.artifact)
            }
        }
    }

    suspend fun setArtifactQuarantineState(
        localTaskId: String,
        artifactId: String,
        state: A2AArtifactQuarantineState,
    ) = dao.setArtifactQuarantineState(localTaskId, artifactId, state.name)

    private suspend fun persistTask(agentId: String, task: A2ATask, clientTaskId: String?): String {
        val existing = clientTaskId?.let { dao.task(it) }
            ?: dao.taskByRemoteId(agentId, task.id)
        existing?.requireReceiptOwner(agentId, task.id)
        val now = clock()
        val localId = existing?.localId ?: clientTaskId ?: idFactory()
        val eventKey = "task:${task.id}:${stableId("task", A2A_JSON.encodeToString(task))}"
        dao.upsertTask(
            A2ATaskEntity(
                localId = localId,
                agentId = agentId,
                remoteTaskId = task.id,
                remoteContextId = task.contextId,
                state = task.status.state.name,
                cancelRequestedAt = existing?.cancelRequestedAt,
                cancelUnconfirmed = if (task.status.state == A2ATaskState.CANCELED) false else existing?.cancelUnconfirmed ?: false,
                lastEventKey = eventKey,
                errorCode = if (task.status.state == A2ATaskState.FAILED) "REMOTE_FAILED" else null,
                errorMessage = task.status.message?.parts?.joinToString("\n") { it.text.orEmpty() }
                    ?.takeIf(String::isNotBlank),
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            ),
        )
        recordEvent(localId, "task", eventKey, A2AStreamResponse(task = task))
        task.artifacts.forEach { artifact -> persistArtifact(localId, artifact) }
        return localId
    }

    private suspend fun persistArtifact(localTaskId: String, artifact: A2AArtifact) {
        val raw = A2A_JSON.encodeToString(artifact)
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_ARTIFACT_BYTES) {
            recordEvent(
                localTaskId = localTaskId,
                kind = "artifact_rejected",
                eventKey = "artifact-rejected:${artifact.artifactId}:${stableId("artifact", raw)}",
                payload = A2AStreamResponse(
                    statusUpdate = A2ATaskStatusUpdateEvent(
                        taskId = "unknown",
                        contextId = "unknown",
                        status = A2ATaskStatus(A2ATaskState.FAILED),
                    ),
                ),
            )
            return
        }
        dao.upsertArtifact(
            A2AArtifactEntity(
                localTaskId = localTaskId,
                artifactId = artifact.artifactId,
                name = artifact.name,
                mediaTypeSummary = artifact.parts.mapNotNull(A2APart::mediaType).distinct().joinToString(",")
                    .ifBlank { null },
                rawJson = raw,
                quarantineState = A2AArtifactQuarantineState.PENDING.name,
                receivedAt = clock(),
            ),
        )
    }

    private suspend fun recordEvent(
        localTaskId: String,
        kind: String,
        eventKey: String,
        payload: A2AStreamResponse,
    ) {
        val raw = A2A_JSON.encodeToString(payload)
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_EVENT_BYTES) return
        dao.insertEvent(
            A2AEventEntity(
                localTaskId = localTaskId,
                eventKey = eventKey,
                kind = kind,
                payloadJson = raw,
                receivedAt = clock(),
            ),
        )
    }

    private suspend fun enabledAgent(agentId: String): A2AAgentEntity {
        val agent = dao.agent(agentId) ?: throw A2AProtocolException("Unknown A2A agent")
        if (!agent.enabled) throw A2AProtocolException("A2A agent is disabled")
        if (boundPeer != null && !agent.acceptsBinding(boundPeer)) throw A2AProtocolException("A2A connection changed")
        val localCard = runCatching { A2A_JSON.parseToJsonElement(agent.cardJson).jsonObject }.getOrNull()
        resolveAgentEndpoint(agent.cardUrl, agent.endpointUrl, agent.approvedEndpointOverride(localCard))
        return agent
    }

    private suspend fun requireCurrent(agent: A2AAgentEntity) {
        if (!enabledAgent(agent.id).acceptsBinding(agent) ||
            (boundPeer != null && !recipientCurrent())) {
            throw A2AProtocolException("A2A connection changed")
        }
    }

    private fun credential(agent: A2AAgentEntity): String? = agent.authSecretAlias?.let { alias ->
        secretStore.load(alias) ?: throw A2AProtocolException("A2A credential unavailable")
    }

    private fun stableId(namespace: String, value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$namespace\u0000$value".toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val MAX_EVENT_BYTES = 2 * 1024 * 1024
        private const val MAX_ARTIFACT_BYTES = 8 * 1024 * 1024
    }
}

/** A card cannot change the confirmed scheme, host or port on its own. */
fun resolveAgentEndpoint(cardUrl: String, declaredEndpoint: String, endpointOverride: String?): String {
    val cardPolicy = a2aPeerPolicyForManualEndpoint(cardUrl)
    val card = cardPolicy.validateA2AUrl(cardUrl)
    val explicitEndpoint = endpointOverride?.trim()?.takeIf(String::isNotBlank)
    if (explicitEndpoint != null) {
        val endpoint = a2aPeerPolicyForManualEndpoint(explicitEndpoint).validateA2AUrl(explicitEndpoint)
        if (endpoint.scheme != card.scheme || endpoint.host != card.host) {
            throw A2AProtocolException("A2A task endpoint must use the paired scheme and host")
        }
        return endpoint.toString()
    }
    return try {
        cardPolicy.validateA2AUrl(declaredEndpoint).toString()
    } catch (failure: A2AProtocolException) {
        throw A2AProtocolException("Agent Card 公布的任务地址与配对主机不一致或不可用；请填写已确认的任务地址（例如与卡片相同的局域网主机及端口）", failure)
    }
}

// Local-only metadata keeps an explicitly chosen endpoint stable even when it initially matches
// the card. It is never sent on the wire and needs no database migration.
private const val LOCAL_ENDPOINT_OVERRIDE = "_nexoEndpointOverride"
private const val LOCAL_DISPLAY_NAME = "_nexoLocalDisplayName"
private fun A2AAgentEntity.approvedEndpointOverride(card: JsonObject?): String? =
    card?.get(LOCAL_ENDPOINT_OVERRIDE)?.jsonPrimitive?.contentOrNull?.takeIf {
        it.toHttpUrlOrNull() == endpointUrl.toHttpUrlOrNull()
    }
private fun A2AAgentEntity.hasLocalName(card: JsonObject?): Boolean =
    card?.get(LOCAL_DISPLAY_NAME)?.jsonPrimitive?.booleanOrNull ?: (displayName.isNotBlank() && displayName != card?.get("name")?.jsonPrimitive?.contentOrNull)

private fun storedAgentCard(card: A2AAgentCard, endpointOverride: String?, namedByUser: Boolean): String {
    val values = A2A_JSON.encodeToJsonElement(card).jsonObject.toMutableMap()
    if (endpointOverride != null) values[LOCAL_ENDPOINT_OVERRIDE] = JsonPrimitive(endpointOverride)
    values[LOCAL_DISPLAY_NAME] = JsonPrimitive(namedByUser)
    return A2A_JSON.encodeToString(JsonObject(values))
}

enum class A2AArtifactQuarantineState {
    PENDING,
    APPROVED,
    REJECTED,
}


internal fun A2ATaskEntity.requireReceiptOwner(agent: String, remote: String?) {
    if (agentId != agent || (remote != null && remoteTaskId != null && remoteTaskId != remote)) {
        throw A2AProtocolException("A2A receipt belongs to a different peer or task")
    }
}
