package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniAppMethodPolicyTest {
    @Test fun privateHostFilesRetainSeparateAuthorizationRoute() {
        for (method in listOf("fs.read", "fs.write", "fs.exists", "fs.list", "fs.delete")) {
            assertTrue(MiniAppMethodPolicy.isPrivateFileMethod(method))
            assertFalse(MiniAppMethodPolicy.isBrokerMethod(method))
            assertEquals(MiniAppPermissions.FILES_PRIVATE, MiniAppMethodPolicy.requiredCapabilityFor(method))
        }
        for (method in listOf("files.readBase64", "files.writeBase64")) {
            assertTrue(MiniAppMethodPolicy.isBrokerMethod(method))
            assertFalse(MiniAppMethodPolicy.isPrivateFileMethod(method))
            assertEquals(MiniAppPermissions.FILES_PRIVATE, MiniAppMethodPolicy.requiredCapabilityFor(method))
        }
    }

    @Test fun sensitiveOutboundAndForbiddenCallsGoThroughTheBroker() {
        for (method in listOf("network.fetch", "network.getResource", "bus.call", "tools.invoke", "share.send")) {
            assertTrue(MiniAppMethodPolicy.isBrokerMethod(method))
            assertTrue(MiniAppMethodPolicy.isExternalEgress(method))
            assertEquals(PolicyRisk.EXTERNAL_EGRESS, MiniAppMethodPolicy.classifyRisk(method))
            assertFalse(MiniAppMethodPolicy.isLocalWrite(method))
        }
        for (method in listOf("ROOT.exec", " AdB .run", "accessibility", "system.settings")) {
            assertTrue(MiniAppMethodPolicy.isForbiddenHostMethod(method))
            assertTrue(MiniAppMethodPolicy.isBrokerMethod(method))
        }
    }
}
