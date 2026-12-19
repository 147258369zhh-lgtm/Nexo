package io.github.mangi.nexo.agent.capability

import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.ReplayPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class NexoToolEffectClassifierTest {
    @Test
    fun unknownToolsFailClosed() {
        assertEquals(EffectClass.HIGH_RISK, NexoToolEffectClassifier.classify("new_unclassified_tool"))
        assertEquals(EffectClass.HIGH_RISK, NexoToolEffectClassifier.classify("search_and_delete_private_files"))
        assertEquals(EffectClass.HIGH_RISK, NexoToolEffectClassifier.classify("list_and_send_credentials"))
        assertEquals(ReplayPolicy.REQUIRE_USER, NexoToolEffectClassifier.replayPolicy(EffectClass.HIGH_RISK))
    }

    @Test
    fun terminalAndReadToolsHaveDistinctRecoveryPolicies() {
        assertEquals(EffectClass.HIGH_RISK, NexoToolEffectClassifier.classify("terminal"))
        assertEquals(EffectClass.READ, NexoToolEffectClassifier.classify("read_file"))
        assertEquals(ReplayPolicy.AUTOMATIC, NexoToolEffectClassifier.replayPolicy(EffectClass.READ))
    }
}
