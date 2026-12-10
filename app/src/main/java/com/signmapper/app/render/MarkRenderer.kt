package com.signmapper.app.render

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.signmapper.app.data.Mark
import com.signmapper.app.data.PhotoDoc
import com.signmapper.app.data.Shape
import com.signmapper.app.measure.Measure
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Draws marks in image pixel coordinates. Used for the editor (with a selection),
 * exported images and thumbnails, so what you see is what gets saved.
 * Sizes scale with the photo, so labels look the same on any resolution.
 */
object MarkRenderer {

    private class TextLine(val text: String, val size: Float)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val handleEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.BLACK }

    /** One size unit: a thousandth of the photo's long edge. */
    fun unit(doc: PhotoDoc) = max(doc.width, doc.height) / 1000f

    /** Black outline for light colours, white for dark ones. */
    fun haloColor(color: Int): Int {
        val lum = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
        return if (lum > 150) Color.BLACK else Color.WHITE
    }

    private fun lines(m: Mark, u: Float, selected: Boolean): List<TextLine> {
        val main = 34f * u
        val out = ArrayList<TextLine>()
        val v = m.inches
        val v2 = m.inches2
        if (v != null && v2 != null) {
            out.add(TextLine(Measure.formatDims(v, v2), main))
            Measure.formatDimsFeet(v, v2)?.let { out.add(TextLine("($it)", main * 0.6f)) }
        } else if (v != null) {
            out.add(TextLine(Measure.formatInches(v), main))
            Measure.formatFeetInches(v)?.let { out.add(TextLine("($it)", main * 0.6f)) }
        }
        if (m.note.isNotBlank()) {
            val size = if (m.shape == Shape.TEXT) main * 0.85f else main * 0.7f
            m.note.trim().lines().forEach { out.add(TextLine(it, size)) }
        }
        if (out.isEmpty() && selected && m.shape == Shape.TEXT) out.add(TextLine("Text", main * 0.85f))
        return out
    }

    private fun blockSize(ls: List<TextLine>): Pair<Float, Float> {
        var w = 0f
        var h = 0f
        for (l in ls) {
            fill.textSize = l.size
            w = max(w, fill.measureText(l.text))
            h += l.size * 1.15f
        }
        return w to h
    }

    /** Where a mark's label sits, or null if it has no label. */
    @Synchronized
    fun labelBounds(doc: PhotoDoc, m: Mark, selected: Boolean = false): RectF? {
        val u = unit(doc)
        val ls = lines(m, u, selected)
        if (ls.isEmpty()) return null
        val (w, h) = blockSize(ls)
        val gap = 10f * u
        val cx: Float
        val cy: Float
        when (m.shape) {
            Shape.TEXT -> { cx = m.x1; cy = m.y1 }
            Shape.BOX -> {
                val top = min(m.y1, m.y2)
                cx = (m.x1 + m.x2) / 2
                // Above the box, or just inside its top edge if there is no room above.
                cy = if (top - gap - h >= 0) top - gap - h / 2 else top + gap + h / 2
            }
            Shape.LINE -> {
                val mx = (m.x1 + m.x2) / 2
                val my = (m.y1 + m.y2) / 2
                val dx = m.x2 - m.x1
                val dy = m.y2 - m.y1
                val len = max(hypot(dx, dy), 1f)
                // Unit normal, pointing up (or right for a vertical line).
                var nx = -dy / len
                var ny = dx / len
                if (ny > 0 || (abs(ny) < 1e-3f && nx < 0)) { nx = -nx; ny = -ny }
                // Push the label off the line far enough that its box clears it.
                val off = gap + abs(nx) * w / 2 + abs(ny) * h / 2
                cx = mx + nx * off
                cy = my + ny * off
            }
        }
        return RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
    }

    /** Draws all marks. [selectedId] gets drag handles of [handleRadius] image px. */
    @Synchronized
    fun draw(c: Canvas, doc: PhotoDoc, selectedId: String? = null, handleRadius: Float = 0f) {
        val u = unit(doc)
        for (m in doc.marks) {
            val sel = m.id == selectedId
            drawShape(c, m, u)
            drawLabel(c, doc, m, u, sel)
            if (sel) drawHandles(c, doc, m, u, handleRadius)
        }
    }

    private fun drawShape(c: Canvas, m: Mark, u: Float) {
        if (m.shape == Shape.TEXT) return
        val w = 4f * u
        for (pass in 0..1) {
            stroke.color = if (pass == 0) haloColor(m.color) else m.color
            stroke.strokeWidth = if (pass == 0) w + 3f * u else w
            if (m.shape == Shape.BOX) {
                c.drawRect(min(m.x1, m.x2), min(m.y1, m.y2), max(m.x1, m.x2), max(m.y1, m.y2), stroke)
            } else {
                c.drawLine(m.x1, m.y1, m.x2, m.y2, stroke)
                // End ticks, square to the line.
                val dx = m.x2 - m.x1
                val dy = m.y2 - m.y1
                val len = max(hypot(dx, dy), 1f)
                val tx = -dy / len * 14f * u
                val ty = dx / len * 14f * u
                c.drawLine(m.x1 - tx, m.y1 - ty, m.x1 + tx, m.y1 + ty, stroke)
                c.drawLine(m.x2 - tx, m.y2 - ty, m.x2 + tx, m.y2 + ty, stroke)
            }
        }
    }

    private fun drawLabel(c: Canvas, doc: PhotoDoc, m: Mark, u: Float, sel: Boolean) {
        val ls = lines(m, u, sel)
        val r = labelBounds(doc, m, sel) ?: return
        fill.color = m.color
        halo.color = haloColor(m.color)
        var y = r.top
        for (l in ls) {
            y += l.size * 1.15f
            val base = y - l.size * 0.25f
            fill.textSize = l.size
            halo.textSize = l.size
            halo.strokeWidth = l.size * 0.16f
            c.drawText(l.text, r.centerX(), base, halo)
            c.drawText(l.text, r.centerX(), base, fill)
        }
    }

    private fun drawHandles(c: Canvas, doc: PhotoDoc, m: Mark, u: Float, r: Float) {
        handleEdge.strokeWidth = r * 0.25f
        when (m.shape) {
            Shape.LINE -> handlePoints(m).forEach { (x, y) ->
                c.drawCircle(x, y, r, handleFill); c.drawCircle(x, y, r, handleEdge)
            }
            Shape.BOX -> handlePoints(m).forEach { (x, y) ->
                c.drawCircle(x, y, r, handleFill); c.drawCircle(x, y, r, handleEdge)
            }
            Shape.TEXT -> labelBounds(doc, m, true)?.let { b ->
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = 2f * u
                    pathEffect = DashPathEffect(floatArrayOf(10f * u, 8f * u), 0f)
                }
                b.inset(-8f * u, -8f * u)
                c.drawRect(b, p)
            }
        }
    }

    /** Drag points: line ends, or the four box corners (index 0..3: x1y1, x2y1, x2y2, x1y2). */
    fun handlePoints(m: Mark): List<Pair<Float, Float>> = when (m.shape) {
        Shape.LINE -> listOf(m.x1 to m.y1, m.x2 to m.y2)
        Shape.BOX -> listOf(m.x1 to m.y1, m.x2 to m.y1, m.x2 to m.y2, m.x1 to m.y2)
        Shape.TEXT -> emptyList()
    }
}
