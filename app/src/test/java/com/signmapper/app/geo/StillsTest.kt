package com.signmapper.app.geo

import com.signmapper.app.export.KeyframeInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class StillsTest {
    private fun yaw(a: Double, x: Float, y: Float, z: Float) =
        floatArrayOf(x, y, z, 0f, sin(a / 2).toFloat(), 0f, cos(a / 2).toFloat())

    private fun k(file: String, pose: FloatArray, ns: Long) = KeyframeInfo(file, pose, floatArrayOf(1f, 1f, 0f, 0f), 10, 10, ns, 1f)

    @Test
    fun stillFollowsNearestKeyframe() {
        // Refining turned the world 90 degrees about up and shifted it 1 m along x near the still.
        val rawKf = yaw(0.0, 0f, 0f, 0f)
        val refKf = yaw(Math.PI / 2, 1f, 0f, 0f)
        val far = yaw(0.0, 5f, 0f, 0f)
        val still = yaw(0.0, 0f, 0f, -2f) // 2 m in front of the raw keyframe
        val out = Stills.follow(
            listOf(k("s", still, 100)),
            listOf(k("a", rawKf, 90), k("b", far, 5000)),
            listOf(k("a", refKf, 90), k("b", far, 5000)),
        ).single()
        // -z turned 90 degrees left is -x: 2 m along -x from (1, 0, 0), facing the same way as the keyframe.
        assertArrayEquals(floatArrayOf(-1f, 0f, 0f), out.pose.copyOf(3), 1e-5f)
        assertArrayEquals(refKf.copyOfRange(3, 7), out.pose.copyOfRange(3, 7), 1e-5f)
    }

    @Test
    fun unchangedWithoutKeyframes() {
        val s = k("s", yaw(0.3, 1f, 2f, 3f), 7)
        assertArrayEquals(s.pose, Stills.follow(listOf(s), emptyList(), emptyList()).single().pose, 0f)
    }

    @Test
    fun intrinsicsFrom1080pTo4by3() {
        // 1920 x 1080 is the full width of 4080 x 3072, centred: scale 2.125, cy shifted by the crop.
        val k = Stills.scaleIntrinsics(floatArrayOf(1500f, 1500f, 960f, 540f), 1920, 1080, 4080, 3072)
        assertArrayEquals(floatArrayOf(3187.5f, 3187.5f, 2040f, 1536f), k, 1e-3f)
    }
}
