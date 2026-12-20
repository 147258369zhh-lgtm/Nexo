package io.github.mangi.nexo.agent.tool

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.XmlResourceParser
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser

/** Reads declared VIEW schemes without constructing links or changing intent routing. */
internal class AppDeepLinkDiscovery(private val context: Context) {
    fun discover(packageName: String): JSONObject {
        val manager = context.packageManager
        return try {
            val resources = manager.getResourcesForApplication(packageName)
            val entries = JSONArray()
            resources.assets.openXmlResourceParser("AndroidManifest.xml").use { parser ->
                readManifest(parser) { name, schemes ->
                    val component = ComponentName(packageName, componentName(packageName, name))
                    val info = try {
                        manager.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(0))
                    } catch (_: PackageManager.NameNotFoundException) {
                        null
                    }
                    if (info != null && info.enabled && info.applicationInfo.enabled && info.exported &&
                        (info.permission == null || manager.checkPermission(info.permission, context.packageName) == PackageManager.PERMISSION_GRANTED)
                    ) {
                        entries.put(JSONObject().put("activity", info.name).put("schemes", JSONArray(schemes)))
                    }
                }
            }
            JSONObject().put("available", true).put("entries", entries)
        } catch (_: PackageManager.NameNotFoundException) {
            unavailable("DEEP_LINKS_UNAVAILABLE")
        } catch (_: SecurityException) {
            unavailable("DEEP_LINKS_ACCESS_DENIED")
        } catch (_: java.io.IOException) {
            unavailable("DEEP_LINKS_UNAVAILABLE")
        } catch (_: org.xmlpull.v1.XmlPullParserException) {
            unavailable("DEEP_LINKS_INVALID_MANIFEST")
        }
    }

    private fun unavailable(code: String) = JSONObject().put("available", false).put("code", code)

    internal fun readManifest(parser: XmlPullParser, onFilter: (String, List<String>) -> Unit) {
        var component: String? = null
        var componentDepth = -1
        var filterDepth = -1
        var view = false
        val schemes = linkedSetOf<String>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when {
                    (parser.name == "activity" || parser.name == "activity-alias") && component == null -> {
                        component = parser.getAttributeValue(ANDROID_NAMESPACE, "name")
                        componentDepth = parser.depth
                    }
                    component != null && parser.name == "intent-filter" && parser.depth == componentDepth + 1 -> {
                        filterDepth = parser.depth
                        view = false
                        schemes.clear()
                    }
                    filterDepth >= 0 && parser.depth == filterDepth + 1 && parser.name == "action" -> {
                        if (parser.getAttributeValue(ANDROID_NAMESPACE, "name") == "android.intent.action.VIEW") view = true
                    }
                    filterDepth >= 0 && parser.depth == filterDepth + 1 && parser.name == "data" -> {
                        parser.getAttributeValue(ANDROID_NAMESPACE, "scheme")?.takeIf { it.isNotBlank() }?.let(schemes::add)
                    }
                }
            } else if (event == XmlPullParser.END_TAG) {
                if (filterDepth == parser.depth && parser.name == "intent-filter") {
                    if (view && schemes.isNotEmpty()) onFilter(component!!, schemes.toList())
                    filterDepth = -1
                }
                if (componentDepth == parser.depth && (parser.name == "activity" || parser.name == "activity-alias")) {
                    component = null
                    componentDepth = -1
                }
            }
            event = parser.next()
        }
    }

    private fun componentName(packageName: String, name: String): String = when {
        name.startsWith(".") -> packageName + name
        '.' !in name -> "$packageName.$name"
        else -> name
    }

    private companion object {
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
    }
}
