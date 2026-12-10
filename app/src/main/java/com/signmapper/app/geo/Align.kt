package com.signmapper.app.geo

import kotlin.math.atan2
import kotlin.math.cos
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
                val shared = aMarkers.keys.firstOrNull { it in bMarkers } ?: continue
                // b -> a, then a -> root
                out[b] = between(bMarkers.getValue(shared), aMarkers.getValue(shared)).then(toRoot)
                queue.addLast(b)
            }
        }
        return out
    }
}
