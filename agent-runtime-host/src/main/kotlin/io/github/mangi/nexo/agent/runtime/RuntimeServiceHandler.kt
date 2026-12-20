package io.github.mangi.nexo.agent.runtime

import android.os.Handler
import android.os.Looper
import android.os.Message
import java.lang.ref.WeakReference

/** Owns Binder ingress cleanup while the Android Service remains the lifecycle owner. */
class RuntimeServiceHandler<T : Any>(
    owner: T,
    private val dispatch: (T, Message) -> Boolean,
    private val isStopped: (T) -> Boolean,
    private val onInvalid: (Exception) -> Unit,
) : Handler(Looper.getMainLooper()) {
    private val ownerRef = WeakReference(owner)
    override fun handleMessage(msg: Message) {
        var transferred = false
        try {
            val owner = ownerRef.get() ?: return
            if (!isStopped(owner)) transferred = dispatch(owner, msg)
        } catch (failure: Exception) {
            onInvalid(failure)
        } finally {
            if (!transferred) AgentRuntimeWire.closeImageDescriptors(msg.data)
        }
    }
}
