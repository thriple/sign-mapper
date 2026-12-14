package com.signmapper.app.geo

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** A marker seen at [t] seconds into the scan, at [pose] (tx, ty, tz, qx, qy, qz, qw). */
class Sighting(val number: Int, val t: Float, val pose: FloatArray)

/**
 * Drift correction from printed markers seen more than once in a scan. ARCore's idea of where the
 * phone is slips a little as you walk; a marker can't move, so when the scan comes back to one,
 * the difference between where it is now and where it was first is the drift built up in between.
 *
 * The correction is a turn about the vertical plus a shift (gravity keeps up right), known exactly
 * at each return to a marker ([anchors]) and blended linearly in time between them: nothing at the
 * start of the scan, the full amount at the return, and held after the last one.
 */
class Drift(val anchors: List<Pair<Float, YawTransform>>) {

    /** The correction for something recorded at [t] seconds (unknown times, t < 0, are left alone). */
    fun at(t: Float): YawTransform {
        if (t < 0f || anchors.isEmpty()) return YawTransform.IDENTITY
        var prevT = 0f
        var prev = YawTransform.IDENTITY
        for ((at, c) in anchors) {
            if (t <= at) {
                val w = if (at > prevT) (t - prevT) / (at - prevT) else 1f
                return blend(prev, c, w.coerceIn(0f, 1f))
            }
            prevT = at; prev = c
        }
        return prev
    }

    /** Largest correction at a marker, in centimetres, for the viewer. */
    var largestCm = 0f
        private set

    companion object {
        /** Sightings of one marker closer together than this (seconds) are one visit. */
        const val VISIT_GAP = 5f
        /** A visit's pose is the average of its sightings in its last this-many seconds. */
        const val AVERAGE_WINDOW = 1.5f
        /** Corrections bigger than this are a mistaken sighting, not drift. */
        const val MAX_SHIFT = 1.0f
        const val MAX_TURN = 0.26f // about 15°

        private fun blend(a: YawTransform, b: YawTransform, w: Float) = YawTransform(
            a.angle + (b.angle - a.angle) * w, a.tx + (b.tx - a.tx) * w, a.ty + (b.ty - a.ty) * w, a.tz + (b.tz - a.tz) * w,
        )

        /** Null when no marker was seen on two separate visits. */
        fun solve(sightings: List<Sighting>): Drift? {
            val first = HashMap<Int, Sighting>()
            val returns = ArrayList<Sighting>()
            for (v in visits(sightings)) {
                if (v.number !in first) first[v.number] = v else returns += v
            }
            if (returns.isEmpty()) return null

            var drift = Drift(emptyList())
            for (r in returns) {
                val ref = first.getValue(r.number)
                // Where the marker belongs: its first sighting, itself corrected for drift up to then.
                val target = moved(ref.pose, drift.at(ref.t))
                val c = Align.between(r.pose, target)
                if (abs(c.angle) > MAX_TURN) continue
                // Shift measured at the marker itself (the transform's own shift is about the origin).
                val out = FloatArray(3)
                c.apply(r.pose[0], r.pose[1], r.pose[2], out)
                if (hypot(hypot(out[0] - r.pose[0], out[1] - r.pose[1]), out[2] - r.pose[2]) > MAX_SHIFT) continue
                val shift = hypot(hypot(out[0] - r.pose[0], out[1] - r.pose[1]), out[2] - r.pose[2])
                drift = Drift(drift.anchors + (r.t to c)).also { it.largestCm = maxOf(drift.largestCm, shift * 100f) }
            }
            return drift.takeIf { it.anchors.isNotEmpty() }
        }

        /**
         * Visits to markers, in time order: sightings of one marker less than [VISIT_GAP] apart are one
         * visit, represented by the average of its last [AVERAGE_WINDOW] seconds (ARCore's estimate has
         * settled by then, and averaging a few sightings evens out their jitter) at its last time.
         */
        fun visits(sightings: List<Sighting>): List<Sighting> {
            val visits = ArrayList<Sighting>()
            fun close(n: Int, run: List<Sighting>) {
                val end = run.last()
                val recent = run.filter { end.t - it.t <= AVERAGE_WINDOW }.map { it.pose }
                visits += Sighting(n, end.t, averagePose(recent))
            }
            for ((n, list) in sightings.filter { it.t >= 0f }.groupBy { it.number }) {
                val sorted = list.sortedBy { it.t }
                var run = arrayListOf(sorted.first())
                for (s in sorted.drop(1)) {
                    if (s.t - run.last().t > VISIT_GAP) { close(n, run); run = arrayListOf() }
                    run += s
                }
                close(n, run)
            }
            return visits.sortedBy { it.t }
        }

        /**
         * Average of poses (tx, ty, tz, qx, qy, qz, qw): mean position, and the mean rotation
         * (quaternions flipped onto one side first, then normalised; fine for nearby rotations).
         */
        fun averagePose(poses: List<FloatArray>): FloatArray {
            if (poses.size == 1) return poses[0].copyOf()
            val out = FloatArray(7)
            val ref = poses[0]
            for (p in poses) {
                for (i in 0..2) out[i] += p[i] / poses.size
                val sign = if (p[3] * ref[3] + p[4] * ref[4] + p[5] * ref[5] + p[6] * ref[6] < 0f) -1f else 1f
                for (i in 3..6) out[i] += sign * p[i]
            }
            val len = kotlin.math.sqrt(out[3] * out[3] + out[4] * out[4] + out[5] * out[5] + out[6] * out[6])
            for (i in 3..6) out[i] /= len
            return out
        }

        /** A pose (tx, ty, tz, qx, qy, qz, qw) moved by [t]: position moved, turned about the vertical. */
        fun moved(pose: FloatArray, t: YawTransform): FloatArray {
            val out = pose.copyOf()
            val p = FloatArray(3)
            t.apply(pose[0], pose[1], pose[2], p)
            out[0] = p[0]; out[1] = p[1]; out[2] = p[2]
            // Yaw quaternion (w = cos a/2, y = sin a/2) times the pose's quaternion.
            val hw = cos(t.angle / 2f); val hy = sin(t.angle / 2f)
            val qx = pose[3]; val qy = pose[4]; val qz = pose[5]; val qw = pose[6]
            out[3] = hw * qx + hy * qz
            out[4] = hw * qy + hy * qw
            out[5] = hw * qz - hy * qx
            out[6] = hw * qw - hy * qy
            return out
        }
    }
}
