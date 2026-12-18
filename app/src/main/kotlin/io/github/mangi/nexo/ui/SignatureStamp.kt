package io.github.mangi.nexo.ui

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlin.math.abs
import kotlin.math.sin

/** The three writers leave ink on the N, the E and X, and the O respectively. */
internal class SignatureStamp(palette: List<Color>, private val dark: Boolean, enlarged: Boolean) {
    private val height = if (enlarged) 368f else 180f
    val aspectRatio = 400f / height
    private val weight = if (enlarged) 22f else 15f
    private val colors = palette.map { it.toArgb() }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        shader = LinearGradient(20f, 0f, 380f, height * .32f, colors.toIntArray(), null, Shader.TileMode.CLAMP)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private class Stroke(val from: Float, val until: Float, val path: Path) {
        val measure = PathMeasure(path, false)
        val drawn = Path()
        val tail = Path()
        val start = FloatArray(2).also { measure.getPosTan(0f, it, null) }
        val end = FloatArray(2).also { measure.getPosTan(measure.length, it, null) }
    }

    private class Writer(val name: String, val strokes: List<Stroke>, val restsAt: Float) {
        val tip = FloatArray(2)
        val badge = RectF()
        var settle = 0f
    }

    private val writers: List<Writer>

    init {
        fun stroke(slot: Int, from: Float, until: Float, trace: Path.() -> Unit): Stroke {
            val path = Path().apply(trace)
            // A single set of letterforms for one line and for the enlarged NE / XO composition.
            val scale = if (enlarged) 1.46f else 1f
            path.transform(android.graphics.Matrix().apply { setScale(scale, scale) })
            path.offset(
                if (enlarged) 73f + 157f * (slot % 2) else 36f + slot * 89f,
                if (enlarged) 32f + 148f * (slot / 2) else 31f,
            )
            return Stroke(from, until, path)
        }
        val n = stroke(0, .015f, .67f) {
            moveTo(0f, 76f)
            lineTo(0f, 0f)
            lineTo(61f, 76f)
            lineTo(61f, 0f)
        }
        val e = stroke(1, 0f, .36f) {
            moveTo(57f, 0f)
            lineTo(0f, 0f)
            lineTo(0f, 38f)
            lineTo(46f, 38f)
            lineTo(0f, 38f)
            lineTo(0f, 76f)
            lineTo(57f, 76f)
        }
        val up = stroke(2, .43f, .585f) {
            moveTo(-2f, 76f)
            lineTo(56f, 0f)
        }
        val down = stroke(2, .645f, .80f) {
            moveTo(-2f, 0f)
            lineTo(56f, 76f)
        }
        val o = stroke(3, .075f, .735f) {
            moveTo(30f, -1f)
            cubicTo(75f, -1f, 75f, 77f, 30f, 77f)
            cubicTo(-15f, 77f, -15f, -1f, 30f, -1f)
            close()
        }
        writers = listOf(
            Writer(wallNames[0], listOf(n), .91f),
            Writer(wallNames[1], listOf(e, up, down), 1f),
            Writer(wallNames[2], listOf(o), .96f),
        )
    }

    fun draw(canvas: Canvas, widthPx: Float, heightPx: Float, progress: Float, nameSizePx: Float) {
        val scale = minOf(widthPx / 400f, heightPx / height)
        if (scale <= 0f) return
        val checkpoint = canvas.save()
        canvas.translate((widthPx - scale * 400f) / 2, (heightPx - scale * height) / 2)
        canvas.scale(scale, scale)
        label.textSize = (nameSizePx / scale).coerceIn(16f, 24f)
        for (writer in writers) for (stroke in writer.strokes) drawInk(canvas, stroke, progress)
        for (i in writers.indices) positionWriter(i, progress)
        // Give nearby captions room before they touch, while the pen tips stay on their strokes.
        for (i in 1 until writers.size) {
            val a = writers[i - 1].badge
            val b = writers[i].badge
            val overlap = a.right + 4f - b.left
            if (overlap <= 0f) continue
            val shift = overlap * ease((a.height() + 24f - abs(a.centerY() - b.centerY())) / 22f)
            val moveA = (shift / 2).coerceAtLeast(shift - (397f - b.right)).coerceAtMost(a.left - 3f)
            a.offset(-moveA, 0f)
            b.offset(shift - moveA, 0f)
        }
        for (i in writers.indices) drawWriter(canvas, i)
        canvas.restoreToCount(checkpoint)
    }

    private fun drawInk(canvas: Canvas, stroke: Stroke, progress: Float) {
        val t = ease((progress - stroke.from) / (stroke.until - stroke.from))
        if (t < 1f) {
            ink.strokeWidth = weight
            ink.alpha = 22
            canvas.drawPath(stroke.path, ink)
        }
        if (t == 0f) return
        val length = t * stroke.measure.length
        val path = if (t == 1f) stroke.path else stroke.drawn.apply {
            rewind()
            stroke.measure.getSegment(0f, length, this, true)
        }
        // Concentric strokes give a soft edge without an offscreen bitmap or blur pass.
        ink.alpha = 13
        ink.strokeWidth = weight * 1.52f
        canvas.drawPath(path, ink)
        ink.alpha = 29
        ink.strokeWidth = weight * 1.22f
        canvas.drawPath(path, ink)
        ink.alpha = 255
        ink.strokeWidth = weight
        canvas.drawPath(path, ink)
        if (t < 1f) {
            stroke.tail.rewind()
            stroke.measure.getSegment((length - 28f).coerceAtLeast(0f), length, stroke.tail, true)
            fill.style = Paint.Style.STROKE
            fill.strokeCap = Paint.Cap.ROUND
            fill.strokeWidth = weight * .48f
            fill.color = 0x72FFFFFF
            canvas.drawPath(stroke.tail, fill)
            fill.style = Paint.Style.FILL
        }
    }

    private fun positionWriter(index: Int, progress: Float) {
        val writer = writers[index]
        val tip = writer.tip
        val strokes = writer.strokes
        val first = strokes.first()
        val last = strokes.last()
        val settle = ease((progress - last.until) / (writer.restsAt - last.until))
        val dockingX = 72f + 128f * index
        val dockingY = height - 31f
        if (progress <= first.from) {
            first.start.copyInto(tip)
        } else if (progress >= last.until) {
            // Let the writer coast in an arc as it leaves its last stroke.
            val arc = sin(Math.PI * settle).toFloat()
            tip[0] = mix(last.end[0], dockingX, settle) + (index - 1) * arc * 26f
            tip[1] = mix(last.end[1], dockingY, settle) + arc * 18f
        } else {
            for (j in strokes.indices) {
                val s = strokes[j]
                if (progress > s.until) continue
                if (progress < s.from) {
                    // Lift the pen across letters and between the two diagonals of X.
                    val previous = strokes[j - 1]
                    val t = ease((progress - previous.until) / (s.from - previous.until))
                    tip[0] = mix(previous.end[0], s.start[0], t)
                    tip[1] = mix(previous.end[1], s.start[1], t) - 12f * sin(Math.PI * t).toFloat()
                } else {
                    val t = ease((progress - s.from) / (s.until - s.from))
                    s.measure.getPosTan(t * s.measure.length, tip, null)
                }
                break
            }
        }
        val w = label.measureText(writer.name) + 34f
        val h = label.textSize + 11f
        val x = tip[0].coerceIn(w / 2 + 3f, 397f - w / 2)
        val y = (tip[1] - (1f - settle) * (h / 2 + 11f)).coerceIn(h / 2 + 2f, height - h / 2 - 2f)
        val box = writer.badge
        box.set(x - w / 2, y - h / 2, x + w / 2, y + h / 2)
        writer.settle = settle
    }

    private fun drawWriter(canvas: Canvas, index: Int) {
        val writer = writers[index]
        val box = writer.badge
        val y = box.centerY()
        val h = box.height()
        val tip = writer.tip
        val settle = writer.settle
        val color = colors[index]
        val dotX = mix(tip[0], box.left + 13f, settle)
        val dotY = mix(tip[1], y, settle)
        fill.color = color
        fill.alpha = 19
        canvas.drawCircle(dotX, dotY, 16f - 9f * settle, fill)
        fill.color = color
        canvas.drawCircle(dotX, dotY, 5.5f - 1.5f * settle, fill)
        fill.color = android.graphics.Color.WHITE
        canvas.drawCircle(dotX, dotY, 3.6f * (1f - settle), fill)
        fill.color = if (dark) 0xF3242D3B.toInt() else 0xF7FFFFFF.toInt()
        canvas.drawRoundRect(box, h / 2, h / 2, fill)
        fill.color = color
        fill.alpha = 44
        fill.style = Paint.Style.STROKE
        fill.strokeWidth = 1f
        canvas.drawRoundRect(box, h / 2, h / 2, fill)
        fill.style = Paint.Style.FILL
        fill.alpha = 255
        canvas.drawCircle(box.left + 13f, y, 4f, fill)
        label.color = color
        canvas.drawText(writer.name, box.left + 22f, y - (label.ascent() + label.descent()) / 2, label)
    }

    private fun mix(start: Float, end: Float, t: Float): Float = start + (end - start) * t

    private fun ease(v: Float): Float {
        val t = v.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
