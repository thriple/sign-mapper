package com.signmapper.app.geo

import kotlin.math.floor

/**
 * How sure the phone's depth is, area by area, while scanning: every depth sample (sure or not)
 * is counted in 20 cm cells. Drives the points' colour ([share]: red where little of the depth is
 * sure, green where most is) and the warning triangles ([warnings]) on the worst spots: a cell
 * with almost no sure depth, seen unsure in many frames, inside solid surface (gaps, not edges).
 * Rules tuned by replaying the user's desk, corner and outdoor scans (DECISIONS.md 2026-12-16).
 * Pure Kotlin; thread-safe.
 */
class ConfidenceGrid(private val cell: Float = 0.2f) {
    private class Cell(val ix: Int, val iy: Int, val iz: Int) {
        var sure = 0
        var unsure = 0
        var unsureFrames = 0
        var lastFrame = -1
        var firstT = -1f
        var state = WAITING
        var lookS = 0f
        var close = false
        var preview: FloatArray? = null // a few unsure samples, for drawing only
        var previewN = 0
    }

    /** Goes up whenever a depth frame was added (the drawn cloud is redone then). */
    @Volatile var version = 0
        private set

    private val cells = HashMap<Long, Cell>()
    private val touched = HashSet<Cell>()
    /** Cells showing a triangle now, kept as they change, so [warnings] doesn't walk every cell. */
    private val warned = LinkedHashSet<Cell>()
    private val clearedAt = ArrayList<FloatArray>() // x, y, z, scan time: triangles just cleared
    private var frame = 0

    /** One depth sample at world (x, y, z), [d] metres from the camera, at scan time [t]. */
    @Synchronized
    fun add(x: Float, y: Float, z: Float, sure: Boolean, d: Float, t: Float) {
        val ix = floor(x / cell).toInt(); val iy = floor(y / cell).toInt(); val iz = floor(z / cell).toInt()
        val c = cells.getOrPut(key(ix, iy, iz)) { Cell(ix, iy, iz).also { it.firstT = t } }
        if (sure) {
            c.sure++
        } else {
            c.unsure++
            if (c.lastFrame != frame) { c.lastFrame = frame; c.unsureFrames++ }
            // Keep up to PREVIEW samples per cell, newest replacing oldest.
            val p = c.preview ?: FloatArray(PREVIEW * 3).also { c.preview = it }
            val k = (c.previewN % PREVIEW) * 3
            p[k] = x; p[k + 1] = y; p[k + 2] = z
            c.previewN++
        }
        if (d < NEAR_M) c.close = true
        touched += c
    }

    /** After a depth frame's samples: updates the triangles of the cells it touched; [dt] s since the last. */
    @Synchronized
    fun endFrame(t: Float, dt: Float) {
        for (c in touched) {
            when (c.state) {
                WAITING -> if (c.unsureFrames >= MIN_FRAMES && t - c.firstT >= 1f && c.sure < MAX_SURE && solidNeighbours(c) >= MIN_SOLID) c.state = WARN
                WARN -> when {
                    c.sure >= 2 * MAX_SURE -> { // rescanned it: enough sure depth now
                        c.state = CLEARED
                        clearedAt += floatArrayOf((c.ix + 0.5f) * cell, (c.iy + 0.5f) * cell, (c.iz + 0.5f) * cell, t)
                    }
                    c.close -> {
                        c.lookS += dt
                        // Looked at up close for 3 s without getting better: glass, black, shiny.
                        // Nothing more to gain, so stop nagging.
                        if (c.lookS >= LOOK_S) c.state = GAVE_UP
                    }
                }
            }
            c.close = false
            if (c.state == WARN) warned += c else warned -= c
        }
        touched.clear()
        frame++
        version++
    }

    private fun solidNeighbours(c: Cell): Int {
        var n = 0
        for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
            if (dx == 0 && dy == 0 && dz == 0) continue
            val o = cells[key(c.ix + dx, c.iy + dy, c.iz + dz)] ?: continue
            if (o.sure >= SOLID_SURE) n++
        }
        return n
    }

    /** Share of the depth at (x, y, z)'s cell that was sure (0 to 1), or -1 with none yet. */
    @Synchronized
    fun share(x: Float, y: Float, z: Float): Float {
        val c = cells[key(floor(x / cell).toInt(), floor(y / cell).toInt(), floor(z / cell).toInt())] ?: return -1f
        val total = c.sure + c.unsure
        return if (total == 0) -1f else c.sure.toFloat() / total
    }

    /**
     * Heatmap colours (ARGB, [color]) for [n] points (x, y, z triples in [xyz]). Locks a chunk at a
     * time: with hundreds of thousands of points one lock held tens of ms, and the scan screen's
     * per-frame calls ([warnings], [justCleared]) waited for it, so long scans stuttered more and more.
     */
    fun colors(xyz: FloatArray, n: Int): IntArray {
        val out = IntArray(n)
        var start = 0
        while (start < n) {
            val end = minOf(n, start + CHUNK)
            synchronized(this) {
                for (i in start until end) {
                    val c = cells[key(floor(xyz[i * 3] / cell).toInt(), floor(xyz[i * 3 + 1] / cell).toInt(), floor(xyz[i * 3 + 2] / cell).toInt())]
                    val total = (c?.sure ?: 0) + (c?.unsure ?: 0)
                    out[i] = color(if (c == null || total == 0) -1f else c.sure.toFloat() / total)
                }
            }
            start = end
        }
        return out
    }

    /**
     * Points to draw (not keep) where the depth is mostly unsure: up to [PREVIEW] unsure samples from
     * each cell under 45% sure that was unsure in 3+ frames, with its heatmap colour.
     */
    @Synchronized
    fun preview(): Pair<FloatArray, IntArray> {
        // Plain arrays, grown as needed (boxed lists made garbage for every sample).
        var xyz = FloatArray(3 * 1024)
        var argb = IntArray(1024)
        var n = 0
        for (c in cells.values) {
            val p = c.preview ?: continue
            val share = c.sure.toFloat() / (c.sure + c.unsure)
            if (share >= 0.45f || c.unsureFrames < 3) continue
            val color = color(share)
            for (i in 0 until minOf(c.previewN, PREVIEW)) {
                if (n == argb.size) { argb = argb.copyOf(n * 2); xyz = xyz.copyOf(n * 6) }
                xyz[n * 3] = p[i * 3]; xyz[n * 3 + 1] = p[i * 3 + 1]; xyz[n * 3 + 2] = p[i * 3 + 2]
                argb[n++] = color
            }
        }
        return xyz.copyOf(n * 3) to argb.copyOf(n)
    }

    /**
     * Triangles cleared within [window] s before scan time [t]: x, y, z and age (s), four floats each,
     * for the short green pop that rewards rescanning a spot.
     */
    @Synchronized
    fun justCleared(t: Float, window: Float = POP_S): FloatArray {
        clearedAt.removeAll { t - it[3] > window }
        val out = FloatArray(clearedAt.size * 4)
        for ((i, c) in clearedAt.withIndex()) { out[i * 4] = c[0]; out[i * 4 + 1] = c[1]; out[i * 4 + 2] = c[2]; out[i * 4 + 3] = t - c[3] }
        return out
    }

    /** Centres (x, y, z triples) of the cells showing a warning triangle now. */
    @Synchronized
    fun warnings(): FloatArray {
        val out = FloatArray(warned.size * 3)
        var i = 0
        for (c in warned) {
            out[i++] = (c.ix + 0.5f) * cell; out[i++] = (c.iy + 0.5f) * cell; out[i++] = (c.iz + 0.5f) * cell
        }
        return out
    }

    private fun key(ix: Int, iy: Int, iz: Int): Long {
        val off = 1 shl 20
        return ((ix + off).toLong() and 0x1FFFFF shl 42) or ((iy + off).toLong() and 0x1FFFFF shl 21) or ((iz + off).toLong() and 0x1FFFFF)
    }

    companion object {
        private const val WAITING = 0
        private const val WARN = 1
        private const val CLEARED = 2
        private const val GAVE_UP = 3
        const val MIN_FRAMES = 25   // unsure in at least this many depth frames (~6-12 s of looking)
        const val MAX_SURE = 10     // ...with fewer sure samples than this
        const val MIN_SOLID = 12    // ...and at least 12 of its 26 neighbours solid (a gap, not an edge)
        const val SOLID_SURE = 20
        const val NEAR_M = 1.5f
        const val LOOK_S = 3f
        const val PREVIEW = 6
        const val POP_S = 0.6f
        private const val CHUNK = 16_384

        /** Heatmap colour (ARGB) for a [share] of sure depth: red under 10%, yellow ~25%, green from 45%. */
        fun color(share: Float): Int {
            if (share < 0f) return 0xFF00E5FF.toInt() // no depth here yet (feature points): the old cyan
            val s = ((share - 0.10f) / 0.35f).coerceIn(0f, 1f)
            val r = if (s < 0.5f) 255 else (255 * (1f - s) * 2f).toInt()
            val g = if (s < 0.5f) (255 * s * 2f).toInt() else 230
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or 40
        }
    }
}
