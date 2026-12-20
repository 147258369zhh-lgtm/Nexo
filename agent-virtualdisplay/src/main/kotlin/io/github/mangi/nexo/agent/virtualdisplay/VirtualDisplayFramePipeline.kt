package io.github.mangi.nexo.agent.virtualdisplay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.WindowManager
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Owns the [ImageReader] / [HandlerThread] frame pipeline, throttled trailing-frame decoding,
 * scaled UI preview publishing, and full-resolution screenshot copying.
 */
class VirtualDisplayFramePipeline(
    private val lock: ReentrantLock,
    private val getLatestBitmap: () -> Bitmap?,
    private val setLatestBitmap: (Bitmap?) -> Unit,
    private val isActiveDisplayId: () -> Boolean,
    private val onFrameDecodedLocked: (nowElapsedMs: Long) -> Unit,
) {
    private val mutablePreview = MutableStateFlow<Bitmap?>(null)
    val preview: StateFlow<Bitmap?> = mutablePreview.asStateFlow()
    val previewSource = VirtualDisplayPreviewSource(preview, ::setPreviewHeight)

    @Volatile private var previewHeight = 0
    @Volatile private var frameHandler: Handler? = null
    private var frameThread: HandlerThread? = null
    private var imageReader: ImageReader? = null

    private var lastDecodedAt = 0L
    private var pictureGeneration = 0L
    private val frameChanged = lock.newCondition()
    private var pendingReadAt = 0L
    private var pendingReadEpoch = 0L
    private var lastPreviewAt = 0L

    data class StartedResources(
        val reader: ImageReader,
        val handler: Handler,
    )

    fun currentReaderLocked(): ImageReader? = imageReader
    fun currentPreviewBitmap(): Bitmap? = mutablePreview.value
    fun pictureGenerationLocked(): Long = pictureGeneration
    fun awaitFrameLocked(timeoutMs: Long) = frameChanged.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    fun hasResourcesLocked(): Boolean = imageReader != null || frameThread != null

    fun startLocked(width: Int, height: Int): StartedResources? {
        var workerToClean: HandlerThread? = null
        return runCatching {
            val worker = HandlerThread("nexo-virtual-display-frame").apply { start() }
            workerToClean = worker
            val workerHandler = Handler(worker.looper)
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
            reader.setOnImageAvailableListener(::onFrameAvailable, workerHandler)
            frameThread = worker
            frameHandler = workerHandler
            imageReader = reader
            StartedResources(reader, workerHandler)
        }.onFailure { throwable ->
            workerToClean?.let { worker -> runCatching { worker.quitSafely() } }
            AndroidAgentLogger.error("Virtual display frame source creation failed", throwable)
        }.getOrNull()
    }

    fun stopLocked() {
        imageReader?.let { reader ->
            runCatching { reader.setOnImageAvailableListener(null, null) }
            runCatching { reader.close() }
        }
        imageReader = null
        frameThread?.let { thread -> runCatching { thread.quitSafely() } }
        frameThread = null
        frameHandler = null
        setLatestBitmap(null)
        lastDecodedAt = 0L
        pendingReadAt = 0L
        pendingReadEpoch++
        lastPreviewAt = 0L
        mutablePreview.value = null
        frameChanged.signalAll()
    }

    fun invalidatePictureLocked() {
        pictureGeneration++
        setLatestBitmap(null)
        mutablePreview.value = null
        lastPreviewAt = 0L
        frameChanged.signalAll()
    }

    fun setPreviewHeight(heightPx: Int) {
        val desired = heightPx.coerceIn(0, 1600)
        if (previewHeight == desired) return
        previewHeight = desired
        if (desired == 0) {
            mutablePreview.value = null
            return
        }
        // A still screen need not submit another buffer just because the user opened the panel.
        frameHandler?.post {
            val (image, reader) = lock.withLock { getLatestBitmap() to imageReader }
            if (image != null) publishPreview(image, desired, SystemClock.elapsedRealtime(), force = true)
            if (reader != null) scheduleLatestRead(reader, immediate = true)
        }
    }

    private fun onFrameAvailable(reader: ImageReader) = scheduleLatestRead(reader, immediate = false)

    private fun scheduleLatestRead(reader: ImageReader, immediate: Boolean) {
        val request = lock.withLock {
            if (imageReader !== reader) return
            val handler = frameHandler ?: return
            val now = SystemClock.uptimeMillis()
            val interval = if (previewHeight > 0) 42L else 180L
            val due = if (immediate || getLatestBitmap() == null) now else maxOf(now, lastDecodedAt + interval)
            if (pendingReadAt != 0L && pendingReadAt <= due) return
            pendingReadAt = due.coerceAtLeast(1)
            Triple(handler, pendingReadAt, ++pendingReadEpoch)
        }
        request.first.postAtTime({
            lock.withLock {
                if (imageReader !== reader || request.third != pendingReadEpoch) return@postAtTime
                pendingReadAt = 0L
            }
            // Trailing read: the last frame of a burst should be shown even if rendering stops.
            readLatest(reader)
        }, request.second)
    }

    private fun readLatest(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            val pictureEpoch = lock.withLock {
                if (imageReader !== reader) return
                pictureGeneration
            }
            val bitmap = decodeImageToBitmap(image) ?: return
            val now = SystemClock.elapsedRealtime()
            lock.withLock {
                if (imageReader !== reader || pictureGeneration != pictureEpoch || !isActiveDisplayId()) return
                setLatestBitmap(bitmap)
                frameChanged.signalAll()
                lastDecodedAt = SystemClock.uptimeMillis()
                onFrameDecodedLocked(now)
            }
            val height = previewHeight
            if (height > 0) publishPreview(bitmap, height, now)
        } catch (e: Exception) {
            AndroidAgentLogger.warnThrottled("virtual_display_frame_decode") {
                "Virtual display frame rejected: ${e.safeLogType()}"
            }
        } finally {
            runCatching { image.close() }
        }
    }

    private fun publishPreview(bitmap: Bitmap, targetHeight: Int, now: Long, force: Boolean = false) {
        lock.withLock {
            if (previewHeight != targetHeight || getLatestBitmap() !== bitmap ||
                (!force && mutablePreview.value != null && now <= lastPreviewAt)
            ) return
        }
        val preview = createUiPreviewBitmap(bitmap, targetHeight)
        lock.withLock {
            if (previewHeight == targetHeight && getLatestBitmap() === bitmap) {
                lastPreviewAt = now
                mutablePreview.value = preview
            }
        }
    }

    private fun decodeImageToBitmap(image: Image): Bitmap? {
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer ?: return null
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0 || rowStride <= 0) return null
        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + rowPadding / pixelStride
        if (paddedWidth < width) return null

        val rawBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        rawBitmap.copyPixelsFromBuffer(buffer)
        return if (paddedWidth == width) {
            rawBitmap
        } else {
            val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, width, height)
            rawBitmap.recycle()
            cropped
        }
    }

    private fun createUiPreviewBitmap(source: Bitmap, maxTargetHeight: Int): Bitmap {
        if (source.height <= maxTargetHeight) return source
        val ratio = maxTargetHeight.toFloat() / source.height.toFloat()
        val targetW = (source.width * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, targetW, maxTargetHeight, true)
    }

    companion object {
        private const val MAX_FRAME_PIXELS = 1080L * 2400L

        fun resolvePhysicalDisplayMetrics(context: Context): Triple<Int, Int, Int> {
            val dm = context.resources.displayMetrics
            var width = dm.widthPixels.coerceAtLeast(720)
            var height = dm.heightPixels.coerceAtLeast(1280)
            val density = dm.densityDpi.coerceIn(160, 640)
            runCatching {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                val point = Point()
                @Suppress("DEPRECATION")
                wm?.defaultDisplay?.getRealSize(point)
                if (point.x > 0 && point.y > 0) {
                    width = point.x
                    height = point.y
                }
            }
            val sourcePixels = width.toLong() * height.toLong()
            val scale = if (sourcePixels > MAX_FRAME_PIXELS) {
                sqrt(MAX_FRAME_PIXELS.toDouble() / sourcePixels.toDouble()).toFloat()
            } else {
                1f
            }
            val safeWidth = (width * scale).roundToInt().coerceAtLeast(1)
            val safeHeight = (height * scale).roundToInt().coerceAtLeast(1)
            val safeDensity = (density * scale).roundToInt().coerceIn(160, 640)
            return Triple(safeWidth, safeHeight, safeDensity)
        }
    }
}
