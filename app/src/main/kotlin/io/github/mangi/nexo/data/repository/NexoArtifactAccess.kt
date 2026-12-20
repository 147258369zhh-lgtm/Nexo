package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.core.RuntimeThemeHost
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class NexoArtifactAccess(context: Context) : VerifiedArtifactFiles(context) {
    suspend fun launch(id: String, share: Boolean = false) {
        val record = withContext(Dispatchers.IO) { ledger.find(id) } ?: error("ARTIFACT_NOT_FOUND")
        val uri = prepareShare(record)
        val type = NexoArtifactMedia.mimeType(record.mediaType, record.label, record.path)
        withContext(Dispatchers.Main) {
            if (!share && type == "application/vnd.android.package-archive" && !appContext.packageManager.canRequestPackageInstalls()) {
                appContext.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${appContext.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                RuntimeThemeHost.notifyUser("允许此来源后，返回并再次打开交给系统安装器", true)
                return@withContext
            }
            val intent = if (share) Intent(Intent.ACTION_SEND).setType(type)
                .putExtra(Intent.EXTRA_STREAM, uri) else Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = android.content.ClipData.newRawUri(record.label, uri)
            appContext.startActivity((if (share) Intent.createChooser(intent, null) else intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
