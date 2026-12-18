package io.github.mangi.nexo.agent.plugin2

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.webkit.PermissionRequest
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest

const val PLUGIN2_PAGE_ORIGIN = "https://appassets.androidplatform.net"

enum class Plugin2PageMediaCapability(
    val resource: String,
    val action: String,
    val capability: String,
    val androidPermission: String,
) {
    MICROPHONE(PermissionRequest.RESOURCE_AUDIO_CAPTURE, "media.microphone", MiniAppPermissions.MICROPHONE,
        Manifest.permission.RECORD_AUDIO),
    CAMERA(PermissionRequest.RESOURCE_VIDEO_CAPTURE, "media.camera", MiniAppPermissions.CAMERA,
        Manifest.permission.CAMERA),
    LOCATION("android.webkit.resource.GEOLOCATION", "location.get", MiniAppPermissions.LOCATION,
        Manifest.permission.ACCESS_FINE_LOCATION),
    ;

    fun isAndroidPermissionGranted(context: Context): Boolean = when (this) {
        LOCATION -> MiniAppLocationProvider.hasForegroundLocationPermission(context)
        else -> ContextCompat.checkSelfPermission(context, androidPermission) == PackageManager.PERMISSION_GRANTED
    }

    fun requestableAndroidPermissions(): List<String> = when (this) {
        LOCATION -> listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        else -> listOf(androidPermission)
    }
}

class Plugin2PageBridgePolicy(
    private val folder: String,
    isolatedOrigin: String? = null,
) {
    val origin: String = isolatedOrigin ?: PLUGIN2_PAGE_ORIGIN
    private val expectedAuthority: String = runCatching { URI(origin).rawAuthority }.getOrNull()
        ?: "appassets.androidplatform.net"
    private val prefix = "/plugin/$folder/"

    fun pageUrl(pagePath: String): String = "$origin/plugin/$folder/${pagePath.trimStart('/')}"

    fun pluginFile(url: String): String? = localPath(url)?.takeIf { it.startsWith(prefix) }
        ?.removePrefix(prefix)?.takeIf { it.isNotEmpty() }

    fun sdkAsset(url: String): String? {
        val path = localPath(url) ?: return null
        val asset = when {
            path.startsWith("/__nexo/") -> path.removePrefix("/__nexo/")
            path.startsWith("/__aicode/") -> path.removePrefix("/__aicode/")
            else -> return null
        }
        return asset.takeIf { it in SDK_ASSETS }?.let { if (it == "aicode.js") "nexo.js" else it }
    }

    fun acceptsSender(origin: String, mainFrame: Boolean, currentUrl: String?): Boolean =
        mainFrame && origin == this.origin && currentUrl?.let(::pluginFile) != null

    private fun localPath(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.rawAuthority != expectedAuthority) return null
        val path = uri.path ?: return null
        if (path.any { it == '\\' || it.isISOControl() } ||
            uri.rawPath.contains("%2f", ignoreCase = true) ||
            path.removePrefix("/").split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return path
    }

    companion object {
        private val SDK_ASSETS = setOf("nexo.js", "aicode.js", "nexo-ui.js", "nexo-map.js", "nexo-map.css", "theme.css", "ui.css")

        fun originForApp(pluginId: String): String {
            val slug = pluginId.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(24)
                .ifBlank { "app" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(pluginId.toByteArray(Charsets.UTF_8))
                .take(4)
                .joinToString("") { "%02x".format(it) }
            return "https://$slug-$digest.miniapp.nexo.local"
        }
    }
}

data class Plugin2PageRequest(val id: String, val sequence: Long, val method: String, val params: JSONObject) {
    companion object {
        private val REQUEST_ID = Regex("req_([1-9][0-9]{0,15})_[0-9]{1,16}")
        private const val MAX_REQUEST_CHARS = 4 * 1024 * 1024 + 4096
        private val METHODS = setOf(
            "plugin.invoke", "plugin.callTool", "fs.read", "fs.write", "fs.list", "fs.exists", "fs.delete",
            "secrets.get", "secrets.set", "preferences.get", "preferences.all", "agent.chat", "agent.tools",
            "ui.toast", "ui.close", "ui.openUrl", "ui.openLogin", "ui.openPreferences", "ui.getContext", "ui.setResult",
            "ui.showMenu",
            "storage.get", "storage.set", "storage.remove", "storage.keys", "storage.clear",
            "db.query", "db.execute", "db.transaction", "db.schemaVersion", "db.migrate",
            "files.readBase64", "files.writeBase64", "files.export", "files.import",
            "models.generate", "models.stream", "models.list", "models.embed",
            "speech.asr", "speech.tts",
            "tools.list", "tools.invoke",
            "workspace.list", "workspace.readText", "workspace.readBinary", "workspace.writeText",
            "artifact.list", "artifact.resolve",
            "location.get", "maps.open",
            "media.pickImage", "media.readLatestScreenshot",
            "screen.capture",
            "clipboard.read", "clipboard.write",
            "notifications.notify",
            "share.send",
            "network.fetch", "bus.call",
            "permissions.list", "permissions.check",
            "app.info",
            "log",
        )

        fun parse(message: String): Plugin2PageRequest? {
            if (message.length > MAX_REQUEST_CHARS) return null
            return runCatching {
                val json = JSONObject(message)
                if (json.length() != 3) return null
                val id = json.opt("id") as? String ?: return null
                val sequence = REQUEST_ID.matchEntire(id)?.groupValues?.get(1)?.toLongOrNull() ?: return null
                val method = (json.opt("method") as? String)?.takeIf { it in METHODS } ?: return null
                val params = json.optJSONObject("params") ?: return null
                Plugin2PageRequest(id, sequence, method, params)
            }.getOrNull()
        }
    }
}

class Plugin2PageRequestSequence {
    private var last = 0L

    fun accept(request: Plugin2PageRequest): Boolean {
        if (request.sequence <= last) return false
        last = request.sequence
        return true
    }
}
