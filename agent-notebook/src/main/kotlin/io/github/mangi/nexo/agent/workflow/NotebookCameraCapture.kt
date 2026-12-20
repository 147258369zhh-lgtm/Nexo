package io.github.mangi.nexo.agent.workflow

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID

/** A cancelled system camera never creates a note attachment. The pending file survives rotation. */
class NotebookCameraCapture(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.cacheDir, "workspace-share").apply { mkdirs() }
    fun prepare(): String = "nexo-notebook-camera-${UUID.randomUUID()}.jpg".also {
        check(file(it).createNewFile()) { "无法准备照片文件，请重试" }
    }
    fun uri(name: String): Uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file(name))
    fun completed(name: String, accepted: Boolean): Boolean {
        val source = file(name)
        if (!accepted || !source.isFile || source.length() !in 1..100L * 1024 * 1024) { source.delete(); return false }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) { source.delete(); return false }
        return true
    }
    fun delete(name: String) { file(name).delete() }
    private fun file(name: String): File {
        require(name.matches(Regex("nexo-notebook-camera-[0-9a-f-]{36}\\.jpg"))) { "拍照临时文件无效" }
        return File(root, name)
    }
}
