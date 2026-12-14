package com.signmapper.app.geo

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Turn about the vertical (Y) axis by [angle] radians, then shift: p' = R(angle) p + t.
 * AR world coordinates already have Y pointing up, so lining up two scans only needs a
 * turn about Y and a shift; leaving tilt out keeps a slightly misread marker from tilting a room.
 * R maps (x, z) to (cos*x + sin*z, -sin*x + cos*z), which lowers a direction's atan2(z, x) by angle.
 */
data class YawTransform(val angle: Float, val tx: Float, val ty: Float, val tz: Float) {
    private val c = cos(angle)
    private val s = sin(angle)

    /** Writes the moved point into out[0..2]. */
    fun apply(x: Float, y: Float, z: Float, out: FloatArray) {
        out[0] = c * x + s * z + tx
        out[1] = y + ty
        out[2] = -s * x + c * z + tz
    }

    /** This transform, then [next]. */
    fun then(next: YawTransform): YawTransform {
        val nc = cos(next.angle)
        val ns = sin(next.angle)
        return YawTransform(
            angle + next.angle,
            nc * tx + ns * tz + next.tx,
            ty + next.ty,
            -ns * tx + nc * tz + next.tz,
        )
    }

    companion object {
        val IDENTITY = YawTransform(0f, 0f, 0f, 0f)
    }
}

object Align {

    /** Direction of a marker's X axis (along the printed pattern's width) on the floor plane, as atan2(z, x). */
    fun heading(pose: FloatArray): Float {
        val qx = pose[3]; val qy = pose[4]; val qz = pose[5]; val qw = pose[6]
        // Rotate (1, 0, 0) by the quaternion.
        val ax = 1f - 2f * (qy * qy + qz * qz)
        val az = 2f * (qx * qz - qw * qy)
        return atan2(az, ax)
    }

    /**
     * Maps scan B's coordinates into scan A's, given the same marker's pose in each
     * (pose = tx, ty, tz, qx, qy, qz, qw).
     */
    fun between(markerInB: FloatArray, markerInA: FloatArray): YawTransform {
        val angle = heading(markerInB) - heading(markerInA)
        val c = cos(angle)
        val s = sin(angle)
        val bx = markerInB[0]; val by = markerInB[1]; val bz = markerInB[2]
        return YawTransform(
            angle,
            markerInA[0] - (c * bx + s * bz),
            markerInA[1] - by,
            markerInA[2] - (-s * bx + c * bz),
        )
    }

    /** Markers closer together than this (on the floor plane) can't give the turn from their positions. */
    const val MIN_SPREAD = 0.5f
    /** A shared marker this far (m) from where the others put it is set aside as a misread. */
    const val MAX_RESIDUAL = 0.25f

    /**
     * Maps scan B into scan A from every marker both saw ([pairs]: pose in B, pose in A).
     * One marker: [between]. Several: the turn comes from where the markers are relative to each
     * other (much steadier than one marker's printed direction) when they're at least [MIN_SPREAD]
     * apart, else from the average of their directions; the shift lines up their centres. With three
     * or more, a marker that disagrees by more than [MAX_RESIDUAL] is dropped and the rest refitted.
     */
    fun fit(pairs: List<Pair<FloatArray, FloatArray>>): YawTransform {
        require(pairs.isNotEmpty())
        if (pairs.size == 1) return between(pairs[0].first, pairs[0].second)
        var use = pairs
        while (true) {
            val t = fitAll(use)
            if (use.size < 3) {
                // Two markers: if they disagree with each other there's no telling which is wrong.
                return if (use.size == 2 && worst(use, t).second > MAX_RESIDUAL) between(use[0].first, use[0].second) else t
            }
            val (i, r) = worst(use, t)
            if (r <= MAX_RESIDUAL) return t
            use = use.filterIndexed { k, _ -> k != i }
        }
    }

    private fun worst(pairs: List<Pair<FloatArray, FloatArray>>, t: YawTransform): Pair<Int, Float> {
        val out = FloatArray(3)
        var worstI = 0
        var worstR = -1f
        for ((i, p) in pairs.withIndex()) {
            val (b, a) = p
            t.apply(b[0], b[1], b[2], out)
            val r = hypot(hypot(out[0] - a[0], out[1] - a[1]), out[2] - a[2])
            if (r > worstR) { worstR = r; worstI = i }
        }
        return worstI to worstR
    }

    private fun fitAll(pairs: List<Pair<FloatArray, FloatArray>>): YawTransform {
        val n = pairs.size
        var bx = 0f; var by = 0f; var bz = 0f; var ax = 0f; var ay = 0f; var az = 0f
        for ((b, a) in pairs) { bx += b[0]; by += b[1]; bz += b[2]; ax += a[0]; ay += a[1]; az += a[2] }
        bx /= n; by /= n; bz /= n; ax /= n; ay /= n; az /= n
        var spread = 0f
        for (i in 0 until n) for (j in i + 1 until n) {
            val p = pairs[i].second; val q = pairs[j].second
            spread = maxOf(spread, hypot(p[0] - q[0], p[2] - q[2]))
        }
        val angle = if (spread >= MIN_SPREAD) {
            // Least-squares turn on the floor plane: R lowers a direction's angle by `angle`, so
            // angle = arg(sum of b * conj(a)) over the centred positions.
            var cross = 0f; var dot = 0f
            for ((b, a) in pairs) {
                val ux = b[0] - bx; val uz = b[2] - bz; val vx = a[0] - ax; val vz = a[2] - az
                dot += ux * vx + uz * vz
                cross += uz * vx - ux * vz
            }
            atan2(cross, dot)
        } else {
            // Mean of the markers' own turns (as a direction, so ±180° can't cancel out).
            var c = 0f; var s = 0f
            for ((b, a) in pairs) { val t = between(b, a).angle; c += cos(t); s += sin(t) }
            atan2(s, c)
        }
        val c = cos(angle); val s = sin(angle)
        return YawTransform(angle, ax - (c * bx + s * bz), ay - by, az - (-s * bx + c * bz))
    }

    /**
     * Every scan reachable from [rootId] through shared markers, with the transform that maps it
     * into the root scan's coordinates. [markers] is scan id -> (marker number -> pose).
     * The root maps to [YawTransform.IDENTITY]; scans with no path are left out.
     */
    fun link(markers: Map<String, Map<Int, FloatArray>>, rootId: String): Map<String, YawTransform> {
        val out = LinkedHashMap<String, YawTransform>()
        if (rootId !in markers) return out
        out[rootId] = YawTransform.IDENTITY
        val queue = ArrayDeque(listOf(rootId))
        while (queue.isNotEmpty()) {
            val a = queue.removeFirst()
            val toRoot = out.getValue(a)
            val aMarkers = markers.getValue(a)
            for ((b, bMarkers) in markers) {
                if (b in out) continue
                val shared = aMarkers.keys.filter { it in bMarkers }.sorted()
                if (shared.isEmpty()) continue
                // b -> a (from every shared marker), then a -> root
                out[b] = fit(shared.map { bMarkers.getValue(it) to aMarkers.getValue(it) }).then(toRoot)
                queue.addLast(b)
            }
        }
        return out
    }
}
