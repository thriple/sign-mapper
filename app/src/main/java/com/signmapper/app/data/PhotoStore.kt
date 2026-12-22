package com.signmapper.app.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

enum class Shape { LINE, BOX, TEXT }

/** One annotation, in image pixel coordinates. TEXT uses only x1, y1. */
data class Mark(
    val id: String = UUID.randomUUID().toString(),
    val shape: Shape,
    val x1: Float,
    val y1: Float,
    val x2: Float = x1,
    val y2: Float = y1,
    val color: Int,
    val inches: Double? = null,
    /** Boxes only: the second dimension of "24 by 12". */
    val inches2: Double? = null,
    val note: String = "",
)

/** A photo and its marks. Kept as JSON so later modes (AR pins) can add fields. */
data class PhotoDoc(
    val id: String,
    val created: Long,
    val width: Int,
    val height: Int,
    val marks: List<Mark> = emptyList(),
    /** The user's name for the photo ("" = none): shown on the home screen, used for the shared web page. */
    val name: String = "",
)

private fun Mark.toJson() = JSONObject().apply {
    put("id", id); put("shape", shape.name)
    put("x1", x1.toDouble()); put("y1", y1.toDouble()); put("x2", x2.toDouble()); put("y2", y2.toDouble())
    put("color", color)
    inches?.let { put("inches", it) }
    inches2?.let { put("inches2", it) }
    put("note", note)
}

private fun markFromJson(o: JSONObject) = Mark(
    id = o.getString("id"),
    shape = Shape.valueOf(o.getString("shape")),
    x1 = o.getDouble("x1").toFloat(), y1 = o.getDouble("y1").toFloat(),
    x2 = o.getDouble("x2").toFloat(), y2 = o.getDouble("y2").toFloat(),
    color = o.getInt("color"),
    inches = if (o.has("inches")) o.getDouble("inches") else null,
    inches2 = if (o.has("inches2")) o.getDouble("inches2") else null,
    note = o.optString("note", ""),
)

private fun PhotoDoc.toJson() = JSONObject().apply {
    put("id", id); put("created", created); put("width", width); put("height", height)
    if (name.isNotBlank()) put("name", name)
    put("marks", JSONArray().apply { marks.forEach { put(it.toJson()) } })
}

private fun docFromJson(o: JSONObject): PhotoDoc {
    val arr = o.optJSONArray("marks") ?: JSONArray()
    return PhotoDoc(
        id = o.getString("id"),
        created = o.getLong("created"),
        width = o.getInt("width"),
        height = o.getInt("height"),
        marks = (0 until arr.length()).map { markFromJson(arr.getJSONObject(it)) },
        name = o.optString("name", ""),
    )
}

/** Photos live in files/photos/<id>/ as photo.jpg (the original), doc.json and thumb.jpg. */
class PhotoStore(private val context: Context) {

    private val root = File(context.filesDir, "photos").apply { mkdirs() }

    private fun dir(id: String) = File(root, id)
    fun photoFile(id: String) = File(dir(id), "photo.jpg")
    fun thumbFile(id: String) = File(dir(id), "thumb.jpg")
    private fun docFile(id: String) = File(dir(id), "doc.json")

    fun list(): List<PhotoDoc> =
        (root.listFiles() ?: emptyArray())
            .mapNotNull { d -> runCatching { docFromJson(JSONObject(File(d, "doc.json").readText())) }.getOrNull() }
            .sortedByDescending { it.created }

    fun load(id: String): PhotoDoc? =
        runCatching { docFromJson(JSONObject(docFile(id).readText())) }.getOrNull()

    fun save(doc: PhotoDoc) {
        val tmp = File(dir(doc.id), "doc.json.tmp")
        tmp.writeText(doc.toJson().toString())
        tmp.renameTo(docFile(doc.id))
    }

    fun delete(id: String) {
        dir(id).deleteRecursively()
    }

    fun loadBitmap(id: String): Bitmap? = BitmapFactory.decodeFile(photoFile(id).path)

    /** Copies an image in (camera file or gallery pick), upright and at most [MAX_EDGE] px. */
    fun importPhoto(uri: Uri): PhotoDoc = importPhoto(ImageDecoder.createSource(context.contentResolver, uri))

    fun importPhoto(file: File): PhotoDoc = importPhoto(ImageDecoder.createSource(file))

    private fun importPhoto(src: ImageDecoder.Source): PhotoDoc {
        val bmp = ImageDecoder.decodeBitmap(src) { dec, info, _ ->
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val m = max(w, h)
            if (m > MAX_EDGE) {
                val s = MAX_EDGE.toFloat() / m
                dec.setTargetSize((w * s).roundToInt(), (h * s).roundToInt())
            }
        }
        return importBitmap(bmp).also { bmp.recycle() }
    }

    /** Saves an upright bitmap (e.g. a frame grabbed from the AR camera) as a new photo. */
    fun importBitmap(bmp: Bitmap): PhotoDoc {
        val id = UUID.randomUUID().toString()
        dir(id).mkdirs()
        photoFile(id).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        val doc = PhotoDoc(id, System.currentTimeMillis(), bmp.width, bmp.height)
        save(doc)
        writeThumb(doc, bmp)
        return doc
    }

    /** Thumbnail with the marks drawn on it, for the photo list. */
    fun writeThumb(doc: PhotoDoc, full: Bitmap) {
        val s = THUMB_EDGE.toFloat() / max(full.width, full.height)
        val thumb = Bitmap.createBitmap((full.width * s).roundToInt(), (full.height * s).roundToInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(thumb)
        c.scale(s, s)
        c.drawBitmap(full, 0f, 0f, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        com.signmapper.app.render.MarkRenderer.draw(c, doc)
        thumbFile(doc.id).outputStream().use { thumb.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        thumb.recycle()
    }

    /**
     * Redraws the thumbnails of marked photos once after the label drawing changes ([THUMB_STYLE]):
     * marks are kept as data, so old photos get the new layout, but their list pictures were saved.
     * Returns whether any changed.
     */
    fun refreshThumbs(): Boolean {
        val stamp = File(root, "thumb-style")
        if (stamp.exists() && stamp.readText().trim() == THUMB_STYLE.toString()) return false
        var any = false
        for (doc in list()) {
            if (doc.marks.isEmpty()) continue
            val full = loadBitmap(doc.id) ?: continue
            runCatching { writeThumb(doc, full) }.onSuccess { any = true }
            full.recycle()
        }
        stamp.writeText(THUMB_STYLE.toString())
        return any
    }

    /** The photo with its marks drawn in, at full size. */
    fun renderMarked(doc: PhotoDoc): Bitmap {
        val bmp = BitmapFactory.decodeFile(photoFile(doc.id).path, BitmapFactory.Options().apply { inMutable = true })
        com.signmapper.app.render.MarkRenderer.draw(Canvas(bmp), doc)
        return bmp
    }

    /** Saves a JPEG into Pictures/<subfolder> in the phone's gallery. */
    fun saveToGallery(bmp: Bitmap, subfolder: String, prefix: String): Uri? {
        val name = prefix + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/$subfolder")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val cr = context.contentResolver
        val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        cr.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        return uri
    }

    /** Copies a camera capture file into the gallery unchanged, so originals are not only in the app. */
    fun copyFileToGallery(file: File, subfolder: String): Uri? {
        val name = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/$subfolder")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val cr = context.contentResolver
        val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        cr.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
        cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        return uri
    }

    companion object {
        const val MAX_EDGE = 4096
        const val THUMB_EDGE = 480
        /** Bumped when marks draw differently, so saved thumbnails are redrawn ([refreshThumbs]). */
        const val THUMB_STYLE = 2
    }
}
