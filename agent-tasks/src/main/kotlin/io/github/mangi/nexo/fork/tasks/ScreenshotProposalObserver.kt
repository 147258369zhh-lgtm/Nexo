package io.github.mangi.nexo.fork.tasks

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Opt-in MediaStore ContentObserver that watches for newly captured screenshots and emits
 * a lightweight, read-only `SCREENSHOT` proposal card (`截屏快捷处理`).
 * Gracefully degrades with zero crashes when media permission is absent or revoked.
 */
class ScreenshotProposalObserver(
    private val proposals: (Context) -> ProactiveProposalStore,
) {
    private val DEBOUNCE_MS = 2_500L
    private val MAX_SCREENSHOT_AGE_MS = 30_000L
    private val RECENT_HINT_WINDOW_MS = 2L * 60L * 1_000L

    private val screenshotKeywords = listOf("screenshot", "screenshots", "截屏", "截图")
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var observer: ContentObserver? = null

    @Volatile
    private var registeredAppContext: Context? = null

    @Volatile
    private var pendingJob: Job? = null

    @Volatile
    private var lastHandledMediaId: Long = -1L

    @Volatile
    private var lastScreenshotAtMs: Long = 0L

    fun hasMediaReadPermission(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val fullImages = ContextCompat.checkSelfPermission(
            app,
            Manifest.permission.READ_MEDIA_IMAGES,
        ) == PackageManager.PERMISSION_GRANTED
        if (fullImages) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return ContextCompat.checkSelfPermission(
                app,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return false
    }

    fun isObserving(): Boolean = observer != null

    fun hasRecentScreenshotHint(nowMs: Long = System.currentTimeMillis()): Boolean {
        val last = lastScreenshotAtMs
        return last > 0L && nowMs - last in 0L..RECENT_HINT_WINDOW_MS
    }

    fun sync(@Suppress("UNUSED_PARAMETER") context: Context): Boolean {
        stop()
        return false
    }

    fun start(context: Context): Boolean {
        val app = context.applicationContext ?: context
        if (!hasMediaReadPermission(app)) return false
        synchronized(lock) {
            if (observer != null && registeredAppContext === app) return true
            stopLocked()
            val contentObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    scheduleCheck(app)
                }
            }
            return runCatching {
                app.contentResolver.registerContentObserver(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    true,
                    contentObserver,
                )
                observer = contentObserver
                registeredAppContext = app
                true
            }.onFailure { err ->
                AndroidAgentLogger.warn("Proactive screenshot watcher register skipped: type=${err.safeLogType()}")
            }.getOrDefault(false)
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        pendingJob?.cancel()
        pendingJob = null
        val currentObserver = observer
        val ctx = registeredAppContext
        observer = null
        registeredAppContext = null
        if (currentObserver != null && ctx != null) {
            runCatching { ctx.contentResolver.unregisterContentObserver(currentObserver) }
        }
    }

    private fun scheduleCheck(app: Context) {
        pendingJob?.cancel()
        pendingJob = scope.launch {
            delay(DEBOUNCE_MS)
            inspectLatestScreenshot(app)
        }
    }

    internal suspend fun inspectLatestScreenshot(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): ProactiveProposalEntity? {
        val app = context.applicationContext ?: context
        val settings = AttentionGovernancePrefs(app).readSettings()
        if (!settings.enabled || !settings.screenshotObserverEnabled) return null
        if (!hasMediaReadPermission(app)) return null

        val candidate = runCatching { queryLatestImage(app) }.getOrNull() ?: return null
        if (candidate.mediaId <= 0L || candidate.mediaId == lastHandledMediaId) return null
        if (!isScreenshotCandidate(candidate.displayName, candidate.relativePath, candidate.dateAddedSec, nowMs)) {
            return null
        }

        lastHandledMediaId = candidate.mediaId
        lastScreenshotAtMs = nowMs

        val draft = buildScreenshotProposalDraft(
            mediaId = candidate.mediaId,
            displayName = candidate.displayName,
        )
        return proposals(app)
            .submit(draft, allowHeadsUpNotification = false)
            .proposal
    }

    internal data class MediaCandidate(
        val mediaId: Long,
        val displayName: String,
        val relativePath: String,
        val dateAddedSec: Long,
    )

    private fun queryLatestImage(context: Context): MediaCandidate? {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DATE_ADDED,
        )
        val queryArgs = Bundle().apply {
            putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.Images.Media.DATE_ADDED))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
        }
        return context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            queryArgs,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            MediaCandidate(
                mediaId = cursor.getLong(0),
                displayName = cursor.getString(1).orEmpty(),
                relativePath = cursor.getString(2).orEmpty(),
                dateAddedSec = cursor.getLong(3),
            )
        }
    }

    fun isScreenshotCandidate(
        displayName: String?,
        relativePath: String?,
        dateAddedSec: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val name = displayName.orEmpty().trim()
        val path = relativePath.orEmpty().trim()
        if (name.isEmpty() && path.isEmpty()) return false
        if (name.startsWith(".pending-", ignoreCase = true) || name.startsWith(".trashed-", ignoreCase = true)) {
            return false
        }
        if (dateAddedSec <= 0L) return false
        val ageMs = nowMs - dateAddedSec * 1_000L
        if (ageMs !in -5_000L..MAX_SCREENSHOT_AGE_MS) return false
        val combined = "$path/$name".lowercase()
        return screenshotKeywords.any { combined.contains(it) }
    }

    internal fun buildScreenshotProposalDraft(
        mediaId: Long,
        displayName: String,
    ): ProactiveProposalDraft {
        val mediaUri = "content://media/external/images/media/$mediaId"
        val payload = JSONObject()
            .put("mediaId", mediaId)
            .put("mediaUri", mediaUri)
            .put("displayName", displayName.take(120))
            .put("actions", JSONArray(listOf("OCR提取", "快速记账", "新建日程")))
            .toString()
        return ProactiveProposalDraft(
            dedupKey = "screenshot:$mediaId",
            category = ProactiveProposalCategory.SCREENSHOT,
            urgency = ProactiveProposalUrgency.NORMAL,
            title = "截屏快捷处理",
            shortSummary = "提文字 · 记账 · 建日程",
            actionType = ProactiveActions.ACTION_SCREENSHOT_QUICK_ACTIONS,
            actionPayloadJson = payload,
            ttlMs = 2L * 60L * 60L * 1_000L,
            cooldownMs = 10L * 60L * 1_000L,
        )
    }

    @androidx.annotation.VisibleForTesting
    fun resetForTests() {
        stop()
        lastHandledMediaId = -1L
        lastScreenshotAtMs = 0L
    }
}
