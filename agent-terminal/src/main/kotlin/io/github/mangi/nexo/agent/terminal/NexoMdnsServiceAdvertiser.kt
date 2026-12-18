package io.github.mangi.nexo.agent.terminal

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class MdnsAdvertiserState {
    STOPPED,
    REGISTERING,
    ACTIVE,
    UNAVAILABLE,
    ERROR,
}

data class MdnsAdvertisedRecord(
    val key: String,
    val serviceName: String,
    val serviceType: String,
    val port: Int,
)

data class MdnsRegistrationSnapshot(
    val state: MdnsAdvertiserState = MdnsAdvertiserState.STOPPED,
    val services: List<MdnsAdvertisedRecord> = emptyList(),
    val errorMessage: String? = null,
)

/** Injectable NSD backend seam for Android [NsdManager] and deterministic unit tests. */
interface NexoMdnsBackend {
    fun register(
        serviceName: String,
        serviceType: String,
        port: Int,
        attributes: Map<String, String>,
        onRegistered: (resolvedName: String) -> Unit,
        onFailed: (reason: String) -> Unit,
    ): Any?

    fun unregister(handle: Any)
}

class AndroidNsdMdnsBackend(
    context: Context,
) : NexoMdnsBackend {
    private val appContext = context.applicationContext

    override fun register(
        serviceName: String,
        serviceType: String,
        port: Int,
        attributes: Map<String, String>,
        onRegistered: (resolvedName: String) -> Unit,
        onFailed: (reason: String) -> Unit,
    ): Any? {
        val nsd = runCatching { appContext.getSystemService(NsdManager::class.java) }.getOrNull()
        if (nsd == null) {
            onFailed("NSD_UNAVAILABLE")
            return null
        }
        val info = NsdServiceInfo().apply {
            this.serviceName = serviceName
            this.serviceType = serviceType
            setPort(port)
            attributes.forEach { (k, v) ->
                runCatching { setAttribute(k, v) }
            }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                onRegistered(serviceInfo.serviceName ?: serviceName)
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                onFailed("NSD_REGISTER_FAILED_$errorCode")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        return runCatching {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            listener
        }.getOrElse { error ->
            onFailed(error.javaClass.simpleName)
            null
        }
    }

    override fun unregister(handle: Any) {
        val listener = handle as? NsdManager.RegistrationListener ?: return
        runCatching {
            appContext.getSystemService(NsdManager::class.java)?.unregisterService(listener)
        }
    }
}

/**
 * Registers `_ssh._tcp.` (`nexo-ssh`) and `_nexo._tcp.` (`nexo-workspace`) mDNS services
 * when Turnkey Remote Dev starts, and unregisters them cleanly when stopped.
 */
class NexoMdnsServiceAdvertiser(
    private val backend: NexoMdnsBackend,
) {
    constructor(context: Context) : this(AndroidNsdMdnsBackend(context))

    private data class ActiveHandle(
        val record: MdnsAdvertisedRecord,
        val handle: Any,
        @Volatile var confirmed: Boolean = false,
    )

    private val lock = Any()
    private val active = ConcurrentHashMap<String, ActiveHandle>()
    private val mutableState = MutableStateFlow(MdnsRegistrationSnapshot())
    val state: StateFlow<MdnsRegistrationSnapshot> = mutableState.asStateFlow()

    fun advertiseSsh(port: Int, hostName: String = SSH_SERVICE_NAME): MdnsRegistrationSnapshot =
        registerInternal(
            key = KEY_SSH,
            serviceName = hostName.trim().ifEmpty { SSH_SERVICE_NAME },
            serviceType = SSH_SERVICE_TYPE,
            port = port,
            attributes = mapOf("role" to "ssh", "app" to "nexo", "port" to port.toString()),
        )

    fun advertiseWorkspace(
        port: Int,
        webDavActive: Boolean,
        sshPort: Int? = null,
    ): MdnsRegistrationSnapshot {
        val attrs = buildMap {
            put("app", "nexo")
            put("workspace", "/workspace")
            put("webdav", if (webDavActive) "1" else "0")
            sshPort?.let { put("ssh_port", it.toString()) }
        }
        return registerInternal(
            key = KEY_WORKSPACE,
            serviceName = WORKSPACE_SERVICE_NAME,
            serviceType = WORKSPACE_SERVICE_TYPE,
            port = port,
            attributes = attrs,
        )
    }

    fun stopService(key: String): MdnsRegistrationSnapshot = synchronized(lock) {
        active.remove(key)?.let { entry ->
            runCatching { backend.unregister(entry.handle) }
        }
        publishLocked(errorMessage = null)
    }

    fun stopAll(): MdnsRegistrationSnapshot = synchronized(lock) {
        val entries = active.values.toList()
        active.clear()
        entries.forEach { entry ->
            runCatching { backend.unregister(entry.handle) }
        }
        val stopped = MdnsRegistrationSnapshot(state = MdnsAdvertiserState.STOPPED)
        mutableState.value = stopped
        stopped
    }

    private fun registerInternal(
        key: String,
        serviceName: String,
        serviceType: String,
        port: Int,
        attributes: Map<String, String>,
    ): MdnsRegistrationSnapshot = synchronized(lock) {
        if (port !in 1..65535) {
            return@synchronized publishLocked("INVALID_PORT")
        }
        active.remove(key)?.let { prev ->
            runCatching { backend.unregister(prev.handle) }
        }
        var immediateError: String? = null
        var immediateResolved: String? = null
        val handle = backend.register(
            serviceName = serviceName,
            serviceType = serviceType,
            port = port,
            attributes = attributes,
            onRegistered = { resolved ->
                synchronized(lock) {
                    val cur = active[key]
                    if (cur != null) {
                        active[key] = cur.copy(
                            record = cur.record.copy(serviceName = resolved),
                            confirmed = true,
                        )
                        publishLocked(errorMessage = null)
                    } else {
                        immediateResolved = resolved
                    }
                }
            },
            onFailed = { reason ->
                synchronized(lock) {
                    active.remove(key)
                    immediateError = reason
                    val nextState = if (reason == "NSD_UNAVAILABLE") {
                        MdnsAdvertiserState.UNAVAILABLE
                    } else {
                        MdnsAdvertiserState.ERROR
                    }
                    publishLocked(errorMessage = reason, fallbackEmptyState = nextState)
                }
            },
        )
        if (handle == null) {
            val reason = immediateError ?: "NSD_UNAVAILABLE"
            val nextState = if (reason == "NSD_UNAVAILABLE") MdnsAdvertiserState.UNAVAILABLE else MdnsAdvertiserState.ERROR
            return@synchronized publishLocked(errorMessage = reason, fallbackEmptyState = nextState)
        }
        val resolvedName = immediateResolved ?: serviceName
        val record = MdnsAdvertisedRecord(
            key = key,
            serviceName = resolvedName,
            serviceType = serviceType,
            port = port,
        )
        active[key] = ActiveHandle(record = record, handle = handle, confirmed = immediateResolved != null)
        publishLocked(errorMessage = null)
    }

    private fun publishLocked(
        errorMessage: String?,
        fallbackEmptyState: MdnsAdvertiserState = MdnsAdvertiserState.STOPPED,
    ): MdnsRegistrationSnapshot {
        val entries = active.values.toList()
        val nextState = when {
            entries.isEmpty() -> fallbackEmptyState
            entries.any { it.confirmed } -> MdnsAdvertiserState.ACTIVE
            else -> MdnsAdvertiserState.REGISTERING
        }
        val snapshot = MdnsRegistrationSnapshot(
            state = nextState,
            services = entries.map { it.record }.sortedBy { it.key },
            errorMessage = errorMessage,
        )
        mutableState.value = snapshot
        return snapshot
    }

    companion object {
        const val KEY_SSH = "ssh"
        const val KEY_WORKSPACE = "workspace"
        const val SSH_SERVICE_TYPE = "_ssh._tcp."
        const val SSH_SERVICE_NAME = "nexo-ssh"
        const val WORKSPACE_SERVICE_TYPE = "_nexo._tcp."
        const val WORKSPACE_SERVICE_NAME = "nexo-workspace"
    }
}
