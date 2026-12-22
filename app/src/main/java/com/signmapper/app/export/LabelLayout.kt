package com.signmapper.app.export

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Places photo mark labels so they don't cover each other or other marks: each label tries spots
 * near its mark (beside a line at several points along it, round a box, further out), at full size
 * and smaller, and takes the one with the least overlap. A label put away from its mark gets a
 * leader line back to it. Text marks stay where they were put and are placed first.
 *
 * Pure (no Android), so the phone's editor, its exported pictures and the shared web page
 * (assets/photo/photo.html, a JavaScript copy of this) lay labels out the same way.
 */
object LabelLayout {
    enum class Kind { LINE, BOX, TEXT }

    /** A mark's shape (image pixels) and its label's full size; w = 0 for no label. */
    class Item(
        val kind: Kind,
        val x1: Float, val y1: Float, val x2: Float, val y2: Float,
        val w: Float, val h: Float,
    )

    /** A placed label: its box, how much it was shrunk, and the leader's mark end (null: none). */
    class Placed(
        val left: Float, val top: Float, val right: Float, val bottom: Float,
        val scale: Float,
        val leaderX: Float?, val leaderY: Float?,
    ) {
        val cx get() = (left + right) / 2
        val cy get() = (top + bottom) / 2
    }

    /** Sizes tried, largest first. */
    val SCALES = floatArrayOf(1f, 0.8f, 0.65f)

    private class Cand(val cx: Float, val cy: Float, val ax: Float, val ay: Float, val penalty: Float)

    /** Labels for [items] (same order; null where there's no label) on a [width] × [height] photo. */
    fun layout(items: List<Item>, width: Float, height: Float, gap: Float): List<Placed?> {
        val out = arrayOfNulls<Placed>(items.size)
        val placed = ArrayList<Placed>()
        val segs = items.map { segments(it) }
        // Text marks first, where they were put.
        for ((i, it) in items.withIndex()) {
            if (it.kind != Kind.TEXT || it.w <= 0f) continue
            val p = Placed(it.x1 - it.w / 2, it.y1 - it.h / 2, it.x1 + it.w / 2, it.y1 + it.h / 2, 1f, null, null)
            out[i] = p
            placed.add(p)
        }
        for ((i, it) in items.withIndex()) {
            if (it.kind == Kind.TEXT || it.w <= 0f) continue
            var best: Placed? = null
            var bestCost = Float.MAX_VALUE
            for (s in SCALES) {
                val w = it.w * s
                val h = it.h * s
                val shrink = (1f - s) * 30f
                for (c in candidates(it, w, h, gap)) {
                    val base = c.penalty + shrink
                    if (base >= bestCost) continue
                    val l = c.cx - w / 2
                    val t = c.cy - h / 2
                    val dist = rectDist(l, t, l + w, t + h, c.ax, c.ay)
                    val far = dist > gap * 1.6f
                    var cost = base + conflicts(l, t, l + w, t + h, i, placed, segs, width, height)
                    // A leader: short, and not through other labels.
                    if (far && cost < bestCost) {
                        val sx = c.ax.coerceIn(l, l + w)
                        val sy = c.ay.coerceIn(t, t + h)
                        cost += dist / h * 2f
                        val leader = floatArrayOf(sx, sy, c.ax, c.ay)
                        for (p in placed) if (segmentHitsRect(leader, p.left, p.top, p.right, p.bottom)) cost += 20f
                    }
                    if (cost < bestCost) {
                        bestCost = cost
                        best = Placed(l, t, l + w, t + h, s, if (far) c.ax else null, if (far) c.ay else null)
                    }
                }
            }
            out[i] = best
            best?.let { placed.add(it) }
        }
        return out.toList()
    }

    /** What a label at this box runs into: other labels, marks, the photo's edges. */
    private fun conflicts(
        l: Float, t: Float, r: Float, b: Float, self: Int,
        placed: List<Placed>, segs: List<List<FloatArray>>, width: Float, height: Float,
    ): Float {
        val area = max((r - l) * (b - t), 1e-3f)
        var cost = 0f
        val inside = max(0f, min(r, width) - max(l, 0f)) * max(0f, min(b, height) - max(t, 0f))
        cost += (1f - inside / area) * 200f
        for (p in placed) {
            val ix = min(r, p.right) - max(l, p.left)
            val iy = min(b, p.bottom) - max(t, p.top)
            if (ix > 0 && iy > 0) cost += 60f + ix * iy / area * 300f
        }
        // Shrunk a little: a label just touching a line is fine.
        val m = min(r - l, b - t) * 0.1f
        for ((j, ss) in segs.withIndex()) {
            for (s in ss) {
                if (segmentHitsRect(s, l + m, t + m, r - m, b - m)) cost += if (j == self) 40f else 25f
            }
        }
        return cost
    }

    /** Spots to try for a label of [w] × [h], with a penalty for being further from the best one. */
    private fun candidates(it: Item, w: Float, h: Float, gap: Float): List<Cand> {
        val out = ArrayList<Cand>()
        when (it.kind) {
            Kind.LINE -> {
                val dx = it.x2 - it.x1
                val dy = it.y2 - it.y1
                val len = max(hypot(dx, dy), 1f)
                // Unit normal, pointing up (or right for a vertical line).
                var nx = -dy / len
                var ny = dx / len
                if (ny > 0 || (abs(ny) < 1e-3f && nx < 0)) { nx = -nx; ny = -ny }
                val reach = abs(nx) * w / 2 + abs(ny) * h / 2
                val step = abs(nx) * w + abs(ny) * h + gap
                for (t in floatArrayOf(0.5f, 0.35f, 0.65f, 0.2f, 0.8f)) {
                    val ax = it.x1 + dx * t
                    val ay = it.y1 + dy * t
                    for (side in 0..1) {
                        val sgn = if (side == 0) 1f else -1f
                        for (level in 0..3) {
                            val off = gap + reach + level * step
                            out.add(Cand(ax + sgn * nx * off, ay + sgn * ny * off, ax, ay, abs(t - 0.5f) * 8f + side * 2f + level * 6f))
                        }
                    }
                }
                ring(out, it.x1 + dx / 2, it.y1 + dy / 2, w, h, gap, 10f)
            }
            Kind.BOX -> {
                val l = min(it.x1, it.x2)
                val r = max(it.x1, it.x2)
                val t = min(it.y1, it.y2)
                val b = max(it.y1, it.y2)
                val cx = (l + r) / 2
                val cy = (t + b) / 2
                for (level in 0..3) {
                    val up = t - gap - h / 2 - level * (h + gap)
                    val down = b + gap + h / 2 + level * (h + gap)
                    val p = level * 6f
                    out.add(Cand(cx, up, cx, t, p))
                    out.add(Cand(l + w / 2, up, l + w / 2, t, p + 2f))
                    out.add(Cand(r - w / 2, up, r - w / 2, t, p + 2f))
                    out.add(Cand(cx, down, cx, b, p + 1f))
                }
                out.add(Cand(cx, t + gap + h / 2, cx, t, 2f))
                out.add(Cand(cx, b - gap - h / 2, cx, b, 3f))
                out.add(Cand(l - gap - w / 2, cy, l, cy, 3f))
                out.add(Cand(r + gap + w / 2, cy, r, cy, 3f))
                ring(out, cx, t, w, h, gap, 12f)
            }
            Kind.TEXT -> {}
        }
        return out
    }

    /** Further-out spots all round ([ax], [ay]), with a leader back. */
    private fun ring(out: MutableList<Cand>, ax: Float, ay: Float, w: Float, h: Float, gap: Float, base: Float) {
        val dirs = arrayOf(floatArrayOf(0f, -1f), floatArrayOf(1f, -1f), floatArrayOf(1f, 0f), floatArrayOf(1f, 1f),
            floatArrayOf(0f, 1f), floatArrayOf(-1f, 1f), floatArrayOf(-1f, 0f), floatArrayOf(-1f, -1f))
        for (k in 1..4) {
            for ((d, v) in dirs.withIndex()) {
                val ox = v[0] * (w / 2 + gap + k * h * 1.4f)
                val oy = v[1] * (h / 2 + gap + k * h * 1.4f)
                out.add(Cand(ax + ox, ay + oy, ax, ay, base + k * 6f + (d % 2) * 1f))
            }
        }
    }

    private fun segments(it: Item): List<FloatArray> = when (it.kind) {
        Kind.LINE -> listOf(floatArrayOf(it.x1, it.y1, it.x2, it.y2))
        Kind.BOX -> listOf(
            floatArrayOf(it.x1, it.y1, it.x2, it.y1), floatArrayOf(it.x2, it.y1, it.x2, it.y2),
            floatArrayOf(it.x2, it.y2, it.x1, it.y2), floatArrayOf(it.x1, it.y2, it.x1, it.y1),
        )
        Kind.TEXT -> emptyList()
    }

    /** Whether segment [s] (x1, y1, x2, y2) passes through the box (Liang–Barsky clipping). */
    fun segmentHitsRect(s: FloatArray, l: Float, t: Float, r: Float, b: Float): Boolean {
        if (r <= l || b <= t) return false
        var lo = 0f
        var hi = 1f
        val dx = s[2] - s[0]
        val dy = s[3] - s[1]
        val p = floatArrayOf(-dx, dx, -dy, dy)
        val q = floatArrayOf(s[0] - l, r - s[0], s[1] - t, b - s[1])
        for (k in 0..3) {
            if (p[k] == 0f) {
                if (q[k] < 0) return false
            } else {
                val u = q[k] / p[k]
                if (p[k] < 0) lo = max(lo, u) else hi = min(hi, u)
                if (lo > hi) return false
            }
        }
        return true
    }

    private fun rectDist(l: Float, t: Float, r: Float, b: Float, x: Float, y: Float): Float {
        val dx = max(max(l - x, 0f), x - r)
        val dy = max(max(t - y, 0f), y - b)
        return hypot(dx, dy)
    }

    /** Where a leader leaves the label: the point of its box nearest the mark end. */
    fun leaderStart(p: Placed): Pair<Float, Float>? {
        val x = p.leaderX ?: return null
        val y = p.leaderY ?: return null
        return x.coerceIn(p.left, p.right) to y.coerceIn(p.top, p.bottom)
    }
}
