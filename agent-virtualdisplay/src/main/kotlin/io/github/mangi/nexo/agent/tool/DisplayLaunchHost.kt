package io.github.mangi.nexo.agent.tool

import android.content.Context
import android.content.Intent
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLaunchResult
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import org.json.JSONObject

interface DisplayLaunchHost {
    fun requireLaunchContext(): Context
    fun selectRequestedSessionError(args: JSONObject): String?
    fun additionalSessionAvailable(): Boolean
    fun planDisplayLaunch(
        requested: CanvasRoutingPolicy.RequestedDisplay,
        targetPackage: String?,
        virtualSessionRequested: Boolean,
    ): CanvasRoutingPolicy.LaunchPlan
    fun hasActiveVirtualDisplay(): Boolean
    fun reacquireActiveDisplayLease(): VirtualDisplayLease?
    fun finishVirtualLaunch(result: VirtualDisplayLaunchResult, previous: VirtualDisplayLease?): VirtualDisplaySnapshot?
    fun virtualLaunchError(code: String, snapshot: VirtualDisplaySnapshot? = null): String
    fun startOnMainDisplay(context: Context, intent: Intent): Int
    fun addDisplaySessions(result: JSONObject): JSONObject
}
