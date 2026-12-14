package com.signmapper.app.geo

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** A grey image, one byte (0–255) per pixel, row by row. */
class Gray(val width: Int, val height: Int, val px: ByteArray) {
    fun at(x: Int, y: Int) = px[y * width + x].toInt() and 0xFF
}

/** A corner with its 256-bit descriptor (rotation-aware BRIEF, as ORB). */
class Feature(val x: Float, val y: Float, val bits: LongArray)

/**
 * Image features for recognising a place seen earlier in a scan: FAST corners, oriented by their
 * brightness centroid, with ORB-style binary descriptors, and matching between two images.
 * Pure Kotlin, no Android.
 */
object Orb {
    private const val PATCH = 15 // half size of the 31×31 patch
    private const val FAST_T = 20

    // 256 point pairs in the patch, fixed (seeded) so every image uses the same ones.
    private val pairs: IntArray = run {
        val r = java.util.Random(0x4D454D41)
        IntArray(256 * 4) {
            var v: Int
            do { v = (r.nextGaussian() * PATCH / 2.0).roundToInt() } while (abs(v) > PATCH - 2)
            v
        }
    }

    // FAST's circle of 16 pixels at radius 3.
    private val cx = intArrayOf(0, 1, 2, 3, 3, 3, 2, 1, 0, -1, -2, -3, -3, -3, -2, -1)
    private val cy = intArrayOf(-3, -3, -2, -1, 0, 1, 2, 3, 3, 3, 2, 1, 0, -1, -2, -3)

    /** Up to [max] features, spread over the image (best per cell of a coarse grid). */
    fun detect(img: Gray, max: Int = 500): List<Feature> {
        val w = img.width; val h = img.height
        val b = PATCH + 3
        if (w <= 2 * b || h <= 2 * b) return emptyList()
        val score = FloatArray(w * h)
        val ring = IntArray(16)
        for (y in b until h - b) for (x in b until w - b) {
            val p = img.at(x, y)
            for (k in 0..15) ring[k] = img.at(x + cx[k], y + cy[k])
            // Quick reject: at least three of the four compass points must differ.
            var quick = 0
            for (k in intArrayOf(0, 4, 8, 12)) if (abs(ring[k] - p) > FAST_T) quick++
            if (quick < 3) continue
            var best = 0
            for (sign in intArrayOf(1, -1)) {
                var run = 0
                var sum = 0
                var bestSum = 0
                for (k in 0 until 16 + 9) {
                    val d = sign * (ring[k % 16] - p)
                    if (d > FAST_T) { run++; sum += d - FAST_T; if (run >= 9) bestSum = maxOf(bestSum, sum) } else { run = 0; sum = 0 }
                }
                best = maxOf(best, bestSum)
            }
            if (best > 0) score[y * w + x] = best.toFloat()
        }
        // Local maxima, then the best few per grid cell.
        val cell = maxOf(16, (kotlin.math.sqrt((w * h).toDouble() / max) * 1.4).toInt())
        val gw = (w + cell - 1) / cell
        val cells = HashMap<Int, MutableList<Int>>()
        for (y in b until h - b) for (x in b until w - b) {
            val i = y * w + x
            val s = score[i]
            if (s == 0f) continue
            var peak = true
            loop@ for (dy in -1..1) for (dx in -1..1) {
                if ((dx != 0 || dy != 0) && score[i + dy * w + dx] > s) { peak = false; break@loop }
            }
            if (peak) cells.getOrPut((y / cell) * gw + x / cell) { ArrayList() }.add(i)
        }
        val perCell = maxOf(1, max / maxOf(1, cells.size) + 1)
        val chosen = cells.values.flatMap { list -> list.sortedByDescending { score[it] }.take(perCell) }
            .sortedByDescending { score[it] }.take(max)
        val smooth = blur(img)
        return chosen.map { i -> describe(smooth, i % w, i / w) }
    }

    private fun describe(img: Gray, x: Int, y: Int): Feature {
        // Orientation from the patch's brightness centroid.
        var m10 = 0.0; var m01 = 0.0
        for (dy in -PATCH..PATCH) for (dx in -PATCH..PATCH) {
            if (dx * dx + dy * dy > PATCH * PATCH) continue
            val v = img.at(x + dx, y + dy)
            m10 += dx * v; m01 += dy * v
        }
        val a = atan2(m01, m10)
        val c = cos(a); val s = sin(a)
        val bits = LongArray(4)
        for (k in 0 until 256) {
            val x1 = pairs[k * 4]; val y1 = pairs[k * 4 + 1]; val x2 = pairs[k * 4 + 2]; val y2 = pairs[k * 4 + 3]
            val ax = x + (c * x1 - s * y1).roundToInt(); val ay = y + (s * x1 + c * y1).roundToInt()
            val bx = x + (c * x2 - s * y2).roundToInt(); val by = y + (s * x2 + c * y2).roundToInt()
            if (img.at(ax, ay) < img.at(bx, by)) bits[k shr 6] = bits[k shr 6] or (1L shl (k and 63))
        }
        return Feature(x.toFloat(), y.toFloat(), bits)
    }

    /** 5×5 box blur (descriptors compare smoothed pixels, so noise flips fewer bits). */
    private fun blur(img: Gray): Gray {
        val w = img.width; val h = img.height
        val tmp = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0
            for (d in -2..2) s += img.at((x + d).coerceIn(0, w - 1), y)
            tmp[y * w + x] = s
        }
        val out = ByteArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0
            for (d in -2..2) s += tmp[(y + d).coerceIn(0, h - 1) * w + x]
            out[y * w + x] = (s / 25).toByte()
        }
        return Gray(w, h, out)
    }

    fun distance(a: LongArray, b: LongArray): Int =
        java.lang.Long.bitCount(a[0] xor b[0]) + java.lang.Long.bitCount(a[1] xor b[1]) +
            java.lang.Long.bitCount(a[2] xor b[2]) + java.lang.Long.bitCount(a[3] xor b[3])

    /** Matches (index in [a], index in [b]): mutual best, clearly better than the second best. */
    fun match(a: List<Feature>, b: List<Feature>, maxDistance: Int = 64): List<Pair<Int, Int>> {
        if (a.isEmpty() || b.isEmpty()) return emptyList()
        fun best(from: List<Feature>, to: List<Feature>): IntArray = IntArray(from.size) { i ->
            var b1 = Int.MAX_VALUE; var b2 = Int.MAX_VALUE; var bi = -1
            for ((j, f) in to.withIndex()) {
                val d = distance(from[i].bits, f.bits)
                if (d < b1) { b2 = b1; b1 = d; bi = j } else if (d < b2) b2 = d
            }
            if (b1 <= maxDistance && b1 < 0.8 * b2) bi else -1
        }
        val ab = best(a, b)
        val ba = best(b, a)
        return ab.indices.filter { ab[it] >= 0 && ba[ab[it]] == it }.map { it to ab[it] }
    }

    /**
     * A small, normalised thumbnail ([w]×[h] means of the image) for a quick "does this look like
     * that" score between keyframes ([similarity]).
     */
    fun thumb(img: Gray, w: Int = 16, h: Int = 12): FloatArray {
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val x0 = x * img.width / w; val x1 = (x + 1) * img.width / w
            val y0 = y * img.height / h; val y1 = (y + 1) * img.height / h
            var s = 0f; var n = 0
            var yy = y0
            while (yy < y1) { var xx = x0; while (xx < x1) { s += img.at(xx, yy); n++; xx += 2 }; yy += 2 }
            out[y * w + x] = if (n > 0) s / n else 0f
        }
        val mean = out.average().toFloat()
        var sd = 0f
        for (i in out.indices) { out[i] -= mean; sd += out[i] * out[i] }
        val norm = kotlin.math.sqrt(sd).coerceAtLeast(1e-6f)
        for (i in out.indices) out[i] /= norm
        return out
    }

    /** Correlation of two [thumb]s, -1..1. */
    fun similarity(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }
}
