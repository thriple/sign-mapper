package com.signmapper.app.geo

import com.signmapper.app.export.KeyframeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * The steps run on a finished scan's folder, shared by the phone (ScanStore) and Memap Desktop:
 * [refine] (SLAM: geo/Slam.kt), [clean] (geo/PointClean.kt) and [fuse] (geo/Tsdf.kt). They read
 * and write the scan's own files; scan.json is left to the caller. Pure Kotlin, no Android.
 */
object ScanRefine {

    /**
     * Re-solves the camera path (geo/Slam.kt) and moves the depth frames, keyframes and points to
     * match; the starting files are kept once as depth/frames.raw.bin, keyframes.raw.json and
     * points.raw.bin. [gray] loads a keyframe picture (smaller is fine; about 480 px wide is plenty).
     * Null when the scan has too few depth frames (scans before build 83), with nothing changed.
     */
    fun refine(
        dir: File, sightings: List<Sighting>, clockStartNs: Long, thorough: Boolean,
        gray: (File) -> Gray?, log: (String) -> Unit = {}, progress: (Float) -> Unit = {},
    ): Slam.Result? {
        val frames = depthFrames(dir, "depth/frames.bin").filter { it.first.exists() }
        if (frames.size < 3) return null
        val allFrames = depthFrames(dir, "depth/frames.bin")
        val rawFrames = depthFrames(dir, "depth/frames.raw.bin").takeIf { it.size == allFrames.size }
        val rawByFile = rawFrames?.associate { it.first.name to it.second }
        val keyframes = readKeyframes(File(dir, "keyframes.json"))
        val rawKeys = readKeyframes(File(dir, "keyframes.raw.json")).associateBy { it.file }
        val maxMm = maxDepthMm(dir)
        fun keyTime(k: KeyframeInfo) = if (clockStartNs == 0L) -1f else (k.timestampNs - clockStartNs) / 1e9f

        val views = ArrayList<SlamView>()
        for ((file, pose, t) in frames) {
            views += SlamView(t, pose, rawByFile?.get(file.name) ?: pose, { DepthImage.fromBytes(file.readBytes()).also { it.maxMm = maxMm } })
        }
        for (k in keyframes) {
            val t = keyTime(k)
            val img = File(dir, k.file)
            val depth = File(dir, k.file.removeSuffix(".jpg") + ".depth")
            if (t < 0f || !img.exists() || !depth.exists()) continue
            views += SlamView(
                t, k.pose, rawKeys[k.file]?.pose ?: k.pose, { DepthImage.fromBytes(depth.readBytes()).also { it.maxMm = maxMm } },
                image = { gray(img) }, fullWidth = k.width, intrinsics = k.intrinsics,
            )
        }
        val result = Slam(thorough, log, progress).run(views, sightings) ?: return null

        // Keep what the scan started from, once.
        File(dir, "depth/frames.bin").copyIfMissing(File(dir, "depth/frames.raw.bin"))
        File(dir, "keyframes.json").copyIfMissing(File(dir, "keyframes.raw.json"))
        File(dir, "points.bin").copyIfMissing(File(dir, "points.raw.bin"))

        writeDepthFrames(dir, allFrames.map { (f, pose, t) -> Triple(f, Drift.moved(pose, result.at(t)), t) })
        if (keyframes.isNotEmpty()) writeKeyframes(dir, keyframes.map { k ->
            KeyframeInfo(k.file, Drift.moved(k.pose, result.at(keyTime(k))), k.intrinsics, k.width, k.height, k.timestampNs, k.sharpness, k.exposure)
        })
        val pts = readPoints(File(dir, "points.bin"))
        val times = readFloats(File(dir, "times.bin"))
        if (times != null && times.size == pts.size / 3) {
            val out = FloatArray(3)
            for (i in times.indices) {
                result.at(times[i]).apply(pts[i * 3], pts[i * 3 + 1], pts[i * 3 + 2], out)
                pts[i * 3] = out[0]; pts[i * 3 + 1] = out[1]; pts[i * 3 + 2] = out[2]
            }
            writePoints(File(dir, "points.bin"), pts)
        }
        return result
    }

    /**
     * Nudges the keyframes so their photos' edges agree (EdgeAlign), for sharper splats, and writes
     * them to keyframes.json; points and everything else stay until [followKeyframes]. [gray]: a keyframe picture in grey at
     * about 960 px wide. Returns how many keyframes moved, or -1 with fewer than three usable.
     */
    fun alignKeyframes(dir: File, gray: (File) -> Gray?, log: (String) -> Unit = {}): Int {
        val keyframes = readKeyframes(File(dir, "keyframes.json"))
        val maxMm = maxDepthMm(dir)
        val usable = keyframes.indices.filter {
            File(dir, keyframes[it].file).exists() && File(dir, keyframes[it].file.removeSuffix(".jpg") + ".depth").exists()
        }.sortedBy { keyframes[it].timestampNs }
        if (usable.size < 3) return -1
        val views = usable.map { i ->
            val k = keyframes[i]
            val depth = File(dir, k.file.removeSuffix(".jpg") + ".depth")
            SlamView(
                0f, k.pose, k.pose, { DepthImage.fromBytes(depth.readBytes()).also { it.maxMm = maxMm } },
                image = { gray(File(dir, k.file)) }, fullWidth = k.width, intrinsics = k.intrinsics,
            )
        }
        val r = EdgeAlign.run(views, log)
        if (r.moved == 0) return 0
        val poses = keyframes.map { it.pose }.toMutableList()
        usable.forEachIndexed { j, i -> poses[i] = r.poses[j] }
        writeKeyframes(dir, keyframes.mapIndexed { i, k -> KeyframeInfo(k.file, poses[i], k.intrinsics, k.width, k.height, k.timestampNs, k.sharpness, k.exposure) })
        return r.moved
    }

    /**
     * Adjusts the keyframes' poses and intrinsics so their photos agree with each other
     * (geo/PhotoAlign.kt) and saves them in keyframes.json. [gray] loads a keyframe picture at about
     * [PhotoAlign.WIDTH] px wide. Null when nothing changed.
     */
    fun photoAlign(
        dir: File, gray: (File) -> Gray?, log: (String) -> Unit = {}, progress: (Float) -> Unit = {},
        learned: PhotoAlign.Learned? = null,
    ): PhotoAlign.Result? {
        val keyframes = readKeyframes(File(dir, "keyframes.json")).filter { File(dir, it.file).exists() }
        val r = PhotoAlign.run(keyframes, { gray(File(dir, it.file)) }, log, progress, learned) ?: return null
        writeKeyframes(dir, keyframes.mapIndexed { i, k -> KeyframeInfo(k.file, r.poses[i], r.intrinsics[i], k.width, k.height, k.timestampNs, k.sharpness, k.exposure) })
        return r
    }

    /**
     * Moves the points and depth frames along with the keyframes after [alignKeyframes] and
     * [photoAlign] (geo/KeyframeMove.kt), so what [clean], [fuse] and [far] make next agrees with the
     * photos. Returns the move, for the caller's pins, photos and markers, or null when there was
     * nothing to do (under [FOLLOW_MIN] typically, or a scan that was never refined).
     */
    fun followKeyframes(dir: File, clockStartNs: Long): KeyframeMove? {
        // `-Dmemap.follow=off` leaves the points where they were (for comparisons).
        if (System.getProperty("memap.follow") == "off") return null
        val frames = depthFrames(dir, "depth/frames.bin")
        val move = KeyframeMove.since(
            depthFrames(dir, "depth/frames.raw.bin").map { it.second to it.third }, frames.map { it.second to it.third },
            readKeyframes(File(dir, "keyframes.raw.json")), readKeyframes(File(dir, "keyframes.json")), clockStartNs,
        ) ?: return null
        if (move.medianMove < FOLLOW_MIN) return null
        for (set in listOf("", ".full")) {
            val f = File(dir, "points$set.bin")
            val pts = readPoints(f)
            val times = readFloats(File(dir, "times$set.bin"))
            if (times == null || pts.isEmpty() || times.size != pts.size / 3) continue
            move.points(pts, times)
            writePoints(f, pts)
        }
        writeDepthFrames(dir, frames.map { (f, pose, t) -> Triple(f, move.pose(pose, t), t) })
        return move
    }

    /** Keyframes that typically moved less than this (metres) leave the points where they are. */
    private const val FOLLOW_MIN = 0.004f

    /**
     * Drops noise from the points (PointClean): seen through by the keyframes' depth, or measured
     * in only one frame and never confirmed. The full set stays as points.full.bin, colors.full.bin,
     * times.full.bin, hits.full.bin. Returns how many were removed, or -1 when the scan has neither
     * hits nor keyframe depth (before build 83) and is left alone.
     */
    fun clean(dir: File): Int {
        val pts = readPoints(File(dir, "points.bin"))
        val n = pts.size / 3
        if (n == 0) return -1
        val hits = File(dir, "hits.bin").takeIf { it.exists() }?.readBytes()?.takeIf { it.size == n }
        val maxMm = maxDepthMm(dir)
        val views = readKeyframes(File(dir, "keyframes.json")).mapNotNull { f ->
            val df = File(dir, f.file.removeSuffix(".jpg") + ".depth")
            if (!df.exists()) null else runCatching { f.pose to DepthImage.fromBytes(df.readBytes()).also { it.maxMm = maxMm } }.getOrNull()
        }
        if (hits == null && views.isEmpty()) return -1
        val keep = PointClean.keep(pts, hits, views)
        val m = keep.count { it }
        if (m < n) {
            for (name in listOf("points", "colors", "times", "hits")) {
                File(dir, "$name.bin").takeIf { it.exists() }?.copyTo(File(dir, "$name.full.bin"), overwrite = true)
            }
            val colors = readInts(File(dir, "colors.bin"))?.takeIf { it.size == n }
            val times = readFloats(File(dir, "times.bin"))?.takeIf { it.size == n }
            val p = FloatArray(m * 3)
            val c = colors?.let { IntArray(m) }
            val t = times?.let { FloatArray(m) }
            val h = hits?.let { ByteArray(m) }
            var k = 0
            for (i in 0 until n) {
                if (!keep[i]) continue
                System.arraycopy(pts, i * 3, p, k * 3, 3)
                if (c != null && colors != null) c[k] = colors[i]
                if (t != null && times != null) t[k] = times[i]
                if (h != null && hits != null) h[k] = hits[i]
                k++
            }
            writePoints(File(dir, "points.bin"), p)
            c?.let { writeInts(File(dir, "colors.bin"), it) }
            t?.let { writeFloats(File(dir, "times.bin"), it) }
            h?.let { writeAtomically(File(dir, "hits.bin"), it) }
        }
        return n - m
    }

    /**
     * Depth fusion (Tsdf) of every depth frame: writes points.fused.bin and colors.fused.bin (colour
     * from the nearest captured point), dropping surface points the depth frames saw through.
     * Returns the number of fused points, or -1 with fewer than three depth frames.
     */
    fun fuse(dir: File): Int {
        val frames = depthFrames(dir, "depth/frames.bin").filter { it.first.exists() }
        if (frames.size < 3) return -1
        val maxMm = maxDepthMm(dir)
        // 3 cm cells; unsure depth close up (within Tsdf.UNSURE_MM) counts a third as much as sure
        // depth. Outdoor scans only reach farther (maxMm). Outdoor used 5 cm cells and sure depth
        // only until the bunker, boulder and tree scans showed it melting edges (DECISIONS.md 2026-12-16).
        // Close-up scans: 1 cm cells, about the depth's own noise.
        val tsdf = if (maxMm == DepthImage.CLOSE_MM) Tsdf(voxel = 0.01f, trunc = 0.04f, unsureWeight = 0.35f) else Tsdf(unsureWeight = 0.35f)
        val views = ArrayList<Pair<FloatArray, DepthImage>>()
        val every = maxOf(1, frames.size / 60) // see-through check on up to ~60 frames
        for ((k, f) in frames.withIndex()) {
            val depth = runCatching { DepthImage.fromBytes(f.first.readBytes()) }.getOrNull()?.also { it.maxMm = maxMm } ?: continue
            tsdf.integrate(f.second, depth)
            if (k % every == 0) views += f.second to depth
        }
        var pts = tsdf.extract()
        val keep = PointClean.keep(pts, null, views)
        val m = keep.count { it }
        if (m < pts.size / 3) {
            val kept = FloatArray(m * 3)
            var k = 0
            for (i in keep.indices) if (keep[i]) { System.arraycopy(pts, i * 3, kept, k * 3, 3); k++ }
            pts = kept
        }
        val ref = readPoints(File(dir, "points.bin"))
        val refColors = readInts(File(dir, "colors.bin"))?.takeIf { it.size == ref.size / 3 }
        val colors = if (refColors != null) Tsdf.nearestColors(pts, ref, refColors) else IntArray(m)
        writePoints(File(dir, "points.fused.bin"), pts)
        writeInts(File(dir, "colors.fused.bin"), colors)
        return m
    }

    /**
     * Outdoor scans' fuzzy layer and sky (geo/Far.kt), after [fuse]: writes points.fuzzy.bin and
     * colors.fuzzy.bin and returns how many fuzzy points there are and the sky picture (null: none
     * seen) for the caller to save as sky.jpg. [picture] loads a keyframe in colour about 480 px wide.
     * Null for Indoor scans or without fused points, with nothing written.
     */
    fun far(dir: File, picture: (File) -> Rgb?): Pair<Int, Rgb?>? {
        if (maxDepthMm(dir) != DepthImage.OUTDOOR_MM) return null
        val frames = depthFrames(dir, "depth/frames.bin").filter { it.first.exists() }
        val fine = readPoints(File(dir, "points.fused.bin"))
        if (frames.size < 3 || fine.isEmpty()) return null
        fun depth(f: File) = runCatching { DepthImage.fromBytes(f.readBytes()) }.getOrNull()
        val every = maxOf(1, frames.size / 60)
        val views = frames.filterIndexed { k, _ -> k % every == 0 }
            .mapNotNull { f -> depth(f.first)?.let { f.second to it.also { d -> d.maxMm = DepthImage.OUTDOOR_MM } } }
        val fuzzy = Far.fuzzy(frames.asSequence().mapNotNull { f -> depth(f.first)?.let { f.second to it } }, fine, views)
        val painter = Far.Painter(fuzzy)
        for (k in readKeyframes(File(dir, "keyframes.json"))) {
            val d = depth(File(dir, k.file.removeSuffix(".jpg") + ".depth")) ?: continue
            val img = picture(File(dir, k.file)) ?: continue
            val s = img.width.toFloat() / k.width
            painter.add(Far.View(k.pose, d, img, floatArrayOf(k.intrinsics[0] * s, k.intrinsics[1] * s, k.intrinsics[2] * s, k.intrinsics[3] * s)))
        }
        val ref = readPoints(File(dir, "points.bin"))
        val refColors = readInts(File(dir, "colors.bin"))?.takeIf { it.size == ref.size / 3 }
        val fallback = if (refColors != null) Tsdf.nearestColors(fuzzy, ref, refColors, 0.2f) else IntArray(fuzzy.size / 3)
        writePoints(File(dir, "points.fuzzy.bin"), fuzzy)
        writeInts(File(dir, "colors.fuzzy.bin"), painter.colors(fallback))
        return fuzzy.size / 3 to painter.sky()
    }

    // ----- the scan folder's files -----

    /** How far depth is trusted for this scan: farther for Outdoor scans, nearer for Close-up ones (scan.json). */
    fun maxDepthMm(dir: File): Int = runCatching {
        val o = JSONObject(File(dir, "scan.json").readText())
        if (o.optBoolean("outdoor", false)) DepthImage.OUTDOOR_MM else if (o.optBoolean("closeUp", false)) DepthImage.CLOSE_MM else DepthImage.INDOOR_MM
    }.getOrDefault(DepthImage.INDOOR_MM)

    /** Depth frames as (file, pose, t) from a frames list (8 little-endian floats per frame). */
    fun depthFrames(dir: File, name: String): List<Triple<File, FloatArray, Float>> {
        val f = File(dir, name)
        if (!f.exists()) return emptyList()
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return (0 until b.remaining() / 32).map { i ->
            val pose = FloatArray(7) { b.float }
            Triple(File(dir, String.format(Locale.US, "depth/d_%05d.depth", i)), pose, b.float)
        }
    }

    fun writeDepthFrames(dir: File, frames: List<Triple<File, FloatArray, Float>>) {
        val b = ByteBuffer.allocate(frames.size * 32).order(ByteOrder.LITTLE_ENDIAN)
        for ((_, pose, t) in frames) { for (v in pose) b.putFloat(v); b.putFloat(t) }
        writeAtomically(File(dir, "depth/frames.bin"), b.array())
    }

    fun readKeyframes(f: File): List<KeyframeInfo> = runCatching {
        val a = JSONArray(f.readText())
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            KeyframeInfo(
                o.getString("file"), o.getJSONArray("pose").toFloats(), o.getJSONArray("intrinsics").toFloats(),
                o.getInt("width"), o.getInt("height"), o.getLong("timestampNs"), o.getDouble("sharpness").toFloat(), o.optDouble("exposure", 0.0).toFloat(),
            )
        }
    }.getOrDefault(emptyList())

    fun writeKeyframes(dir: File, list: List<KeyframeInfo>) {
        val a = JSONArray()
        list.forEach { f ->
            a.put(JSONObject().apply {
                put("file", f.file); put("pose", JSONArray().apply { f.pose.forEach { put(it.toDouble()) } })
                put("intrinsics", JSONArray().apply { f.intrinsics.forEach { put(it.toDouble()) } })
                put("width", f.width); put("height", f.height); put("timestampNs", f.timestampNs)
                put("sharpness", f.sharpness.toDouble())
                if (f.exposure > 0f) put("exposure", f.exposure.toDouble())
            })
        }
        writeAtomically(File(dir, "keyframes.json"), a.toString().toByteArray())
    }

    private fun JSONArray.toFloats() = FloatArray(length()) { getDouble(it).toFloat() }

    /** x, y, z per point (count, then big-endian floats). */
    fun readPoints(f: File): FloatArray {
        if (!f.exists()) return FloatArray(0)
        return runCatching {
            DataInputStream(f.inputStream().buffered()).use { inp -> FloatArray(inp.readInt() * 3) { inp.readFloat() } }
        }.getOrDefault(FloatArray(0))
    }

    fun writePoints(f: File, xyz: FloatArray) = write(f) { out -> out.writeInt(xyz.size / 3); for (v in xyz) out.writeFloat(v) }

    fun readFloats(f: File): FloatArray? {
        if (!f.exists()) return null
        return runCatching { DataInputStream(f.inputStream().buffered()).use { inp -> FloatArray(inp.readInt()) { inp.readFloat() } } }.getOrNull()
    }

    fun writeFloats(f: File, v: FloatArray) = write(f) { out -> out.writeInt(v.size); for (x in v) out.writeFloat(x) }

    fun readInts(f: File): IntArray? {
        if (!f.exists()) return null
        return runCatching { DataInputStream(f.inputStream().buffered()).use { inp -> IntArray(inp.readInt()) { inp.readInt() } } }.getOrNull()
    }

    fun writeInts(f: File, v: IntArray) = write(f) { out -> out.writeInt(v.size); for (x in v) out.writeInt(x) }

    private fun write(f: File, body: (DataOutputStream) -> Unit) {
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        DataOutputStream(tmp.outputStream().buffered()).use(body)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    private fun writeAtomically(f: File, bytes: ByteArray) {
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    private fun File.copyIfMissing(to: File) {
        if (exists() && !to.exists()) copyTo(to)
    }
}
