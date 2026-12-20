package io.github.mangi.nexo.agent.tool

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import io.github.mangi.nexo.agent.device.RootShellDeviceController
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.agent.model.AgentToolProtocol.ModelImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Only accepts memory-backed screenshots. A timed out recognition retains its own input until completion. */
object ScreenVision {
    private val busy = AtomicBoolean()

    internal data class Block(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int)

    internal fun result(width: Int, height: Int, blocks: List<Block>): JSONObject? {
        val list = JSONArray()
        val text = StringBuilder()
        for (block in blocks.take(128)) {
            val left = block.left.coerceAtLeast(0)
            val top = block.top.coerceAtLeast(0)
            val right = block.right.coerceAtMost(width)
            val bottom = block.bottom.coerceAtMost(height)
            val label = block.text.trim().take(minOf(1024, 8192 - text.length))
            if (left >= right || top >= bottom || label.isEmpty()) continue
            list.put(JSONObject().put("text", label).put("left", left).put("top", top)
                .put("right", right).put("bottom", bottom))
            text.appendLine(label)
            if (text.length >= 8192) break
        }
        if (list.length() == 0) return null
        return JSONObject().put("text", text.toString().trimEnd()).put("blocks", list)
            .put("width", width).put("height", height).put("coordinate_space", "screenshot")
            .put("source", "mlkit_offline").put("untrusted", true)
    }

    private fun decode(image: ModelImage): Bitmap? {
        if (image.source != "screen" || image.bytes !in 16..12_582_912 ||
            image.mimeType !in setOf("image/png", "image/jpeg")) return null
        val prefix = "data:${image.mimeType};base64,"
        if (!image.reference.startsWith(prefix) || image.reference.length > prefix.length + image.bytes * 2) return null
        val bytes = try {
            Base64.getDecoder().decode(image.reference.substring(prefix.length))
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.size != image.bytes) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth != image.width || options.outHeight != image.height ||
            options.outWidth.toLong() * options.outHeight !in 1L..10_000_000L) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options.apply {
            inJustDecodeBounds = false
            inMutable = true
        })
    }

    suspend fun recognize(image: ModelImage): JSONObject? = withContext(Dispatchers.Default) {
        if (!busy.compareAndSet(false, true)) return@withContext null
        var pending = false
        var input: Bitmap? = null
        try {
            val bitmap = decode(image) ?: return@withContext null
            input = bitmap
            val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            try {
                withTimeoutOrNull(3500) {
                    suspendCancellableCoroutine<JSONObject?> { continuation ->
                        recognizer.process(InputImage.fromBitmap(bitmap, 0)).addOnCompleteListener({ it.run() }) { task ->
                            try {
                                if (continuation.isActive) {
                                    val blocks = if (task.isSuccessful) task.result.textBlocks.take(128).mapNotNull { block ->
                                        block.boundingBox?.let { Block(block.text, it.left, it.top, it.right, it.bottom) }
                                    } else emptyList()
                                    continuation.resume(result(bitmap.width, bitmap.height, blocks))
                                }
                            } finally {
                                bitmap.recycle()
                                busy.set(false)
                                recognizer.close()
                            }
                        }
                        pending = true
                    }
                }
            } finally {
                if (!pending) recognizer.close()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            null // unavailable ML Kit or invalid image, caller retains explicit fallback policy
        } catch (_: LinkageError) {
            null
        } finally {
            if (!pending) {
                input?.recycle()
                busy.set(false)
            }
        }
    }

    internal data class Receipt(val ocr: JSONObject?, val rendered: Rendered?)

    internal suspend fun prepare(
        frame: RootShellDeviceController.Observation,
        virtual: Boolean,
        options: io.github.mangi.nexo.agent.model.AgentScreenObservationContract.Options,
    ): Receipt {
        val image = frame.image?.takeIf { it.source == "screen" } ?: return Receipt(null, null)
        val ocr = if (virtual || options.offlineOcr || !options.includeScreenshot ||
            frame.elementObservation?.nodes.isNullOrEmpty()) recognize(image) else null
        val rendered = withContext(Dispatchers.Default) {
            try {
                render(frame, options.setOfMark, virtual)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: RuntimeException) {
                null // Encoding failure does not invalidate the original screenshot or action.
            }
        }
        return Receipt(ocr, rendered ?: Rendered(image, JSONArray()))
    }

    internal data class Rendered(val image: ModelImage, val marks: JSONArray)

    internal fun render(frame: RootShellDeviceController.Observation, mark: Boolean, compress: Boolean): Rendered? {
        val image = frame.image?.takeIf { it.source == "screen" } ?: return null
        if (!mark && !compress) return Rendered(image, JSONArray())
        val bitmap = decode(image) ?: return null
        try {
            val marks = JSONArray()
            val space = frame.coordinateSpace
            if (mark && space != null && space.screenWidth > 0 && space.screenHeight > 0) {
                val canvas = Canvas(bitmap)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = (bitmap.width / 48f).coerceIn(16f, 42f) }
                for (node in frame.elementObservation?.nodes.orEmpty()) {
                    if (!node.enabled || node.password || !(node.clickable || node.longClickable || node.editable || node.scrollable)) continue
                    val label = "@e${marks.length() + 1}"
                    val w = paint.measureText(label) + 8f
                    val h = paint.textSize + 8f
                    val x = (node.bounds.left.toFloat() * bitmap.width / space.screenWidth).coerceIn(0f, maxOf(0f, bitmap.width - w))
                    val y = (node.bounds.top.toFloat() * bitmap.height / space.screenHeight).coerceIn(0f, maxOf(0f, bitmap.height - h))
                    paint.color = Color.BLACK
                    canvas.drawRect(x, y, x + w, y + h, paint)
                    paint.color = Color.WHITE
                    canvas.drawText(label, x + 4, y + paint.textSize, paint)
                    marks.put(JSONObject().put("label", label).put("index", node.index))
                }
            }
            val bytes = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 78, bytes)) return null
            val jpeg = bytes.toByteArray()
            if (marks.length() == 0 && jpeg.size >= image.bytes) return Rendered(image, marks)
            return Rendered(AgentImageCodec.fromScreenBytes(jpeg, "screen", "image/jpeg"), marks)
        } finally {
            bitmap.recycle()
        }
    }
}
