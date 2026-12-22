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
import com.signmapper.app.export.LabelLayout
import com.signmapper.app.measure.Measure
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Draws marks in image pixel coordinates. Used for the editor (with a selection),
 * exported images and thumbnails, so what you see is what gets saved.
 * Sizes scale with the photo, so labels look the same on any resolution, times `k`: the editor
 * passes less than 1 when zoomed in, so labels and lines keep their size on screen and crowded
 * labels come apart. Labels are placed by [LabelLayout] so they don't cover each other.
 */
object MarkRenderer {

    private class TextLine(val text: String, val size: Float, val wrap: Boolean = false)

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

    /** Notes wrap at this many main text sizes wide. */
    const val WRAP = 7f

    /**
     * A mark's label lines before wrapping: text, size in units (a thousandth of the long edge), and
     * whether it wraps (notes) at [WRAP] × 34 units.
     */
    fun labelLines(m: Mark, selected: Boolean = false): List<Triple<String, Float, Boolean>> =
        rawLines(m, 1f, selected).map { Triple(it.text, it.size, it.wrap) }

    /** The label's lines, notes word-wrapped so the label stays compact. */
    private fun lines(m: Mark, u: Float, selected: Boolean): List<TextLine> {
        val max = WRAP * 34f * u
        val out = ArrayList<TextLine>()
        for (l in rawLines(m, u, selected)) {
            fill.textSize = l.size
            if (!l.wrap || fill.measureText(l.text) <= max) { out.add(l); continue }
            var cur = ""
            for (word in l.text.split(' ').filter { it.isNotEmpty() }) {
                val next = if (cur.isEmpty()) word else "$cur $word"
                if (cur.isNotEmpty() && fill.measureText(next) > max) {
                    out.add(TextLine(cur, l.size)); cur = word
                } else cur = next
            }
            if (cur.isNotEmpty()) out.add(TextLine(cur, l.size))
        }
        return out
    }

    private fun rawLines(m: Mark, u: Float, selected: Boolean): List<TextLine> {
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
            m.note.trim().lines().forEach { out.add(TextLine(it, size, wrap = true)) }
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

    private var cacheKey: Any? = null
    private var cache: List<LabelLayout.Placed?> = emptyList()

    /** Every mark's label (same order as `doc.marks`), at zoom factor [k]. */
    @Synchronized
    fun layout(doc: PhotoDoc, selectedId: String? = null, k: Float = 1f): List<LabelLayout.Placed?> {
        val key = Triple(doc, selectedId, k)
        if (key == cacheKey) return cache
        val u = unit(doc) * k
        val items = doc.marks.map { m ->
            val ls = lines(m, u, m.id == selectedId)
            val (w, h) = if (ls.isEmpty()) 0f to 0f else blockSize(ls)
            val kind = when (m.shape) {
                Shape.LINE -> LabelLayout.Kind.LINE
                Shape.BOX -> LabelLayout.Kind.BOX
                Shape.TEXT -> LabelLayout.Kind.TEXT
            }
            LabelLayout.Item(kind, m.x1, m.y1, m.x2, m.y2, w, h)
        }
        cache = LabelLayout.layout(items, doc.width.toFloat(), doc.height.toFloat(), 10f * u)
        cacheKey = key
        return cache
    }

    /** Where a mark's label sits, or null if it has no label. */
    fun labelBounds(doc: PhotoDoc, m: Mark, selectedId: String? = null, k: Float = 1f): RectF? {
        val i = doc.marks.indexOfFirst { it.id == m.id }
        val p = layout(doc, selectedId, k).getOrNull(i) ?: return null
        return RectF(p.left, p.top, p.right, p.bottom)
    }

    /** Draws all marks. [selectedId] gets drag handles of [handleRadius] image px. */
    @Synchronized
    fun draw(c: Canvas, doc: PhotoDoc, selectedId: String? = null, handleRadius: Float = 0f, k: Float = 1f) {
        val u = unit(doc) * k
        val placed = layout(doc, selectedId, k)
        for (m in doc.marks) drawShape(c, m, u)
        // Leaders under the labels, so text stays readable where they cross.
        for ((i, m) in doc.marks.withIndex()) placed[i]?.let { drawLeader(c, m, it, u) }
        for ((i, m) in doc.marks.withIndex()) {
            val sel = m.id == selectedId
            placed[i]?.let { drawLabel(c, m, it, u, sel) }
            if (sel) drawHandles(c, m, placed[i], u, handleRadius)
        }
    }

    private fun drawLeader(c: Canvas, m: Mark, p: LabelLayout.Placed, u: Float) {
        val (sx, sy) = LabelLayout.leaderStart(p) ?: return
        val ex = p.leaderX ?: return
        val ey = p.leaderY ?: return
        for (pass in 0..1) {
            stroke.color = if (pass == 0) haloColor(m.color) else m.color
            stroke.strokeWidth = if (pass == 0) 4.5f * u else 2f * u
            c.drawLine(sx, sy, ex, ey, stroke)
        }
        fill.color = m.color
        c.drawCircle(ex, ey, 4f * u, fill)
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

    private fun drawLabel(c: Canvas, m: Mark, p: LabelLayout.Placed, u: Float, sel: Boolean) {
        val ls = lines(m, u * p.scale, sel)
        fill.color = m.color
        halo.color = haloColor(m.color)
        var y = p.top
        for (l in ls) {
            y += l.size * 1.15f
            val base = y - l.size * 0.25f
            fill.textSize = l.size
            halo.textSize = l.size
            halo.strokeWidth = l.size * 0.16f
            c.drawText(l.text, p.cx, base, halo)
            c.drawText(l.text, p.cx, base, fill)
        }
    }

    private fun drawHandles(c: Canvas, m: Mark, label: LabelLayout.Placed?, u: Float, r: Float) {
        handleEdge.strokeWidth = r * 0.25f
        when (m.shape) {
            Shape.LINE -> handlePoints(m).forEach { (x, y) ->
                c.drawCircle(x, y, r, handleFill); c.drawCircle(x, y, r, handleEdge)
            }
            Shape.BOX -> handlePoints(m).forEach { (x, y) ->
                c.drawCircle(x, y, r, handleFill); c.drawCircle(x, y, r, handleEdge)
            }
            Shape.TEXT -> label?.let { RectF(it.left, it.top, it.right, it.bottom) }?.let { b ->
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
