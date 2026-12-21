package com.signmapper.app.geo

import com.signmapper.app.export.KeyframeInfo
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Keyframe poses adjusted so their photos agree with each other, for splats without ghosting
 * (the "3D film without the glasses" look). Features are matched between keyframes that look the
 * same way (ORB, then refined to a fraction of a pixel), and every keyframe's 6-DoF pose plus a
 * shared focal-length scale, image-centre shift and lens distortion (one radial term, OpenCV's
 * k1) are solved so each match lies on the line where the other photo's pose says it must (Sampson epipolar error, robust, with priors that
 * keep the changes small). Pure Kotlin, no Android.
 */
object PhotoAlign {
    /** Pictures are matched at about this width. */
    const val WIDTH = 960

    private const val FEATURES = 2000
    private const val PARTNERS = 30
    private const val MAX_ANGLE_DEG = 50.0
    private const val MIN_BASELINE_M = 0.02
    private const val MIN_MATCHES = 20
    private const val MAX_MATCHES = 100
    private const val HUBER_PX = 1.0 // at WIDTH
    private const val ROT_SIGMA = 2.0 * Math.PI / 180 / 0.5
    private const val MOVE_SIGMA = 0.02 / 0.5
    private const val FOCAL_SIGMA = 0.01
    private const val CENTRE_SIGMA = 20.0 // px at WIDTH
    /** Lens term prior; `-Dmemap.k1=off` holds it at 0 (for comparisons). */
    private val K1_SIGMA = if (System.getProperty("memap.k1") == "off") 1e-9 else 0.1
    /** Shared parameters: focal scale, centre x, centre y, k1; then 6 per keyframe. */
    private const val SHARED = 4
    private const val BLOCK = SHARED + 12

    class Result(
        val poses: List<FloatArray>,
        val intrinsics: List<FloatArray>,
        val pairs: Int,
        /** Median of the pairs' median epipolar error, in pixels of the keyframes' full size. */
        val beforePx: Double,
        val afterPx: Double,
        val focalScale: Double,
        /** Lens distortion solved (OpenCV k1 on normalised coordinates; negative is barrel). */
        val k1: Double,
        val medianTurnDeg: Double,
        val medianMoveCm: Double,
    )

    /** Matched pixels (x, y pairs, at the matching width) of keyframes [i] and [j]. */
    internal class Pair(val i: Int, val j: Int, var p1: DoubleArray, var p2: DoubleArray) {
        val n get() = p1.size / 2
    }

    /**
     * Adjusted poses and intrinsics for [frames] (same order), or null when too little matched or
     * nothing improved. [gray] loads a keyframe picture at about [WIDTH] px wide. [progress]: 0..1,
     * from any thread.
     */
    /**
     * [g] brightened so its median reaches [TARGET_MEDIAN] of white in linear light (about 89/255 in
     * sRGB), by at most 2^10; never darkened. Highlights may clip. For feature detection only.
     * After Spirula Studio's "exposure for analysis" (auto mode).
     */
    fun brighten(g: Gray): Gray {
        val hist = IntArray(256)
        for (b in g.px) hist[b.toInt() and 0xFF]++
        var seen = 0
        var median = 0
        while (median < 255 && seen + hist[median] <= g.px.size / 2) { seen += hist[median]; median++ }
        val lin = toLinear(median / 255f)
        val gain = (TARGET_MEDIAN / maxOf(lin, 1e-6f)).coerceIn(1f, 1024f)
        if (gain < 1.05f) return g
        val lut = ByteArray(256) { v -> (toSrgb(minOf(1f, toLinear(v / 255f) * gain)) * 255f + 0.5f).toInt().toByte() }
        return Gray(g.width, g.height, ByteArray(g.px.size) { lut[g.px[it].toInt() and 0xFF] })
    }

    /** Median brightness [brighten] lifts dark photos to (linear light). */
    const val TARGET_MEDIAN = 0.1f

    private fun toLinear(c: Float) = if (c <= 0.04045f) c / 12.92f else Math.pow(((c + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
    private fun toSrgb(l: Float) = if (l <= 0.0031308f) l * 12.92f else (1.055 * Math.pow(l.toDouble(), 1 / 2.4) - 0.055).toFloat()

    /**
     * A second source of matches (Memap Desktop: ALIKED + LightGlue), asked for keyframe pairs ORB
     * matched poorly. Returns matched points as x1, y1, x2, y2, … in fractions of each picture's
     * width (any order), or null for none (e.g. out of time). Called from one thread.
     */
    fun interface Learned {
        fun matches(a: KeyframeInfo, b: KeyframeInfo): FloatArray?

        /** The share of its time limit used so far (0..1), so progress keeps pace when the limit cuts it short. */
        fun timeUsed(): Float = 0f
    }

    fun run(
        frames: List<KeyframeInfo>, gray: (KeyframeInfo) -> Gray?, log: (String) -> Unit = {},
        progress: (Float) -> Unit = {}, learned: Learned? = null,
    ): Result? {
        val n = frames.size
        if (n < 3) return null
        // Dark photos brightened first, so their corners pass the detector's fixed contrast threshold.
        val imgs = frames.indices.toList().parallelStream().map { gray(frames[it])?.let(::brighten) }.collect(java.util.stream.Collectors.toList())
        progress(0.05f)
        val feats = imgs.indices.toList().parallelStream().map { i -> imgs[i]?.let { Orb.detect(it, FEATURES) } ?: emptyList() }.collect(java.util.stream.Collectors.toList())
        progress(0.1f)
        val scale = DoubleArray(n) { i -> imgs[i]?.let { it.width.toDouble() / frames[i].width } ?: 1.0 }
        val model = model(frames, scale)
        val r0 = model.r0; val c0 = model.c0

        // Partners: keyframes looking within MAX_ANGLE_DEG of the same way, a little apart.
        val cosMax = cos(Math.toRadians(MAX_ANGLE_DEG))
        val chosen = HashSet<Long>()
        for (i in 0 until n) {
            if (imgs[i] == null) continue
            (0 until n).filter { j ->
                j != i && imgs[j] != null && dist(c0[i], c0[j]) >= MIN_BASELINE_M && axisCos(r0[i], r0[j]) >= cosMax
            }.sortedByDescending { axisCos(r0[i], r0[it]) }.take(PARTNERS).forEach { j ->
                chosen += minOf(i, j).toLong() * n + maxOf(i, j)
            }
        }
        val x0 = DoubleArray(SHARED + 6 * n).also { it[3] = storedK1(frames) }
        val done = java.util.concurrent.atomic.AtomicInteger()
        // Shares of the progress bar by time: learned matching can run for its whole time limit,
        // far longer than ORB or the fit, so a time-left estimate from the bar's speed holds.
        val orbShare = if (learned != null) 0.05f else 0.5f
        val learnedShare = 0.75f
        val fitFrom = if (learned != null) 0.1f + orbShare + learnedShare else 0.6f
        val keys = chosen.toList()
        val orb = keys.parallelStream().map { key ->
            val i = (key / n).toInt(); val j = (key % n).toInt()
            matchPair(i, j, imgs[i]!!, imgs[j]!!, feats[i], feats[j], model, x0)
                .also { progress(0.1f + orbShare * done.incrementAndGet() / chosen.size) }
        }.collect(java.util.stream.Collectors.toList())
        val byKey = HashMap<Long, Pair>()
        keys.forEachIndexed { k, key -> orb[k]?.let { byKey[key] = it } }
        log("Photo alignment: ${chosen.size} keyframe pairs tried, ${byKey.size} matched")
        if (learned != null) {
            // The pairs ORB matched poorly, each keyframe's closest partners first (so a time limit
            // still covers every keyframe), then the learned matches go through the same checks.
            val weak = keys.filter { (byKey[it]?.n ?: 0) < MAX_MATCHES / 2 }
            fun rank(key: Long): Int {
                val i = (key / n).toInt(); val j = (key % n).toInt()
                val ci = axisCos(r0[i], r0[j])
                return minOf(
                    (0 until n).count { it != i && axisCos(r0[i], r0[it]) > ci },
                    (0 until n).count { it != j && axisCos(r0[j], r0[it]) > ci },
                )
            }
            val order = weak.map { it to rank(it) }.sortedBy { it.second }.map { it.first }
            var better = 0; var asked = 0
            for ((k, key) in order.withIndex()) {
                val i = (key / n).toInt(); val j = (key % n).toInt()
                val m = learned.matches(frames[i], frames[j]) ?: break
                asked++
                learnedPair(i, j, imgs[i]!!, imgs[j]!!, m, model, x0)?.let { p ->
                    if (p.n > (byKey[key]?.n ?: 0)) { byKey[key] = p; better++ }
                }
                progress(0.1f + orbShare + learnedShare * maxOf((k + 1f) / order.size, learned.timeUsed()).coerceAtMost(1f))
            }
            log("Photo alignment: learned matching on $asked of ${order.size} weak pairs, $better improved; ${byKey.size} pairs matched")
        }
        val pairs = byKey.values.toList()
        if (pairs.size < n / 2) { log("Photo alignment: only ${pairs.size} keyframe pairs matched, left as they are"); return null }
        return fit(frames, scale, pairs, log) { progress(fitFrom + (1 - fitFrom) * it) }
    }

    private fun model(frames: List<KeyframeInfo>, scale: DoubleArray) = Model(
        frames.size,
        Array(frames.size) { i -> DoubleArray(4) { frames[i].intrinsics[it] * scale[i] } },
        Array(frames.size) { cvRotation(frames[it].pose) },
        Array(frames.size) { i -> DoubleArray(3) { frames[i].pose[it].toDouble() } },
    )

    /** Solves poses and intrinsics from matches ([scale]: matching width / keyframe width, per keyframe). */
    internal fun fit(
        frames: List<KeyframeInfo>, scale: DoubleArray, pairs: List<Pair>, log: (String) -> Unit = {},
        progress: (Float) -> Unit = {},
    ): Result? {
        val n = frames.size
        val model = model(frames, scale)
        // An earlier run's lens term is the starting point (k1 is absolute, so runs don't compound).
        val x0 = DoubleArray(SHARED + 6 * n).also { it[3] = storedK1(frames) }
        val before = medianError(pairs, model, x0, frames, scale)
        val x = x0.copyOf()
        solve(pairs, model, x, 25) { progress(0.5f * it) }
        // Matches far off the solved lines are mismatches: drop them and solve again.
        for (p in pairs) keepWithin(p, model, x, 3 * HUBER_PX)
        val kept = pairs.filter { it.n >= MIN_MATCHES / 2 }
        solve(kept, model, x, 25) { progress(0.5f + 0.5f * it) }
        val after = medianError(kept, model, x, frames, scale)
        if (after >= before * 0.95) { log("Photo alignment: no gain (%.1f px), left as they are".format(before)); return null }

        val turns = DoubleArray(n) { i -> Math.toDegrees(norm(x, SHARED + 6 * i)) }
        val moves = DoubleArray(n) { i -> 100 * norm(x, SHARED + 3 + 6 * i) }
        val poses = List(n) { i -> glPose(model.rotation(x, i), model.centre(x, i)) }
        // fx, fy, cx, cy, then k1 (Transforms writes it for the trainer's OpenCV camera).
        val intrinsics = List(n) { i ->
            val k = frames[i].intrinsics.copyOf(5)
            k[0] = (k[0] * (1 + x[0])).toFloat(); k[1] = (k[1] * (1 + x[0])).toFloat()
            k[2] = (k[2] + x[1] / scale[i]).toFloat(); k[3] = (k[3] + x[2] / scale[i]).toFloat()
            k[4] = x[3].toFloat()
            k
        }
        log("Photo alignment: focal x%.3f, lens k1 %.3f".format(1 + x[0], x[3]))
        return Result(poses, intrinsics, kept.size, before, after, 1 + x[0], x[3], turns.sorted()[n / 2], moves.sorted()[n / 2])
    }

    /** The k1 an earlier photo alignment stored with the keyframes (intrinsics[4]), else 0. */
    private fun storedK1(frames: List<KeyframeInfo>) = frames.map { it.intrinsics.getOrElse(4) { 0f }.toDouble() }.average()

    /** The poses and intrinsics for a parameter vector: shared focal scale, centre shift and k1, then 6 per keyframe. */
    private class Model(val n: Int, val k0: Array<DoubleArray>, val r0: Array<DoubleArray>, val c0: Array<DoubleArray>) {
        fun rotation(x: DoubleArray, i: Int): DoubleArray = mul(r0[i], rotvec(x[SHARED + 6 * i], x[SHARED + 1 + 6 * i], x[SHARED + 2 + 6 * i]))
        fun centre(x: DoubleArray, i: Int) = DoubleArray(3) { c0[i][it] + x[SHARED + 3 + 6 * i + it] }
        /**
         * Pixel ([u], [v]) of keyframe [i] (at the matching width) with the lens distortion taken
         * out: OpenCV's x_d = x_u (1 + k1 r_u²) inverted by fixed-point steps, into [out] at [at].
         */
        fun undistort(x: DoubleArray, i: Int, u: Double, v: Double, out: DoubleArray, at: Int) {
            val k = k0[i]
            val fx = k[0] * (1 + x[0]); val fy = k[1] * (1 + x[0]); val cx = k[2] + x[1]; val cy = k[3] + x[2]
            val k1 = x[3]
            val xd = (u - cx) / fx; val yd = (v - cy) / fy
            var xu = xd; var yu = yd
            repeat(4) {
                val f = 1 + k1 * (xu * xu + yu * yu)
                xu = xd / f; yu = yd / f
            }
            out[at] = cx + fx * xu; out[at + 1] = cy + fy * yu
        }
        /** Fundamental matrix taking pixels of i to lines in j. */
        fun fundamental(x: DoubleArray, i: Int, j: Int): DoubleArray {
            val ri = rotation(x, i); val rj = rotation(x, j)
            val ci = centre(x, i); val cj = centre(x, j)
            val r = mul(transpose(rj), ri)
            val d = DoubleArray(3) { ci[it] - cj[it] }
            val t = mulVec(transpose(rj), d)
            val l = sqrt(t[0] * t[0] + t[1] * t[1] + t[2] * t[2])
            for (a in 0..2) t[a] /= l
            val tx = doubleArrayOf(0.0, -t[2], t[1], t[2], 0.0, -t[0], -t[1], t[0], 0.0)
            val e = mul(tx, r)
            return mul(mul(transpose(kInv(x, j)), e), kInv(x, i))
        }
        private fun kInv(x: DoubleArray, i: Int): DoubleArray {
            val k = k0[i]
            val fx = k[0] * (1 + x[0]); val fy = k[1] * (1 + x[0]); val cx = k[2] + x[1]; val cy = k[3] + x[2]
            return doubleArrayOf(1 / fx, 0.0, -cx / fx, 0.0, 1 / fy, -cy / fy, 0.0, 0.0, 1.0)
        }
    }

    /** Signed Sampson errors of a pair's matches, in pixels at the matching width. */
    private fun errors(p: Pair, model: Model, x: DoubleArray, out: DoubleArray = DoubleArray(p.n)): DoubleArray {
        val f = model.fundamental(x, p.i, p.j)
        val q = DoubleArray(4)
        for (k in 0 until p.n) {
            model.undistort(x, p.i, p.p1[2 * k], p.p1[2 * k + 1], q, 0)
            model.undistort(x, p.j, p.p2[2 * k], p.p2[2 * k + 1], q, 2)
            val u1 = q[0]; val v1 = q[1]; val u2 = q[2]; val v2 = q[3]
            val a = f[0] * u1 + f[1] * v1 + f[2]; val b = f[3] * u1 + f[4] * v1 + f[5]; val c = f[6] * u1 + f[7] * v1 + f[8]
            val a2 = f[0] * u2 + f[3] * v2 + f[6]; val b2 = f[1] * u2 + f[4] * v2 + f[7]
            val num = u2 * a + v2 * b + c
            out[k] = num / sqrt(a * a + b * b + a2 * a2 + b2 * b2).coerceAtLeast(1e-12)
        }
        return out
    }

    private fun medianError(pairs: List<Pair>, model: Model, x: DoubleArray, frames: List<KeyframeInfo>, scale: DoubleArray): Double {
        val per = pairs.map { p ->
            // Sampson error is about half the sum of both point-to-line distances: double it to compare with them.
            val e = errors(p, model, x).map { abs(it) }.sorted()
            2 * e[e.size / 2] / scale[p.i]
        }.sorted()
        return per[per.size / 2]
    }

    private fun keepWithin(p: Pair, model: Model, x: DoubleArray, limit: Double) {
        val e = errors(p, model, x)
        val keep = e.indices.filter { abs(e[it]) <= limit }
        p.p1 = DoubleArray(keep.size * 2) { p.p1[2 * keep[it / 2] + it % 2] }
        p.p2 = DoubleArray(keep.size * 2) { p.p2[2 * keep[it / 2] + it % 2] }
    }

    /**
     * Levenberg-Marquardt over all parameters, Huber-weighted, with numeric derivatives per pair
     * (each match depends on the shared 3 and the two keyframes' 6).
     */
    private fun solve(pairs: List<Pair>, model: Model, x: DoubleArray, iterations: Int, progress: (Float) -> Unit = {}) {
        val m = x.size
        val prior = DoubleArray(m) { k ->
            when {
                k == 0 -> 1 / (FOCAL_SIGMA * FOCAL_SIGMA)
                k < 3 -> 1 / (CENTRE_SIGMA * CENTRE_SIGMA)
                k == 3 -> 1 / (K1_SIGMA * K1_SIGMA)
                (k - SHARED) % 6 < 3 -> 1 / (ROT_SIGMA * ROT_SIGMA)
                else -> 1 / (MOVE_SIGMA * MOVE_SIGMA)
            }
        }
        fun cost(v: DoubleArray): Double {
            var s = pairs.parallelStream().mapToDouble { p -> errors(p, model, v).sumOf { huber(it) } }.sum()
            for (k in 0 until m) s += 0.5 * prior[k] * v[k] * v[k]
            return s
        }
        var lambda = 1e-3
        var current = cost(x)
        repeat(iterations) { iteration ->
            progress(iteration.toFloat() / iterations)
            val h = DoubleArray(m * m)
            val g = DoubleArray(m)
            val blocks = pairs.parallelStream().map { p -> block(p, model, x) }.collect(java.util.stream.Collectors.toList())
            for ((p, blk) in pairs.zip(blocks)) {
                val idx = indices(p)
                for (a in 0 until BLOCK) {
                    g[idx[a]] += blk[BLOCK * BLOCK + a]
                    for (b in 0 until BLOCK) h[idx[a] * m + idx[b]] += blk[a * BLOCK + b]
                }
            }
            for (k in 0 until m) { h[k * m + k] += prior[k]; g[k] += prior[k] * x[k] }
            var accepted = false
            while (!accepted && lambda < 1e8) {
                val a = h.copyOf()
                for (k in 0 until m) a[k * m + k] += lambda * h[k * m + k]
                val step = cholSolve(a, g, m)
                if (step == null) { lambda *= 10; continue }
                val trial = DoubleArray(m) { x[it] - step[it] }
                val c = cost(trial)
                if (c < current) {
                    val gain = (current - c) / current
                    System.arraycopy(trial, 0, x, 0, m)
                    current = c
                    lambda = maxOf(lambda / 3, 1e-7)
                    accepted = true
                    if (gain < 1e-5) return
                } else lambda *= 10
            }
            if (!accepted) return
        }
    }

    private fun huber(r: Double): Double = if (abs(r) <= HUBER_PX) 0.5 * r * r else HUBER_PX * (abs(r) - 0.5 * HUBER_PX)

    private fun indices(p: Pair) = IntArray(BLOCK) { a ->
        when {
            a < SHARED -> a
            a < SHARED + 6 -> SHARED + 6 * p.i + (a - SHARED)
            else -> SHARED + 6 * p.j + (a - SHARED - 6)
        }
    }

    /** A pair's BLOCK×BLOCK share of JᵀWJ, then its BLOCK of JᵀWr (IRLS Huber weights). */
    private fun block(p: Pair, model: Model, x: DoubleArray): DoubleArray {
        val idx = indices(p)
        val r = errors(p, model, x)
        val cnt = p.n
        val jac = Array(BLOCK) { DoubleArray(cnt) }
        val v = x.copyOf()
        val tmp = DoubleArray(cnt)
        for (a in 0 until BLOCK) {
            val k = idx[a]
            val eps = if (k in 1..2) 1e-3 else 1e-6
            v[k] = x[k] + eps
            errors(p, model, v, tmp)
            for (q in 0 until cnt) jac[a][q] = (tmp[q] - r[q]) / eps
            v[k] = x[k]
        }
        val out = DoubleArray(BLOCK * BLOCK + BLOCK)
        for (q in 0 until cnt) {
            val w = if (abs(r[q]) <= HUBER_PX) 1.0 else HUBER_PX / abs(r[q])
            for (a in 0 until BLOCK) {
                val ja = jac[a][q] * w
                out[BLOCK * BLOCK + a] += ja * r[q]
                for (b in a until BLOCK) out[a * BLOCK + b] += ja * jac[b][q]
            }
        }
        for (a in 0 until BLOCK) for (b in 0 until a) out[a * BLOCK + b] = out[b * BLOCK + a]
        return out
    }

    /** Solves A s = b for symmetric positive-definite A (m×m); null if it isn't. */
    private fun cholSolve(a: DoubleArray, b: DoubleArray, m: Int): DoubleArray? {
        for (j in 0 until m) {
            var d = a[j * m + j]
            for (k in 0 until j) d -= a[j * m + k] * a[j * m + k]
            if (d <= 0) return null
            val l = sqrt(d)
            a[j * m + j] = l
            for (i in j + 1 until m) {
                var s = a[i * m + j]
                val ri = i * m; val rj = j * m
                for (k in 0 until j) s -= a[ri + k] * a[rj + k]
                a[i * m + j] = s / l
            }
        }
        val y = DoubleArray(m)
        for (i in 0 until m) { var s = b[i]; for (k in 0 until i) s -= a[i * m + k] * y[k]; y[i] = s / a[i * m + i] }
        for (i in m - 1 downTo 0) { var s = y[i]; for (k in i + 1 until m) s -= a[k * m + i] * y[k]; y[i] = s / a[i * m + i] }
        return y
    }

    /**
     * Matches between keyframes i and j: ORB, each refined in j to a fraction of a pixel (patch
     * tracking), and kept when near the line the current poses predict. Null if too few.
     */
    private fun matchPair(i: Int, j: Int, a: Gray, b: Gray, fa: List<Feature>, fb: List<Feature>, model: Model, x: DoubleArray): Pair? {
        val m = guidedMatch(fa, fb, model.fundamental(x, i, j))
        if (m.size < MIN_MATCHES) return null
        val p1 = ArrayList<Double>(); val p2 = ArrayList<Double>()
        for ((ia, ib) in m) {
            val f = fa[ia]; val g = fb[ib]
            val r = refine(a, b, f.x.toInt(), f.y.toInt(), g.x.toDouble(), g.y.toDouble()) ?: continue
            p1 += f.x.toDouble(); p1 += f.y.toDouble(); p2 += r[0]; p2 += r[1]
        }
        return finish(i, j, p1, p2)
    }

    /**
     * Learned matches ([m]: x1, y1, x2, y2 in fractions of the width) between keyframes i and j,
     * kept when near the line the current poses predict and refined in j by patch tracking, as
     * ORB's are. Null if too few.
     */
    private fun learnedPair(i: Int, j: Int, a: Gray, b: Gray, m: FloatArray, model: Model, x: DoubleArray): Pair? {
        if (m.size / 4 < MIN_MATCHES) return null
        val f = model.fundamental(x, i, j)
        val p1 = ArrayList<Double>(); val p2 = ArrayList<Double>()
        for (k in 0 until m.size / 4) {
            val u1 = (m[4 * k] * a.width).toDouble(); val v1 = (m[4 * k + 1] * a.width).toDouble()
            val u2 = (m[4 * k + 2] * b.width).toDouble(); val v2 = (m[4 * k + 3] * b.width).toDouble()
            val la = f[0] * u1 + f[1] * v1 + f[2]; val lb = f[3] * u1 + f[4] * v1 + f[5]; val lc = f[6] * u1 + f[7] * v1 + f[8]
            val a2 = f[0] * u2 + f[3] * v2 + f[6]; val b2 = f[1] * u2 + f[4] * v2 + f[7]
            val num = u2 * la + v2 * lb + lc
            if (num * num > GUIDE_PX * GUIDE_PX * (la * la + lb * lb + a2 * a2 + b2 * b2)) continue
            val ax = u1.toInt(); val ay = v1.toInt()
            val rr = refine(a, b, ax, ay, u2, v2) ?: continue
            p1 += ax.toDouble(); p1 += ay.toDouble(); p2 += rr[0]; p2 += rr[1]
        }
        return finish(i, j, p1, p2)
    }

    /** A pair from refined matches: null under [MIN_MATCHES], at most [MAX_MATCHES] (a fixed random choice). */
    private fun finish(i: Int, j: Int, p1: List<Double>, p2: List<Double>): Pair? {
        val pair = Pair(i, j, p1.toDoubleArray(), p2.toDoubleArray())
        if (pair.n < MIN_MATCHES) return null
        if (pair.n > MAX_MATCHES) {
            val rnd = java.util.Random(i * 100003L + j)
            val order = (0 until pair.n).shuffled(rnd).take(MAX_MATCHES)
            pair.p1 = DoubleArray(MAX_MATCHES * 2) { pair.p1[2 * order[it / 2] + it % 2] }
            pair.p2 = DoubleArray(MAX_MATCHES * 2) { pair.p2[2 * order[it / 2] + it % 2] }
        }
        return pair
    }

    /**
     * Mutual best descriptor matches, clearly better than the second best, among features near the
     * line the current poses predict ([GUIDE_PX]): with few candidates each, far more match than
     * across whole pictures.
     */
    private fun guidedMatch(fa: List<Feature>, fb: List<Feature>, f: DoubleArray): List<kotlin.Pair<Int, Int>> {
        if (fa.isEmpty() || fb.isEmpty()) return emptyList()
        val near = Array(fa.size) { IntArray(0) }
        val back = Array(fb.size) { ArrayList<Int>() }
        val cand = ArrayList<Int>()
        for ((ia, p) in fa.withIndex()) {
            val u1 = p.x.toDouble(); val v1 = p.y.toDouble()
            val a = f[0] * u1 + f[1] * v1 + f[2]; val b = f[3] * u1 + f[4] * v1 + f[5]; val c = f[6] * u1 + f[7] * v1 + f[8]
            cand.clear()
            for ((ib, q) in fb.withIndex()) {
                val u2 = q.x.toDouble(); val v2 = q.y.toDouble()
                val a2 = f[0] * u2 + f[3] * v2 + f[6]; val b2 = f[1] * u2 + f[4] * v2 + f[7]
                val num = u2 * a + v2 * b + c
                if (num * num <= GUIDE_PX * GUIDE_PX * (a * a + b * b + a2 * a2 + b2 * b2)) cand += ib
            }
            near[ia] = cand.toIntArray()
            for (ib in cand) back[ib] += ia
        }
        fun best(d: (Int) -> Int, list: IntArray): Int {
            var b1 = Int.MAX_VALUE; var b2 = Int.MAX_VALUE; var bi = -1
            for (k in list) { val dd = d(k); if (dd < b1) { b2 = b1; b1 = dd; bi = k } else if (dd < b2) b2 = dd }
            return if (b1 <= 64 && b1 < 0.8 * b2) bi else -1
        }
        val out = ArrayList<kotlin.Pair<Int, Int>>()
        for (ia in fa.indices) {
            val ib = best({ Orb.distance(fa[ia].bits, fb[it].bits) }, near[ia])
            if (ib < 0) continue
            if (best({ Orb.distance(fb[ib].bits, fa[it].bits) }, back[ib].toIntArray()) == ia) out += ia to ib
        }
        return out
    }

    private const val GUIDE_PX = 15.0 // at WIDTH

    private const val HALF = 5 // 11×11 patch

    /**
     * Where the patch of [a] around (ax, ay) sits in [b], starting from (bx, by): Lucas-Kanade
     * translation with brightness offset, to a fraction of a pixel. Null if it drifts, doesn't
     * settle or doesn't look alike.
     */
    private fun refine(a: Gray, b: Gray, ax: Int, ay: Int, bx: Double, by: Double): DoubleArray? {
        if (ax < HALF || ay < HALF || ax >= a.width - HALF || ay >= a.height - HALF) return null
        val size = (2 * HALF + 1) * (2 * HALF + 1)
        val ref = DoubleArray(size)
        var k = 0
        for (dy in -HALF..HALF) for (dx in -HALF..HALF) ref[k++] = a.at(ax + dx, ay + dy).toDouble()
        val refMean = ref.average()
        var x = bx; var y = by
        val cur = DoubleArray(size); val gx = DoubleArray(size); val gy = DoubleArray(size)
        for (iter in 0 until 15) {
            if (x < HALF + 1 || y < HALF + 1 || x >= b.width - HALF - 2 || y >= b.height - HALF - 2) return null
            k = 0
            for (dy in -HALF..HALF) for (dx in -HALF..HALF) {
                val px = x + dx; val py = y + dy
                cur[k] = sample(b, px, py)
                gx[k] = 0.5 * (sample(b, px + 1, py) - sample(b, px - 1, py))
                gy[k] = 0.5 * (sample(b, px, py + 1) - sample(b, px, py - 1))
                k++
            }
            val curMean = cur.average()
            var sxx = 0.0; var sxy = 0.0; var syy = 0.0; var ex = 0.0; var ey = 0.0
            for (q in 0 until size) {
                val e = (ref[q] - refMean) - (cur[q] - curMean)
                sxx += gx[q] * gx[q]; sxy += gx[q] * gy[q]; syy += gy[q] * gy[q]
                ex += gx[q] * e; ey += gy[q] * e
            }
            val det = sxx * syy - sxy * sxy
            if (det < 1e-6 * (sxx + syy) * (sxx + syy)) return null
            val sx = (syy * ex - sxy * ey) / det
            val sy = (sxx * ey - sxy * ex) / det
            x += sx; y += sy
            if (abs(x - bx) > 3 || abs(y - by) > 3) return null
            if (sx * sx + sy * sy < 1e-3) {
                // Must look alike once lined up.
                var num = 0.0; var da = 0.0; var db = 0.0
                for (q in 0 until size) { val u = ref[q] - refMean; val w = cur[q] - curMean; num += u * w; da += u * u; db += w * w }
                return if (num / sqrt(da * db + 1e-9) >= 0.7) doubleArrayOf(x, y) else null
            }
        }
        return null
    }

    private fun sample(g: Gray, x: Double, y: Double): Double {
        val x0 = x.toInt(); val y0 = y.toInt()
        val fx = x - x0; val fy = y - y0
        val a = g.at(x0, y0); val b = g.at(x0 + 1, y0); val c = g.at(x0, y0 + 1); val d = g.at(x0 + 1, y0 + 1)
        return (a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy
    }

    // --- small 3×3 helpers (row-major) ---

    /** Camera-to-world rotation in the computer-vision convention (+Y down, looking down +Z). */
    private fun cvRotation(p: FloatArray): DoubleArray {
        val x = p[3].toDouble(); val y = p[4].toDouble(); val z = p[5].toDouble(); val w = p[6].toDouble()
        val r = doubleArrayOf(
            1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
            2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
            2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y),
        )
        for (row in 0..2) { r[row * 3 + 1] = -r[row * 3 + 1]; r[row * 3 + 2] = -r[row * 3 + 2] }
        return r
    }

    /** Back to a pose (tx, ty, tz, qx, qy, qz, qw) in the OpenGL convention. */
    private fun glPose(cv: DoubleArray, c: DoubleArray): FloatArray {
        val r = cv.copyOf()
        for (row in 0..2) { r[row * 3 + 1] = -r[row * 3 + 1]; r[row * 3 + 2] = -r[row * 3 + 2] }
        val tr = r[0] + r[4] + r[8]
        val q = DoubleArray(4)
        if (tr > 0) {
            val s = sqrt(tr + 1) * 2
            q[3] = 0.25 * s; q[0] = (r[7] - r[5]) / s; q[1] = (r[2] - r[6]) / s; q[2] = (r[3] - r[1]) / s
        } else if (r[0] > r[4] && r[0] > r[8]) {
            val s = sqrt(1 + r[0] - r[4] - r[8]) * 2
            q[3] = (r[7] - r[5]) / s; q[0] = 0.25 * s; q[1] = (r[1] + r[3]) / s; q[2] = (r[2] + r[6]) / s
        } else if (r[4] > r[8]) {
            val s = sqrt(1 + r[4] - r[0] - r[8]) * 2
            q[3] = (r[2] - r[6]) / s; q[0] = (r[1] + r[3]) / s; q[1] = 0.25 * s; q[2] = (r[5] + r[7]) / s
        } else {
            val s = sqrt(1 + r[8] - r[0] - r[4]) * 2
            q[3] = (r[3] - r[1]) / s; q[0] = (r[2] + r[6]) / s; q[1] = (r[5] + r[7]) / s; q[2] = 0.25 * s
        }
        val l = sqrt(q.sumOf { it * it })
        return floatArrayOf(c[0].toFloat(), c[1].toFloat(), c[2].toFloat(), (q[0] / l).toFloat(), (q[1] / l).toFloat(), (q[2] / l).toFloat(), (q[3] / l).toFloat())
    }

    private fun rotvec(x: Double, y: Double, z: Double): DoubleArray {
        val t = sqrt(x * x + y * y + z * z)
        if (t < 1e-12) return doubleArrayOf(1.0, -z, y, z, 1.0, -x, -y, x, 1.0)
        val kx = x / t; val ky = y / t; val kz = z / t
        val c = cos(t); val s = sin(t); val v = 1 - c
        return doubleArrayOf(
            c + kx * kx * v, kx * ky * v - kz * s, kx * kz * v + ky * s,
            ky * kx * v + kz * s, c + ky * ky * v, ky * kz * v - kx * s,
            kz * kx * v - ky * s, kz * ky * v + kx * s, c + kz * kz * v,
        )
    }

    private fun mul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { k ->
        val r = k / 3; val c = k % 3
        a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
    }

    private fun mulVec(a: DoubleArray, v: DoubleArray) = DoubleArray(3) { r -> a[r * 3] * v[0] + a[r * 3 + 1] * v[1] + a[r * 3 + 2] * v[2] }

    private fun transpose(a: DoubleArray) = DoubleArray(9) { k -> a[(k % 3) * 3 + k / 3] }

    /** Cosine between two cameras' viewing directions (their third columns). */
    private fun axisCos(a: DoubleArray, b: DoubleArray) = a[2] * b[2] + a[5] * b[5] + a[8] * b[8]

    private fun dist(a: DoubleArray, b: DoubleArray) =
        sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))

    private fun norm(x: DoubleArray, at: Int) = sqrt(x[at] * x[at] + x[at + 1] * x[at + 1] + x[at + 2] * x[at + 2])
}
