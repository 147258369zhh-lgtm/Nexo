package io.github.mangi.nexo.fork.a2a

import android.content.Context
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import java.util.UUID

internal fun A2AAgentRepository(
    context: Context,
    client: A2AHttpClient,
    dao: A2ADao = A2ADatabase.get(context).dao(),
    secretStore: A2ASecretStore = A2ASecretStore(context),
    clock: () -> Long = System::currentTimeMillis,
    idFactory: () -> String = { UUID.randomUUID().toString() },
    boundPeer: A2AAgentEntity? = null,
): A2AAgentRepository = A2AAgentRepository(
    client, dao, secretStore, clock, idFactory, boundPeer,
    recipientCurrent = RuntimeInvocationScope::isEgressRecipientCurrent,
)

internal fun peerConnections(context: Context) =
    A2APeerConnections { client -> A2AAgentRepository(context, client) }
