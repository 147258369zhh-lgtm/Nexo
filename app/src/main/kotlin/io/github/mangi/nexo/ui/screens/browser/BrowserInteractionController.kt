package io.github.mangi.nexo.ui.screens.browser

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.Manifest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import io.github.zhh_lgtm.nexo.ui.foundation.NexoPrompt
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.browser.AgentBrowserSession
import io.github.mangi.nexo.agent.browser.BrowserInteractionPolicy
import io.github.mangi.nexo.agent.browser.BrowserUserInteractionHost
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owns Activity result callbacks, so no Activity or stale web prompt survives its window. */
internal class BrowserInteractionController(
    private val activity: ComponentActivity,
    private val session: AgentBrowserSession,
) : BrowserUserInteractionHost {
    private var foreground = false
    var dialog by mutableStateOf<NexoPrompt?>(null)
        private set

    fun resolve(prompt: NexoPrompt, choice: Int?) {
        if (dialog !== prompt) return
        dialog = null
        if (choice == null || !windowAvailable()) prompt.cancel() else prompt.select(choice)
    }
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var filePickerInFlight = false
    private var captureUri: Uri? = null
    private var captureFile: File? = null
    private var pendingMedia: PermissionRequest? = null
    private var permissionInFlight = false
    private var pendingPermissionAction: (() -> Unit)? = null
    private var permissionCancellation: (() -> Unit)? = null
    private var qrInFlight = false
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var customViewContainer: FrameLayout? = null

    private val customViewBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            hideCustomView()
        }
    }

    init {
        activity.onBackPressedDispatcher.addCallback(activity, customViewBackCallback)
    }

    private val filePicker = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        filePickerInFlight = false
        val callback = fileCallback
        fileCallback = null
        val captured = captureUri
        captureUri = null
        val uris = if (result.resultCode == android.app.Activity.RESULT_OK) {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
                ?.filter { it.scheme == "content" }?.toTypedArray()
                ?.takeIf { it.isNotEmpty() }
                ?: captured?.takeIf { captureFile?.length()?.let { size -> size > 0 } == true }?.let { arrayOf(it) }
        } else null
        callback?.onReceiveValue(uris)
        captured?.let { uri ->
            activity.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        // A selected upload must stay readable while WebView consumes it. Only remove cancelled captures.
        if (callback == null || uris == null) captureFile?.delete()
        captureFile = null
    }

    private val permissions = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        permissionInFlight = false
        val action = pendingPermissionAction
        val denied = permissionCancellation
        pendingPermissionAction = null
        permissionCancellation = null
        if (grants.isNotEmpty() && grants.values.all { it } && foreground) action?.invoke() else denied?.invoke()
    }

    private val cameraQr = activity.registerForActivityResult(ScanContract()) { result ->
        qrInFlight = false
        result.contents?.let(::confirmQr)
    }

    private val photoQr = activity.registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) { qrInFlight = false; return@registerForActivityResult }
        activity.lifecycleScope.launch {
            val decoded = withContext(Dispatchers.IO) { BrowserQrDecoder.decode(activity.contentResolver, uri) }
            qrInFlight = false
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (decoded == null) toast(R.string.browser_qr_not_found) else confirmQr(decoded)
        }
    }

    fun setForeground(value: Boolean) {
        foreground = value
        if (!value && !filePickerInFlight && !permissionInFlight) {
            cancelPageRequests()
        }
        session.setHostForeground(this, value)
    }

    override fun chooseFiles(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams) {
        if (!windowAvailable() || filePickerInFlight || fileCallback != null || params.mode == WebChromeClient.FileChooserParams.MODE_SAVE) {
            callback.onReceiveValue(null)
            return
        }
        cancelMediaPermission()
        dismissDialog()
        fileCallback = callback
        val types = params.acceptTypes.flatMap { it.split(',') }.map(String::trim).filter(String::isNotBlank)
            .map { type ->
                if (type.startsWith('.')) MimeTypeMap.getSingleton().getMimeTypeFromExtension(type.drop(1).lowercase()) ?: "*/*"
                else type
            }.distinct()
        val fileIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = types.singleOrNull() ?: "*/*"
            if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val options = mutableListOf(activity.getString(R.string.browser_upload_choose_file) to { launchFileIntent(fileIntent) })
        // Capture is an explicit user choice; a website cannot silently open a camera or recorder.
        if (types.any { it.startsWith("image/") }) {
            options += activity.getString(R.string.browser_upload_photo) to { capture(MediaStore.ACTION_IMAGE_CAPTURE, ".jpg") }
        }
        if (types.any { it.startsWith("video/") }) {
            options += activity.getString(R.string.browser_upload_video) to { capture(MediaStore.ACTION_VIDEO_CAPTURE, ".mp4") }
        }
        if (types.any { it.startsWith("audio/") }) {
            options += activity.getString(R.string.browser_upload_audio) to {
                launchFileIntent(Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
        }
        if (options.size == 1) launchFileIntent(fileIntent) else {
            dialog = NexoPrompt(
                activity.getString(R.string.browser_upload_title), options.map { it.first },
                activity.getString(R.string.action_cancel), cancel = { finishFile(null) },
            ) { options[it].second() }
        }
    }

    private fun capture(action: String, suffix: String) {
        requestAndroidPermissions(arrayOf(Manifest.permission.CAMERA), onDenied = { finishFile(null) }) {
            if (fileCallback == null) return@requestAndroidPermissions
            runCatching {
                val directory = File(activity.cacheDir, "workspace-share/browser-captures").apply { mkdirs() }
                directory.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86_400_000L }?.forEach(File::delete)
                val output = File.createTempFile("capture-", suffix, directory)
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", output)
                captureFile = output
                captureUri = uri
                launchFileIntent(Intent(action).apply {
                    putExtra(MediaStore.EXTRA_OUTPUT, uri)
                    clipData = ClipData.newRawUri("capture", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                })
            }.onFailure { finishFile(null); toast(R.string.browser_upload_unavailable) }
        }
    }

    private fun launchFileIntent(intent: Intent) {
        if (fileCallback == null || !windowAvailable()) { finishFile(null); return }
        runCatching {
            filePickerInFlight = true
            filePicker.launch(intent)
        }.onFailure {
            filePickerInFlight = false
            finishFile(null)
            toast(R.string.browser_upload_unavailable)
        }
    }

    private fun finishFile(uris: Array<Uri>?) {
        val callback = fileCallback
        fileCallback = null
        callback?.onReceiveValue(uris)
        if (!filePickerInFlight) {
            captureUri?.let { uri ->
                activity.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            captureFile?.delete()
            captureFile = null
            captureUri = null
        }
    }

    override fun requestMediaPermission(request: PermissionRequest) {
        cancelMediaPermission()
        if (!windowAvailable() || permissionInFlight || fileCallback != null ||
            !BrowserInteractionPolicy.sameSecureOrigin(session.snapshots.value.url, request.origin.toString())
        ) { request.deny(); return }
        dismissDialog()
        pendingMedia = request
        val wanted = request.resources.mapNotNull { resource ->
            when (resource) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
                else -> null
            }
        }.distinct().toTypedArray()
        if (wanted.isEmpty() || wanted.size != request.resources.distinct().size) { cancelMediaPermission(); return }
        val labels = wanted.joinToString("、") { permission ->
            activity.getString(if (permission == Manifest.permission.CAMERA) R.string.browser_camera else R.string.browser_microphone)
        }
        dialog = NexoPrompt(
            activity.getString(R.string.browser_website_permission_title),
            listOf(activity.getString(R.string.browser_allow_once)), activity.getString(R.string.action_cancel),
            activity.getString(R.string.browser_website_permission_message, request.origin.toString(), labels),
            cancel = { cancelMediaPermission(request) },
        ) {
            requestAndroidPermissions(wanted, onDenied = { cancelMediaPermission(request) }) {
                if (pendingMedia === request && foreground &&
                    BrowserInteractionPolicy.sameSecureOrigin(session.snapshots.value.url, request.origin.toString())
                ) {
                    pendingMedia = null
                    request.grant(request.resources)
                } else cancelMediaPermission(request)
            }
        }
    }

    override fun cancelMediaPermission(request: PermissionRequest?) {
        if (request != null && pendingMedia !== request) return
        val pending = pendingMedia
        pendingMedia = null
        if (pending != null) {
            dismissDialog()
            runCatching { pending.deny() }
            // Keep an already displayed Android permission launch in flight, but invalidate its action.
            pendingPermissionAction = null
            permissionCancellation = null
        }
    }

    override fun cancelPageRequests() {
        hideCustomView()
        cancelMediaPermission()
        dismissDialog()
        finishFile(null)
        pendingPermissionAction = null
        permissionCancellation = null
    }

    override fun openExternalScheme(url: String) {
        if (!windowAvailable()) return
        val scheme = url.substringBefore(':', missingDelimiterValue = "").lowercase(Locale.ROOT)
        if (scheme != "tel" && scheme != "mailto") return
        runCatching {
            val target = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            activity.startActivity(Intent.createChooser(target, null))
        }.onFailure {
            toast(R.string.browser_no_external_app)
        }
    }

    override fun showCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (!windowAvailable()) {
            runCatching { callback.onCustomViewHidden() }
            return
        }
        if (customView != null) hideCustomView()
        val decor = activity.window?.decorView as? ViewGroup ?: run {
            runCatching { callback.onCustomViewHidden() }
            return
        }
        val container = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        decor.addView(container)
        customView = view
        customViewCallback = callback
        customViewContainer = container
        customViewBackCallback.isEnabled = true
        runCatching {
            WindowCompat.getInsetsController(activity.window, decor).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    override fun hideCustomView() {
        val view = customView
        val container = customViewContainer
        val callback = customViewCallback
        customView = null
        customViewContainer = null
        customViewCallback = null
        customViewBackCallback.isEnabled = false
        if (view != null && container != null) {
            runCatching { container.removeView(view) }
        }
        if (container != null) {
            runCatching { (container.parent as? ViewGroup)?.removeView(container) }
        }
        if (view != null || container != null) {
            runCatching {
                activity.window?.let { window ->
                    WindowCompat.getInsetsController(window, window.decorView)
                        .show(WindowInsetsCompat.Type.systemBars())
                }
            }
        }
        runCatching { callback?.onCustomViewHidden() }
    }

    fun showQrOptions() {
        if (!windowAvailable() || qrInFlight) return
        cancelPageRequests()
        dialog = NexoPrompt(
            activity.getString(R.string.browser_scan_qr),
            listOf(activity.getString(R.string.browser_qr_camera), activity.getString(R.string.browser_qr_album)),
            activity.getString(R.string.action_cancel),
        ) { which ->
            if (which == 0) requestAndroidPermissions(arrayOf(Manifest.permission.CAMERA), onDenied = { toast(R.string.browser_camera_denied) }) {
                runCatching {
                    qrInFlight = true
                    cameraQr.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        .setCaptureActivity(io.github.mangi.nexo.ui.screens.browser.BrowserQrCaptureActivity::class.java)
                        .setPrompt(activity.getString(R.string.browser_qr_camera_prompt))
                        .setBeepEnabled(false).setOrientationLocked(false))
                }.onFailure { qrInFlight = false; toast(R.string.browser_upload_unavailable) }
            } else {
                runCatching {
                    qrInFlight = true
                    photoQr.launch("image/*")
                }.onFailure { qrInFlight = false; toast(R.string.browser_upload_unavailable) }
            }
        }
    }

    private fun confirmQr(value: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        val address = BrowserInteractionPolicy.confirmedQrWebAddress(value)
        dismissDialog()
        dialog = NexoPrompt(
            activity.getString(R.string.browser_qr_result),
            listOfNotNull(address?.let { activity.getString(R.string.browser_qr_open) }),
            activity.getString(R.string.action_cancel), value.take(8192),
        ) { address?.let { session.loadUrlFromUser(activity.applicationContext, it) } }
    }

    private fun requestAndroidPermissions(required: Array<String>, onDenied: () -> Unit, action: () -> Unit) {
        if (!windowAvailable() || permissionInFlight) { onDenied(); return }
        val missing = required.filter { ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) { action(); return }
        permissionInFlight = true
        pendingPermissionAction = action
        permissionCancellation = onDenied
        runCatching { permissions.launch(missing.toTypedArray()) }.onFailure {
            permissionInFlight = false
            pendingPermissionAction = null
            permissionCancellation = null
            onDenied()
        }
    }

    private fun dismissDialog() {
        dialog = null
    }

    private fun toast(message: Int) = NexoNotice.show(activity, message, NexoNotice.SHORT)

    private fun windowAvailable(): Boolean = foreground && !activity.isFinishing && !activity.isDestroyed
}
