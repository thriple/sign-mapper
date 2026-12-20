package com.signmapper.app.export

/**
 * One saved keyframe. [pose] is the camera pose in the scan's world (tx, ty, tz, qx, qy, qz, qw;
 * OpenGL convention: +X right, +Y up, looking down -Z, for the image as stored, in sensor orientation).
 * [intrinsics] is fx, fy, cx, cy in pixels of this image.
 */
class KeyframeInfo(
    val file: String,
    val pose: FloatArray,
    val intrinsics: FloatArray,
    val width: Int,
    val height: Int,
    val timestampNs: Long,
    val sharpness: Float,
    /** Light gathered: exposure time in seconds × ISO / 100. 0 when not recorded (older scans). */
    val exposure: Float = 0f,
)

/** Writes keyframes as a Nerfstudio `transforms.json`, which splat trainers (Brush, Nerfstudio) read. */
object Transforms {

    /** Camera-to-world 4x4 matrix (rows) from a pose (tx, ty, tz, qx, qy, qz, qw). */
    fun matrix(pose: FloatArray): Array<FloatArray> {
        val x = pose[3]; val y = pose[4]; val z = pose[5]; val w = pose[6]
        return arrayOf(
            floatArrayOf(1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w), pose[0]),
            floatArrayOf(2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w), pose[1]),
            floatArrayOf(2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y), pose[2]),
            floatArrayOf(0f, 0f, 0f, 1f),
        )
    }

    /**
     * [frames] paths are written as given (e.g. "keyframes/kf_0000.jpg"); [plyFile] is the seed
     * point cloud, if any. Intrinsics are written per frame (autofocus can change them slightly)
     * and, from the first frame, at the top level for tools that only read those. [depths] are
     * the frames' depth maps (see [DepthMaps]), written as Memap's own `memap_depth` field.
     */
    fun nerfstudio(frames: List<KeyframeInfo>, plyFile: String?, depths: List<String?>? = null): String {
        val sb = StringBuilder("{\n  \"camera_model\": \"OPENCV\",\n")
        frames.firstOrNull()?.let { f ->
            sb.append(intrinsicsJson(f, "  ", lens = false)).append(",\n")
        }
        // Top-level lens terms are 0; a frame's own k1 (photo alignment) overrides it.
        sb.append("  \"k1\": 0, \"k2\": 0, \"p1\": 0, \"p2\": 0,\n")
        if (plyFile != null) sb.append("  \"ply_file_path\": \"").append(plyFile).append("\",\n")
        sb.append("  \"frames\": [")
        frames.forEachIndexed { i, f ->
            if (i > 0) sb.append(',')
            sb.append("\n    {\n      \"file_path\": \"").append(f.file).append("\",\n")
            sb.append(intrinsicsJson(f, "      ")).append(",\n")
            if (f.exposure > 0f) sb.append("      \"exposure\": ").append(f.exposure).append(",\n")
            depths?.getOrNull(i)?.let { sb.append("      \"memap_depth\": \"").append(it).append("\",\n") }
            sb.append("      \"transform_matrix\": [")
            matrix(f.pose).forEachIndexed { r, row ->
                if (r > 0) sb.append(", ")
                sb.append('[').append(row.joinToString(", ")).append(']')
            }
            sb.append("]\n    }")
        }
        sb.append("\n  ]\n}\n")
        return sb.toString()
    }

    /** fl_x, fl_y, cx, cy, w, h, and k1 when photo alignment solved one (intrinsics[4]). */
    private fun intrinsicsJson(f: KeyframeInfo, indent: String, lens: Boolean = true) =
        "$indent\"fl_x\": ${f.intrinsics[0]}, \"fl_y\": ${f.intrinsics[1]}, " +
            "\"cx\": ${f.intrinsics[2]}, \"cy\": ${f.intrinsics[3]}, \"w\": ${f.width}, \"h\": ${f.height}" +
            (f.intrinsics.getOrNull(4)?.takeIf { lens && it != 0f }?.let { ", \"k1\": $it" } ?: "")
}
