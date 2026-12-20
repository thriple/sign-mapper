package com.signmapper.app.export

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.stream.IntStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Small depth maps of the scan's own points as each keyframe saw them, for depth supervision in
 * splat training (the trainer's `depth-weight`; DECISIONS.md 2026-12-17 "Depth supervision").
 *
 * File format ("MDEP"): the 4 bytes "MDEP", u32 width, u32 height (little endian), then
 * width × height u16 millimetres along the camera's view axis, row by row, 0 where unknown.
 */
object DepthMaps {
    /** Map width in pixels; the height follows the photo's shape. */
    const val WIDTH = 256

    /** Folder (next to transforms.json) the maps are written to. */
    const val FOLDER = "depths"

    /**
     * The depth map of [pts] (x, y, z…) seen from [kf], or null when too little of it is known.
     * Each point covers about [cell] metres (the fused points' spacing). Points seen through gaps
     * in a nearer surface are dropped: a pixel more than 8% + 3 cm behind its nearest neighbour
     * within 1 pixel is left unknown.
     */
    fun render(kf: KeyframeInfo, pts: FloatArray, cell: Float = 0.03f): ShortArray? {
        val s = WIDTH.toFloat() / kf.width
        val w = WIDTH
        val h = max(1, (kf.height * s).roundToInt())
        val fx = kf.intrinsics[0] * s; val fy = kf.intrinsics[1] * s
        val cx = kf.intrinsics[2] * s; val cy = kf.intrinsics[3] * s
        val k1 = kf.intrinsics.getOrElse(4) { 0f }
        // World to camera: R^T (p - t), OpenGL camera (looks down -Z, +Y up).
        val m = Transforms.matrix(kf.pose)
        val tx = kf.pose[0]; val ty = kf.pose[1]; val tz = kf.pose[2]
        val z = FloatArray(w * h) { Float.MAX_VALUE }
        for (i in 0 until pts.size / 3) {
            val dx = pts[i * 3] - tx; val dy = pts[i * 3 + 1] - ty; val dz = pts[i * 3 + 2] - tz
            val zc = -(m[0][2] * dx + m[1][2] * dy + m[2][2] * dz)
            if (zc < 0.05f) continue
            val xc = m[0][0] * dx + m[1][0] * dy + m[2][0] * dz
            val yc = m[0][1] * dx + m[1][1] * dy + m[2][1] * dz
            // Through the lens as the trainer sees it (OpenCV k1, from photo alignment).
            val xn = xc / zc; val yn = -yc / zc
            val d = 1 + k1 * (xn * xn + yn * yn)
            val u = fx * xn * d + cx
            val v = cy + fy * yn * d
            val r = max(0.5f, fx * cell * 0.6f / zc)
            val x0 = max(0, (u - r).toInt()); val x1 = min(w - 1, ceil(u + r).toInt() - 1)
            val y0 = max(0, (v - r).toInt()); val y1 = min(h - 1, ceil(v + r).toInt() - 1)
            for (y in y0..y1) for (x in x0..x1) {
                val k = y * w + x
                if (zc < z[k]) z[k] = zc
            }
        }
        val out = ShortArray(w * h)
        var known = 0
        for (y in 0 until h) for (x in 0 until w) {
            val d = z[y * w + x]
            if (d == Float.MAX_VALUE) continue
            var near = d
            for (yy in max(0, y - 1)..min(h - 1, y + 1)) for (xx in max(0, x - 1)..min(w - 1, x + 1)) near = min(near, z[yy * w + xx])
            if (d > near * 1.08f + 0.03f) continue
            val mm = (d * 1000f).roundToInt()
            if (mm in 1..65535) { out[y * w + x] = mm.toShort(); known++ }
        }
        return if (known >= w * h / 20) out else null
    }

    /** The map as an "MDEP" file. */
    fun encode(map: ShortArray, w: Int, h: Int): ByteArray {
        val b = ByteBuffer.allocate(12 + 2 * map.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("MDEP".toByteArray()).putInt(w).putInt(h)
        for (v in map) b.putShort(v)
        return b.array()
    }

    /**
     * Writes a map per frame into [dir]/depths (old maps removed) and returns each frame's path
     * relative to [dir] (null where its map had too little known), in [frames]' order.
     */
    fun write(dir: File, frames: List<KeyframeInfo>, pts: FloatArray): List<String?> {
        val folder = File(dir, FOLDER)
        folder.deleteRecursively()
        folder.mkdirs()
        val names = arrayOfNulls<String>(frames.size)
        IntStream.range(0, frames.size).parallel().forEach { i ->
            val kf = frames[i]
            val map = render(kf, pts) ?: return@forEach
            val h = map.size / WIDTH
            val name = "$FOLDER/%04d.depth".format(i)
            File(dir, name).writeBytes(encode(map, WIDTH, h))
            names[i] = name
        }
        return names.toList()
    }
}
