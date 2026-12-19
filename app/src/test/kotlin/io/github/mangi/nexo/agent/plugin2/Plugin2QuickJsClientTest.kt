package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import java.util.concurrent.Executor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2QuickJsClientTest {
    private val context = BindingContext()
    private val client = Plugin2QuickJsClient(context)
    private val component = ComponentName(context, Plugin2SandboxService::class.java)

    @Test fun tighteningParentCancelsOnlyTheActiveQuickJsCall() {
        val parent = AgentRunController()
        var active: IBinder? = null
        var cancelled: IBinder? = null
        var invocations = 0
        connectWith(object : IBinder by Binder() {
            override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.setDataPosition(0)
                data.enforceInterface(Plugin2SandboxService.DESCRIPTOR)
                when (code) {
                    Plugin2SandboxService.HELLO -> {
                        requireNotNull(reply).writeNoException()
                        reply.writeInt(android.os.Process.myUid() + 1)
                    }
                    Plugin2SandboxService.INVOKE -> {
                        data.readTypedObject(ParcelFileDescriptor.CREATOR)?.close()
                        active = requireNotNull(data.readStrongBinder())
                        if (++invocations == 1) parent.requireOnDeviceProcessing()
                        requireNotNull(reply).writeNoException()
                        reply.writeString("""{"ok":true}""")
                    }
                    Plugin2SandboxService.CANCEL -> cancelled = data.readStrongBinder()
                    else -> error("Unexpected sandbox operation")
                }
                reply?.setDataPosition(0)
                return true
            }
        })
        fun invoke(owner: AgentRunController) = RuntimeInvocationScope.withController(owner) {
            client.invoke("", "handler", JSONObject(), JSONObject()) { _, _ -> error("Unexpected host call") }
        }
        assertEquals("PLUGIN2_ON_DEVICE_ONLY", assertThrows(IllegalStateException::class.java) {
            invoke(AgentRunController(parent))
        }.message)
        assertSame(active, cancelled)
        assertEquals(true, invoke(AgentRunController()).getBoolean("ok"))
        org.junit.Assert.assertNotSame(active, cancelled)
        assertEquals(2, invocations)
        assertEquals(1, context.connections.size)
        assertEquals(emptyList<ServiceConnection>(), context.unbound)
    }

    private fun connectWith(service: IBinder) {
        context.bind = { it.onServiceConnected(component, service); true }
    }

    private class BindingContext : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val connections = mutableListOf<ServiceConnection>()
        val unbound = mutableListOf<ServiceConnection>()
        lateinit var bind: (ServiceConnection) -> Boolean

        override fun getApplicationContext(): Context = this
        override fun bindIsolatedService(service: Intent, flags: Int, instanceName: String,
            executor: Executor, conn: ServiceConnection): Boolean {
            connections.add(conn)
            return bind(conn)
        }
        override fun unbindService(conn: ServiceConnection) {
            unbound.add(conn)
        }
    }
}
