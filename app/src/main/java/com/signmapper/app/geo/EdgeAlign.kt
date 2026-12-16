package com.signmapper.app.geo

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Nudges keyframe poses so the photos agree, for sharper splats: each keyframe's edges (strong,
 * thinned brightness changes in the photo), lifted to 3D with its own depth, are projected into its
 * time neighbours and pulled onto the edges there. Each keyframe gets a small turn and shift of its
 * own (all six directions; the refined pose is the starting point and is held to within about 0.5°
 * and 1 cm), and keeps it only when that is clearly better:
 * - at most 1° and 3 cm,
 * - and edges land at least 5% closer on two thirds of its neighbours, each checked on its own.
 * Two rounds. Points, pins and markers don't move; only the keyframes splats train from.
 * Tested on desk and corner scans (DECISIONS.md 2026-12-16). Pure Kotlin.
 */
object EdgeAlign {
    class Result(
        /** Pose of every view, in input order (unchanged where not moved). */
        val poses: List<FloatArray>,
        val moved: Int,
        val tried: Int,
    )

    private const val NEIGHBOURS = 3
    private const val ROUNDS = 2
    private const val MAX_TURN = 1.0 // degrees
    private const val MAX_SHIFT = 0.03 // metres
    private const val MIN_POINTS = 300
    private val PRIOR_TURN = Math.toRadians(0.5)
    private const val PRIOR_SHIFT = 0.01

    /** [views]: keyframes in time order, each with its picture (about 960 px wide), depth and intrinsics. */
    fun run(views: List<SlamView>, log: (String) -> Unit = {}): Result {
        val n = views.size
        val poses = views.map { it.pose.copyOf() }
        if (n < 2) return Result(poses, 0, 0)
        // A keyframe's lifted edges (camera space), kept; its edge field (2 MB) is made again when needed.
        val local = arrayOfNulls<FloatArray>(n)
        java.util.stream.IntStream.range(0, n).parallel().forEach { i ->
            runCatching {
                val img = views[i].image?.invoke() ?: return@runCatching
                val depth = views[i].depth() ?: return@runCatching
                val k = scaled(views[i], img) ?: return@runCatching
                local[i] = lift(edges(img), img.width, k, depth)
            }
        }
        fun field(i: Int): Field? = runCatching {
            val img = views[i].image?.invoke() ?: return@runCatching null
            Field(img.width, img.height, distance(edges(img), img.width, img.height))
        }.getOrNull()
        var current = poses.map { it.copyOf() }
        var moved = 0
        var tried = 0
        val everMoved = BooleanArray(n)
        repeat(ROUNDS) { round ->
            val next = current.map { it.copyOf() }
            val accepted = IntArray(n)
            java.util.stream.IntStream.range(0, n).parallel().forEach { k ->
                if (local[k] == null) return@forEach
                val field = field(k) ?: return@forEach
                val kk = scaledIntrinsics(views[k], field.w) ?: return@forEach
                val nbrs = ((k - NEIGHBOURS)..(k + NEIGHBOURS)).filter { it != k && it in 0 until n && local[it] != null }
                if (nbrs.isEmpty()) return@forEach
                val worlds = nbrs.map { toWorld(local[it]!!, current[it]) }
                val newPose = solve(field, kk, current[k], worlds) ?: return@forEach
                // Small enough, and better against most neighbours one by one.
                val turn = Math.toDegrees(Level.turn(current[k], newPose))
                val shift = sqrt(sq(newPose[0] - current[k][0]) + sq(newPose[1] - current[k][1]) + sq(newPose[2] - current[k][2]).toDouble())
                if (turn > MAX_TURN || shift > MAX_SHIFT) return@forEach
                var better = 0; var total = 0
                for (x in worlds) {
                    val a = median(field, kk, current[k], x) ?: continue
                    val b = median(field, kk, newPose, x) ?: continue
                    total++
                    if (b < a * 0.95f) better++
                }
                if (total == 0 || better < 0.67 * total) return@forEach
                System.arraycopy(newPose, 0, next[k], 0, 7)
                accepted[k] = 1
            }
            current = next
            val m = accepted.sum()
            for (k in 0 until n) if (accepted[k] == 1) everMoved[k] = true
            tried = local.count { it != null }
            log("Edge alignment round ${round + 1}: $m of $tried keyframes moved")
        }
        moved = everMoved.count { it }
        return Result(current, moved, tried)
    }

    // ----- edges -----

    /** Thinned edges: Sobel strength at a local maximum across the edge, in the strongest 10% of pixels. */
    internal fun edges(img: Gray): BooleanArray {
        val w = img.width; val h = img.height
        val mag = FloatArray(w * h); val dir = ByteArray(w * h)
        fun p(x: Int, y: Int) = (img.px[y * w + x].toInt() and 0xFF).toFloat()
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val gx = (p(x + 1, y - 1) + 2 * p(x + 1, y) + p(x + 1, y + 1)) - (p(x - 1, y - 1) + 2 * p(x - 1, y) + p(x - 1, y + 1))
            val gy = (p(x - 1, y + 1) + 2 * p(x, y + 1) + p(x + 1, y + 1)) - (p(x - 1, y - 1) + 2 * p(x, y - 1) + p(x + 1, y - 1))
            val i = y * w + x
            mag[i] = sqrt(gx * gx + gy * gy)
            // Direction in 45° steps (0: across x, 1: diagonal, 2: across y, 3: other diagonal).
            var a = Math.round(kotlin.math.atan2(gy, gx) / (Math.PI / 4)).toInt() % 4
            if (a < 0) a += 4
            dir[i] = a.toByte()
        }
        // The strongest 10%, from a histogram.
        val bins = IntArray(2048)
        val top = 1450f
        for (m in mag) bins[(m / top * 2047).toInt().coerceIn(0, 2047)]++
        var count = 0; var cut = 2047
        while (cut > 0 && count + bins[cut] < mag.size / 10) { count += bins[cut]; cut-- }
        val thr = cut * top / 2047
        val out = BooleanArray(w * h)
        val steps = arrayOf(intArrayOf(0, 1), intArrayOf(1, 1), intArrayOf(1, 0), intArrayOf(1, -1)) // (dy, dx)
        for (y in 3 until h - 3) for (x in 3 until w - 3) {
            val i = y * w + x
            val m = mag[i]
            if (m <= thr) continue
            val s = steps[dir[i].toInt()]
            val a = mag[(y - s[0]) * w + (x - s[1])]
            val b = mag[(y + s[0]) * w + (x + s[1])]
            if (m >= a && m >= b) out[i] = true
        }
        return out
    }

    /** Euclidean distance to the nearest edge pixel (Felzenszwalb and Huttenlocher's two passes). */
    internal fun distance(edges: BooleanArray, w: Int, h: Int): FloatArray {
        val inf = 1e12f
        val d = FloatArray(w * h) { if (edges[it]) 0f else inf }
        val f = FloatArray(maxOf(w, h)); val out = FloatArray(maxOf(w, h))
        val v = IntArray(maxOf(w, h)); val z = FloatArray(maxOf(w, h) + 1)
        fun pass(len: Int) {
            var k = 0; v[0] = 0; z[0] = -inf; z[1] = inf
            for (q in 1 until len) {
                var s: Float
                while (true) {
                    s = ((f[q] + q * q) - (f[v[k]] + v[k] * v[k])) / (2f * q - 2f * v[k])
                    if (s <= z[k] && k > 0) k-- else break
                }
                if (s <= z[k]) { v[0] = q; z[0] = -inf; z[1] = inf; k = 0; continue }
                k++; v[k] = q; z[k] = s; z[k + 1] = inf
            }
            k = 0
            for (q in 0 until len) {
                while (z[k + 1] < q) k++
                out[q] = (q - v[k]).toFloat().let { it * it } + f[v[k]]
            }
        }
        for (x in 0 until w) {
            for (y in 0 until h) f[y] = d[y * w + x]
            pass(h)
            for (y in 0 until h) d[y * w + x] = out[y]
        }
        for (y in 0 until h) {
            for (x in 0 until w) f[x] = d[y * w + x]
            pass(w)
            for (x in 0 until w) d[y * w + x] = sqrt(minOf(out[x], inf))
        }
        return d
    }

    /** Distance to the nearest edge with its gradient, sampled between pixels. */
    private class Field(val w: Int, val h: Int, val d: FloatArray) {
        /**
         * Distance, d/du, d/dv at image point (u, v) (pixel i spans i..i+1, so its centre is i + 0.5);
         * bilinear, gradient by central differences.
         */
        fun at(u: Double, v: Double, out: DoubleArray) {
            val x = u - 0.5; val y = v - 0.5
            out[0] = sample(d, x, y)
            out[1] = (sample(d, x + 1, y) - sample(d, x - 1, y)) / 2
            out[2] = (sample(d, x, y + 1) - sample(d, x, y - 1)) / 2
        }

        private fun sample(a: FloatArray, u: Double, v: Double): Double {
            val x = u.coerceIn(0.0, w - 1.001); val y = v.coerceIn(0.0, h - 1.001)
            val x0 = x.toInt(); val y0 = y.toInt(); val fx = x - x0; val fy = y - y0
            val i = y0 * w + x0
            return (a[i] * (1 - fx) + a[i + 1] * fx) * (1 - fy) + (a[i + w] * (1 - fx) + a[i + w + 1] * fx) * fy
        }
    }

    /** fx, fy, cx, cy for a picture [width] px wide (intrinsics are for the full-size one). */
    private fun scaledIntrinsics(view: SlamView, width: Int): DoubleArray? {
        val k = view.intrinsics ?: return null
        if (view.fullWidth <= 0) return null
        val s = width.toDouble() / view.fullWidth
        return DoubleArray(4) { k[it] * s }
    }

    private fun scaled(view: SlamView, img: Gray) = scaledIntrinsics(view, img.width)

    /**
     * Every other edge pixel as a camera-space point (OpenGL camera, looking down -z), where the depth
     * around it is smooth (no jump over 3% in the 3×3 depth pixels) and trusted: sure, or unsure but
     * within 2 m.
     */
    private fun lift(edges: BooleanArray, w: Int, k: DoubleArray, depth: DepthImage): FloatArray {
        val out = ArrayList<Float>()
        var every = 0
        for (i in edges.indices) {
            if (!edges[i]) continue
            if (every++ % 2 != 0) continue
            val u = i % w; val v = i / w
            val rx = (u + 0.5 - k[2]) / k[0]; val ry = (k[3] - (v + 0.5)) / k[1]
            val du = (depth.cx + depth.fx * rx).toInt(); val dv = (depth.cy - depth.fy * ry).toInt()
            if (du < 1 || dv < 1 || du >= depth.width - 1 || dv >= depth.height - 1) continue
            val di = dv * depth.width + du
            val z = (depth.mm[di].toInt() and 0xFFFF) / 1000f
            if (z <= 0.2f || z >= 2.5f) continue
            if ((depth.conf[di].toInt() and 0xFF) < DepthImage.MIN_CONF && z >= 2.0f) continue
            var smooth = true
            for (a in -1..1) for (b in -1..1) {
                val o = (depth.mm[di + a * depth.width + b].toInt() and 0xFFFF) / 1000f
                if (abs(o - z) >= 0.03f * z) smooth = false
            }
            if (!smooth) continue
            out += (rx * z).toFloat(); out += (ry * z).toFloat(); out += -z
        }
        return out.toFloatArray()
    }

    private fun toWorld(local: FloatArray, pose: FloatArray): FloatArray {
        val r = Level.rotation(pose)
        val out = FloatArray(local.size)
        for (i in 0 until local.size / 3) {
            val x = local[i * 3].toDouble(); val y = local[i * 3 + 1].toDouble(); val z = local[i * 3 + 2].toDouble()
            out[i * 3] = (r[0] * x + r[1] * y + r[2] * z + pose[0]).toFloat()
            out[i * 3 + 1] = (r[3] * x + r[4] * y + r[5] * z + pose[1]).toFloat()
            out[i * 3 + 2] = (r[6] * x + r[7] * y + r[8] * z + pose[2]).toFloat()
        }
        return out
    }

    // ----- solving -----

    /**
     * Pose of the keyframe that brings the neighbours' edge points [worlds] onto its edges:
     * Gauss-Newton over a turn w and shift tau in the camera's frame (R' = R exp(w), t' = t + R tau),
     * edges more than 8 px away ignored, held to the starting pose. Null with too few points in view.
     */
    private fun solve(field: Field, k: DoubleArray, pose: FloatArray, worlds: List<FloatArray>): FloatArray? {
        val r0 = Level.rotation(pose)
        val t0 = doubleArrayOf(pose[0].toDouble(), pose[1].toDouble(), pose[2].toDouble())
        val w = DoubleArray(3); val tau = DoubleArray(3)
        val pw = 1 / (PRIOR_TURN * PRIOR_TURN); val pt = 1 / (PRIOR_SHIFT * PRIOR_SHIFT)
        val s = DoubleArray(3); val j = DoubleArray(6)
        var r2 = r0; var t2 = t0
        for (iteration in 0 until 15) {
            r2 = mul(r0, exp(w))
            t2 = DoubleArray(3) { a -> t0[a] + r0[a * 3] * tau[0] + r0[a * 3 + 1] * tau[1] + r0[a * 3 + 2] * tau[2] }
            val hm = DoubleArray(36); val bv = DoubleArray(6)
            var used = 0
            for (x in worlds) for (i in 0 until x.size / 3) {
                val dx = x[i * 3] - t2[0]; val dy = x[i * 3 + 1] - t2[1]; val dz = x[i * 3 + 2] - t2[2]
                val cx = r2[0] * dx + r2[3] * dy + r2[6] * dz
                val cy = r2[1] * dx + r2[4] * dy + r2[7] * dz
                val cz = r2[2] * dx + r2[5] * dy + r2[8] * dz
                val zz = -cz
                if (zz < 0.1) continue
                val u = k[2] + k[0] * cx / zz; val v = k[3] - k[1] * cy / zz
                if (u < 1 || v < 1 || u >= field.w - 2 || v >= field.h - 2) continue
                field.at(u, v, s)
                val res = s[0]
                if (res > 8) continue
                used++
                val hub = if (res < 2) 1.0 else 2 / res
                // d(res)/d(camera point), then d(camera point)/d(w) = [p]x and /d(tau) = -I.
                val gx = s[1] * k[0] / zz
                val gy = -s[2] * k[1] / zz
                val gz = s[1] * k[0] * cx / (zz * zz) - s[2] * k[1] * cy / (zz * zz)
                j[0] = gy * cz - gz * cy; j[1] = gz * cx - gx * cz; j[2] = gx * cy - gy * cx
                j[3] = -gx; j[4] = -gy; j[5] = -gz
                for (a in 0..5) {
                    bv[a] += hub * j[a] * res
                    for (b in 0..5) hm[a * 6 + b] += hub * j[a] * j[b]
                }
            }
            if (used < MIN_POINTS) return null
            for (a in 0..2) { hm[a * 7] += pw + 1e-6; bv[a] += pw * w[a] }
            for (a in 3..5) { hm[a * 7] += pt + 1e-6; bv[a] += pt * tau[a - 3] }
            val d = solve6(hm, bv) ?: return null
            for (a in 0..2) { w[a] += d[a]; tau[a] += d[a + 3] }
            if (sqrt(d.sumOf { it * it }) < 1e-6) break
        }
        r2 = mul(r0, exp(w))
        t2 = DoubleArray(3) { a -> t0[a] + r0[a * 3] * tau[0] + r0[a * 3 + 1] * tau[1] + r0[a * 3 + 2] * tau[2] }
        val q = quaternion(r2)
        return floatArrayOf(t2[0].toFloat(), t2[1].toFloat(), t2[2].toFloat(), q[0].toFloat(), q[1].toFloat(), q[2].toFloat(), q[3].toFloat())
    }

    /** Median distance (px) from the points [world] as seen from [pose] to the nearest edge; null with under 100 in view. */
    private fun median(field: Field, k: DoubleArray, pose: FloatArray, world: FloatArray): Float? {
        val r = Level.rotation(pose)
        val out = FloatArray(world.size / 3); var m = 0
        val s = DoubleArray(3)
        for (i in 0 until world.size / 3) {
            val dx = world[i * 3] - pose[0].toDouble(); val dy = world[i * 3 + 1] - pose[1].toDouble(); val dz = world[i * 3 + 2] - pose[2].toDouble()
            val cx = r[0] * dx + r[3] * dy + r[6] * dz
            val cy = r[1] * dx + r[4] * dy + r[7] * dz
            val zz = -(r[2] * dx + r[5] * dy + r[8] * dz)
            if (zz < 0.1) continue
            val u = k[2] + k[0] * cx / zz; val v = k[3] - k[1] * cy / zz
            if (u < 1 || v < 1 || u >= field.w - 2 || v >= field.h - 2) continue
            field.at(u, v, s)
            out[m++] = s[0].toFloat()
        }
        if (m < 100) return null
        val a = out.copyOf(m); a.sort()
        return a[m / 2]
    }

    private fun sq(x: Float) = x * x

    /** Rotation for a turn vector (Rodrigues), row-major. */
    private fun exp(w: DoubleArray): DoubleArray {
        val th = sqrt(w[0] * w[0] + w[1] * w[1] + w[2] * w[2])
        val a = if (th > 1e-9) sin(th) / th else 1.0
        val b = if (th > 1e-9) (1 - cos(th)) / (th * th) else 0.5
        val k = doubleArrayOf(0.0, -w[2], w[1], w[2], 0.0, -w[0], -w[1], w[0], 0.0)
        val kk = mul(k, k)
        return DoubleArray(9) { (if (it % 4 == 0) 1.0 else 0.0) + a * k[it] + b * kk[it] }
    }

    private fun mul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
        val r = i / 3; val c = i % 3
        a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
    }

    /** Quaternion (x, y, z, w) of a rotation matrix (row-major). */
    internal fun quaternion(m: DoubleArray): DoubleArray {
        val tr = m[0] + m[4] + m[8]
        val q = when {
            tr > 0 -> { val s = sqrt(tr + 1) * 2; doubleArrayOf((m[7] - m[5]) / s, (m[2] - m[6]) / s, (m[3] - m[1]) / s, s / 4) }
            m[0] > m[4] && m[0] > m[8] -> { val s = sqrt(1 + m[0] - m[4] - m[8]) * 2; doubleArrayOf(s / 4, (m[1] + m[3]) / s, (m[2] + m[6]) / s, (m[7] - m[5]) / s) }
            m[4] > m[8] -> { val s = sqrt(1 + m[4] - m[0] - m[8]) * 2; doubleArrayOf((m[1] + m[3]) / s, s / 4, (m[5] + m[7]) / s, (m[2] - m[6]) / s) }
            else -> { val s = sqrt(1 + m[8] - m[0] - m[4]) * 2; doubleArrayOf((m[2] + m[6]) / s, (m[5] + m[7]) / s, s / 4, (m[3] - m[1]) / s) }
        }
        val n = sqrt(q.sumOf { it * it })
        val sign = if (q[3] < 0) -1.0 else 1.0
        return DoubleArray(4) { sign * q[it] / n }
    }

    /** Solves h x = -b for 6 unknowns (Gaussian elimination with pivoting); null if singular. */
    private fun solve6(h: DoubleArray, b: DoubleArray): DoubleArray? {
        val a = Array(6) { r -> DoubleArray(7) { c -> if (c < 6) h[r * 6 + c] else -b[r] } }
        for (col in 0..5) {
            var p = col
            for (r in col + 1..5) if (abs(a[r][col]) > abs(a[p][col])) p = r
            if (abs(a[p][col]) < 1e-12) return null
            val t = a[p]; a[p] = a[col]; a[col] = t
            for (r in 0..5) {
                if (r == col) continue
                val f = a[r][col] / a[col][col]
                for (c in col..6) a[r][c] -= f * a[col][c]
            }
        }
        return DoubleArray(6) { a[it][6] / a[it][it] }
    }
}
