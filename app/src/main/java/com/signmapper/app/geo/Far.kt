package com.signmapper.app.geo

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** A small colour picture: ARGB per pixel, row by row. */
class Rgb(val width: Int, val height: Int, val px: IntArray)

/**
 * What Outdoor scans see beyond the sharp fused surface (DECISIONS.md "Fuzzy layer and sky sphere"):
 * - **Fuzzy layer**: farther, lower-confidence depth fused in coarse cells ([FUZZY_VOXEL]) and kept
 *   only where many frames agree ([FUZZY_MIN_WEIGHT]) and the sharp points have nothing. On the
 *   emplacement scan it filled the far back as a coherent wall; readings seen fewer times were
 *   clouds of bushes and sky edges.
 * - **Sky sphere**: keyframe pixels with no usable depth (or beyond the trusted range), above the
 *   horizon, averaged into an equirectangular picture ([SKY_W] × [SKY_H]); gaps are blurred in from
 *   around them and below the horizon fades darker.
 * Pure Kotlin, no Android.
 */
object Far {
    const val FUZZY_VOXEL = 0.08f
    const val FUZZY_MIN_CONF = 60
    const val FUZZY_MIN_WEIGHT = 20f
    /** Fuzzy points nearer than this to a sharp point are left out (the sharp one covers it). */
    const val FUZZY_GAP = 0.12f
    /** Alpha of fuzzy points' colours, so viewers can draw them bigger and softer than sharp ones. */
    const val FUZZY_ALPHA = 0x80
    const val SKY_MAX_CONF = 1
    const val SKY_W = 1024
    const val SKY_H = 512

    fun isFuzzy(argb: Int) = argb != 0 && (argb ushr 24) == FUZZY_ALPHA

    /**
     * Fuzzy points from [frames] (depth image and camera pose), left out near [fine] (the sharp
     * fused points) and where the depth frames saw through them ([views], as PointClean).
     */
    fun fuzzy(frames: Sequence<Pair<FloatArray, DepthImage>>, fine: FloatArray, views: List<Pair<FloatArray, DepthImage>>): FloatArray {
        val tsdf = Tsdf(voxel = FUZZY_VOXEL, trunc = FUZZY_VOXEL * 4)
        for ((pose, d) in frames) {
            // Every reading with some confidence, up to the Outdoor range, counts as sure here.
            val conf = ByteArray(d.conf.size) { i ->
                if (d.mm[i].toInt() != 0 && (d.conf[i].toInt() and 0xFF) >= FUZZY_MIN_CONF) 0xFF.toByte() else 0
            }
            tsdf.integrate(pose, DepthImage(d.width, d.height, d.fx, d.fy, d.cx, d.cy, d.mm, conf).also { it.maxMm = DepthImage.OUTDOOR_MM })
        }
        val pts = tsdf.extract(FUZZY_MIN_WEIGHT)
        val taken = HashSet<Long>()
        fun key(x: Int, y: Int, z: Int) = (x.toLong() * 73856093L) xor (y.toLong() * 19349663L) xor (z.toLong() * 83492791L)
        fun cell(v: Float) = floor(v / FUZZY_GAP).toInt()
        for (i in 0 until fine.size / 3) taken += key(cell(fine[i * 3]), cell(fine[i * 3 + 1]), cell(fine[i * 3 + 2]))
        val far = BooleanArray(pts.size / 3) { i ->
            val cx = cell(pts[i * 3]); val cy = cell(pts[i * 3 + 1]); val cz = cell(pts[i * 3 + 2])
            var near = false
            for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) if (key(cx + dx, cy + dy, cz + dz) in taken) near = true
            !near
        }
        val clean = PointClean.keep(pick(pts, far), null, views)
        return pick(pick(pts, far), clean)
    }

    private fun pick(pts: FloatArray, keep: BooleanArray): FloatArray {
        val out = FloatArray(keep.count { it } * 3)
        var k = 0
        for (i in keep.indices) if (keep[i]) { System.arraycopy(pts, i * 3, out, k, 3); k += 3 }
        return out
    }

    /** One keyframe for [Painter]: camera pose, its depth, a small picture and fx fy cx cy for it. */
    class View(val pose: FloatArray, val depth: DepthImage, val picture: Rgb, val k: FloatArray)

    /**
     * Colours the fuzzy points from the keyframes that see them, and paints the sky, one keyframe at
     * a time ([add]), so only one picture is in memory at once.
     */
    class Painter(private val fuzzy: FloatArray) {
        private val n = fuzzy.size / 3
        private val sum = LongArray(n * 3)
        private val count = IntArray(n)
        private val skySum = FloatArray(SKY_W * SKY_H * 3)
        private val skyCount = FloatArray(SKY_W * SKY_H)

        fun add(v: View) {
            val r = Tsdf.rotation(v.pose)
            val w = v.picture.width; val h = v.picture.height
            val d = v.depth
            // Fuzzy points: seen in this keyframe and not hidden behind something nearer.
            for (i in 0 until n) {
                val ex = fuzzy[i * 3] - v.pose[0]; val ey = fuzzy[i * 3 + 1] - v.pose[1]; val ez = fuzzy[i * 3 + 2] - v.pose[2]
                // World to camera: transpose of the camera-to-world rotation.
                val cx = r[0] * ex + r[3] * ey + r[6] * ez
                val cy = r[1] * ex + r[4] * ey + r[7] * ez
                val z = -(r[2] * ex + r[5] * ey + r[8] * ez)
                if (z < 0.3f) continue
                val u = v.k[2] + v.k[0] * cx / z; val vv = v.k[3] - v.k[1] * cy / z
                if (u < 0f || vv < 0f || u >= w || vv >= h) continue
                val du = (d.cx + d.fx * cx / z).toInt(); val dv = (d.cy - d.fy * cy / z).toInt()
                if (du in 0 until d.width && dv in 0 until d.height) {
                    val di = dv * d.width + du
                    val seen = (d.mm[di].toInt() and 0xFFFF) / 1000f
                    val sure = (d.conf[di].toInt() and 0xFF) >= DepthImage.MIN_CONF
                    if (sure && seen > 0f && seen < z * 0.9f - 0.15f) continue // something nearer in the way
                }
                val c = v.picture.px[vv.toInt() * w + u.toInt()]
                sum[i * 3] += ((c shr 16) and 0xFF).toLong(); sum[i * 3 + 1] += ((c shr 8) and 0xFF).toLong(); sum[i * 3 + 2] += (c and 0xFF).toLong()
                count[i]++
            }
            // Sky: pixels above the horizon with no depth of any confidence within the trusted range.
            for (py in 0 until h) for (px in 0 until w) {
                val rx = (px + 0.5f - v.k[2]) / v.k[0]; val ry = (v.k[3] - (py + 0.5f)) / v.k[1]
                val du = (d.cx + d.fx * rx).toInt(); val dv = (d.cy - d.fy * ry).toInt()
                if (du in 0 until d.width && dv in 0 until d.height) {
                    val di = dv * d.width + du
                    val mm = d.mm[di].toInt() and 0xFFFF
                    if (mm in 200..DepthImage.OUTDOOR_MM && (d.conf[di].toInt() and 0xFF) >= SKY_MAX_CONF) continue
                }
                val wx = r[0] * rx + r[1] * ry - r[2]; val wy = r[3] * rx + r[4] * ry - r[5]; val wz = r[6] * rx + r[7] * ry - r[8]
                val len = sqrt(wx * wx + wy * wy + wz * wz)
                if (wy / len < HORIZON) continue
                val bin = skyBin(wx / len, wy / len, wz / len)
                val c = v.picture.px[py * w + px]
                skySum[bin * 3] += ((c shr 16) and 0xFF).toFloat(); skySum[bin * 3 + 1] += ((c shr 8) and 0xFF).toFloat(); skySum[bin * 3 + 2] += (c and 0xFF).toFloat()
                skyCount[bin] += 1f
            }
        }

        /** Colour per fuzzy point (alpha [FUZZY_ALPHA]); [fallback] for points no keyframe saw. */
        fun colors(fallback: IntArray): IntArray = IntArray(n) { i ->
            val rgb = if (count[i] == 0) fallback[i] and 0xFFFFFF else {
                val c = count[i]
                ((sum[i * 3] / c).toInt() shl 16) or ((sum[i * 3 + 1] / c).toInt() shl 8) or (sum[i * 3 + 2] / c).toInt()
            }
            (FUZZY_ALPHA shl 24) or rgb
        }

        /** The sky picture, or null when under 2% of the sphere was seen (no sky in the scan). */
        fun sky(): Rgb? {
            if (skyCount.count { it > 0f } < SKY_W * SKY_H / 50) return null
            return Rgb(SKY_W, SKY_H, fill(skySum, skyCount, SKY_W, SKY_H))
        }
    }

    /**
     * Pixels of a keyframe photo ([px], [w] × [h], fx fy cx cy [k] at that size, camera [pose]) that
     * are blown-out sky: white in all three channels (from [BLOWN]), no depth reading of confidence
     * [BLOWN_DEPTH_CONF]+ within the trusted range in [depth], and looking above [HORIZON]; then grown into bright
     * neighbours (the glow round the edge). Training leaves these transparent so the sky sphere shows
     * there instead of white splats (DECISIONS.md "Blown-out sky"). Null when there are none.
     */
    fun blownSky(px: IntArray, w: Int, h: Int, k: FloatArray, pose: FloatArray, depth: DepthImage): BooleanArray? {
        val r = Tsdf.rotation(pose)
        val d = depth
        val out = BooleanArray(w * h)
        var any = false
        fun low(c: Int) = minOf(c shr 16 and 255, c shr 8 and 255, c and 255)
        for (py in 0 until h) for (px0 in 0 until w) {
            val i = py * w + px0
            if (low(px[i]) < BLOWN) continue
            val rx = (px0 + 0.5f - k[2]) / k[0]; val ry = (k[3] - (py + 0.5f)) / k[1]
            val du = (d.cx + d.fx * rx).toInt(); val dv = (d.cy - d.fy * ry).toInt()
            if (du in 0 until d.width && dv in 0 until d.height) {
                val di = dv * d.width + du
                val mm = d.mm[di].toInt() and 0xFFFF
                // ARCore reports scattered low-confidence depth in a white sky; only confident readings count.
                if (mm in 200..DepthImage.OUTDOOR_MM && (d.conf[di].toInt() and 0xFF) >= BLOWN_DEPTH_CONF) continue
            }
            val wx = r[0] * rx + r[1] * ry - r[2]; val wy = r[3] * rx + r[4] * ry - r[5]; val wz = r[6] * rx + r[7] * ry - r[8]
            if (wy / sqrt(wx * wx + wy * wy + wz * wz) < HORIZON) continue
            out[i] = true; any = true
        }
        if (!any) return null
        repeat(GROW) {
            val grown = out.copyOf()
            for (py in 0 until h) for (x in 0 until w) {
                val i = py * w + x
                if (out[i] || low(px[i]) < GLOW) continue
                if ((x > 0 && out[i - 1]) || (x < w - 1 && out[i + 1]) || (py > 0 && out[i - w]) || (py < h - 1 && out[i + w])) grown[i] = true
            }
            System.arraycopy(grown, 0, out, 0, out.size)
        }
        return out
    }

    /**
     * Sky in a keyframe photo, blue or white, not only blown out (DECISIONS.md "Sky mask"): pixels above
     * [HORIZON] with sky colours ([skyColour]), no sure depth reading within range, and no cell of the
     * scan's [points] (x y z ...) there; kept only when joined to such a pixel well above the horizon
     * ([SKY_SEED]), so white walls and windows at eye level stay. Then grown into bright neighbours,
     * and joined with [blownSky]. Depth alone isn't enough: glass, white walls and car bodies often
     * have none. Null when there's no sky.
     */
    fun skyMask(px: IntArray, w: Int, h: Int, k: FloatArray, pose: FloatArray, depth: DepthImage, points: FloatArray): BooleanArray? {
        val r = Tsdf.rotation(pose)
        val d = depth
        // Cells of the picture with scan points in them (and their neighbours): something is there.
        val cell = max(1, w / SKY_CELLS)
        val cw = (w + cell - 1) / cell; val ch = (h + cell - 1) / cell
        val count = IntArray(cw * ch)
        for (i in 0 until points.size / 3) {
            val dx = points[i * 3] - pose[0]; val dy = points[i * 3 + 1] - pose[1]; val dz = points[i * 3 + 2] - pose[2]
            val cx = r[0] * dx + r[3] * dy + r[6] * dz; val cy = r[1] * dx + r[4] * dy + r[7] * dz; val z = -(r[2] * dx + r[5] * dy + r[8] * dz)
            if (z < 0.2f || z > DepthImage.OUTDOOR_MM / 1000f) continue
            val u = k[2] + k[0] * cx / z; val v = k[3] - k[1] * cy / z
            if (u < 0f || v < 0f || u >= w || v >= h) continue
            count[(v.toInt() / cell) * cw + u.toInt() / cell]++
        }
        val solidCell = BooleanArray(cw * ch)
        for (y in 0 until ch) for (x in 0 until cw) {
            if (count[y * cw + x] < SKY_CELL_POINTS) continue
            for (yy in max(0, y - 1)..min(ch - 1, y + 1)) for (xx in max(0, x - 1)..min(cw - 1, x + 1)) solidCell[yy * cw + xx] = true
        }
        val solid = BooleanArray(w * h)
        val cand = BooleanArray(w * h)
        val seed = ArrayDeque<Int>()
        for (py in 0 until h) for (x in 0 until w) {
            val i = py * w + x
            if (solidCell[(py / cell) * cw + x / cell]) { solid[i] = true; continue }
            val rx = (x + 0.5f - k[2]) / k[0]; val ry = (k[3] - (py + 0.5f)) / k[1]
            val du = (d.cx + d.fx * rx).toInt(); val dv = (d.cy - d.fy * ry).toInt()
            if (du in 0 until d.width && dv in 0 until d.height) {
                val di = dv * d.width + du
                val mm = d.mm[di].toInt() and 0xFFFF
                if (mm in 200..DepthImage.OUTDOOR_MM && (d.conf[di].toInt() and 0xFF) >= BLOWN_DEPTH_CONF) { solid[i] = true; continue }
            }
            val wx = r[0] * rx + r[1] * ry - r[2]; val wy = r[3] * rx + r[4] * ry - r[5]; val wz = r[6] * rx + r[7] * ry - r[8]
            val up = wy / sqrt(wx * wx + wy * wy + wz * wz)
            if (up < HORIZON || !skyColour(px[i])) continue
            cand[i] = true
            if (up >= SKY_SEED) seed.addLast(i)
        }
        val out = BooleanArray(w * h)
        var any = false
        for (i in seed) out[i] = true
        while (seed.isNotEmpty()) { // joined to the sky well above the horizon (8 neighbours)
            val i = seed.removeFirst(); val x = i % w; val y = i / w
            any = true
            for (yy in max(0, y - 1)..min(h - 1, y + 1)) for (xx in max(0, x - 1)..min(w - 1, x + 1)) {
                val j = yy * w + xx
                if (cand[j] && !out[j]) { out[j] = true; seed.addLast(j) }
            }
        }
        if (any) repeat(GROW) {
            val grown = out.copyOf()
            for (py in 0 until h) for (x in 0 until w) {
                val i = py * w + x
                if (out[i] || solid[i] || lum(px[i]) < SKY_GLOW) continue
                if ((x > 0 && out[i - 1]) || (x < w - 1 && out[i + 1]) || (py > 0 && out[i - w]) || (py < h - 1 && out[i + w])) grown[i] = true
            }
            System.arraycopy(grown, 0, out, 0, out.size)
        }
        val blown = blownSky(px, w, h, k, pose, depth)
        if (blown != null) for (i in out.indices) if (blown[i]) { out[i] = true; any = true }
        return if (any) out else null
    }

    /** Blue sky (blue above red, not below green) or white and grey cloud, not dark. */
    fun skyColour(c: Int): Boolean {
        val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
        if (lum(c) < 110) return false
        val lo = minOf(r, g, b); val hi = maxOf(r, g, b)
        return (b >= r + 10 && b >= g - 5) || (lo >= 185 && hi - lo <= 40)
    }

    private fun lum(c: Int) = ((c shr 16 and 255) * 77 + (c shr 8 and 255) * 150 + (c and 255) * 29) shr 8

    /** Sky must join a pixel this far above level (sin of 15°). */
    private const val SKY_SEED = 0.26f
    /** The picture's width in point cells, and the points that make a cell solid. */
    private const val SKY_CELLS = 60
    private const val SKY_CELL_POINTS = 4
    /** Bright edge pixels the sky mask grows into. */
    private const val SKY_GLOW = 150

    /** White enough in every channel to be clipped. */
    const val BLOWN = 245
    /** Depth confidence that keeps a white pixel solid (as the fuzzy layer's). */
    private const val BLOWN_DEPTH_CONF = 60
    /** Bright edge pixels the mask grows into, [GROW] pixels at most. */
    private const val GLOW = 200
    private const val GROW = 4

    /** Lowest elevation painted on the sky: a little below level (sin of about -3°). */
    private const val HORIZON = -0.05f

    /** Equirectangular bin of a unit direction (Y up; longitude 0 looks down -Z). */
    fun skyBin(x: Float, y: Float, z: Float): Int {
        val lon = atan2(x, -z) // -π..π
        val lat = asin(y.coerceIn(-1f, 1f))
        val u = ((lon / (2 * PI) + 0.5) * SKY_W).toInt().coerceIn(0, SKY_W - 1)
        val v = ((0.5 - lat / PI) * SKY_H).toInt().coerceIn(0, SKY_H - 1)
        return v * SKY_W + u
    }

    /**
     * Averages the bins, fills empty ones from coarser averages of their surroundings (pull-push),
     * then darkens below the horizon.
     */
    internal fun fill(sum: FloatArray, count: FloatArray, w0: Int, h0: Int): IntArray {
        // Level 0: average colour and how sure (0..1) per bin.
        val levels = ArrayList<Triple<Int, Int, Pair<FloatArray, FloatArray>>>()
        var w = w0; var h = h0
        var col = FloatArray(w * h * 3) { sum[it] / max(1f, count[it / 3]) }
        var a = FloatArray(w * h) { min(1f, count[it] / 4f) }
        levels += Triple(w, h, col to a)
        while (w > 1 || h > 1) { // pull: halve, weighted by how sure
            val nw = (w + 1) / 2; val nh = (h + 1) / 2
            val nc = FloatArray(nw * nh * 3); val na = FloatArray(nw * nh)
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x; val j = (y / 2) * nw + x / 2
                for (c in 0..2) nc[j * 3 + c] += col[i * 3 + c] * a[i]
                na[j] += a[i]
            }
            for (j in na.indices) {
                if (na[j] > 0f) for (c in 0..2) nc[j * 3 + c] /= na[j]
                na[j] = min(1f, na[j])
            }
            w = nw; h = nh; col = nc; a = na
            levels += Triple(w, h, col to a)
        }
        for (l in levels.size - 2 downTo 0) { // push: blend in the coarser level where unsure
            val (fw, fh, fine) = levels[l]
            val (cw, ch, coarse) = levels[l + 1]
            val (fc, fa) = fine
            val cc = coarse.first
            for (y in 0 until fh) for (x in 0 until fw) {
                val i = y * fw + x
                if (fa[i] >= 1f) continue
                // Bilinear sample of the coarser level (bin centres), wrapping around in longitude.
                val sx = (x + 0.5f) / 2f - 0.5f; val sy = ((y + 0.5f) / 2f - 0.5f).coerceIn(0f, ch - 1f)
                val x0 = floor(sx).toInt(); val y0 = floor(sy).toInt()
                val tx = sx - x0; val ty = sy - y0
                val y1 = min(y0 + 1, ch - 1)
                for (c in 0..2) {
                    fun at(xx: Int, yy: Int) = cc[(yy * cw + Math.floorMod(xx, cw)) * 3 + c]
                    val up = (at(x0, y0) * (1 - tx) + at(x0 + 1, y0) * tx) * (1 - ty) + (at(x0, y1) * (1 - tx) + at(x0 + 1, y1) * tx) * ty
                    fc[i * 3 + c] = fc[i * 3 + c] * fa[i] + up * (1 - fa[i])
                }
                fa[i] = 1f
            }
        }
        val (_, _, top) = levels[0]
        val c0 = top.first
        return IntArray(w0 * h0) { i ->
            val lat = (0.5f - (i / w0 + 0.5f) / h0) * PI.toFloat()
            // Below the horizon: fade to a third as bright over 20°, nothing there was measured.
            val dim = if (lat >= 0f) 1f else 1f - 0.67f * min(1f, -lat / (20f * PI.toFloat() / 180f))
            val r = (c0[i * 3] * dim).toInt().coerceIn(0, 255)
            val g = (c0[i * 3 + 1] * dim).toInt().coerceIn(0, 255)
            val b = (c0[i * 3 + 2] * dim).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
