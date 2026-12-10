package com.signmapper.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.signmapper.app.export.KeyframeInfo
import com.signmapper.app.export.Transforms
import com.signmapper.app.geo.Trim
import com.signmapper.app.geo.Upright
import com.signmapper.app.splat.ColorMatch
import com.signmapper.app.splat.SplatInit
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
)

/** A printed marker seen during a scan: its number and pose (tx, ty, tz, qx, qy, qz, qw) in this scan. */
data class MarkerSighting(val number: Int, val pose: FloatArray)

data class Scan(
    val id: String,
    val name: String,
    val created: Long,
    val pins: List<Pin> = emptyList(),
    val photos: List<PhotoPin> = emptyList(),
    val markers: List<MarkerSighting> = emptyList(),
    val groupId: String? = null,
)

/** A named, colour-coded set of scans (a job or a site), chosen in the scan list. */
data class ScanGroup(val id: String, val name: String, val color: Int)

private fun FloatArray.toJson() = JSONArray().apply { this@toJson.forEach { put(it.toDouble()) } }
private fun JSONArray.toFloats() = FloatArray(length()) { getDouble(it).toFloat() }

private fun Pin.toJson() = JSONObject().apply {
    put("id", id); put("x", x.toDouble()); put("y", y.toDouble()); put("z", z.toDouble())
    put("color", color); inches?.let { put("inches", it) }; put("note", note)
}

private fun pinFromJson(o: JSONObject) = Pin(
    id = o.getString("id"),
    x = o.getDouble("x").toFloat(), y = o.getDouble("y").toFloat(), z = o.getDouble("z").toFloat(),
    color = o.getInt("color"),
    inches = if (o.has("inches")) o.getDouble("inches") else null,
    note = o.optString("note", ""),
)

private fun Scan.toJson() = JSONObject().apply {
    put("id", id); put("name", name); put("created", created)
    groupId?.let { put("groupId", it) }
    put("pins", JSONArray().apply { pins.forEach { put(it.toJson()) } })
    put("photos", JSONArray().apply {
        photos.forEach { p ->
            put(JSONObject().apply {
                put("photoId", p.photoId); put("pose", p.pose.toJson())
                put("intrinsics", p.intrinsics.toJson()); put("rotation", p.rotation)
            })
        }
    })
    put("markers", JSONArray().apply {
        markers.forEach { m -> put(JSONObject().apply { put("number", m.number); put("pose", m.pose.toJson()) }) }
    })
}

private fun scanFromJson(o: JSONObject): Scan {
    val pins = o.optJSONArray("pins") ?: JSONArray()
    val photos = o.optJSONArray("photos") ?: JSONArray()
    val markers = o.optJSONArray("markers") ?: JSONArray()
    return Scan(
        id = o.getString("id"),
        name = o.getString("name"),
        created = o.getLong("created"),
        groupId = if (o.has("groupId")) o.getString("groupId") else null,
        pins = (0 until pins.length()).map { pinFromJson(pins.getJSONObject(it)) },
        photos = (0 until photos.length()).map {
            val p = photos.getJSONObject(it)
            PhotoPin(p.getString("photoId"), p.getJSONArray("pose").toFloats(), p.getJSONArray("intrinsics").toFloats(), p.getInt("rotation"))
        },
        markers = (0 until markers.length()).map {
            val m = markers.getJSONObject(it)
            MarkerSighting(m.getInt("number"), m.getJSONArray("pose").toFloats())
        },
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
     * Writes the training inputs into the scan folder: transforms.json (keyframes and their poses,
     * starting splats = init.ply), init.ply (soft, surface-aligned starting splats from the points)
     * and colour-matched copies of the keyframes in splat/frames (see [matchFrameColours]).
     * Returns false if the scan has no usable keyframes or points.
     */
    fun prepareSplatDataset(id: String): Boolean {
        val frames = keyframes(id).filter { File(dir(id), it.file).exists() }
        val all = loadPoints(id)
        val allColors = loadColors(id)?.takeIf { it.size == all.size / 3 }
        // Train from the trimmed points only, so stray points (through windows, depth noise) seed no splats.
        val keep = Trim.keep(all)
        val n = keep.count { it }
        val pts = FloatArray(n * 3)
        val colors = allColors?.let { IntArray(n) }
        var k = 0
        for (i in keep.indices) {
            if (!keep[i]) continue
            System.arraycopy(all, i * 3, pts, k * 3, 3)
            if (colors != null && allColors != null) colors[k] = allColors[i]
            k++
        }
        if (frames.size < 3 || pts.size < 9) return false
        // Close-ups have few points (about one per 2–3 cm): split them so training starts from at
        // least 50k small splats instead of a few thousand big blurry ones (scan 18, DECISIONS.md).
        val settings = SplatInit.Settings(minSplats = 50_000)
        writeAtomically(File(dir(id), "init.ply"), SplatInit.toPly(SplatInit.build(pts, colors, settings), settings.opacity))
        val matched = if (colors != null) matchFrameColours(id, frames, pts, colors) else frames
        writeAtomically(File(dir(id), "transforms.json"), Transforms.nerfstudio(matched, "init.ply").toByteArray())
        return true
    }

    /** Training-only files that can go once the splats are trained (the keyframes themselves stay). */
    fun deleteSplatInputs(id: String) {
        File(dir(id), "init.ply").delete()
        File(splatDir(id), "frames").deleteRecursively()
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
        val gains = ColorMatch.normalise(raw)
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
            KeyframeInfo("splat/frames/$name", f.pose, f.intrinsics, f.width, f.height, f.timestampNs, f.sharpness)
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
    fun create(): Scan {
        val n = (root.listFiles()?.size ?: 0) + 1
        val stamp = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(Date())
        val scan = Scan(UUID.randomUUID().toString(), "Scan $n · $stamp", System.currentTimeMillis())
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

    /** The scan's points as x, y, z triples (empty if none were saved). */
    fun loadPoints(id: String): FloatArray {
        val f = File(dir(id), "points.bin")
        if (!f.exists()) return FloatArray(0)
        return runCatching {
            DataInputStream(f.inputStream().buffered()).use { inp ->
                val n = inp.readInt()
                FloatArray(n * 3) { inp.readFloat() }
            }
        }.getOrDefault(FloatArray(0))
    }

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
    fun loadColors(id: String): IntArray? {
        val f = File(dir(id), "colors.bin")
        if (!f.exists()) return null
        return runCatching {
            DataInputStream(f.inputStream().buffered()).use { inp ->
                val n = inp.readInt()
                IntArray(n) { inp.readInt() }
            }
        }.getOrNull()
    }

    /** Saves one keyframe's JPEG (at [KeyframeInfo.file]) and adds it to keyframes.json. */
    fun addKeyframe(id: String, k: KeyframeInfo, jpeg: ByteArray) {
        val img = File(dir(id), k.file)
        img.parentFile?.mkdirs()
        img.writeBytes(jpeg)
        val list = keyframes(id) + k
        val a = JSONArray()
        list.forEach { f ->
            a.put(JSONObject().apply {
                put("file", f.file); put("pose", f.pose.toJson()); put("intrinsics", f.intrinsics.toJson())
                put("width", f.width); put("height", f.height); put("timestampNs", f.timestampNs)
                put("sharpness", f.sharpness.toDouble())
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
                o.getInt("width"), o.getInt("height"), o.getLong("timestampNs"), o.getDouble("sharpness").toFloat(),
            )
        }
    }.getOrDefault(emptyList())

    /**
     * Writes the scan to a zip: its own files (scan.json, points.bin, colors.bin) plus points.ply,
     * a standard coloured point cloud that most 3D tools open. Grey where there is no colour.
     * With keyframes, also keyframes/ and a Nerfstudio transforms.json, so the zip is a dataset
     * that splat trainers (Brush, Nerfstudio) open directly. With trained splats, also splats.ply.
     */
    fun exportZip(id: String, out: OutputStream) {
        val pts = loadPoints(id)
        val colors = loadColors(id)?.takeIf { it.size == pts.size / 3 }
        ZipOutputStream(out.buffered()).use { zip ->
            for (name in listOf("scan.json", "points.bin", "colors.bin")) {
                val f = File(dir(id), name)
                if (!f.exists()) continue
                zip.putNextEntry(ZipEntry(name))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            val frames = keyframes(id).filter { File(dir(id), it.file).exists() }
            if (frames.isNotEmpty()) {
                for (k in frames) {
                    zip.putNextEntry(ZipEntry(k.file))
                    File(dir(id), k.file).inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("keyframes.json"))
                File(dir(id), "keyframes.json").inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("transforms.json"))
                zip.write(Transforms.nerfstudio(frames, "points.ply").toByteArray())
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
