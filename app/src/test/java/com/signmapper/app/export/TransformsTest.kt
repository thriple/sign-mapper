package com.signmapper.app.export

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class TransformsTest {
    private fun frame(pose: FloatArray) =
        KeyframeInfo("keyframes/kf_0000.jpg", pose, floatArrayOf(1500f, 1501f, 960f, 540f), 1920, 1080, 1L, 10f)

    @Test
    fun identityPoseKeepsTranslation() {
        val m = Transforms.matrix(floatArrayOf(1f, 2f, 3f, 0f, 0f, 0f, 1f))
        assertArrayEquals(floatArrayOf(1f, 0f, 0f, 1f), m[0], 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 1f, 0f, 2f), m[1], 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, 3f), m[2], 1e-6f)
    }

    @Test
    fun quarterTurnAboutY() {
        // 90 degrees about +Y: the camera's forward (-Z) ends up pointing along -X.
        val h = sqrt(0.5f)
        val m = Transforms.matrix(floatArrayOf(0f, 0f, 0f, 0f, h, 0f, h))
        val forward = floatArrayOf(-m[0][2], -m[1][2], -m[2][2])
        assertArrayEquals(floatArrayOf(-1f, 0f, 0f), forward, 1e-5f)
    }

    @Test
    fun writesNerfstudioFields() {
        val json = Transforms.nerfstudio(listOf(frame(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1f))), "points.ply")
        for (key in listOf("\"camera_model\": \"OPENCV\"", "\"fl_x\": 1500.0", "\"w\": 1920", "\"ply_file_path\": \"points.ply\"",
            "\"file_path\": \"keyframes/kf_0000.jpg\"", "\"transform_matrix\": [[1.0, 0.0, 0.0, 0.0]")) {
            assertTrue(key, json.contains(key))
        }
        assertTrue(!json.contains("exposure"))
    }

    @Test
    fun writesRecordedExposure() {
        val f = frame(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1f))
        val lit = KeyframeInfo(f.file, f.pose, f.intrinsics, f.width, f.height, f.timestampNs, f.sharpness, 0.025f)
        assertTrue(Transforms.nerfstudio(listOf(lit), null).contains("\"exposure\": 0.025,"))
    }

    @Test
    fun lensTermIsPerFrameAndTheFileParses() {
        val f = frame(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1f))
        val lens = KeyframeInfo(f.file, f.pose, floatArrayOf(1500f, 1501f, 960f, 540f, 0.03f), f.width, f.height, f.timestampNs, f.sharpness)
        // org.json refuses duplicate keys, as the trainer does (build 221's bug: k1 twice at the top).
        val o = org.json.JSONObject(Transforms.nerfstudio(listOf(lens, lens), null))
        assertTrue(o.getDouble("k1") == 0.0)
        val frames = o.getJSONArray("frames")
        assertTrue(Math.abs(frames.getJSONObject(1).getDouble("k1") - 0.03) < 1e-6)
    }
}
