package com.signmapper.app.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class AlignTest {

    /** Pose of a wall marker turned by [beta] about Y (its X axis stays level). */
    private fun pose(x: Float, y: Float, z: Float, beta: Float) =
        floatArrayOf(x, y, z, 0f, sin(beta / 2), 0f, cos(beta / 2))

    /** Inverse of p' = R(angle) p + t, to place the marker in scan B for a known B -> A transform. */
    private fun inverse(t: YawTransform, x: Float, y: Float, z: Float): FloatArray {
        val dx = x - t.tx; val dy = y - t.ty; val dz = z - t.tz
        val c = cos(-t.angle); val s = sin(-t.angle)
        return floatArrayOf(c * dx + s * dz, dy, -s * dx + c * dz)
    }

    private fun assertPoint(e: FloatArray, a: FloatArray) {
        for (i in 0..2) assertEquals("coord $i", e[i], a[i], 1e-4f)
    }

    @Test fun headingOfTurnedMarker() {
        // Turning (1,0,0) by +beta about Y gives (cos, 0, -sin): heading -beta.
        assertEquals(-0.5f, Align.heading(pose(0f, 0f, 0f, 0.5f)), 1e-5f)
        assertEquals(0f, Align.heading(pose(0f, 0f, 0f, 0f)), 1e-5f)
    }

    @Test fun betweenRecoversKnownTransform() {
        val truth = YawTransform(0.7f, 1f, 0.2f, -3f)
        val betaA = 0.3f
        val cA = floatArrayOf(2f, 1.4f, -1f)
        val cB = inverse(truth, cA[0], cA[1], cA[2])
        // B's marker heading is A's plus the angle (R lowers heading by angle).
        val markerA = pose(cA[0], cA[1], cA[2], betaA)
        val markerB = pose(cB[0], cB[1], cB[2], betaA - truth.angle)
        val t = Align.between(markerB, markerA)
        assertEquals(truth.angle, t.angle, 1e-4f)
        // Any point of B lands where the true transform puts it.
        val out = FloatArray(3)
        val expect = FloatArray(3)
        for (p in listOf(floatArrayOf(0f, 0f, 0f), floatArrayOf(5f, -1f, 2f), cB)) {
            t.apply(p[0], p[1], p[2], out)
            truth.apply(p[0], p[1], p[2], expect)
            assertPoint(expect, out)
        }
    }

    @Test fun thenComposes() {
        val a = YawTransform(0.4f, 1f, 2f, 3f)
        val b = YawTransform(-1.1f, -2f, 0.5f, 4f)
        val both = a.then(b)
        val mid = FloatArray(3); val direct = FloatArray(3); val composed = FloatArray(3)
        a.apply(1.5f, -0.3f, 2.2f, mid)
        b.apply(mid[0], mid[1], mid[2], direct)
        both.apply(1.5f, -0.3f, 2.2f, composed)
        assertPoint(direct, composed)
    }

    @Test fun linkChainsThroughSharedMarkers() {
        // Room A and B share marker 1; B and C share marker 2; D shares nothing.
        val tBA = YawTransform(0.5f, 3f, 0f, 1f)   // B -> A
        val tCB = YawTransform(-0.8f, 0f, 0.1f, 4f) // C -> B
        val m1A = pose(1f, 1.2f, 0f, 0.2f)
        val m1Bc = inverse(tBA, 1f, 1.2f, 0f)
        val m1B = pose(m1Bc[0], m1Bc[1], m1Bc[2], 0.2f - tBA.angle)
        val m2B = pose(-2f, 1.1f, 5f, 1.0f)
        val m2Cc = inverse(tCB, -2f, 1.1f, 5f)
        val m2C = pose(m2Cc[0], m2Cc[1], m2Cc[2], 1.0f - tCB.angle)
        val links = Align.link(
            mapOf(
                "A" to mapOf(1 to m1A),
                "B" to mapOf(1 to m1B, 2 to m2B),
                "C" to mapOf(2 to m2C),
                "D" to mapOf(5 to pose(0f, 0f, 0f, 0f)),
            ),
            "A",
        )
        assertEquals(setOf("A", "B", "C"), links.keys)
        assertFalse("D" in links)
        // A point in C goes C -> B -> A.
        val p = floatArrayOf(0.3f, 0.9f, -1.7f)
        val mid = FloatArray(3); val expect = FloatArray(3); val got = FloatArray(3)
        tCB.apply(p[0], p[1], p[2], mid)
        tBA.apply(mid[0], mid[1], mid[2], expect)
        links.getValue("C").apply(p[0], p[1], p[2], got)
        assertPoint(expect, got)
    }

    // Markers 2 m apart whose printed directions are each misread by a few degrees: positions give
    // the turn far more exactly than either marker alone.
    @Test fun fitUsesMarkerPositionsForTheTurn() {
        val truth = YawTransform(0.4f, 1f, 0.1f, -2f)
        val inA = listOf(floatArrayOf(0f, 1f, 0f), floatArrayOf(2f, 1.2f, 0.5f), floatArrayOf(1f, 0.8f, 2f))
        val misread = listOf(0.06f, -0.05f, 0.04f)
        val pairs = inA.mapIndexed { i, a ->
            val b = inverse(truth, a[0], a[1], a[2])
            pose(b[0], b[1], b[2], 0.2f - truth.angle + misread[i]) to pose(a[0], a[1], a[2], 0.2f)
        }
        val t = Align.fit(pairs)
        assertEquals(truth.angle, t.angle, 1e-4f)
        assertEquals(truth.tx, t.tx, 1e-3f); assertEquals(truth.ty, t.ty, 1e-3f); assertEquals(truth.tz, t.tz, 1e-3f)
        // One marker alone carries its misreading.
        assertEquals(truth.angle - 0.06f, Align.between(pairs[0].first, pairs[0].second).angle, 1e-4f)
    }

    @Test fun fitDropsAMarkerThatDisagrees() {
        val truth = YawTransform(-0.3f, 0.5f, 0f, 1f)
        val inA = listOf(floatArrayOf(0f, 1f, 0f), floatArrayOf(2f, 1f, 0f), floatArrayOf(0f, 1f, 2f), floatArrayOf(2f, 1f, 2f))
        val pairs = inA.mapIndexed { i, a ->
            val b = inverse(truth, a[0], a[1], a[2])
            if (i == 3) b[0] += 0.8f // misplaced or misread in scan B
            pose(b[0], b[1], b[2], -truth.angle) to pose(a[0], a[1], a[2], 0f)
        }
        val t = Align.fit(pairs)
        assertEquals(truth.angle, t.angle, 1e-4f)
        assertEquals(truth.tx, t.tx, 1e-3f); assertEquals(truth.tz, t.tz, 1e-3f)
    }

    @Test fun fitOfCloseMarkersAveragesTheirDirections() {
        val truth = YawTransform(0.5f, 0f, 0f, 0f)
        val inA = listOf(floatArrayOf(0f, 1f, 0f), floatArrayOf(0.2f, 1f, 0f))
        val pairs = inA.mapIndexed { i, a ->
            val b = inverse(truth, a[0], a[1], a[2])
            pose(b[0], b[1], b[2], -truth.angle + if (i == 0) 0.04f else -0.04f) to pose(a[0], a[1], a[2], 0f)
        }
        assertEquals(truth.angle, Align.fit(pairs).angle, 1e-4f)
    }

    @Test fun linkUsesAllSharedMarkers() {
        val truth = YawTransform(0.4f, 1f, 0f, -2f)
        val a = mapOf(1 to pose(0f, 1f, 0f, 0f), 2 to pose(3f, 1f, 0f, 0f))
        val b = a.mapValues { (k, p) ->
            val q = inverse(truth, p[0], p[1], p[2])
            pose(q[0], q[1], q[2], -truth.angle + if (k == 1) 0.08f else -0.08f)
        }
        val t = Align.link(mapOf("a" to a, "b" to b), "a").getValue("b")
        assertEquals(truth.angle, t.angle, 1e-4f)
    }
}
