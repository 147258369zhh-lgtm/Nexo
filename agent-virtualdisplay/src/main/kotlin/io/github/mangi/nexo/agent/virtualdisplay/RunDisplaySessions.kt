package io.github.mangi.nexo.agent.virtualdisplay

interface RunDisplaySessions {
    fun snapshotFor(lease: VirtualDisplayLease?): VirtualDisplaySnapshot?
    fun refreshLaunchObservation(lease: VirtualDisplayLease?): VirtualDisplaySnapshot?
    fun snapshotForRun(runId: String): VirtualDisplaySnapshot?
    fun snapshotsForRun(ownerRunId: String): List<VirtualDisplaySnapshot>
    fun chooseSession(ownerRunId: String, sessionId: String): VirtualDisplayLease?
    fun currentLease(ownerRunId: String): VirtualDisplayLease?
    fun validate(lease: VirtualDisplayLease?): Boolean
    fun releaseLease(lease: VirtualDisplayLease?): Boolean
}
