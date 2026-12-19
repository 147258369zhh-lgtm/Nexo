package io.github.mangi.nexo.agent.mcp

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import java.net.URI

object McpAuthorizationBrowser {
    private const val CUSTOM_TABS_SERVICE = "android.support.customtabs.action.CustomTabsService"
    private const val CUSTOM_TABS_SESSION = "android.support.customtabs.extra.SESSION"

    fun open(context: Context, url: String, preferAppLink: Boolean = false) {
        val parsed = URI(url)
        require(parsed.scheme.equals("https", ignoreCase = true) && !parsed.host.isNullOrBlank() &&
            parsed.rawUserInfo == null && parsed.rawFragment == null)
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
        if (generateSequence(context) { (it as? ContextWrapper)?.baseContext }.none { it is Activity }) {
            view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (preferAppLink && tryStart(context, Intent(view).addFlags(
                Intent.FLAG_ACTIVITY_REQUIRE_DEFAULT or Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER))) return

        // Resolve the user's web browser without giving package discovery the authorization URI.
        val browser = try {
            val pm = context.packageManager
            val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/")).addCategory(Intent.CATEGORY_BROWSABLE)
            web.resolveActivity(pm)?.packageName?.takeIf { pkg ->
                pm.resolveService(Intent(CUSTOM_TABS_SERVICE).setPackage(pkg), PackageManager.ResolveInfoFlags.of(0L)) != null
            }
        } catch (_: SecurityException) { null }
        if (browser != null) {
            val tab = Intent(view).setPackage(browser).putExtras(Bundle().apply { putBinder(CUSTOM_TABS_SESSION, null) })
            if (tryStart(context, tab)) return
        }
        context.startActivity(view)
    }

    private fun tryStart(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
