package com.signmapper.app.geo

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/**
 * Depth fusion (TSDF, truncated signed distance): every depth frame of a scan is blended into a
 * sparse grid of [voxel]-sized cells, each holding a weighted average of how far it sits in front
 * of (+) or behind (-) the measured surface, up to [trunc]. Noise averages out across frames and
 * one-off readings stay weak, so the surface pulled out where the average crosses zero ([extract])
 * is thinner and smoother than the raw points. Pure Kotlin, no Android.
 */
class Tsdf(
    private val voxel: Float = 0.03f,
    private val trunc: Float = 0.09f,
    /**
     * Weight of an unsure depth reading (a sure one counts 1), used within [UNSURE_MM]; 0 leaves
     * unsure depth out. Dark or plain surfaces (a switched-off monitor) only get unsure depth, but
     * indoors and close up it mostly agrees with the sure depth around it, so many frames of it
     * add up to a surface while one-off readings stay below what [extract] keeps.
     */
    private val unsureWeight: Float = 0f,
) {
    private class Block {
        val d = FloatArray(512)
        val w = FloatArray(512)
        val frame = IntArray(512) // last frame that updated each cell
    }

    private val blocks = HashMap<Long, Block>()
    private var frameNo = 0
    val blockCount get() = blocks.size

    /**
     * Blends one depth frame in. [pose]: tx ty tz qx qy qz qw of the camera (OpenGL: looking down -z,
     * y up), as ARCore's camera pose; [depth] in the same orientation (sensor), its own intrinsics.
     */
    fun integrate(pose: FloatArray, depth: DepthImage) {
        frameNo++
        val r = rotation(pose)
        val tx = pose[0]; val ty = pose[1]; val tz = pose[2]
        val step = voxel * 0.5f
        val samples = (2 * trunc / step).toInt()
        var cachedKey = Long.MIN_VALUE
        var cached: Block? = null
        for (v in 0 until depth.height) for (u in 0 until depth.width) {
            var d = depth.sureAt(u, v)
            var wt = 1f
            if (d == 0f && unsureWeight > 0f) {
                d = depth.depthAt(u, v, 0, UNSURE_MM)
                wt = unsureWeight
            }
            if (d == 0f) continue
            val rx = (u + 0.5f - depth.cx) / depth.fx
            val ry = (depth.cy - (v + 0.5f)) / depth.fy
            var last = Long.MIN_VALUE
            var lastIdx = -1
            for (k in 0..samples) {
                val s = -trunc + k * step
                val z = d + s
                // Camera point (rx z, ry z, -z) to world.
                val cx = rx * z; val cy = ry * z; val cz = -z
                val wx = r[0] * cx + r[1] * cy + r[2] * cz + tx
                val wy = r[3] * cx + r[4] * cy + r[5] * cz + ty
                val wz = r[6] * cx + r[7] * cy + r[8] * cz + tz
                val ix = floor(wx / voxel).toInt(); val iy = floor(wy / voxel).toInt(); val iz = floor(wz / voxel).toInt()
                val key = blockKey(ix shr 3, iy shr 3, iz shr 3)
                val idx = (ix and 7) + 8 * (iy and 7) + 64 * (iz and 7)
                if (key == last && idx == lastIdx) continue // same cell as the previous sample
                last = key; lastIdx = idx
                val b = if (key == cachedKey) cached!! else blocks.getOrPut(key) { Block() }.also { cachedKey = key; cached = it }
                // One update per cell per frame: neighbouring pixels landing in the same cell are
                // one frame's evidence, not several.
                if (b.frame[idx] == frameNo) continue
                b.frame[idx] = frameNo
                val sdf = -s / trunc // + in front of the surface
                val w = b.w[idx]
                b.d[idx] = (b.d[idx] * w + sdf * wt) / (w + wt)
                b.w[idx] = min(w + wt, MAX_WEIGHT)
            }
        }
    }

    /**
     * Surface points: where the average changes sign between neighbouring cells that both have at
     * least [minWeight] (frames' worth) of evidence, placed by linear interpolation.
     */
    fun extract(minWeight: Float = 3f): FloatArray {
        val out = FloatArrayList()
        for ((key, b) in blocks) {
            val bx = unpack(key, 42); val by = unpack(key, 21); val bz = unpack(key, 0)
            for (idx in 0 until 512) {
                val w0 = b.w[idx]
                if (w0 < minWeight) continue
                val d0 = b.d[idx]
                val ix = bx * 8 + (idx and 7); val iy = by * 8 + ((idx shr 3) and 7); val iz = bz * 8 + (idx shr 6)
                for (axis in 0..2) {
                    val jx = ix + if (axis == 0) 1 else 0
                    val jy = iy + if (axis == 1) 1 else 0
                    val jz = iz + if (axis == 2) 1 else 0
                    val nb = blocks[blockKey(jx shr 3, jy shr 3, jz shr 3)] ?: continue
                    val j = (jx and 7) + 8 * (jy and 7) + 64 * (jz and 7)
                    if (nb.w[j] < minWeight) continue
                    val d1 = nb.d[j]
                    // A real crossing changes sign gently; a jump from + to - is two surfaces meeting.
                    if (d0 * d1 >= 0f || abs(d0 - d1) > 0.8f) continue
                    val t = d0 / (d0 - d1)
                    out.add((ix + 0.5f + if (axis == 0) t else 0f) * voxel)
                    out.add((iy + 0.5f + if (axis == 1) t else 0f) * voxel)
                    out.add((iz + 0.5f + if (axis == 2) t else 0f) * voxel)
                }
            }
        }
        return out.toArray()
    }

    private class FloatArrayList {
        private var a = FloatArray(3 * 4096)
        private var n = 0
        fun add(v: Float) {
            if (n == a.size) a = a.copyOf(a.size * 2)
            a[n++] = v
        }
        fun toArray() = a.copyOf(n)
    }

    companion object {
        const val MAX_WEIGHT = 100f
        /** Unsure depth is used up to 2 m: on desk and corner scans 70-90% of it was within 2 cm of
         *  the sure surface there, falling to about 40% at 2-3 m (DECISIONS.md 2026-12-16). */
        const val UNSURE_MM = 2000
        private const val OFF = 1 shl 20

        private fun blockKey(x: Int, y: Int, z: Int): Long =
            (((x + OFF).toLong() and 0x1FFFFF) shl 42) or (((y + OFF).toLong() and 0x1FFFFF) shl 21) or ((z + OFF).toLong() and 0x1FFFFF)

        private fun unpack(key: Long, shift: Int): Int = ((key shr shift) and 0x1FFFFF).toInt() - OFF

        /** Row-major rotation matrix (camera to world) of a tx ty tz qx qy qz qw pose. */
        fun rotation(p: FloatArray): FloatArray {
            val x = p[3]; val y = p[4]; val z = p[5]; val w = p[6]
            return floatArrayOf(
                1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
                2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
                2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y),
            )
        }

        /**
         * Colour for each of [points] from the nearest of [ref] (with [refColors], 0 = none) within
         * about [cell]; 0 when none is near.
         */
        fun nearestColors(points: FloatArray, ref: FloatArray, refColors: IntArray, cell: Float = 0.05f): IntArray {
            val grid = HashMap<Long, IntArrayHolder>()
            fun k(x: Float, y: Float, z: Float) = blockKey(floor(x / cell).toInt(), floor(y / cell).toInt(), floor(z / cell).toInt())
            for (i in 0 until ref.size / 3) {
                if (refColors[i] == 0) continue
                grid.getOrPut(k(ref[i * 3], ref[i * 3 + 1], ref[i * 3 + 2])) { IntArrayHolder() }.add(i)
            }
            return IntArray(points.size / 3) { i ->
                val x = points[i * 3]; val y = points[i * 3 + 1]; val z = points[i * 3 + 2]
                val cx = floor(x / cell).toInt(); val cy = floor(y / cell).toInt(); val cz = floor(z / cell).toInt()
                var best = -1
                var bestD = Float.MAX_VALUE
                for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
                    val h = grid[blockKey(cx + dx, cy + dy, cz + dz)] ?: continue
                    for (q in 0 until h.n) {
                        val j = h.a[q]
                        val ex = ref[j * 3] - x; val ey = ref[j * 3 + 1] - y; val ez = ref[j * 3 + 2] - z
                        val dd = ex * ex + ey * ey + ez * ez
                        if (dd < bestD) { bestD = dd; best = j }
                    }
                }
                if (best < 0) 0 else refColors[best]
            }
        }

        private class IntArrayHolder {
            var a = IntArray(4)
            var n = 0
            fun add(v: Int) {
                if (n == a.size) a = a.copyOf(n * 2)
                a[n++] = v
            }
        }
    }
}
