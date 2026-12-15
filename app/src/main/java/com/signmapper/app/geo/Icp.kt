package com.signmapper.app.geo

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A relative pose with gravity kept: a turn [yaw] about the vertical and a shift [dx], [dy], [dz],
 * both in the "level frame" of the first view (its position, turned to its heading, Y up). ARCore
 * measures gravity well from the accelerometer; what slips is heading and position, so the scan's
 * SLAM corrects only those four (as visual-inertial systems usually do).
 */
data class Rel4(val yaw: Double, val dx: Double, val dy: Double, val dz: Double)

/** Heading and level-frame helpers for poses (tx, ty, tz, qx, qy, qz, qw; Y up). */
object Level {
    /** Heading about the vertical: turning a pose by YawTransform(a) adds a. */
    fun heading(p: FloatArray): Double = 2.0 * atan2(p[4].toDouble(), p[6].toDouble())

    /** Camera-to-world rotation, row-major. */
    fun rotation(p: FloatArray): DoubleArray {
        val x = p[3].toDouble(); val y = p[4].toDouble(); val z = p[5].toDouble(); val w = p[6].toDouble()
        return doubleArrayOf(
            1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
            2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
            2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y),
        )
    }

    /** Camera to level frame: Ry(-heading) * rotation (the camera's tilt only), row-major. */
    fun tilt(p: FloatArray): DoubleArray {
        val r = rotation(p)
        val h = heading(p)
        val c = cos(h); val s = sin(h)
        // Ry(-h) rows: (c, 0, -s), (0, 1, 0), (s, 0, c)
        return DoubleArray(9) { k ->
            val row = k / 3; val col = k % 3
            when (row) {
                0 -> c * r[col] - s * r[6 + col]
                1 -> r[3 + col]
                else -> s * r[col] + c * r[6 + col]
            }
        }
    }

    /** [b] relative to [a]: b's position in a's level frame and the heading difference. */
    fun between(a: FloatArray, b: FloatArray): Rel4 {
        val h = heading(a)
        val c = cos(h); val s = sin(h)
        val x = (b[0] - a[0]).toDouble(); val y = (b[1] - a[1]).toDouble(); val z = (b[2] - a[2]).toDouble()
        return Rel4(wrap(heading(b) - h), c * x - s * z, y, s * x + c * z)
    }

    /** Angle of the full 3D turn from [a] to [b], radians. */
    fun turn(a: FloatArray, b: FloatArray): Double {
        val d = abs(a[3] * b[3] + a[4] * b[4] + a[5] * b[5] + a[6] * b[6]).toDouble().coerceAtMost(1.0)
        return 2.0 * kotlin.math.acos(d)
    }

    fun wrap(a: Double): Double {
        var x = a
        while (x > Math.PI) x -= 2 * Math.PI
        while (x < -Math.PI) x += 2 * Math.PI
        return x
    }
}

/**
 * One depth frame ready for alignment: every sure pixel as a camera-space point (OpenGL camera,
 * looking down -z) with a surface normal from its neighbours, and the camera's tilt.
 */
class DepthView(val depth: DepthImage, pose: FloatArray) {
    val tilt = Level.tilt(pose)
    val w = depth.width
    val h = depth.height
    /** x, y, z per pixel; z = 0 where there is no sure depth. */
    val pts = FloatArray(w * h * 3)
    /** Unit normal per pixel (facing the camera); zero where none. */
    val normals = FloatArray(w * h * 3)
    var valid = 0
        private set

    init {
        for (v in 0 until h) for (u in 0 until w) {
            val d = depth.sureAt(u, v)
            if (d == 0f) continue
            val i = (v * w + u) * 3
            pts[i] = (u + 0.5f - depth.cx) / depth.fx * d
            pts[i + 1] = (depth.cy - (v + 0.5f)) / depth.fy * d
            pts[i + 2] = -d
        }
        for (v in 1 until h - 1) for (u in 1 until w - 1) {
            val i = (v * w + u) * 3
            if (pts[i + 2] == 0f) continue
            val l = i - 3; val r = i + 3; val t = i - w * 3; val b = i + w * 3
            if (pts[l + 2] == 0f || pts[r + 2] == 0f || pts[t + 2] == 0f || pts[b + 2] == 0f) continue
            val ax = pts[r] - pts[l]; val ay = pts[r + 1] - pts[l + 1]; val az = pts[r + 2] - pts[l + 2]
            val bx = pts[b] - pts[t]; val by = pts[b + 1] - pts[t + 1]; val bz = pts[b + 2] - pts[t + 2]
            var nx = ay * bz - az * by; var ny = az * bx - ax * bz; var nz = ax * by - ay * bx
            val len = sqrt(nx * nx + ny * ny + nz * nz)
            if (len < 1e-9f) continue
            nx /= len; ny /= len; nz /= len
            // Facing the camera, and not seen almost edge-on (those normals are noise).
            val px = pts[i]; val py = pts[i + 1]; val pz = pts[i + 2]
            val pl = sqrt(px * px + py * py + pz * pz)
            var dot = (nx * px + ny * py + nz * pz) / pl
            if (dot > 0f) { nx = -nx; ny = -ny; nz = -nz; dot = -dot }
            if (dot > -0.2f) continue
            normals[i] = nx; normals[i + 1] = ny; normals[i + 2] = nz
            valid++
        }
    }

    fun hasNormal(i: Int) = normals[i * 3] != 0f || normals[i * 3 + 1] != 0f || normals[i * 3 + 2] != 0f
}

/**
 * Point-to-plane ICP between two depth frames, solving only heading and position (gravity kept):
 * the source frame's points are moved into the target's level frame, matched to the target pixel
 * they project onto, and pulled onto that pixel's surface plane. Pure Kotlin, no Android.
 */
object Icp {
    class Result(
        /** Source relative to target (source's position in the target's level frame). */
        val rel: Rel4,
        /** Information (inverse covariance) of (yaw, dx, dy, dz), in 1/m² and 1/rad². */
        val info: DoubleArray,
        /** Source points that landed on a target surface within [INLIER] / that landed in view at all. */
        val inliers: Int,
        val overlap: Int,
        val rms: Double,
        /** Source pixels used: every [stride]th row and column. */
        val stride: Int = 2,
    ) {
        val inlierShare get() = if (overlap == 0) 0.0 else inliers.toDouble() / overlap
    }

    const val INLIER = 0.03
    /** Depth noise used for the information, and a factor for neighbouring pixels' errors being shared. */
    private const val SIGMA = 0.01
    private const val SHARED = 40.0

    /**
     * Aligns [source] to [target] from the starting guess [init]. Null when too few points match.
     * [stride] skips source pixels (2 = every other row and column).
     */
    fun align(target: DepthView, source: DepthView, init: Rel4, iterations: Int = 20, stride: Int = 2): Result? {
        var yaw = init.yaw; var px = init.dx; var py = init.dy; var pz = init.dz
        val gs = source.tilt
        val gt = target.tilt
        val tw = target.w; val th = target.h
        val tfx = target.depth.fx; val tfy = target.depth.fy; val tcx = target.depth.cx; val tcy = target.depth.cy
        val hm = DoubleArray(16); val bv = DoubleArray(4)
        var inliers = 0; var overlap = 0; var sq = 0.0
        for (it in 0..iterations) {
            val last = it == iterations
            // Wide matching first, tightening as the guess improves.
            val maxDist = if (last) INLIER else 0.12 - (0.12 - INLIER) * it / iterations
            hm.fill(0.0); bv.fill(0.0)
            inliers = 0; overlap = 0; sq = 0.0
            val c = cos(yaw); val s = sin(yaw)
            var v = 0
            while (v < source.h) {
                var u = 0
                while (u < source.w) {
                    val si = (v * source.w + u) * 3
                    u += stride
                    val sz = source.pts[si + 2]
                    if (sz == 0f) continue
                    val sx = source.pts[si].toDouble(); val sy = source.pts[si + 1].toDouble(); val szd = sz.toDouble()
                    // Source camera -> source level -> target level.
                    val ax = gs[0] * sx + gs[1] * sy + gs[2] * szd
                    val ay = gs[3] * sx + gs[4] * sy + gs[5] * szd
                    val az = gs[6] * sx + gs[7] * sy + gs[8] * szd
                    val x = c * ax + s * az + px
                    val y = ay + py
                    val z = -s * ax + c * az + pz
                    // Target level -> target camera (transpose of its tilt).
                    val cx = gt[0] * x + gt[3] * y + gt[6] * z
                    val cy = gt[1] * x + gt[4] * y + gt[7] * z
                    val cz = gt[2] * x + gt[5] * y + gt[8] * z
                    if (-cz < 0.1) continue
                    val tu = floor(tcx + tfx * cx / -cz).toInt()
                    val tv = floor(tcy - tfy * cy / -cz).toInt()
                    if (tu < 0 || tv < 0 || tu >= tw || tv >= th) continue
                    val ti = tv * tw + tu
                    if (!target.hasNormal(ti)) continue
                    overlap++
                    val qx = target.pts[ti * 3].toDouble(); val qy = target.pts[ti * 3 + 1].toDouble(); val qz = target.pts[ti * 3 + 2].toDouble()
                    val ex = cx - qx; val ey = cy - qy; val ez = cz - qz
                    if (ex * ex + ey * ey + ez * ez > maxDist * maxDist) continue
                    val nx = target.normals[ti * 3].toDouble(); val ny = target.normals[ti * 3 + 1].toDouble(); val nz = target.normals[ti * 3 + 2].toDouble()
                    val r = nx * ex + ny * ey + nz * ez
                    if (abs(r) < INLIER) { inliers++; sq += r * r }
                    // Normal in the target's level frame.
                    val wx = gt[0] * nx + gt[1] * ny + gt[2] * nz
                    val wy = gt[3] * nx + gt[4] * ny + gt[5] * nz
                    val wz = gt[6] * nx + gt[7] * ny + gt[8] * nz
                    // d(point)/d(yaw) for a turn applied in the target's level frame: (z, 0, -x).
                    val j0 = wx * z - wz * x
                    val wgt = if (abs(r) < 0.01) 1.0 else 0.01 / abs(r) // Huber
                    val j = doubleArrayOf(j0, wx, wy, wz)
                    for (a in 0..3) {
                        bv[a] += wgt * j[a] * r
                        for (b in 0..3) hm[a * 4 + b] += wgt * j[a] * j[b]
                    }
                }
                v += stride
            }
            if (overlap < 50 || inliers < 30) return null
            if (last) break
            val d = solve4(hm, bv) ?: return null
            // Left update in the target's level frame: x' = Ry(d0) x + (d1, d2, d3).
            val dc = cos(d[0]); val ds = sin(d[0])
            val nx = dc * px + ds * pz + d[1]
            val nz = -ds * px + dc * pz + d[3]
            yaw = Level.wrap(yaw + d[0]); px = nx; py += d[2]; pz = nz
        }
        // Information about (yaw, shift); the ICP's own shift is moved by turning about the target,
        // the graph's shift is the source's position, which a turn also moves: δp = δq - δyaw (ŷ × p).
        val m = DoubleArray(16)
        m[0] = 1.0
        m[4] = -pz; m[5] = 1.0
        m[10] = 1.0
        m[12] = px; m[15] = 1.0
        val info = DoubleArray(16)
        for (a in 0..3) for (b in 0..3) {
            var sum = 0.0
            for (k in 0..3) for (l in 0..3) sum += m[k * 4 + a] * hm[k * 4 + l] * m[l * 4 + b]
            info[a * 4 + b] = sum / (SIGMA * SIGMA * SHARED)
        }
        return Result(Rel4(yaw, px, py, pz), info, inliers, overlap, if (inliers > 0) sqrt(sq / inliers) else 1.0, stride)
    }

    /** Solves the 4×4 system h x = -b (Gaussian elimination with pivoting); null if singular. */
    internal fun solve4(h: DoubleArray, b: DoubleArray): DoubleArray? {
        val a = Array(4) { r -> DoubleArray(5) { c -> if (c < 4) h[r * 4 + c] + if (r == c) 1e-9 else 0.0 else -b[r] } }
        for (col in 0..3) {
            var p = col
            for (r in col + 1..3) if (abs(a[r][col]) > abs(a[p][col])) p = r
            if (abs(a[p][col]) < 1e-12) return null
            val t = a[p]; a[p] = a[col]; a[col] = t
            for (r in 0..3) {
                if (r == col) continue
                val f = a[r][col] / a[col][col]
                for (c in col..4) a[r][c] -= f * a[col][c]
            }
        }
        return DoubleArray(4) { a[it][4] / a[it][it] }
    }
}
