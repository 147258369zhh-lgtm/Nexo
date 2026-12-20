package io.github.mangi.nexo.agent.browser

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import java.net.URI

/** Opens an HTTPS authorization request in the user's browser. Callback validation belongs to the flow. */
object AuthorizationBrowser {
    fun open(context: Context, url: String, preferAppLink: Boolean = false) {
        val parsed = URI(url)
        require(parsed.scheme.equals("https", ignoreCase = true) && !parsed.host.isNullOrBlank() &&
            parsed.rawUserInfo == null && parsed.rawFragment == null)
        val uri = Uri.parse(url)
        val view = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        if (generateSequence(context) { (it as? ContextWrapper)?.baseContext }.none { it is Activity }) {
            view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (preferAppLink && tryStart(context, Intent(view).addFlags(
                Intent.FLAG_ACTIVITY_REQUIRE_DEFAULT or Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER))) return

        val browser = try {
            val pm = context.packageManager
            val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/"))
                .addCategory(Intent.CATEGORY_BROWSABLE)
            probe.resolveActivity(pm)?.packageName?.takeIf { packageName ->
                pm.resolveService(
                    Intent("android.support.customtabs.action.CustomTabsService").setPackage(packageName),
                    PackageManager.ResolveInfoFlags.of(0L),
                ) != null
            }
        } catch (_: SecurityException) { null }
        if (browser != null) {
            val tab = CustomTabsIntent.Builder().build().intent
                .setData(uri).setPackage(browser).addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(view.flags)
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
