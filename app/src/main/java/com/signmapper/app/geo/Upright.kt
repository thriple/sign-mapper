package com.signmapper.app.geo

import kotlin.math.abs

/** Which way to turn a camera frame so world up points up in the picture. */
object Upright {
    /**
     * Clockwise turn in degrees (0, 90, 180 or 270) for a frame taken from [pose]
     * (tx ty tz qx qy qz qw, ARCore's camera: x right, y up in the sensor image).
     */
    fun degrees(pose: FloatArray): Int {
        val x = pose[3]; val y = pose[4]; val z = pose[5]; val w = pose[6]
        // World-y parts of the camera's x and y axes (row 1 of the rotation matrix).
        val ux = 2f * (x * y + z * w)
        val uy = 1f - 2f * (x * x + z * z)
        return if (abs(uy) >= abs(ux)) (if (uy >= 0f) 0 else 180) else (if (ux > 0f) 270 else 90)
    }
}
