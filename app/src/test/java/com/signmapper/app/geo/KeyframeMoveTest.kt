package com.signmapper.app.geo

import com.signmapper.app.export.KeyframeInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class KeyframeMoveTest {
    private fun pitch(a: Double, x: Float, y: Float, z: Float) = floatArrayOf(x, y, z, sin(a / 2).toFloat(), 0f, 0f, cos(a / 2).toFloat())

    private val from = List(5) { pitch(0.0, it.toFloat(), 0f, 0f) }
    /** Each keyframe tilted a little about its own place and lifted 1 cm more than the last. */
    private val to = List(5) { pitch(0.02 * it, it.toFloat(), 0.01f * it, 0f) }
    private val times = List(5) { it.toFloat() }

    @Test
    fun whatAKeyframeSawStaysInFrontOfIt() {
        val move = KeyframeMove(times, from, to)
        // 2 m in front of keyframe 3 (looking down -Z), before and after.
        val p = floatArrayOf(3f, 0f, -2f)
        move.points(p, floatArrayOf(3f))
        assertArrayEquals(floatArrayOf(3f, 0.03f + 2f * sin(0.06f), -2f * cos(0.06f)), p, 1e-5f)
        assertArrayEquals(to[3], move.pose(from[3], 3f), 1e-6f)
        assertEquals(0.02f, move.medianMove, 1e-6f)
    }

    @Test
    fun blendsBetweenKeyframesAndLeavesUnknownTimes() {
        val move = KeyframeMove(times, from, to)
        assertEquals(0.015f, move.pose(pitch(0.0, 1.5f, 0f, 0f), 1.5f)[1], 2e-4f)
        val p = floatArrayOf(1f, 2f, 3f)
        move.points(p, floatArrayOf(-1f))
        assertArrayEquals(floatArrayOf(1f, 2f, 3f), p, 0f)
    }

    @Test
    fun findsTheMoveSinceThePointsWerePlacedAndNothingAfterwards() {
        val clock = 1_000_000_000L
        fun k(i: Int, pose: FloatArray) = KeyframeInfo("k$i", pose, floatArrayOf(1f, 1f, 0f, 0f), 10, 10, clock + i * 1_000_000_000L, 1f)
        // Depth frames were lifted 5 cm by the refine; the keyframes then moved on to [to] + 5 cm.
        fun up(p: FloatArray, d: Float) = p.copyOf().also { it[1] += d }
        val ft = List(41) { it / 10f }
        val rawFrames = ft.map { pitch(0.0, it, 0f, 0f) to it }
        val frames = rawFrames.map { up(it.first, 0.05f) to it.second }
        val raw = from.mapIndexed { i, p -> k(i, p) }
        val now = to.mapIndexed { i, p -> k(i, up(p, 0.05f)) }
        val move = KeyframeMove.since(rawFrames, frames, raw, now, clock)!!
        assertEquals(0.02f, move.medianMove, 1e-5f)
        val followed = frames.map { (p, t) -> move.pose(p, t) to t }
        assertTrue(KeyframeMove.since(rawFrames, followed, raw, now, clock)!!.medianMove < 0.001f)
    }
}
