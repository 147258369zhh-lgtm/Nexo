package io.github.mangi.nexo.agent.plugin2

/** Short-lived page grants belong to one running installation. No callback or I/O runs under the lock. */
class Plugin2InvocationSessions(private val taint: MiniAppLocationTaintTracker) {
    class Session internal constructor(internal val installDir: String, internal val updatedAt: Long) {
        internal val approved = mutableMapOf<String, Long>()
    }

    private val active = mutableMapOf<String, Session>()

    @Synchronized
    fun open(record: Plugin2Record): Session {
        val current = active[record.id]
        if (current != null && current.installDir == record.installDir && current.updatedAt == record.updatedAt) return current
        return Session(record.installDir, record.updatedAt).also { active[record.id] = it }
    }

    @Synchronized
    fun clear(pluginId: String) {
        active.remove(pluginId)
        taint.clear(pluginId)
    }

    @Synchronized
    fun invalidateAll() {
        // Safe mode invalidates grants, but surviving pages can still hold sensitive data.
        active.clear()
    }

    @Synchronized
    fun requireActive(pluginId: String, session: Session) {
        if (active[pluginId] !== session) {
            throw Plugin2InvocationDenied("应用会话已结束", "PLUGIN2_SESSION_CHANGED")
        }
    }

    @Synchronized
    fun isApproved(pluginId: String, session: Session, key: String, version: Long): Boolean {
        requireActive(pluginId, session)
        return session.approved[key] == version
    }

    @Synchronized
    fun approve(pluginId: String, session: Session, key: String, version: Long) {
        requireActive(pluginId, session)
        session.approved[key] = version
    }

    @Synchronized
    fun markLocation(pluginId: String, session: Session, snapshot: MiniAppLocationSnapshot) {
        requireActive(pluginId, session)
        taint.markLocationRead(pluginId, snapshot = snapshot)
    }

    @Synchronized
    fun markClipboard(pluginId: String, session: Session) {
        requireActive(pluginId, session)
        taint.markSensitiveRead(pluginId, "clipboard")
    }
}
