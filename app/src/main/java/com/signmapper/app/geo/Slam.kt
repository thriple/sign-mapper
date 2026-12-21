package com.signmapper.app.geo

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One camera view of a scan for [Slam]: when it was taken ([t], seconds into the scan), its pose now
 * ([pose]; may already be corrected) and as ARCore first reported it ([raw]), and how to read its
 * depth and (keyframes only) its picture. Loaders may return null.
 */
class SlamView(
    val t: Float,
    val pose: FloatArray,
    val raw: FloatArray,
    val depth: () -> DepthImage?,
    val image: (() -> Gray?)? = null,
    /** Width of the full-size picture, which [intrinsics] are for (the loaded one may be smaller). */
    val fullWidth: Int = 0,
    /** fx, fy, cx, cy of the full-size picture. */
    val intrinsics: FloatArray? = null,
)

/**
 * The scan's SLAM back end, run once when a scan is finished (and by Memap Desktop): it re-solves
 * where the camera was at every moment by combining
 * - **ARCore's motion** between neighbouring views (looser where the phone turned fast),
 * - **ICP** between neighbouring depth frames (surfaces must line up),
 * - **loop closures**: places seen again, found from the keyframe pictures (ORB features matched,
 *   checked with depth) and from views near each other, each confirmed by ICP,
 * - **markers** seen more than once (supplemental: a strong, trusted link when there),
 * in one pose graph over heading and position (gravity from ARCore is kept). Loop and marker
 * links that disagree with everything else are dropped. The result is a correction for any moment
 * of the scan ([Result.at]), so points, pins, photos and markers can follow. Pure Kotlin.
 */
class Slam(
    private val thorough: Boolean = false,
    private val log: (String) -> Unit = {},
    /** 0..1 as the work goes (from several threads); each phase has a share of it ([Share]). */
    private val progress: (Float) -> Unit = {},
) {

    class Result(
        private val times: FloatArray,
        private val corrections: List<YawTransform>,
        /** Links used: ICP between neighbours, loop closures (pictures, nearby views), marker visits. */
        val icpLinks: Int,
        val pictureLoops: Int,
        val nearbyLoops: Int,
        val markerLinks: Int,
        /** Largest move of any camera position, cm. */
        val largestCm: Float,
        /** New pose of every input view, in input order. */
        val poses: List<FloatArray>,
    ) {
        /** The correction for something recorded at [t] seconds (unknown times, t < 0, are left alone). */
        fun at(t: Float): YawTransform = interpolate(times, corrections, t)
    }

    private class Node(val view: SlamView, val index: Int)

    private val maxNodes = if (thorough) 1500 else 600
    // Recently used depth views (~0.35 MB each), shared by the threads below.
    private val cache = object : LinkedHashMap<Int, DepthView?>(96, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, DepthView?>) = size > 64
    }

    /**
     * Solves the scan. [views] are every depth frame and keyframe (any order); [sightings] every
     * marker sighting. Null when there are too few views with depth to do anything.
     */
    fun run(views: List<SlamView>, sightings: List<Sighting>): Result? {
        val order = views.indices.sortedBy { views[it].t }
        // Thin out views on long scans to keep the graph quick to solve: keyframes (they carry the
        // pictures) get up to half the budget, depth frames the rest.
        val keyIdx = order.filter { views[it].image != null }
        val depthOnly = order.filter { views[it].image == null }
        val keyEvery = (keyIdx.size + maxNodes / 2 - 1) / (maxNodes / 2)
        val depthBudget = maxNodes - minOf(keyIdx.size, maxNodes / 2)
        val depthEvery = maxOf(1, (depthOnly.size + depthBudget - 1) / depthBudget)
        val chosen = HashSet<Int>()
        keyIdx.forEachIndexed { k, i -> if (k % maxOf(1, keyEvery) == 0) chosen += i }
        depthOnly.forEachIndexed { k, i -> if (k % depthEvery == 0) chosen += i }
        val nodes = order.filter { it in chosen }.mapIndexed { k, i -> Node(views[i], k) }
        if (nodes.size < 3) return null
        log("SLAM: ${nodes.size} views (${views.size} in the scan)")

        val g = PoseGraph()
        for (n in nodes) {
            val p = n.view.pose
            g.add(Level.heading(p), p[0].toDouble(), p[1].toDouble(), p[2].toDouble())
        }

        // ARCore's own motion between neighbours: trusted less when the phone turned or moved a lot.
        for (k in 1 until nodes.size) {
            val a = nodes[k - 1].view.raw; val b = nodes[k].view.raw
            val turn = Level.turn(a, b)
            val dist = hypot(hypot((b[0] - a[0]).toDouble(), (b[1] - a[1]).toDouble()), (b[2] - a[2]).toDouble())
            val gap = (nodes[k].view.t - nodes[k - 1].view.t).toDouble().coerceAtLeast(0.0)
            g.edge(k - 1, k, Level.between(a, b), PoseGraph.info(0.002 + 0.05 * turn + 0.002 * gap, 0.003 + 0.02 * dist + 0.01 * turn + 0.002 * gap))
        }

        // ICP between near neighbours in time.
        var icp = 0
        val steps = if (thorough) intArrayOf(1, 2, 4) else intArrayOf(1, 2)
        val odometry = nodes.indices.flatMap { b -> steps.filter { b - it >= 0 }.map { Triple(b - it, b, g.relative(b - it, b)) } }
        for ((k, r) in alignAll(nodes, odometry, Share.ODOMETRY).withIndex()) {
            val (a, b, guess) = odometry[k]
            if (r == null || !accept(r, guess, 0.10, 0.09, 0.6, 0.02)) continue
            g.edge(a, b, r.rel, r.info)
            icp++
        }
        log("SLAM: $icp ICP links")

        // Markers: each visit links the marker (one node per marker) to the view nearest in time.
        var markerLinks = 0
        val markerNode = HashMap<Int, Int>()
        val times = FloatArray(nodes.size) { nodes[it].view.t }
        for (v in Drift.visits(sightings)) {
            val k = nearest(times, v.t)
            if (abs(times[k] - v.t) > 1f) continue
            val m = Level.between(nodes[k].view.raw, v.pose)
            val dist = sqrt(m.dx * m.dx + m.dy * m.dy + m.dz * m.dz)
            val node = markerNode.getOrPut(v.number) {
                val c = cos(g.heading(k)); val s = sin(g.heading(k)); val p = g.position(k)
                g.add(g.heading(k) + m.yaw, p[0] + c * m.dx + s * m.dz, p[1] + m.dy, p[2] - s * m.dx + c * m.dz)
            }
            g.edge(k, node, m, PoseGraph.info(0.03, 0.01 + 0.01 * dist), robust = true)
            markerLinks++
        }
        g.optimize()

        // Loop closures from the keyframe pictures.
        val pictureLoops = pictureLoops(nodes, g)
        g.optimize()
        // Loop closures from views that are near each other now; again once the graph has settled.
        var nearbyLoops = 0
        val rounds = if (thorough) 2 else 1
        repeat(rounds) { i ->
            val each = (Share.NEARBY.endInclusive - Share.NEARBY.start) / rounds
            nearbyLoops += nearbyLoops(nodes, g, Share.NEARBY.start + i * each..Share.NEARBY.start + (i + 1) * each)
            g.optimize()
        }
        progress(1f)
        val active = g.edges.count { it.robust && it.active }
        val dropped = g.edges.count { it.robust && !it.active }
        log("SLAM: $pictureLoops picture loops, $nearbyLoops nearby loops, $markerLinks marker links; $active kept, $dropped dropped as disagreeing")

        // Corrections at each view: new pose = correction applied to the starting pose.
        val corrections = nodes.map { n ->
            val p = n.view.pose
            val angle = Level.wrap(g.heading(n.index) - Level.heading(p))
            val c = cos(angle); val s = sin(angle)
            val q = g.position(n.index)
            YawTransform(
                angle.toFloat(),
                (q[0] - (c * p[0] + s * p[2])).toFloat(),
                (q[1] - p[1]).toFloat(),
                (q[2] - (-s * p[0] + c * p[2])).toFloat(),
            )
        }
        var largest = 0.0
        for (n in nodes) {
            val p = n.view.pose; val q = g.position(n.index)
            largest = maxOf(largest, hypot(hypot(q[0] - p[0], q[1] - p[1]), q[2] - p[2]))
        }
        cache.clear()
        val poses = views.map { v -> Drift.moved(v.pose, interpolate(times, corrections, v.t)) }
        return Result(times, corrections, icp, pictureLoops, nearbyLoops, markerLinks, (largest * 100).toFloat(), poses)
    }

    private fun nearest(times: FloatArray, t: Float): Int {
        var best = 0
        for (k in times.indices) if (abs(times[k] - t) < abs(times[best] - t)) best = k
        return best
    }

    private fun view(n: Node): DepthView? {
        synchronized(cache) { if (cache.containsKey(n.index)) return cache[n.index] }
        // Built outside the lock (two threads may build the same view once; harmless).
        val v = runCatching { n.view.depth()?.let { DepthView(it, n.view.pose) } }.getOrNull()?.takeIf { it.valid >= 200 }
        synchronized(cache) { cache[n.index] = v }
        return v
    }

    /** ICP for every (target, source, guess), on all cores; results in the same order. */
    private fun alignAll(nodes: List<Node>, pairs: List<Triple<Int, Int, Rel4>>, share: ClosedFloatingPointRange<Float>): Array<Icp.Result?> {
        val out = arrayOfNulls<Icp.Result>(pairs.size)
        val tick = ticker(share, pairs.size)
        java.util.stream.IntStream.range(0, pairs.size).parallel().forEach { k ->
            val (a, b, guess) = pairs[k]
            out[k] = runCatching { align(nodes[a], nodes[b], guess) }.getOrNull()
            tick()
        }
        return out
    }

    /** Reports [share] filling as [count] pieces of work finish (on any thread). */
    private fun ticker(share: ClosedFloatingPointRange<Float>, count: Int): () -> Unit {
        val done = java.util.concurrent.atomic.AtomicInteger()
        progress(share.start)
        return { progress(share.start + (share.endInclusive - share.start) * done.incrementAndGet() / maxOf(1, count)) }
    }

    /** Each phase's share of the progress, from timing a thorough run (scan 11; the last 9% is the final solve). */
    private object Share {
        val ODOMETRY = 0f..0.26f
        val PICTURES = 0.26f..0.54f
        val PICTURE_LOOPS = 0.54f..0.61f
        val NEARBY = 0.61f..0.91f
    }

    private fun align(a: Node, b: Node, init: Rel4): Icp.Result? {
        val ta = view(a) ?: return null
        val sb = view(b) ?: return null
        // Sparse depth (plain walls close up, as in a tight corner) uses every pixel, else every other.
        return Icp.align(ta, sb, init, stride = if (minOf(ta.valid, sb.valid) < SPARSE) 1 else 2)
    }

    /** An ICP result is used when enough matched, well, and it didn't wander far from the guess. */
    private fun accept(r: Icp.Result, guess: Rel4, maxShift: Double, maxTurn: Double, share: Double, rms: Double): Boolean {
        val shift = hypot(hypot(r.rel.dx - guess.dx, r.rel.dy - guess.dy), r.rel.dz - guess.dz)
        return r.overlap >= (if (r.stride == 1) 200 else 400) && r.inlierShare >= share && r.rms <= rms &&
            shift <= maxShift && abs(Level.wrap(r.rel.yaw - guess.yaw)) <= maxTurn
    }

    /** Views now within reach of an earlier one, facing the same way: ICP decides if they overlap. */
    private fun nearbyLoops(nodes: List<Node>, g: PoseGraph, share: ClosedFloatingPointRange<Float>): Int {
        val forward = nodes.map { n ->
            // Viewing direction on the floor plane, turned by the current heading.
            val r = Level.tilt(n.view.pose)
            val h = g.heading(n.index)
            val fx = -r[2]; val fz = -r[8]
            val c = cos(h); val s = sin(h)
            doubleArrayOf(c * fx + s * fz, -s * fx + c * fz)
        }
        val connected = g.edges.filter { it.active }.map { minOf(it.i, it.j).toLong() shl 32 or maxOf(it.i, it.j).toLong() }.toHashSet()
        val tries = ArrayList<Triple<Int, Int, Rel4>>()
        val every = if (thorough) 1 else 2
        for (b in nodes.indices step every) {
            val pb = g.position(b)
            val candidates = ArrayList<Pair<Int, Double>>()
            for (a in 0 until b) {
                if (nodes[b].view.t - nodes[a].view.t < MIN_GAP) break
                val pa = g.position(a)
                val d = hypot(hypot(pa[0] - pb[0], pa[1] - pb[1]), pa[2] - pb[2])
                if (d > 0.8) continue
                val fa = forward[a]; val fb = forward[b]
                val la = hypot(fa[0], fa[1]); val lb = hypot(fb[0], fb[1])
                if (la > 0.3 && lb > 0.3 && (fa[0] * fb[0] + fa[1] * fb[1]) / (la * lb) < cos(Math.toRadians(35.0))) continue
                candidates += a to d
            }
            for ((a, _) in candidates.sortedBy { it.second }.take(2)) {
                if (!connected.add(a.toLong() shl 32 or b.toLong())) continue
                tries += Triple(a, b, g.relative(a, b))
            }
        }
        var added = 0
        for ((k, r) in alignAll(nodes, tries, share).withIndex()) {
            val (a, b, guess) = tries[k]
            if (r == null || !accept(r, guess, 0.3, 0.17, 0.6, 0.015)) continue
            g.edge(a, b, r.rel, r.info, robust = true)
            added++
        }
        return added
    }

    private class KeyLook(val node: Int, val features: List<Feature>, val points: FloatArray, val thumb: FloatArray)

    /** Keyframe pairs that look alike are matched by features, the matches lifted to 3D by depth. */
    private fun pictureLoops(nodes: List<Node>, g: PoseGraph): Int {
        // Pictures are read and their features found on all cores.
        val keyNodes = nodes.filter { it.view.image != null && it.view.intrinsics != null }
        val found = arrayOfNulls<KeyLook>(keyNodes.size)
        val read = ticker(Share.PICTURES, keyNodes.size)
        java.util.stream.IntStream.range(0, keyNodes.size).parallel().forEach { j ->
            found[j] = runCatching { look(keyNodes[j]) }.getOrNull()
            read()
        }
        val looks = found.filterNotNull()
        log("SLAM: ${looks.size} pictures read")
        if (looks.size < 2) return 0
        val tried = HashSet<Long>()
        val tries = ArrayList<Pair<KeyLook, KeyLook>>()
        for (bi in looks.indices) {
            val b = looks[bi]
            // Earlier keyframes that look most alike, plus the nearest ones now.
            val earlier = looks.subList(0, bi).filter { nodes[b.node].view.t - nodes[it.node].view.t >= MIN_GAP }
            if (earlier.isEmpty()) continue
            val bySight = earlier.map { it to Orb.similarity(it.thumb, b.thumb) }
                .filter { it.second > if (thorough) 0.3f else 0.5f }.sortedByDescending { it.second }
                .take(if (thorough) 12 else 4).map { it.first }
            val pb = g.position(b.node)
            val byPlace = earlier.sortedBy { val p = g.position(it.node); hypot(hypot(p[0] - pb[0], p[1] - pb[1]), p[2] - pb[2]) }
                .take(if (thorough) 6 else 2)
            for (a in (bySight + byPlace).distinct()) {
                if (tried.add(a.node.toLong() shl 32 or b.node.toLong())) tries += a to b
            }
        }
        // Matching, RANSAC and the ICP check, on all cores.
        val results = arrayOfNulls<Icp.Result>(tries.size)
        val guesses = arrayOfNulls<Rel4>(tries.size)
        val tick = ticker(Share.PICTURE_LOOPS, tries.size)
        java.util.stream.IntStream.range(0, tries.size).parallel().forEach { k ->
            val (a, b) = tries[k]
            runCatching {
                val rel = ransac(a, b) ?: return@runCatching
                guesses[k] = rel
                results[k] = align(nodes[a.node], nodes[b.node], rel)
            }
            tick()
        }
        var added = 0
        for (k in tries.indices) {
            val r = results[k] ?: continue
            val rel = guesses[k] ?: continue
            if (!accept(r, rel, 0.1, 0.09, 0.5, 0.02)) continue
            g.edge(tries[k].first.node, tries[k].second.node, r.rel, r.info, robust = true)
            added++
        }
        return added
    }

    /** A keyframe's features with their 3D points (from its depth); null without picture or depth. */
    private fun look(n: Node): KeyLook? {
        val load = n.view.image ?: return null
        val k = n.view.intrinsics ?: return null
        val img = load() ?: return null
        val dv = view(n) ?: return null
        val feats = Orb.detect(img, if (thorough) 500 else 300)
        // Each feature's 3D point in the view's level frame (NaN where there's no depth).
        val pts = FloatArray(feats.size * 3) { Float.NaN }
        val sc = img.width.toFloat() / n.view.fullWidth.coerceAtLeast(1)
        for ((i, f) in feats.withIndex()) {
            val rx = (f.x / sc + 0.5f / sc - k[2]) / k[0]
            val ry = (k[3] - (f.y / sc + 0.5f / sc)) / k[1]
            val du = (dv.depth.cx + dv.depth.fx * rx).toInt()
            val dvv = (dv.depth.cy - dv.depth.fy * ry).toInt()
            // Sure depth at the feature, else at a neighbouring depth pixel (depth is sparse on plain walls).
            var d = dv.depth.sureAt(du, dvv)
            if (d == 0f) {
                loop@ for (dy in -1..1) for (dx in -1..1) {
                    d = dv.depth.sureAt(du + dx, dvv + dy)
                    if (d != 0f) break@loop
                }
            }
            if (d == 0f) continue
            val cx = rx * d; val cy = ry * d; val cz = -d
            val t = dv.tilt
            pts[i * 3] = (t[0] * cx + t[1] * cy + t[2] * cz).toFloat()
            pts[i * 3 + 1] = (t[3] * cx + t[4] * cy + t[5] * cz).toFloat()
            pts[i * 3 + 2] = (t[6] * cx + t[7] * cy + t[8] * cz).toFloat()
        }
        return KeyLook(n.index, feats, pts, Orb.thumb(img))
    }

    /**
     * Heading and shift of [b] relative to [a] from their matched features' 3D points (two matches
     * fix it, gravity being known); null when too few matches agree.
     */
    private fun ransac(a: KeyLook, b: KeyLook): Rel4? {
        val matches = Orb.match(a.features, b.features).filter { (i, j) -> !a.points[i * 3].isNaN() && !b.points[j * 3].isNaN() }
        if (matches.size < MIN_INLIERS) return null
        val rnd = java.util.Random(matches.size.toLong())
        var best: List<Pair<Int, Int>> = emptyList()
        fun pa(i: Int, k: Int) = a.points[i * 3 + k].toDouble()
        fun pb(j: Int, k: Int) = b.points[j * 3 + k].toDouble()
        fun inliers(rel: Rel4): List<Pair<Int, Int>> {
            val c = cos(rel.yaw); val s = sin(rel.yaw)
            return matches.filter { (i, j) ->
                val x = c * pb(j, 0) + s * pb(j, 2) + rel.dx - pa(i, 0)
                val y = pb(j, 1) + rel.dy - pa(i, 1)
                val z = -s * pb(j, 0) + c * pb(j, 2) + rel.dz - pa(i, 2)
                x * x + y * y + z * z < 0.05 * 0.05
            }
        }
        repeat(300) {
            val m1 = matches[rnd.nextInt(matches.size)]; val m2 = matches[rnd.nextInt(matches.size)]
            if (m1 == m2) return@repeat
            val ax = pa(m2.first, 0) - pa(m1.first, 0); val az = pa(m2.first, 2) - pa(m1.first, 2)
            val bx = pb(m2.second, 0) - pb(m1.second, 0); val bz = pb(m2.second, 2) - pb(m1.second, 2)
            if (hypot(ax, az) < 0.1 || hypot(bx, bz) < 0.1) return@repeat
            if (abs((pa(m2.first, 1) - pa(m1.first, 1)) - (pb(m2.second, 1) - pb(m1.second, 1))) > 0.05) return@repeat
            val yaw = atan2(bz, bx) - atan2(az, ax)
            val c = cos(yaw); val s = sin(yaw)
            val rel = Rel4(yaw,
                pa(m1.first, 0) - (c * pb(m1.second, 0) + s * pb(m1.second, 2)),
                pa(m1.first, 1) - pb(m1.second, 1),
                pa(m1.first, 2) - (-s * pb(m1.second, 0) + c * pb(m1.second, 2)))
            val inl = inliers(rel)
            if (inl.size > best.size) best = inl
        }
        if (best.size < MIN_INLIERS || best.size < matches.size * 0.3) return null
        // Least-squares fit on the agreeing matches (turn on the floor plane, then the shift).
        var ax = 0.0; var ay = 0.0; var az = 0.0; var bx = 0.0; var by = 0.0; var bz = 0.0
        for ((i, j) in best) { ax += pa(i, 0); ay += pa(i, 1); az += pa(i, 2); bx += pb(j, 0); by += pb(j, 1); bz += pb(j, 2) }
        val n = best.size.toDouble()
        ax /= n; ay /= n; az /= n; bx /= n; by /= n; bz /= n
        var dot = 0.0; var cross = 0.0
        for ((i, j) in best) {
            val ux = pb(j, 0) - bx; val uz = pb(j, 2) - bz; val vx = pa(i, 0) - ax; val vz = pa(i, 2) - az
            dot += ux * vx + uz * vz
            cross += uz * vx - ux * vz
        }
        val yaw = atan2(cross, dot)
        val c = cos(yaw); val s = sin(yaw)
        return Rel4(yaw, ax - (c * bx + s * bz), ay - by, az - (-s * bx + c * bz))
    }

    companion object {
        /** Correction at [t], blended linearly between the two nearest views in time. */
        internal fun interpolate(times: FloatArray, corrections: List<YawTransform>, t: Float): YawTransform {
            if (t < 0f || times.isEmpty()) return YawTransform.IDENTITY
            if (t <= times[0]) return corrections[0]
            if (t >= times.last()) return corrections.last()
            var lo = 0; var hi = times.size - 1
            while (hi - lo > 1) { val mid = (lo + hi) / 2; if (times[mid] <= t) lo = mid else hi = mid }
            val w = (t - times[lo]) / (times[hi] - times[lo]).coerceAtLeast(1e-6f)
            val a = corrections[lo]; val b = corrections[hi]
            return YawTransform(
                a.angle + Level.wrap((b.angle - a.angle).toDouble()).toFloat() * w,
                a.tx + (b.tx - a.tx) * w, a.ty + (b.ty - a.ty) * w, a.tz + (b.tz - a.tz) * w,
            )
        }

        /** Views closer in time than this (s) are neighbours, not a return to a place. */
        const val MIN_GAP = 4f
        const val MIN_INLIERS = 15
        /** Depth views with fewer surface pixels than this are aligned using every pixel. */
        const val SPARSE = 3000
    }
}
