package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLaunchRequestContractTest {
    @Test
    fun packageNameCanLaunchWithoutInstalledAppNameHint() {
        val result = AgentLaunchRequestContract.parseLaunchApp(JSONObject("""{"package_name":" app.target "}"""))
        assertTrue(result is AgentLaunchRequestContract.Result.Valid)
        val request = (result as AgentLaunchRequestContract.Result.Valid).request
        assertEquals("app.target", request.packageName)
        assertEquals(null, request.appName)
        assertEquals(CanvasRoutingPolicy.RequestedDisplay.AUTO, request.display)
        assertFalse(request.virtualSessionRequested)
    }

    @Test
    fun appNameCanLaunchWithoutPackageHintAndVirtualAliasesRemainAccepted() {
        val result = AgentLaunchRequestContract.parseLaunchApp(JSONObject("""{"app_name":"  Demo  ","display":"background","session_id":"s1"}"""))
        assertTrue(result is AgentLaunchRequestContract.Result.Valid)
        val request = (result as AgentLaunchRequestContract.Result.Valid).request
        assertEquals("Demo", request.appName)
        assertEquals(CanvasRoutingPolicy.RequestedDisplay.VIRTUAL, request.display)
        assertTrue(request.virtualSessionRequested)
    }

    @Test
    fun missingIdentityAndUnsupportedDisplayKeepExistingDiagnostics() {
        assertEquals(
            AgentLaunchRequestContract.Result.Invalid("INVALID_ARGUMENT", "package_name 和 app_name 至少提供一个"),
            AgentLaunchRequestContract.parseLaunchApp(JSONObject()),
        )
        assertEquals(
            AgentLaunchRequestContract.Result.Invalid("INVALID_ARGUMENT", "display 仅支持 auto、virtual 或 main"),
            AgentLaunchRequestContract.parseLaunchApp(JSONObject("""{"package_name":"app.target","display":"side"}""")),
        )
    }

    @Test
    fun sessionAndMainDisplayConflictsKeepExistingDiagnostics() {
        assertEquals(
            AgentLaunchRequestContract.Result.Invalid("INVALID_ARGUMENT", "new_session 与 session_id 不能同时使用"),
            AgentLaunchRequestContract.parseLaunchApp(JSONObject("""{"package_name":"app.target","new_session":true,"session_id":"s1"}""")),
        )
        assertEquals(
            AgentLaunchRequestContract.Result.Invalid("INVALID_ARGUMENT", "虚拟屏会话参数不能与 display=main 同时使用"),
            AgentLaunchRequestContract.parseLaunchApp(JSONObject("""{"app_name":"Demo","display":"physical","new_session":true}""")),
        )
        assertTrue(AgentLaunchRequestContract.sessionConflict(JSONObject("""{"new_session":true,"session_id":"s1"}""")))
        assertTrue(AgentLaunchRequestContract.hasVirtualSessionRequest(JSONObject("""{"session_id":"s1"}""")))
    }
}
