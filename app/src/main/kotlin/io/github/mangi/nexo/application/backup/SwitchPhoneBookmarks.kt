package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupFileTree
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.serialization.Serializable
import org.json.JSONArray
import org.json.JSONObject

@Serializable
internal data class BrowserBookmarkSnapshot(
    val initialized: Boolean,
    val items: List<Item>,
) {
    @Serializable
    data class Item(val url: String, val title: String, val addedAt: Long)

    fun validate() {
        if ((!initialized && items.isNotEmpty()) || items.any { it.url.isBlank() }) {
            throw NexoBackupException("浏览器收藏数据无效")
        }
    }
}

/** BrowserBookmarksStore shares one on-disk object between bookmarks and device-local history. */
internal object SwitchPhoneBookmarks {
    const val RELATIVE_FILE = "browser/bookmarks_history.json"

    private fun read(filesDir: File): JSONObject? {
        val path = File(filesDir, RELATIVE_FILE).toPath()
        NexoBackupFileTree.requireSafeParents(filesDir, path)
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw NexoBackupException("收藏文件无效")
        return JSONObject(path.toFile().readText(Charsets.UTF_8))
    }

    fun capture(filesDir: File): BrowserBookmarkSnapshot {
        val root = read(filesDir) ?: return BrowserBookmarkSnapshot(false, emptyList())
        val array = root.getJSONArray("bookmarks")
        val items = List(array.length()) { i ->
            val obj = array.getJSONObject(i)
            BrowserBookmarkSnapshot.Item(obj.getString("url"), obj.optString("title"), obj.optLong("addedAt"))
        }
        return BrowserBookmarkSnapshot(root.optBoolean("initialized") || items.isNotEmpty(), items)
            .also { it.validate() }
    }

    /** Called at startup under the restore lock, with the original file already in the rollback journal. */
    fun restore(filesDir: File, snapshot: BrowserBookmarkSnapshot) {
        if (!snapshot.initialized) return
        val current = read(filesDir) ?: JSONObject().put("history", JSONArray())
        current.put("initialized", true).put("bookmarks", JSONArray().apply {
            snapshot.items.forEach {
                put(JSONObject().put("url", it.url).put("title", it.title).put("addedAt", it.addedAt))
            }
        })
        val target = File(filesDir, RELATIVE_FILE)
        val parent = checkNotNull(target.parentFile)
        parent.mkdirs()
        val temp = File.createTempFile("bookmarks-", ".tmp", parent)
        try {
            temp.outputStream().use { stream ->
                stream.write(current.toString().toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            SwitchPhoneRestoreRollback.moveReplacing(temp, target)
            if (capture(filesDir) != snapshot) throw NexoBackupException("收藏恢复核对失败")
        } finally {
            temp.delete()
        }
    }
}
