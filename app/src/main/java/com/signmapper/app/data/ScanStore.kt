package com.signmapper.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.signmapper.app.AppState
import com.signmapper.app.export.DepthMaps
import com.signmapper.app.export.KeyframeInfo
import com.signmapper.app.export.Transforms
import com.signmapper.app.geo.Drift
import com.signmapper.app.geo.Gray
import com.signmapper.app.geo.PhotoAlign
import com.signmapper.app.geo.ScanRefine
import com.signmapper.app.geo.Stills
import com.signmapper.app.geo.Sighting
import com.signmapper.app.geo.Trim
import com.signmapper.app.geo.Upright
import com.signmapper.app.geo.Rgb
import com.signmapper.app.splat.ColorMatch
import com.signmapper.app.splat.Haze
import com.signmapper.app.geo.FlatFaces
import com.signmapper.app.geo.DepthImage
import com.signmapper.app.splat.SplatCloud
import com.signmapper.app.splat.SplatInit
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** A pin in AR world space (metres, Y up). */
data class Pin(
    val id: String = UUID.randomUUID().toString(),
    val x: Float,
    val y: Float,
    val z: Float,
    val color: Int,
    val inches: Double? = null,
    val note: String = "",
    /** Seconds into the live scan when placed (for drift correction); -1 when placed later or unknown. */
    val t: Float = -1f,
)

/**
 * A photo taken during a scan. [pose] is the display-oriented camera pose
 * (tx, ty, tz, qx, qy, qz, qw; the camera looks along -Z). [intrinsics] is fx, fy, cx, cy, width, height
 * of the sensor image, and [rotation] how far the sensor image was turned to make the photo upright.
 */
data class PhotoPin(
    val photoId: String,
    val pose: FloatArray,
    val intrinsics: FloatArray,
    val rotation: Int,
    /** Seconds into the scan when taken; -1 if unknown. */
    val t: Float = -1f,
)

/**
 * A printed marker seen during a scan: its number and pose (tx, ty, tz, qx, qy, qz, qw) in this scan,
 * and when ([t] seconds into the scan, -1 for scans before drift correction).
 */
data class MarkerSighting(val number: Int, val pose: FloatArray, val t: Float = -1f)

data class Scan(
    val id: String,
    val name: String,
    val created: Long,
    val pins: List<Pin> = emptyList(),
    val photos: List<PhotoPin> = emptyList(),
    val markers: List<MarkerSighting> = emptyList(),
    val groupId: String? = null,
    /** Every marker sighting, about one a second while one is in view, as recorded (never corrected). */
    val sightings: List<MarkerSighting> = emptyList(),
    /** ARCore timestamp of the scan's first frame: keyframe times are measured from it. */
    val clockStartNs: Long = 0L,
    /** Largest correction made when the scan was finished (refine, or markers before build 106), cm; -1 if none. */
    val driftCm: Float = -1f,
    /** Places seen again that refining the scan linked up (loop closures); -1 if not refined (geo/Slam.kt). */
    val loops: Int = -1,
    /** Marker visits refining the scan used. */
    val markerLinks: Int = 0,
    /** Clear haze slider position in the viewer (0 = off, up to Haze.LEVELS). */
    val haze: Int = 0,
    /** Flat Surface mode: show and train from walls, floor and ceiling only, snapped flat (FlatFaces). */
    val flat: Boolean = false,
    /** Outdoor mode (chosen at New AR scan): depth trusted out to 8 m instead of 5. */
    val outdoor: Boolean = false,
    /** Close-up mode (chosen at New AR scan): small things from 20 cm to 1.5 m, finer keyframes and points. */
    val closeUp: Boolean = false,
    /** Points removed by [ScanStore.cleanPoints] when the scan was finished; -1 if not cleaned. */
    val cleaned: Int = -1,
    /** Points from depth fusion ([ScanStore.fuseDepth]); -1 if not built (scans before build 83). */
    val fusedPoints: Int = -1,
    /** Use the fused points instead of the raw ones everywhere (viewer, splats, export), if built. */
    val useFused: Boolean = true,
    /** "12 MP stills" toggle (chosen at New AR scan): full-size stills for desktop splats (geo/Stills.kt). */
    val stills: Boolean = false,
    /** Outdoor fuzzy layer points ([ScanStore.fuseDepth], geo/Far.kt); -1 if not built. */
    val fuzzyPoints: Int = -1,
    /** Show and train from the fuzzy layer along with the fused points (View options "Far fill"). */
    val farFill: Boolean = true,
    /** Show the sky sphere (sky.jpg) behind the 3D view and in the shared HTML, if built. */
    val sky: Boolean = true,
)

/** A named, colour-coded set of scans (a job or a site), chosen in the scan list. */
data class ScanGroup(val id: String, val name: String, val color: Int)

private fun FloatArray.toJson() = JSONArray().apply { this@toJson.forEach { put(it.toDouble()) } }
private fun JSONArray.toFloats() = FloatArray(length()) { getDouble(it).toFloat() }

private fun Pin.toJson() = JSONObject().apply {
    put("id", id); put("x", x.toDouble()); put("y", y.toDouble()); put("z", z.toDouble())
    put("color", color); inches?.let { put("inches", it) }; put("note", note); put("t", t.toDouble())
}

private fun pinFromJson(o: JSONObject) = Pin(
    id = o.getString("id"),
    x = o.getDouble("x").toFloat(), y = o.getDouble("y").toFloat(), z = o.getDouble("z").toFloat(),
    color = o.getInt("color"),
    inches = if (o.has("inches")) o.getDouble("inches") else null,
    note = o.optString("note", ""),
    t = o.optDouble("t", -1.0).toFloat(),
)

private fun Scan.toJson() = JSONObject().apply {
    put("id", id); put("name", name); put("created", created)
    groupId?.let { put("groupId", it) }
    put("pins", JSONArray().apply { pins.forEach { put(it.toJson()) } })
    put("photos", JSONArray().apply {
        photos.forEach { p ->
            put(JSONObject().apply {
                put("photoId", p.photoId); put("pose", p.pose.toJson())
                put("intrinsics", p.intrinsics.toJson()); put("rotation", p.rotation); put("t", p.t.toDouble())
            })
        }
    })
    put("markers", JSONArray().apply { markers.forEach { put(it.toJson()) } })
    put("sightings", JSONArray().apply { sightings.forEach { put(it.toJson()) } })
    put("clockStartNs", clockStartNs); put("driftCm", driftCm.toDouble())
    put("loops", loops); put("markerLinks", markerLinks)
    put("haze", haze)
    put("flat", flat)
    put("outdoor", outdoor)
    put("closeUp", closeUp)
    put("cleaned", cleaned)
    put("fusedPoints", fusedPoints)
    put("useFused", useFused)
    put("stills", stills)
    put("fuzzyPoints", fuzzyPoints)
    put("farFill", farFill)
    put("sky", sky)
}

private fun MarkerSighting.toJson() = JSONObject().apply { put("number", number); put("pose", pose.toJson()); put("t", t.toDouble()) }
private fun sightingFromJson(m: JSONObject) =
    MarkerSighting(m.getInt("number"), m.getJSONArray("pose").toFloats(), m.optDouble("t", -1.0).toFloat())

private fun scanFromJson(o: JSONObject): Scan {
    val pins = o.optJSONArray("pins") ?: JSONArray()
    val photos = o.optJSONArray("photos") ?: JSONArray()
    val markers = o.optJSONArray("markers") ?: JSONArray()
    val sightings = o.optJSONArray("sightings") ?: JSONArray()
    return Scan(
        id = o.getString("id"),
        name = o.getString("name"),
        created = o.getLong("created"),
        groupId = if (o.has("groupId")) o.getString("groupId") else null,
        pins = (0 until pins.length()).map { pinFromJson(pins.getJSONObject(it)) },
        photos = (0 until photos.length()).map {
            val p = photos.getJSONObject(it)
            PhotoPin(
                p.getString("photoId"), p.getJSONArray("pose").toFloats(), p.getJSONArray("intrinsics").toFloats(), p.getInt("rotation"),
                p.optDouble("t", -1.0).toFloat(),
            )
        },
        markers = (0 until markers.length()).map { sightingFromJson(markers.getJSONObject(it)) },
        sightings = (0 until sightings.length()).map { sightingFromJson(sightings.getJSONObject(it)) },
        clockStartNs = o.optLong("clockStartNs", 0L),
        driftCm = o.optDouble("driftCm", -1.0).toFloat(),
        loops = o.optInt("loops", -1),
        markerLinks = o.optInt("markerLinks", 0),
        haze = o.optInt("haze", 0),
        flat = o.optBoolean("flat", false),
        outdoor = o.optBoolean("outdoor", false),
        closeUp = o.optBoolean("closeUp", false),
        cleaned = o.optInt("cleaned", -1),
        fusedPoints = o.optInt("fusedPoints", -1),
        useFused = o.optBoolean("useFused", true),
        stills = o.optBoolean("stills", false),
        fuzzyPoints = o.optInt("fuzzyPoints", -1),
        farFill = o.optBoolean("farFill", true),
        sky = o.optBoolean("sky", true),
    )
}

/**
 * Scans live in files/scans/<id>/ as scan.json, points.bin (float x, y, z triples) and
 * colors.bin (one ARGB int per point, 0 = no colour; missing in scans made before colours),
 * and keyframes/ + keyframes.json (camera frames with poses for splat training, SPLAT_PLAN.md).
 */
class ScanStore(context: Context) {

    private val root = File(context.filesDir, "scans").apply { mkdirs() }
    private val groupsFile = File(context.filesDir, "scan_groups.json")

    fun groups(): List<ScanGroup> = runCatching {
        val a = JSONArray(groupsFile.readText())
        (0 until a.length()).map { a.getJSONObject(it).let { o -> ScanGroup(o.getString("id"), o.getString("name"), o.getInt("color")) } }
    }.getOrDefault(emptyList())

    fun saveGroups(groups: List<ScanGroup>) {
        val a = JSONArray()
        groups.forEach { g -> a.put(JSONObject().apply { put("id", g.id); put("name", g.name); put("color", g.color) }) }
        val tmp = File(groupsFile.path + ".tmp")
        tmp.writeText(a.toString())
        tmp.renameTo(groupsFile)
    }

    /**
     * Puts the scans in [group] (or takes them out of any group when null), saves the group,
     * and drops groups left with no scans.
     */
    fun setGroup(scanIds: Collection<String>, group: ScanGroup?) {
        for (id in scanIds) load(id)?.let { save(it.copy(groupId = group?.id)) }
        val used = list().mapNotNull { it.groupId }.toSet()
        val all = groups().filter { it.id != group?.id } + listOfNotNull(group)
        saveGroups(all.filter { it.id in used })
    }

    /** Renames or recolours a group. */
    fun updateGroup(group: ScanGroup) = saveGroups(groups().map { if (it.id == group.id) group else it })

    private fun dir(id: String) = File(root, id)

    /** The scan's folder; splat training reads it as a Nerfstudio dataset (transforms.json, init.ply, keyframes/). */
    fun scanDir(id: String) = dir(id)

    /** Where splat training writes checkpoint.ply, splats.ply and status.json. */
    fun splatDir(id: String) = File(dir(id), "splat")

    /** The trained splats (standard 3DGS PLY), if training has finished. */
    fun splatsFile(id: String) = File(splatDir(id), "splats.ply")

    /**
     * Haze scores for [cloud], this scan's splats as parsed from [splatsFile] (see [Haze]). Worked
     * out once from the scan's points and keyframes, then kept in splat/haze.bin until the splats
     * change. Returns null if the scan has no keyframes.
     */
    fun hazeScores(id: String, cloud: SplatCloud): ByteArray? {
        val f = File(splatDir(id), "haze.bin")
        val stamp = splatsFile(id).lastModified()
        runCatching {
            DataInputStream(f.inputStream().buffered()).use { inp ->
                if (inp.readLong() == stamp && inp.readInt() == cloud.count) {
                    return ByteArray(cloud.count).also { inp.readFully(it) }
                }
            }
        }
        val frames = keyframes(id)
        if (frames.isEmpty()) return null
        val scores = Haze.scores(cloud.centers, loadPoints(id), frames)
        val out = java.io.ByteArrayOutputStream(scores.size + 12)
        DataOutputStream(out).use { it.writeLong(stamp); it.writeInt(scores.size); it.write(scores) }
        runCatching { writeAtomically(f, out.toByteArray()) }
        return scores
    }

    /** Aligns the keyframes with each other before training, and moves everything else along with them. */
    private fun alignPhotos(id: String) {
        // Keyframes nudged so their photos' edges agree, for sharper splats (geo/EdgeAlign.kt).
        runCatching { ScanRefine.alignKeyframes(dir(id), { grayPicture(it, 960) }) }
        // Then so the photos agree with each other: no double images in the splats (geo/PhotoAlign.kt).
        // Running it again changes nothing (no gain), so repeat trainings don't add up.
        runCatching { ScanRefine.photoAlign(dir(id), { grayPicture(it, PhotoAlign.WIDTH) }) }
        // The points, pins and photos follow the keyframes, so they agree with the photos. On the write
        // queue and marked as processing: an open viewer is view-only meanwhile, then reads it again.
        runBlocking {
            AppState.io.launch {
                AppState.processing[id] = true
                try {
                    runCatching { followKeyframes(id) }
                } finally {
                    AppState.processing.remove(id)
                }
            }.join()
        }
    }

    private fun followKeyframes(id: String) {
        val s = load(id) ?: return
        val move = ScanRefine.followKeyframes(dir(id), s.clockStartNs)
        if (move == null) {
            if (s.fusedPoints < 0) fuseDepth(id) // stopped before fusing last time
            return
        }
        save(s.copy(
            pins = s.pins.map { p ->
                val m = floatArrayOf(p.x, p.y, p.z).also { move.points(it, floatArrayOf(p.t)) }
                p.copy(x = m[0], y = m[1], z = m[2])
            },
            photos = s.photos.map { it.copy(pose = move.pose(it.pose, it.t)) },
            markers = s.markers.map { it.copy(pose = move.pose(it.pose, it.t)) },
            fusedPoints = -1, // made again below
        ))
        fuseDepth(id)
    }

    /**
     * Writes the training inputs into the scan folder: transforms.json (keyframes and their poses,
     * starting splats = init.ply), init.ply (soft, surface-aligned starting splats from the points)
     * and colour-matched copies of the keyframes in splat/frames (see [matchFrameColours]).
     * Returns false if the scan has no usable keyframes or points.
     */
    fun prepareSplatDataset(id: String): Boolean {
        alignPhotos(id)
        val frames = keyframes(id).filter { File(dir(id), it.file).exists() }
        val all = loadPoints(id)
        val allColors = loadColors(id)?.takeIf { it.size == all.size / 3 }
        // Train from the trimmed points only, so stray points (through windows, depth noise) seed no splats.
        val keep = Trim.keep(all)
        val n = keep.count { it }
        var pts = FloatArray(n * 3)
        var colors = allColors?.let { IntArray(n) }
        var k = 0
        for (i in keep.indices) {
            if (!keep[i]) continue
            System.arraycopy(all, i * 3, pts, k * 3, 3)
            colors?.let { c -> if (allColors != null) c[k] = allColors[i] }
            k++
        }
        if (frames.size < 3 || pts.size < 9) return false
        // Flat Surface mode: train from the room's faces only (falls back if no faces were found).
        val flat = if (load(id)?.flat == true) FlatFaces.snap(pts, colors).takeIf { it.points.size >= 9 } else null
        if (flat != null) { pts = flat.points; colors = flat.colors }
        // Close-ups have few points (about one per 2–3 cm): split them so training starts from at
        // least 50k small splats instead of a few thousand big blurry ones (scan 18, DECISIONS.md).
        val settings = SplatInit.Settings(minSplats = 50_000)
        writeAtomically(File(dir(id), "init.ply"), SplatInit.toPly(SplatInit.build(pts, colors, settings), settings.opacity))
        val matched = if (colors != null) matchFrameColours(id, frames, pts, colors) else frames
        // The points' depth as each keyframe saw it, for the trainer's depth loss.
        val depths = runCatching { DepthMaps.write(dir(id), matched, pts) }.getOrNull()
        writeAtomically(File(dir(id), "transforms.json"), Transforms.nerfstudio(matched, "init.ply", depths).toByteArray())
        return true
    }

    /** Training-only files that can go once the splats are trained (the keyframes themselves stay). */
    fun deleteSplatInputs(id: String) {
        File(dir(id), "init.ply").delete()
        File(splatDir(id), "frames").deleteRecursively()
        File(dir(id), DepthMaps.FOLDER).deleteRecursively()
    }

    /**
     * Writes each keyframe into splat/frames with per-channel gains that even out the camera's
     * exposure and white-balance drift (ColorMatch), and returns the frames pointing at those copies.
     * Gains are measured on half-size images; a frame that fails to decode keeps its original.
     */
    private fun matchFrameColours(id: String, frames: List<KeyframeInfo>, pts: FloatArray, colors: IntArray): List<KeyframeInfo> {
        val raw = frames.map { f ->
            val bmp = BitmapFactory.decodeFile(File(dir(id), f.file).path, BitmapFactory.Options().apply { inSampleSize = 2 })
                ?: return@map null
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            bmp.recycle()
            val sx = w.toFloat() / f.width
            val sy = h.toFloat() / f.height
            val k = floatArrayOf(f.intrinsics[0] * sx, f.intrinsics[1] * sy, f.intrinsics[2] * sx, f.intrinsics[3] * sy)
            ColorMatch.frameGains(pts, colors, f.pose, k, w, h, px)
        }
        val gains = ColorMatch.normalise(raw) { frames[it].exposure > 0f }
        val out = File(splatDir(id), "frames").apply { mkdirs() }
        return frames.mapIndexed { i, f ->
            val src = BitmapFactory.decodeFile(File(dir(id), f.file).path) ?: return@mapIndexed f
            val g = gains[i]
            val dst = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(g[0], g[1], g[2], 1f) }) }
            Canvas(dst).drawBitmap(src, 0f, 0f, paint)
            src.recycle()
            val name = File(f.file).name
            val tmp = File(out, "$name.tmp")
            tmp.outputStream().use { dst.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            dst.recycle()
            tmp.renameTo(File(out, name))
            KeyframeInfo("splat/frames/$name", f.pose, f.intrinsics, f.width, f.height, f.timestampNs, f.sharpness, f.exposure)
        }
    }

    private fun writeAtomically(f: File, bytes: ByteArray) {
        val tmp = File(f.path + ".tmp")
        tmp.writeBytes(bytes)
        tmp.renameTo(f)
    }

    fun list(): List<Scan> =
        (root.listFiles() ?: emptyArray())
            .mapNotNull { d -> runCatching { scanFromJson(JSONObject(File(d, "scan.json").readText())) }.getOrNull() }
            .sortedByDescending { it.created }

    fun load(id: String): Scan? =
        runCatching { scanFromJson(JSONObject(File(dir(id), "scan.json").readText())) }.getOrNull()

    /** A new, empty scan named like "Scan 3 · Dec 10, 2:14 PM"; rename it later. */
    fun create(outdoor: Boolean = false, flat: Boolean = false, stills: Boolean = false, closeUp: Boolean = false): Scan {
        val n = (root.listFiles()?.size ?: 0) + 1
        val stamp = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(Date())
        val scan = Scan(UUID.randomUUID().toString(), "Scan $n · $stamp", System.currentTimeMillis(), outdoor = outdoor, flat = flat, stills = stills, closeUp = closeUp)
        save(scan)
        return scan
    }

    fun save(scan: Scan) {
        dir(scan.id).mkdirs()
        val tmp = File(dir(scan.id), "scan.json.tmp")
        tmp.writeText(scan.toJson().toString())
        tmp.renameTo(File(dir(scan.id), "scan.json"))
    }

    fun delete(id: String) {
        dir(id).deleteRecursively()
    }

    fun savePoints(id: String, xyz: FloatArray, count: Int) {
        dir(id).mkdirs()
        val tmp = File(dir(id), "points.bin.tmp")
        DataOutputStream(tmp.outputStream().buffered()).use { out ->
            out.writeInt(count)
            for (i in 0 until count * 3) out.writeFloat(xyz[i])
        }
        tmp.renameTo(File(dir(id), "points.bin"))
    }

    /** When each point was first recorded, in seconds into the scan (for drift correction). */
    fun saveTimes(id: String, times: FloatArray) {
        dir(id).mkdirs()
        val tmp = File(dir(id), "times.bin.tmp")
        DataOutputStream(tmp.outputStream().buffered()).use { out ->
            out.writeInt(times.size)
            for (t in times) out.writeFloat(t)
        }
        tmp.renameTo(File(dir(id), "times.bin"))
    }

    fun loadTimes(id: String): FloatArray? {
        val f = File(dir(id), "times.bin")
        if (!f.exists()) return null
        return runCatching {
            DataInputStream(f.inputStream().buffered()).use { inp -> FloatArray(inp.readInt()) { inp.readFloat() } }
        }.getOrNull()
    }

    /**
     * Refines a finished scan (geo/Slam.kt via ScanRefine): re-solves the camera path from ARCore's
     * motion, ICP between depth frames, places seen again (keyframe pictures, nearby views) and
     * markers, then moves points, keyframes, depth frames, pins, photos and markers to match. Scans
     * without depth frames (before build 83) get the marker-only drift correction instead.
     */
    fun refine(id: String, log: (String) -> Unit = {}) {
        val s = load(id) ?: return
        if (s.loops >= 0 || s.driftCm >= 0f) return
        val r = ScanRefine.refine(
            dir(id), s.sightings.map { Sighting(it.number, it.t, it.pose) }, s.clockStartNs, thorough = false, gray = { grayPicture(it) }, log = log,
        ) ?: return fixDrift(id)
        val out = FloatArray(3)
        save((load(id) ?: s).copy(
            pins = s.pins.map { p ->
                if (p.t < 0f) p else {
                    r.at(p.t).apply(p.x, p.y, p.z, out)
                    p.copy(x = out[0], y = out[1], z = out[2])
                }
            },
            photos = s.photos.map { p -> if (p.t < 0f) p else p.copy(pose = Drift.moved(p.pose, r.at(p.t))) },
            markers = s.markers.map { m -> if (m.t < 0f) m else m.copy(pose = Drift.moved(m.pose, r.at(m.t))) },
            driftCm = r.largestCm,
            loops = r.pictureLoops + r.nearbyLoops,
            markerLinks = r.markerLinks,
        ))
    }

    /** A keyframe picture in grey at about [width] px wide: 480 for feature matching, 960 for edges. */
    private fun grayPicture(f: File, width: Int = 480): Gray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= width) sample *= 2
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        try {
            val w = bmp.width; val h = bmp.height
            val argb = IntArray(w * h)
            bmp.getPixels(argb, 0, w, 0, 0, w, h)
            val px = ByteArray(w * h) { i ->
                val c = argb[i]
                (((c shr 16 and 255) * 77 + (c shr 8 and 255) * 150 + (c and 255) * 29) shr 8).toByte()
            }
            return Gray(w, h, px)
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Corrects the scan for drift if it came back to a printed marker (geo/Drift.kt): points,
     * keyframe poses, pins, photos and markers move back into line. Run once, when the scan is
     * finished; the uncorrected points and keyframes are kept as points.raw.bin and keyframes.raw.json.
     */
    fun fixDrift(id: String) {
        val s = load(id) ?: return
        if (s.driftCm >= 0f) return
        val drift = Drift.solve(s.sightings.map { Sighting(it.number, it.t, it.pose) }) ?: return
        val pts = loadPoints(id, raw = true)
        val times = loadTimes(id)?.takeIf { it.size == pts.size / 3 } ?: return
        val d = dir(id)
        File(d, "points.bin").copyTo(File(d, "points.raw.bin"), overwrite = true)
        val out = FloatArray(3)
        for (i in times.indices) {
            drift.at(times[i]).apply(pts[i * 3], pts[i * 3 + 1], pts[i * 3 + 2], out)
            pts[i * 3] = out[0]; pts[i * 3 + 1] = out[1]; pts[i * 3 + 2] = out[2]
        }
        savePoints(id, pts, times.size)
        val frames = keyframes(id)
        if (frames.isNotEmpty() && s.clockStartNs != 0L) {
            File(d, "keyframes.json").copyTo(File(d, "keyframes.raw.json"), overwrite = true)
            writeKeyframes(id, frames.map { f ->
                val pose = Drift.moved(f.pose, drift.at((f.timestampNs - s.clockStartNs) / 1e9f))
                KeyframeInfo(f.file, pose, f.intrinsics, f.width, f.height, f.timestampNs, f.sharpness, f.exposure)
            })
        }
        val depthPoses = File(d, "depth/frames.bin")
        if (depthPoses.exists()) {
            depthPoses.copyTo(File(d, "depth/frames.raw.bin"), overwrite = true)
            writeDepthFrames(id, depthFrames(id).map { (file, pose, t) -> Triple(file, Drift.moved(pose, drift.at(t)), t) })
        }
        save(s.copy(
            pins = s.pins.map { p ->
                if (p.t < 0f) p else {
                    drift.at(p.t).apply(p.x, p.y, p.z, out)
                    p.copy(x = out[0], y = out[1], z = out[2])
                }
            },
            photos = s.photos.map { p -> if (p.t < 0f) p else p.copy(pose = Drift.moved(p.pose, drift.at(p.t))) },
            markers = s.markers.map { m -> if (m.t < 0f) m else m.copy(pose = Drift.moved(m.pose, drift.at(m.t))) },
            driftCm = drift.largestCm,
        ))
    }

    /** Whether this scan shows its depth-fusion points (built, and the switch is on). */
    private fun fused(id: String): Boolean =
        load(id)?.let { it.useFused && it.fusedPoints > 0 } == true && File(dir(id), "points.fused.bin").exists()

    /**
     * The scan's points as x, y, z triples (empty if none were saved): the depth-fusion points when
     * the scan uses them, else the captured ones ([raw] = always the captured ones).
     */
    fun loadPoints(id: String, raw: Boolean = false): FloatArray {
        val f = File(dir(id), if (!raw && fused(id)) "points.fused.bin" else "points.bin")
        if (!f.exists()) return FloatArray(0)
        val pts = runCatching {
            DataInputStream(f.inputStream().buffered()).use { inp ->
                val n = inp.readInt()
                FloatArray(n * 3) { inp.readFloat() }
            }
        }.getOrDefault(FloatArray(0))
        return if (!raw && fuzzy(id)) pts + ScanRefine.readPoints(File(dir(id), "points.fuzzy.bin")) else pts
    }

    /**
     * Whether the fuzzy layer (Outdoor, geo/Far.kt) is added after the fused points by [loadPoints]
     * and [loadColors]; its colours carry alpha Far.FUZZY_ALPHA so viewers can draw it softer.
     */
    private fun fuzzy(id: String): Boolean =
        fused(id) && load(id)?.farFill == true && File(dir(id), "points.fuzzy.bin").exists() && File(dir(id), "colors.fuzzy.bin").exists()

    /** Whether the scan has a sky sphere picture (Outdoor scans with sky in view). */
    fun hasSky(id: String): Boolean = File(dir(id), "sky.jpg").exists()

    /** The sky sphere picture (equirectangular JPEG, geo/Far.kt), when built and switched on. */
    fun skyFile(id: String): File? = File(dir(id), "sky.jpg").takeIf { it.exists() && load(id)?.sky == true }

    fun saveColors(id: String, argb: IntArray) {
        dir(id).mkdirs()
        val tmp = File(dir(id), "colors.bin.tmp")
        DataOutputStream(tmp.outputStream().buffered()).use { out ->
            out.writeInt(argb.size)
            for (c in argb) out.writeInt(c)
        }
        tmp.renameTo(File(dir(id), "colors.bin"))
    }

    /** One colour per point, or null for scans saved before colours were recorded. */
    fun loadColors(id: String, raw: Boolean = false): IntArray? {
        val f = File(dir(id), if (!raw && fused(id)) "colors.fused.bin" else "colors.bin")
        if (!f.exists()) return null
        val colors = runCatching {
            DataInputStream(f.inputStream().buffered()).use { inp ->
                val n = inp.readInt()
                IntArray(n) { inp.readInt() }
            }
        }.getOrNull() ?: return null
        return if (!raw && fuzzy(id)) colors + (ScanRefine.readInts(File(dir(id), "colors.fuzzy.bin")) ?: IntArray(0)) else colors
    }

    /** Frames that measured each point (unsigned bytes, PointAccumulator), for cleaning. */
    fun saveHits(id: String, hits: ByteArray) {
        dir(id).mkdirs()
        writeAtomically(File(dir(id), "hits.bin"), hits)
    }

    fun loadHits(id: String): ByteArray? = File(dir(id), "hits.bin").takeIf { it.exists() }?.readBytes()

    /**
     * One depth frame for fusion: depth/d_NNNNN.depth, and its pose and time (seconds into the scan)
     * appended to depth/frames.bin (8 little-endian floats per frame, in order).
     */
    fun saveDepthFrame(id: String, index: Int, pose: FloatArray, t: Float, depth: DepthImage) {
        val d = File(dir(id), "depth").apply { mkdirs() }
        File(d, String.format(Locale.US, "d_%05d.depth", index)).writeBytes(depth.toBytes())
        val b = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        for (v in pose) b.putFloat(v)
        b.putFloat(t)
        java.io.FileOutputStream(File(d, "frames.bin"), true).use { it.write(b.array()) }
    }

    /** Depth frames as (file, pose, t), in capture order. */
    fun depthFrames(id: String): List<Triple<File, FloatArray, Float>> {
        val f = File(dir(id), "depth/frames.bin")
        if (!f.exists()) return emptyList()
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return (0 until b.remaining() / 32).map { i ->
            val pose = FloatArray(7) { b.float }
            Triple(File(dir(id), String.format(Locale.US, "depth/d_%05d.depth", i)), pose, b.float)
        }
    }

    private fun writeDepthFrames(id: String, frames: List<Triple<File, FloatArray, Float>>) {
        val b = ByteBuffer.allocate(frames.size * 32).order(ByteOrder.LITTLE_ENDIAN)
        for ((_, pose, t) in frames) { for (v in pose) b.putFloat(v); b.putFloat(t) }
        writeAtomically(File(dir(id), "depth/frames.bin"), b.array())
    }

    /**
     * Depth fusion (geo/Tsdf.kt) of every depth frame kept while scanning, run once when the scan is
     * finished (after drift correction and cleaning). Writes points.fused.bin and colors.fused.bin
     * (colour from the nearest captured point); the scan then uses them while [Scan.useFused] is on.
     * Surface points that the depth frames saw through are dropped too (PointClean).
     */
    fun fuseDepth(id: String) {
        val s = load(id) ?: return
        if (s.fusedPoints >= 0) return
        val m = ScanRefine.fuse(dir(id))
        if (m >= 0) save((load(id) ?: s).copy(fusedPoints = m))
        if (m <= 0 || !s.outdoor) return
        // Outdoor: the fuzzy layer of far, less sure depth and the sky sphere (geo/Far.kt).
        val (fuzzy, sky) = ScanRefine.far(dir(id)) { colorPicture(it) } ?: return
        if (sky != null) {
            val bmp = Bitmap.createBitmap(sky.px, sky.width, sky.height, Bitmap.Config.ARGB_8888)
            val tmp = File(dir(id), "sky.jpg.tmp")
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            bmp.recycle()
            tmp.renameTo(File(dir(id), "sky.jpg"))
        }
        save((load(id) ?: s).copy(fuzzyPoints = fuzzy))
    }

    /** A keyframe in colour, about [width] px wide, for the fuzzy layer and sky. */
    private fun colorPicture(f: File, width: Int = 480): Rgb? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= width) sample *= 2
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return Rgb(bmp.width, bmp.height, px).also { bmp.recycle() }
    }

    /** A keyframe's raw depth, next to its JPEG (keyframes/kf_NNNN.depth). */
    /** Frame times and heat while recording (ar/PerfLog.kt); only for diagnosing slow scans. */
    fun savePerf(id: String, csv: String) {
        if (csv.count { it == '\n' } <= 1) return
        dir(id).mkdirs()
        writeAtomically(File(dir(id), "perf.csv"), csv.toByteArray())
    }

    fun saveKeyframeDepth(id: String, file: String, depth: DepthImage) {
        val f = File(dir(id), file)
        f.parentFile?.mkdirs()
        writeAtomically(f, depth.toBytes())
    }

    /**
     * Drops noise from a finished scan (geo/PointClean.kt): points seen through by the keyframes'
     * depth, and points measured in only one frame that no keyframe confirms. Run once, after drift
     * correction; the full set stays as points.full.bin, colors.full.bin, times.full.bin, hits.full.bin.
     * Scans from before build 83 have neither hits nor depth and are left alone.
     */
    fun cleanPoints(id: String) {
        val s = load(id) ?: return
        if (s.cleaned >= 0) return
        val removed = ScanRefine.clean(dir(id))
        if (removed >= 0) save((load(id) ?: s).copy(cleaned = removed))
    }

    /** Saves one keyframe's JPEG (at [KeyframeInfo.file]) and adds it to keyframes.json. */
    fun addKeyframe(id: String, k: KeyframeInfo, jpeg: ByteArray) {
        val img = File(dir(id), k.file)
        img.parentFile?.mkdirs()
        img.writeBytes(jpeg)
        writeKeyframes(id, keyframes(id) + k)
    }

    /** Saves one full-size still (stills/st_NNNN.jpg, raw pose) and adds it to stills.json (geo/Stills.kt). */
    fun addStill(id: String, k: KeyframeInfo, jpeg: ByteArray, length: Int) {
        val img = File(dir(id), k.file)
        img.parentFile?.mkdirs()
        img.outputStream().use { it.write(jpeg, 0, length) }
        val list = ScanRefine.readKeyframes(File(dir(id), "stills.json")) + k
        val a = JSONArray()
        list.forEach { f ->
            a.put(JSONObject().apply {
                put("file", f.file); put("pose", f.pose.toJson()); put("intrinsics", f.intrinsics.toJson())
                put("width", f.width); put("height", f.height); put("timestampNs", f.timestampNs)
                put("sharpness", f.sharpness.toDouble())
                if (f.exposure > 0f) put("exposure", f.exposure.toDouble())
            })
        }
        writeAtomically(File(dir(id), "stills.json"), a.toString().toByteArray())
    }

    private fun writeKeyframes(id: String, list: List<KeyframeInfo>) {
        val a = JSONArray()
        list.forEach { f ->
            a.put(JSONObject().apply {
                put("file", f.file); put("pose", f.pose.toJson()); put("intrinsics", f.intrinsics.toJson())
                put("width", f.width); put("height", f.height); put("timestampNs", f.timestampNs)
                put("sharpness", f.sharpness.toDouble())
                if (f.exposure > 0f) put("exposure", f.exposure.toDouble())
            })
        }
        val tmp = File(dir(id), "keyframes.json.tmp")
        tmp.writeText(a.toString())
        tmp.renameTo(File(dir(id), "keyframes.json"))
    }

    /**
     * A small upright picture for the scan list: the middle keyframe, made once and kept as thumb.jpg.
     * Null for scans without keyframes.
     */
    fun thumbnail(id: String): File? {
        val out = File(dir(id), "thumb.jpg")
        if (out.exists()) return out
        val frames = keyframes(id).filter { File(dir(id), it.file).exists() }
        val f = frames.getOrNull(frames.size / 2) ?: return null
        return runCatching {
            val src = BitmapFactory.decodeFile(File(dir(id), f.file).path, BitmapFactory.Options().apply { inSampleSize = 8 })
                ?: return null
            val turn = Upright.degrees(f.pose)
            val bmp = if (turn == 0) src else
                Bitmap.createBitmap(src, 0, 0, src.width, src.height, Matrix().apply { postRotate(turn.toFloat()) }, true)
            val tmp = File(dir(id), "thumb.jpg.tmp")
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            if (bmp !== src) bmp.recycle()
            src.recycle()
            tmp.renameTo(out)
            out
        }.getOrNull()
    }

    /** The scan's saved keyframes (empty for scans made before keyframes were recorded). */
    fun keyframes(id: String): List<KeyframeInfo> = runCatching {
        val a = JSONArray(File(dir(id), "keyframes.json").readText())
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            KeyframeInfo(
                o.getString("file"), o.getJSONArray("pose").toFloats(), o.getJSONArray("intrinsics").toFloats(),
                o.getInt("width"), o.getInt("height"), o.getLong("timestampNs"), o.getDouble("sharpness").toFloat(), o.optDouble("exposure", 0.0).toFloat(),
            )
        }
    }.getOrDefault(emptyList())

    /**
     * Writes the scan to a zip: its own files (scan.json, points.bin, colors.bin) plus points.ply,
     * a standard coloured point cloud that most 3D tools open. Grey where there is no colour.
     * With keyframes, also keyframes/ and a Nerfstudio transforms.json, so the zip is a dataset
     * that splat trainers (Brush, Nerfstudio) open directly. With trained splats, also splats.ply.
     */
    fun exportZip(id: String, out: OutputStream, markedPhoto: (photoId: String) -> ByteArray? = { null }) {
        val pts = loadPoints(id)
        val colors = loadColors(id)?.takeIf { it.size == pts.size / 3 }
        ZipOutputStream(out.buffered()).use { zip ->
            for (name in listOf(
                "scan.json", "points.bin", "colors.bin", "times.bin", "hits.bin", "points.raw.bin", "keyframes.raw.json",
                "points.full.bin", "colors.full.bin", "times.full.bin", "hits.full.bin",
                "points.fused.bin", "colors.fused.bin", "points.fuzzy.bin", "colors.fuzzy.bin", "sky.jpg", "depth/frames.bin", "depth/frames.raw.bin", "perf.csv",
            )) {
                val f = File(dir(id), name)
                if (!f.exists()) continue
                zip.putNextEntry(ZipEntry(name))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            for ((f, _, _) in depthFrames(id)) {
                if (!f.exists()) continue
                zip.putNextEntry(ZipEntry("depth/" + f.name))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            val frames = keyframes(id).filter { File(dir(id), it.file).exists() }
            if (frames.isNotEmpty()) {
                for (k in frames) {
                    zip.putNextEntry(ZipEntry(k.file))
                    File(dir(id), k.file).inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    val depth = k.file.removeSuffix(".jpg") + ".depth"
                    File(dir(id), depth).takeIf { it.exists() }?.let { f ->
                        zip.putNextEntry(ZipEntry(depth))
                        f.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
                zip.putNextEntry(ZipEntry("keyframes.json"))
                File(dir(id), "keyframes.json").inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                // Full-size stills too (12 MP toggle), posed to follow the refined keyframes: the
                // transforms.json then trains on both sizes (Brush reads per-frame sizes).
                val stills = Stills.read(dir(id))
                for (st in stills) {
                    zip.putNextEntry(ZipEntry(st.file))
                    File(dir(id), st.file).inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                File(dir(id), "stills.json").takeIf { it.exists() }?.let { f ->
                    zip.putNextEntry(ZipEntry("stills.json"))
                    f.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("transforms.json"))
                zip.write(Transforms.nerfstudio(frames + stills, "points.ply").toByteArray())
                zip.closeEntry()
            }
            // The scan's photos with their marks drawn on (photos/<photoId>.jpg), for Memap Desktop.
            for (ph in load(id)?.photos.orEmpty()) {
                val jpeg = runCatching { markedPhoto(ph.photoId) }.getOrNull() ?: continue
                zip.putNextEntry(ZipEntry("photos/${ph.photoId}.jpg"))
                zip.write(jpeg)
                zip.closeEntry()
            }
            splatsFile(id).takeIf { it.exists() }?.let { f ->
                zip.putNextEntry(ZipEntry("splats.ply"))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("points.ply"))
            val n = pts.size / 3
            val header = "ply\nformat binary_little_endian 1.0\nelement vertex $n\n" +
                "property float x\nproperty float y\nproperty float z\n" +
                "property uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n"
            zip.write(header.toByteArray(Charsets.US_ASCII))
            val buf = ByteBuffer.allocate(n * 15).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n) {
                val c = colors?.get(i)?.takeIf { it != 0 } ?: 0xFF808080.toInt()
                buf.putFloat(pts[i * 3]).putFloat(pts[i * 3 + 1]).putFloat(pts[i * 3 + 2])
                buf.put((c shr 16).toByte()).put((c shr 8).toByte()).put(c.toByte())
            }
            zip.write(buf.array())
            zip.closeEntry()
        }
    }
}
