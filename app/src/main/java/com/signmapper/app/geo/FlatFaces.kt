package com.signmapper.app.geo

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Flat Surface mode (DECISIONS.md, 2026-12-11): keep only the room's right-angle faces (walls,
 * floor, ceiling), snap points onto them and drop everything else. Pure Kotlin, no Android.
 *
 * World y is up (ARCore). Walls are found along the two floor axes after turning to the wall
 * direction; floor and ceiling are the lowest and highest wide horizontal faces. A point goes to
 * the nearest face within that face's own smear; only densely measured patches of a face are kept,
 * so openings (doors, windows) stay open.
 */
object FlatFaces {
    /** [axis]: 0 = across the first wall direction, 1 = height, 2 = across the second. */
    class Face(val axis: Int, val offset: Float, val smear: Float)

    class Result(val points: FloatArray, val colors: IntArray?, val faces: List<Face>, val angleDeg: Int)

    private const val WALL_HEIGHT = 2.0f
    private const val WALL_WIDTH = 1.5f
    private const val SLAB_WIDTH = 1.5f
    private const val BAND = 0.12f      // points this close to a peak are measured for the face
    private const val MIN_SMEAR = 0.05f
    private const val CELL = 0.10f      // density check on the face
    private const val MIN_IN_CELL = 4

    fun snap(points: FloatArray, colors: IntArray?): Result {
        val n = points.size / 3
        if (n == 0) return Result(FloatArray(0), colors?.let { IntArray(0) }, emptyList(), 0)
        val deg = wallAngle(points)
        val a = Math.toRadians(deg.toDouble())
        val c = cos(a).toFloat(); val s = sin(a).toFloat()
        // Room coordinates: q[0] = u, q[1] = y, q[2] = w.
        val q = Array(3) { FloatArray(n) }
        for (i in 0 until n) {
            val x = points[i * 3]; val z = points[i * 3 + 2]
            q[0][i] = x * c + z * s
            q[1][i] = points[i * 3 + 1]
            q[2][i] = -x * s + z * c
        }
        val faces = ArrayList<Face>()
        faces += findFaces(q, 0, n).filter { wide(q, it, 1, WALL_HEIGHT) && wide(q, it, 2, WALL_WIDTH) }
        faces += findFaces(q, 2, n).filter { wide(q, it, 1, WALL_HEIGHT) && wide(q, it, 0, WALL_WIDTH) }
        val slabs = findFaces(q, 1, n).filter { wide(q, it, 0, SLAB_WIDTH) && wide(q, it, 2, SLAB_WIDTH) }
            .sortedBy { it.offset }
        if (slabs.isNotEmpty()) {
            faces += slabs.first()
            if (slabs.size > 1 && slabs.last().offset - slabs.first().offset > SLAB_WIDTH) faces += slabs.last()
        }

        // Nearest face (relative to its smear) for each point.
        val faceOf = IntArray(n) { -1 }
        for (i in 0 until n) {
            var best = 1f
            for ((f, face) in faces.withIndex()) {
                val d = abs(q[face.axis][i] - face.offset) / face.smear
                if (d <= best) { best = d; faceOf[i] = f }
            }
        }
        // Dense patches only.
        val counts = HashMap<Long, Int>()
        fun key(i: Int): Long {
            val face = faces[faceOf[i]]
            val (p, r) = others(face.axis)
            val cp = floor(q[p][i] / CELL).toLong() and 0xFFFFF
            val cr = floor(q[r][i] / CELL).toLong() and 0xFFFFF
            return (faceOf[i].toLong() shl 40) or (cp shl 20) or cr
        }
        for (i in 0 until n) if (faceOf[i] >= 0) counts.merge(key(i), 1, Int::plus)
        val keep = BooleanArray(n) { faceOf[it] >= 0 && (counts[key(it)] ?: 0) >= MIN_IN_CELL }

        val m = keep.count { it }
        val out = FloatArray(m * 3)
        val outColors = colors?.let { IntArray(m) }
        var k = 0
        for (i in 0 until n) {
            if (!keep[i]) continue
            val face = faces[faceOf[i]]
            q[face.axis][i] = face.offset
            val u = q[0][i]; val w = q[2][i]
            out[k * 3] = u * c - w * s
            out[k * 3 + 1] = q[1][i]
            out[k * 3 + 2] = u * s + w * c
            if (outColors != null) outColors[k] = colors[i]
            k++
        }
        return Result(out, outColors, faces, deg)
    }

    private fun others(axis: Int) = when (axis) { 0 -> 1 to 2; 1 -> 0 to 2; else -> 0 to 1 }

    /** Turn (0..89 degrees) where points pile up most sharply along both floor axes. */
    fun wallAngle(points: FloatArray): Int {
        val n = points.size / 3
        val step = maxOf(1, n / 50_000)
        var bestDeg = 0
        var bestScore = -1.0
        for (deg in 0 until 90) {
            val a = Math.toRadians(deg.toDouble())
            val c = cos(a).toFloat(); val s = sin(a).toFloat()
            val hu = HashMap<Int, Int>(); val hw = HashMap<Int, Int>()
            var i = 0
            while (i < n) {
                val x = points[i * 3]; val z = points[i * 3 + 2]
                hu.merge(floor((x * c + z * s) / 0.05f).toInt(), 1, Int::plus)
                hw.merge(floor((-x * s + z * c) / 0.05f).toInt(), 1, Int::plus)
                i += step
            }
            val score = hu.values.sumOf { it.toDouble() * it } + hw.values.sumOf { it.toDouble() * it }
            if (score > bestScore) { bestScore = score; bestDeg = deg }
        }
        return bestDeg
    }

    /** Peaks of the point counts along [axis] (1 cm bins, smoothed over 5 cm, 30 cm apart). */
    private fun findFaces(q: Array<FloatArray>, axis: Int, n: Int): List<Face> {
        val v = q[axis]
        val lo = v.min(); val hi = v.max()
        val bins = ((hi - lo) / 0.01f).toInt() + 1
        if (bins > 20_000 || bins < 3) return emptyList()
        val h = IntArray(bins)
        for (x in v) h[((x - lo) / 0.01f).toInt()]++
        val sm = IntArray(bins) { b -> (maxOf(0, b - 2)..minOf(bins - 1, b + 2)).sumOf { h[it] } }
        val minCount = maxOf(100, n / 200)
        val faces = ArrayList<Face>()
        for (b in 0 until bins) {
            if (sm[b] < minCount / 4) continue
            var isMax = true
            for (o in maxOf(0, b - 15)..minOf(bins - 1, b + 15)) {
                if (sm[o] > sm[b] || (sm[o] == sm[b] && o < b)) { isMax = false; break }
            }
            if (!isMax) continue
            // A face stands out: at least 3 times the counts 20–50 cm to either side (floors and
            // ceilings spread evenly along the wall axes; that plateau is not a wall).
            fun around(from: Int, to: Int): Double {
                val r = maxOf(0, from)..minOf(bins - 1, to)
                return if (r.isEmpty()) 0.0 else r.sumOf { sm[it] }.toDouble() / r.count()
            }
            if (sm[b] < 3 * maxOf(around(b - 50, b - 20), around(b + 20, b + 50))) continue
            val peak = lo + (b + 0.5f) * 0.01f
            val near = ArrayList<Float>()
            for (x in v) if (abs(x - peak) <= BAND) near += x
            if (near.size < minCount) continue
            near.sort()
            val mid = near[near.size / 2]
            val dev = near.map { abs(it - mid) }.sorted()
            val smear = (1.4826f * dev[dev.size / 2] * 2f).coerceIn(MIN_SMEAR, BAND)
            faces += Face(axis, mid, smear)
        }
        return faces
    }

    /** Whether the points on [face] span at least [min] metres along [along] (2nd–98th percentile). */
    private fun wide(q: Array<FloatArray>, face: Face, along: Int, min: Float): Boolean {
        val vals = ArrayList<Float>()
        val v = q[face.axis]
        for (i in v.indices) if (abs(v[i] - face.offset) <= face.smear) vals += q[along][i]
        if (vals.size < 10) return false
        vals.sort()
        return vals[vals.size * 98 / 100] - vals[vals.size * 2 / 100] >= min
    }
}
