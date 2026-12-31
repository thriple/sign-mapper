package com.signmapper.desktop

import com.signmapper.app.export.ExportMarker
import com.signmapper.app.export.ExportPhoto
import com.signmapper.app.export.ExportPin
import com.signmapper.app.export.HtmlExport
import com.signmapper.app.export.DepthMaps
import com.signmapper.app.export.KeyframeInfo
import com.signmapper.app.export.Transforms
import com.signmapper.app.geo.DepthImage
import com.signmapper.app.geo.Far
import com.signmapper.app.geo.FlatFaces
import com.signmapper.app.geo.Gray
import com.signmapper.app.geo.Rgb
import com.signmapper.app.geo.ScanRefine
import com.signmapper.app.geo.Stills
import com.signmapper.app.geo.PhotoAlign
import com.signmapper.app.geo.PlanAngle
import com.signmapper.app.geo.Trim
import com.signmapper.app.measure.Measure
import com.signmapper.app.splat.ColorMatch
import com.signmapper.app.splat.Haze
import com.signmapper.app.splat.SplatCloud
import com.signmapper.app.splat.SplatInit
import com.signmapper.app.splat.SplatPack
import org.json.JSONObject
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/** Training length and size. The phone trains 500–30,000 steps at 960 px with up to 300k splats. */
enum class Quality(val label: String, val steps: Int, val maxSplats: Int) {
    QUICK("Quick: 5,000 steps", 5_000, 300_000),
    GOOD("Good: 15,000 steps", 15_000, 600_000),
    BEST("Best: 30,000 steps", 30_000, 1_000_000);

    /**
     * Trainer settings (Brush's names plus Memap's, native/memap-splat/src/lib.rs): full-size keyframes
     * and 12 MP stills (up to 4096 px wide; 1080p keyframes are unaffected), no checkpoints.
     */
    fun settings(splats: Int = maxSplats) =
        """{"total-train-iters": $steps, "max-resolution": 4096, "max-splats": $splats, "sh-degree": 1, "export-every": 0}"""
}

/**
 * Scan zip to shared 3D view, the way the phone makes it (ScanStore.prepareSplatDataset, then the
 * viewer's Share 3D view with Trimmed on), but training new splats with the desktop trainer.
 */
class Pipeline(
    private val log: (String) -> Unit,
    /** Overall progress, 0..1. */
    private val progress: (Float) -> Unit,
    private val cancelled: () -> Boolean,
) {
    /**
     * The steps ahead and where each ends on the overall progress, e.g. "SLAM=0.291;Cleaning=0.369",
     * for the new window's segmented bar; sent again when they change.
     */
    var steps: (String) -> Unit = {}

    /** What preparing found, for the new window's Scan contents card (written as project/stats.json). */
    val stats = JSONObject()

    /**
     * Makes the 3D view of [zip] in a new folder inside [outParent] and returns it. Trains with
     * [trainer] (the memap-splat-train program) when given; otherwise uses the phone's splats, if any.
     */
    fun run(zip: File, outParent: File, quality: Quality, trainer: File?, maxSplats: Int = quality.maxSplats): File {
        val work = Files.createTempDirectory("memap-").toFile()
        try {
            log("Opening ${zip.name}")
            val scan = ScanFolder.unzip(zip, work)
            // New splats are trained from a refined scan (the phone's splats match the phone's own result).
            if (trainer != null) refine(scan)
            val prep = prepared(scan)
            val frames = prep.frames
            checkCancelled()

            val trained = trainer != null && frames.size >= 3
            var run: Project.Run? = null
            val splats: File? = when {
                trained -> {
                    writeInputs(scan, frames, prep.points, prep.colors)
                    log("Training ${quality.label}, up to ${maxSplats / 1000}k splats")
                    val r = runTrainer(scan.dir, quality.settings(maxSplats), File(scan.dir, "splat"), trainer!!)
                    run = Project.Run(quality.name.lowercase(), quality.steps, r.seconds, r.splats)
                    r.file
                }
                else -> scan.phoneSplats()?.also {
                    log(if (trainer == null) "No trainer found: using the splats trained on the phone" else "Too few keyframes to train: using the phone's splats")
                } ?: run { log("No splats: the view will show points only"); null }
            }
            progress(0.95f)
            checkCancelled()

            val out = freshFolder(outParent, safeName(scan.info.name))
            export(scan, prep, splats, out)
            // What Train more needs later: the prepared scan and training inputs, without the depth frames.
            if (run != null) {
                keepProject(scan.dir, File(out, PROJECT_FOLDER))
                Project(maxSplats, listOf(run)).write(File(out, PROJECT_FOLDER))
            }
            progress(1f)
            log("Done: ${out.path}")
            return out
        } finally {
            work.deleteRecursively()
        }
    }

    /**
     * Trains [out]'s splats (a view this app made, with its project folder) for [steps] more steps,
     * starting from its splats.ply, then remakes the view in the same folder. [grow]: new splats may
     * be added (until halfway through the extra steps), up to [maxSplats]; otherwise the splats there
     * only sharpen. Cancelled or failed, the view stays as it was.
     */
    fun more(out: File, steps: Int, grow: Boolean, maxSplats: Int, trainer: File): File {
        val dir = File(out, PROJECT_FOLDER)
        val project = Project.read(dir) ?: error("${out.name} has no project folder (made before Train more, or with the phone's splats)")
        val current = File(out, "splats.ply")
        require(current.isFile) { "${out.name} has no splats.ply" }
        val scan = ScanFolder(dir)
        val prep = prepared(scan)
        val done = project.steps
        val settings = """{"total-train-iters": ${done + steps}, "max-resolution": 4096, "max-splats": $maxSplats, "sh-degree": 1, "export-every": 0, """ +
            """"resume-ply": ${JSONObject.quote(current.absolutePath)}, "start-iter": $done, "growth-stop-iter": ${if (grow) done + steps / 2 else done}}"""
        val trainDir = File(dir, "splat-more").apply { deleteRecursively() }
        log("Training ${"%,d".format(steps)} more steps from step ${"%,d".format(done)}" + if (grow) ", up to ${maxSplats / 1000}k splats" else ", no new splats")
        try {
            val r = runTrainer(dir, settings, trainDir, trainer, from = done)
            progress(0.95f)
            r.file.copyTo(current, overwrite = true)
            export(scan, prep, current, out)
            Project(maxSplats, project.runs + Project.Run(if (grow) "more" else "more-sharpen", steps, r.seconds, r.splats)).write(dir)
        } finally {
            trainDir.deleteRecursively()
        }
        progress(1f)
        log("Done: ${out.path}")
        return out
    }

    /**
     * For the new window: unzips and refines [zip] (as [run] does before training) into a new view
     * folder in [outParent], keeping only its project folder (with stats.json); returns the view folder.
     * Training inputs are written later by [inputs], once the settings are chosen.
     */
    fun prepare(zip: File, outParent: File): File {
        val work = Files.createTempDirectory("memap-").toFile()
        try {
            log("Opening ${zip.name}")
            val scan = ScanFolder.unzip(zip, work)
            stats.put("name", scan.info.name).put("outdoor", JSONObject(File(work, "scan.json").readText()).optBoolean("outdoor", false))
                .put("flat", scan.info.flat).put("depthFrames", File(work, "depth").listFiles()?.count { it.name.endsWith(".depth") } ?: 0)
                .put("capturedPoints", (File(work, "points.full.bin").takeIf { it.exists() } ?: File(work, "points.bin")).let { if (it.exists()) java.io.DataInputStream(it.inputStream().buffered()).use { s -> s.readInt() } else 0 })
                .put("stills", Stills.read(work).size).put("photos", scan.info.photos.size).put("pins", scan.info.pins.size)
            depthBands(File(work, "depth"))?.let { b ->
                stats.put("depthBands", org.json.JSONArray(b.map { it.toDouble() })).put("sureDepth", b[4].toDouble())
            }
            stats.put("depthTo", com.signmapper.app.geo.ScanRefine.maxDepthMm(work) / 1000.0)
            val frames = scan.keyframes()
            if (frames.size >= 2) stats.put("seconds", (frames.maxOf { it.timestampNs } - frames.minOf { it.timestampNs }) / 1e9)
            refineShare = 0.97f
            refine(scan)
            checkCancelled()
            return finish(scan, outParent)
        } finally {
            work.deleteRecursively()
        }
    }

    /** As [prepare], from a video file or a folder of photos (Video.kt) instead of a scan zip. */
    fun prepareVideo(source: File, outParent: File): File {
        val work = Files.createTempDirectory("memap-").toFile()
        try {
            log("Opening ${source.name}")
            Video.read(source, work, log, steps, { progress(0.98f * it) }) { k, v -> stats.put(k, v) }
            File(work, "colmap").deleteRecursively()
            val scan = ScanFolder(work)
            stats.put("name", scan.info.name).put("source", "video")
            return finish(scan, outParent)
        } finally {
            work.deleteRecursively()
        }
    }

    /** The last part of preparing: keeps [scan] in a new view folder in [outParent], with its stats and preview. */
    private fun finish(scan: ScanFolder, outParent: File): File {
        val prep = prepared(scan)
        stats.put("keyframes", prep.frames.size).put("points", prep.points.size / 3)
        val out = freshFolder(outParent, safeName(scan.info.name))
        val dir = File(out, PROJECT_FOLDER)
        keepProject(scan.dir, dir)
        // The points the view shows, for the window's preview above the cards.
        writePreview(File(dir, PREVIEW), prep.points, prep.colors)
        File(dir, "stats.json").writeText(stats.toString(2))
        log("Ready to generate splats.")
        println("VIEW " + out.absolutePath)
        return out
    }

    /**
     * Shares of the depth readings in [dir]'s depth frames by confidence: none (0), 1-59, 60-119,
     * 120-199, 200+ (the window's Depth confidence chart; 200+ is "sure"). Every 2nd pixel each way.
     */
    internal fun depthBands(dir: File): FloatArray? {
        val counts = LongArray(5)
        dir.listFiles { f -> f.name.endsWith(".depth") }?.forEach { f ->
            val d = runCatching { com.signmapper.app.geo.DepthImage.fromBytes(f.readBytes()) }.getOrNull() ?: return@forEach
            for (y in 0 until d.height step 2) for (x in 0 until d.width step 2) {
                val i = y * d.width + x
                val c = d.conf[i].toInt() and 0xFF
                val band = when {
                    c == 0 || d.mm[i].toInt() == 0 -> 0
                    c < 60 -> 1
                    c < 120 -> 2
                    c < 200 -> 3
                    else -> 4
                }
                counts[band]++
            }
        }
        val total = counts.sum()
        return if (total == 0L) null else FloatArray(5) { counts[it].toFloat() / total }
    }

    /** A plain coloured point PLY (x y z, red green blue; grey where there is no colour). */
    internal fun writePreview(f: File, pts: FloatArray, colors: IntArray?) {
        val n = pts.size / 3
        val header = "ply\nformat binary_little_endian 1.0\nelement vertex $n\n" +
            "property float x\nproperty float y\nproperty float z\nproperty uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n"
        val b = java.nio.ByteBuffer.allocate(n * 15).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) {
            b.putFloat(pts[i * 3]).putFloat(pts[i * 3 + 1]).putFloat(pts[i * 3 + 2])
            val c = colors?.getOrNull(i)?.takeIf { it != 0 } ?: 0xFF9AA0A6.toInt()
            b.put((c shr 16).toByte()).put((c shr 8).toByte()).put(c.toByte())
        }
        f.outputStream().buffered().use { it.write(header.toByteArray()); it.write(b.array()) }
    }

    /** Writes the training inputs into [view]'s project folder; [stills]: train on the 12 MP stills too. */
    fun inputs(view: File, stills: Boolean) {
        val scan = ScanFolder(File(view, PROJECT_FOLDER))
        val prep = prepared(scan)
        writeInputs(scan, prep.frames, prep.points, prep.colors, stills)
    }

    /** Makes [view]'s shared 3D view again from its project folder and splats.ply (points only without splats). */
    fun exportView(view: File) {
        val scan = ScanFolder(File(view, PROJECT_FOLDER))
        export(scan, prepared(scan), File(view, "splats.ply").takeIf { it.isFile }, view)
        log("Done: ${view.path}")
    }

    /** The scan as the view shows it: trimmed points, then Flat Surface mode's faces when the scan uses it. */
    class Prepared(val frames: List<KeyframeInfo>, val all: FloatArray, val points: FloatArray, val colors: IntArray?)

    private fun prepared(scan: ScanFolder): Prepared {
        val info = scan.info
        val all = scan.points()
        val allColors = scan.colors()?.takeIf { it.size == all.size / 3 }
        val frames = scan.keyframes()
        log("${info.name}: ${all.size / 3} points, ${frames.size} keyframes, ${info.photos.size} photos, ${info.pins.size} pins")
        require(all.size >= 9) { "the scan has no points" }
        val keep = Trim.keep(all)
        var pts = FloatArray(keep.count { it } * 3)
        var colors = allColors?.let { IntArray(pts.size / 3) }
        var k = 0
        for (i in keep.indices) {
            if (!keep[i]) continue
            System.arraycopy(all, i * 3, pts, k * 3, 3)
            if (colors != null && allColors != null) colors[k] = allColors[i]
            k++
        }
        if (info.flat) FlatFaces.snap(pts, colors).takeIf { it.points.size >= 9 }?.let { pts = it.points; colors = it.colors }
        return Prepared(frames, all, pts, colors)
    }

    /** Writes the shared 3D view (folder page, one-file page, photos, splats.ply) into [out]. */
    private fun export(scan: ScanFolder, prep: Prepared, splats: File?, out: File) {
        val info = scan.info
        val pts = prep.points
        val colors = prep.colors
        val frames = prep.frames
        val all = prep.all
        val packed = splats?.let { f ->
            val bytes = f.readBytes()
            // Trimmed crops the splats to the shown points' space; Clear haze at the scan's level hides
            // splats the camera saw through (Haze.kt). Splats are matched to their haze score by centre.
            // Points from photos are sparse: splats up to two cells from one are kept.
            val region = Trim.region(pts, margin = if (scan.sparse) 2 else 0)
            val hidden = HashSet<Long>()
            if (info.haze > 0 && frames.isNotEmpty()) {
                val cloud = SplatCloud.parse(bytes)
                val scores = Haze.scores(cloud.centers, all, frames)
                val limit = Haze.threshold(info.haze)
                for (i in 0 until cloud.count) if (scores[i] >= limit) {
                    hidden.add(centreKey(cloud.centers[i * 3], cloud.centers[i * 3 + 1], cloud.centers[i * 3 + 2]))
                }
                log("Clear haze level ${info.haze}: ${hidden.size} of ${cloud.count} splats hidden")
            }
            SplatPack.pack(bytes) { x, y, z -> region.contains(x, y, z) && centreKey(x, y, z) !in hidden }
        }

        // One file to share: the photos go inside the page (no index.html or photos/ folder next to it).
        val embeddedPhotos = info.photos.map { ph -> ExportPhoto(ph.x, ph.y, ph.z, scan.photoFile(ph.id)?.readBytes()) }
        if (info.photos.isNotEmpty() && embeddedPhotos.all { it.jpeg == null }) log("This zip has no photo pictures (saved before the phone added them, build 95): photo spots only")
        val pins = info.pins.map { p ->
            val label = listOfNotNull(p.inches?.let { Measure.formatInches(it) }, p.note.takeIf { it.isNotBlank() }).joinToString(" · ")
            ExportPin(p.x, p.y, p.z, label, p.color)
        }
        val markers = info.markers.map { ExportMarker(it.number, it.x, it.y, it.z) }
        val angle = PlanAngle.of(pts)
        val template = resource("viewer/viewer.html")
        val vert = if (packed != null) resource("splat/splat.vert") else ""
        val frag = if (packed != null) resource("splat/splat.frag") else ""
        File(out, "${safeName(info.name)}.html").writeText(
            HtmlExport.build(template, info.name, pts, colors, pins, markers, embeddedPhotos, angle, packed, vert, frag, scan.sky()),
        )
        // Older versions also wrote these; they would be stale copies now.
        File(out, "index.html").delete()
        File(out, "photos").takeIf { it.isDirectory }?.deleteRecursively()
        if (splats != null && splats.canonicalFile != File(out, "splats.ply").canonicalFile) splats.copyTo(File(out, "splats.ply"), overwrite = true)
        log("${packed?.count ?: 0} splats in the view")
    }

    /**
     * Refines the scan again with the thorough settings (more views kept, more places tried as loop
     * closures: geo/Slam.kt), starting from where the phone left it, then cleans and fuses its
     * points as the phone does. Scans without depth frames (before build 83) are left as they are.
     */
    /** Share of the overall progress that [refine] fills: its start of a training run, or all of `--prepare`. */
    private var refineShare = 0.04f

    private fun refineProgress(f: Float) = progress(refineShare * f)

    /** [refine]'s steps (ends in its own 0..1, matching its refineProgress calls and PhotoAlign's shares). */
    private fun refineSteps(learned: Boolean, byPhotos: Boolean = false) {
        fun photo(x: Float) = 0.38f + 0.48f * x
        val list = buildList {
            add("SLAM" to 0.3f); add("Edge alignment" to 0.38f)
            if (byPhotos) { add("Photo details" to photo(0.3f)); add("Photo matching" to photo(0.75f)); add("Placing cameras" to photo(1f)) }
            else if (learned) { add("Photo matching" to photo(0.15f)); add("Learned matching" to photo(0.9f)) } else add("Photo matching" to photo(0.6f))
            if (!byPhotos) add("Photo fit" to photo(1f))
            add("Cleaning" to 0.94f); add("Far fill" to 0.99f); add("Saving" to 1f)
        }.map { (n, e) -> n to refineShare * e } + (if (refineShare < 1f) listOf("Finishing" to 1f) else emptyList())
        steps(list.joinToString(";") { (n, e) -> "%s=%.4f".format(java.util.Locale.ROOT, n, e) })
    }

    /** Adjusts the keyframes until their photos agree (geo/PhotoAlign.kt). [shown]: the steps shown are already these, with learned matching. */
    private fun alignPhotos(dir: File, shown: Boolean) {
        val learned = LearnedMatch.open(dir, log)
        if (learned == null || !shown) refineSteps(learned != null)
        ScanRefine.photoAlign(dir, { grayPicture(it, PhotoAlign.WIDTH) }, log, { refineProgress(0.38f + 0.48f * it) }, learned).also { learned?.close() }?.let { p ->
            log("Photos aligned: mismatch %.1f px to %.1f px over %d keyframe pairs (focal length x%.3f)".format(p.beforePx, p.afterPx, p.pairs, p.focalScale))
            stats.put("photoBeforePx", p.beforePx.toDouble()).put("photoAfterPx", p.afterPx.toDouble())
        }
    }

    private fun refine(scan: ScanFolder) {
        val dir = scan.dir
        val info = scan.info
        // Start again from the points before the phone's cleaning.
        for (name in listOf("points", "colors", "times", "hits")) {
            File(dir, "$name.full.bin").takeIf { it.exists() }?.copyTo(File(dir, "$name.bin"), overwrite = true)
        }
        log("Refining the scan (SLAM)")
        val learnedLikely = System.getProperty("memap.learned") != "off" && LearnedMatch.modelsDir() != null
        val byPhotos = System.getProperty("memap.place") != "off" && Video.available()
        refineSteps(learnedLikely, byPhotos)
        val r = ScanRefine.refine(dir, info.sightings, info.clockStartNs, thorough = true, gray = { grayPicture(it) }, log = log) { refineProgress(0.3f * it) }
        if (r == null) {
            log("No depth frames in this zip (scan made before build 83): using the phone's points")
            return
        }
        stats.put("placesSeenAgain", r.pictureLoops + r.nearbyLoops).put("largestCm", r.largestCm.toDouble())
        log("Refined: ${r.pictureLoops + r.nearbyLoops} links to places seen again, ${r.markerLinks} marker visits; moved up to ${"%.1f".format(r.largestCm)} cm")
        // Keyframes nudged so their photos' edges agree, for sharper splats.
        refineProgress(0.3f)
        val aligned = ScanRefine.alignKeyframes(dir, { grayPicture(it, 960) })
        if (aligned >= 0) log("Keyframes aligned by their edges: $aligned moved")
        // Then so their photos agree with each other (no double images in the splats).
        log("Aligning the keyframes' photos")
        refineProgress(0.38f)
        // By the photos alone (COLMAP) where that works; else by adjusting the phone's own positions.
        val placed = byPhotos && try {
            Video.placeScan(dir, log, { refineProgress(0.38f + 0.48f * it) }) { k, v -> stats.put(k, v) }
        } catch (e: IllegalStateException) {
            log("Placing the photos failed: ${e.message}")
            false
        }
        if (!placed) alignPhotos(dir, learnedLikely && !byPhotos)
        // The points follow the keyframes, so they agree with the photos the splats are trained on.
        refineProgress(0.86f)
        val follow = ScanRefine.followKeyframes(dir, info.clockStartNs)
        if (follow != null) log("Points moved with the photos: typically %.1f cm".format(follow.medianMove * 100))
        val cleaned = ScanRefine.clean(dir)
        val fused = ScanRefine.fuse(dir)
        if (cleaned >= 0) log("Cleaned: $cleaned noisy points removed")
        if (cleaned >= 0) stats.put("cleaned", cleaned)
        if (fused >= 0) stats.put("fusedPoints", fused)
        refineProgress(0.94f)
        // Outdoor: fuzzy layer of far, less sure depth and the sky sphere (geo/Far.kt).
        ScanRefine.far(dir) { colorPicture(it) }?.let { (fuzzy, sky) ->
            log("Far fill: $fuzzy coarse points" + if (sky != null) "; sky sphere made" else "; no sky in view")
            stats.put("farFill", fuzzy).put("sky", sky != null)
            if (sky != null) {
                val img = BufferedImage(sky.width, sky.height, BufferedImage.TYPE_INT_RGB)
                img.setRGB(0, 0, sky.width, sky.height, sky.px, 0, sky.width)
                writeJpeg(img, File(dir, "sky.jpg"), 0.88f)
            } else File(dir, "sky.jpg").delete()
        }
        val out = FloatArray(3)
        fun moved(x: Float, y: Float, z: Float, t: Float): FloatArray {
            if (t < 0f) return floatArrayOf(x, y, z)
            r.at(t).apply(x, y, z, out)
            return out.copyOf().also { follow?.points(it, floatArrayOf(t)) }
        }
        scan.info = ScanInfo(
            info.name,
            info.pins.map { p -> val m = moved(p.x, p.y, p.z, p.t); Pin(m[0], m[1], m[2], p.color, p.inches, p.note, p.t) },
            info.photos.map { p -> val m = moved(p.x, p.y, p.z, p.t); Photo(p.id, m[0], m[1], m[2], p.t) },
            info.markers.map { k -> val m = moved(k.x, k.y, k.z, k.t); Marker(k.number, m[0], m[1], m[2], k.t) },
            info.haze, info.flat, if (fused >= 0) fused else info.fusedPoints, info.useFused, info.sightings, info.clockStartNs,
            info.farFill, info.sky,
        )
        scan.saveInfo()
        refineProgress(1f)
        checkCancelled()
    }

    /** Writes the training inputs (starting splats, colour-matched keyframes, transforms.json) into the scan folder. */
    private fun writeInputs(scan: ScanFolder, frames: List<KeyframeInfo>, pts: FloatArray, colors: IntArray?, useStills: Boolean = true) {
        val dir = scan.dir
        // Full-size stills (the 12 MP toggle) train alongside the keyframes, posed to follow them.
        val stills = if (useStills) Stills.read(dir) else emptyList()
        log("Preparing ${frames.size} keyframes" + if (stills.isNotEmpty()) " and ${stills.size} full-size stills" else "")
        // As on the phone: at least 50k small starting splats, so close-ups don't start big and blurry.
        val init = SplatInit.Settings(minSplats = 50_000)
        File(dir, "init.ply").writeBytes(SplatInit.toPly(SplatInit.build(pts, colors, init), init.opacity))
        val matched = if (colors != null) matchFrameColours(dir, frames + stills, pts, colors) else frames + stills
        // The points' depth as each keyframe saw it, for the trainer's depth loss. Not from
        // photos' few points: far ones would show through the gaps between near ones.
        val depths = if (scan.sparse) null else DepthMaps.write(dir, matched, pts)
        if (depths != null) log("Depth maps: ${depths.count { it != null }} of ${matched.size} views")
        File(dir, "transforms.json").writeText(Transforms.nerfstudio(matched, "init.ply", depths))
        progress(0.05f)
        checkCancelled()
    }

    /** A finished training run: the splats, the training time and how many splats it ended with. */
    class Trained(val file: File, val seconds: Float, val splats: Int)

    /**
     * Runs [trainer] on the dataset in [dir] (transforms.json) with [settingsJson], into [outDir];
     * returns the trained splats. [from]: the step a resumed run starts at (for the time left).
     */
    private fun runTrainer(dir: File, settingsJson: String, outDir: File, trainer: File, from: Int = 0): Trained {
        val settings = File(dir, "settings.json").apply { writeText(settingsJson) }
        outDir.mkdirs()
        // A copy in the work folder: it is surely executable there, and on a Mac it carries no
        // download quarantine from the app bundle.
        val exe = File(dir, trainer.name)
        trainer.copyTo(exe, overwrite = true)
        exe.setExecutable(true)
        val proc = ProcessBuilder(exe.path, dir.path, outDir.path, settings.path).redirectErrorStream(true).start()
        // Closing the window mid-training stops the trainer too.
        val stop = Thread { proc.destroy() }
        Runtime.getRuntime().addShutdownHook(stop)
        val step = Regex("""step (\d+)/(\d+)\s+splats (\d+)\s+([\d.]+)s""")
        val tail = ArrayDeque<String>()
        var lastLogged = from
        var seconds = 0f
        var count = 0
        try {
            proc.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (cancelled()) { proc.destroy(); break }
                    val m = step.find(line)
                    if (m == null) {
                        tail.addLast(line); if (tail.size > 20) tail.removeFirst()
                        continue
                    }
                    val (iter, total, splats, secs) = m.destructured
                    val i = iter.toInt(); val t = total.toInt()
                    seconds = secs.toFloat(); count = splats.toInt()
                    progress(0.05f + 0.9f * (i - from) / (t - from).coerceAtLeast(1))
                    if (i - lastLogged >= 1000 || i == t) {
                        lastLogged = i
                        val s = seconds
                        val left = if (i in (from + 1) until t) ((t - i) * s / (i - from) / 60f).let { " · about ${it.toInt() + 1} min left" } else ""
                        log("Step $i of $t · ${count / 1000}k splats · ${(s / 60).toInt()} min ${(s % 60).toInt()} s$left")
                    }
                }
            }
            val code = proc.waitFor()
            checkCancelled()
            val result = File(outDir, "splats.ply")
            check(code == 0 && result.exists()) { "training failed (exit $code):\n" + tail.joinToString("\n") }
            return Trained(result, seconds, count)
        } finally {
            runCatching { Runtime.getRuntime().removeShutdownHook(stop) }
            exe.delete()
        }
    }

    /**
     * Copies of the keyframes with the camera's exposure and white-balance drift evened out
     * (ColorMatch, as on the phone), in splat/frames; returns the frames pointing at them.
     */
    private fun matchFrameColours(dir: File, frames: List<KeyframeInfo>, pts: FloatArray, colors: IntArray): List<KeyframeInfo> {
        val raw = frames.parallelStream().map { f ->
            val img = ImageIO.read(File(dir, f.file)) ?: return@map null
            val w = img.width; val h = img.height
            val px = img.getRGB(0, 0, w, h, null, 0, w)
            val sx = w.toFloat() / f.width; val sy = h.toFloat() / f.height
            val kk = floatArrayOf(f.intrinsics[0] * sx, f.intrinsics[1] * sy, f.intrinsics[2] * sx, f.intrinsics[3] * sy)
            ColorMatch.frameGains(pts, colors, f.pose, kk, w, h, px)
        }.toList()
        val gains = ColorMatch.normalise(raw) { frames[it].exposure > 0f }
        // Outdoor scans with a sky: the sky is left transparent (PNG alpha) so it isn't trained into splats (Far.skyMask).
        val sky = ScanRefine.maxDepthMm(dir) == DepthImage.OUTDOOR_MM && File(dir, "sky.jpg").exists()
        val masked = java.util.concurrent.atomic.AtomicInteger()
        val out = File(dir, "splat/frames").apply { mkdirs() }
        return frames.indices.toList().parallelStream().map { i ->
            val f = frames[i]
            val img = ImageIO.read(File(dir, f.file)) ?: return@map f
            val g = gains[i]
            val w = img.width; val h = img.height
            val px = img.getRGB(0, 0, w, h, null, 0, w)
            val blown = if (sky) File(dir, f.file.removeSuffix(".jpg") + ".depth").takeIf { it.exists() }?.let { df ->
                val d = runCatching { DepthImage.fromBytes(df.readBytes()) }.getOrNull() ?: return@let null
                val sx = w.toFloat() / f.width; val sy = h.toFloat() / f.height
                val kk = floatArrayOf(f.intrinsics[0] * sx, f.intrinsics[1] * sy, f.intrinsics[2] * sx, f.intrinsics[3] * sy)
                if (System.getProperty("memap.skymask") == "blown") Far.blownSky(px, w, h, kk, f.pose, d) else Far.skyMask(px, w, h, kk, f.pose, d, pts)
            } else null
            for (j in px.indices) {
                val c = px[j]
                val r = ((c shr 16 and 255) * g[0]).toInt().coerceIn(0, 255)
                val gr = ((c shr 8 and 255) * g[1]).toInt().coerceIn(0, 255)
                val b = ((c and 255) * g[2]).toInt().coerceIn(0, 255)
                // Masked: black and transparent (the trainer reads colour as premultiplied by alpha).
                px[j] = if (blown?.get(j) == true) 0 else (0xFF shl 24) or (r shl 16) or (gr shl 8) or b
            }
            val stem = File(f.file).name.removeSuffix(".jpg")
            val name = if (blown != null) {
                masked.incrementAndGet()
                val dst = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
                dst.setRGB(0, 0, w, h, px, 0, w)
                "$stem.png".also { ImageIO.write(dst, "png", File(out, it)) }
            } else {
                val dst = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
                dst.setRGB(0, 0, w, h, px, 0, w)
                "$stem.jpg".also { writeJpeg(dst, File(out, it), 0.92f) }
            }
            KeyframeInfo("splat/frames/$name", f.pose, f.intrinsics, f.width, f.height, f.timestampNs, f.sharpness, f.exposure)
        }.toList().also { if (sky) log("Sky left transparent in ${masked.get()} of ${frames.size} pictures") }
    }

    /** A keyframe picture in grey at about [width] px wide (decoded at a half or less, which is quick). */
    private fun grayPicture(f: File, width: Int = 480): Gray? {
        val (w, h, argb) = smallPicture(f, width) ?: return null
        return Gray(w, h, ByteArray(w * h) { i ->
            val c = argb[i]
            (((c shr 16 and 255) * 77 + (c shr 8 and 255) * 150 + (c and 255) * 29) shr 8).toByte()
        })
    }

    /** A keyframe picture in colour at about [width] px wide, for the fuzzy layer and sky. */
    private fun colorPicture(f: File, width: Int = 480): Rgb? = smallPicture(f, width)?.let { (w, h, argb) -> Rgb(w, h, argb) }

    private fun smallPicture(f: File, width: Int): Triple<Int, Int, IntArray>? {
        val input = ImageIO.createImageInputStream(f) ?: return null
        return input.use {
            val reader = ImageIO.getImageReaders(it).asSequence().firstOrNull() ?: return null
            try {
                reader.input = it
                val full = reader.getWidth(0)
                var sample = 1
                while (full / (sample * 2) >= width) sample *= 2
                val img = reader.read(0, reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) })
                val w = img.width; val h = img.height
                Triple(w, h, img.getRGB(0, 0, w, h, null, 0, w))
            } finally {
                reader.dispose()
            }
        }
    }

    private fun checkCancelled() {
        if (cancelled()) throw CancelledException()
    }

    class CancelledException : Exception("cancelled")

    /** A view's project folder: what training more needs, and the runs so far (project.json). */
    class Project(val maxSplats: Int, val runs: List<Run>) {
        /** One training run: "quick" / "good" / "best", or "more" / "more-sharpen" for Train more. */
        class Run(val kind: String, val steps: Int, val seconds: Float, val splats: Int)

        val steps get() = runs.sumOf { it.steps }
        val seconds get() = runs.sumOf { it.seconds.toDouble() }.toFloat()

        fun write(dir: File) {
            val o = JSONObject().put("version", 1).put("maxSplats", maxSplats)
            o.put("runs", runs.map { JSONObject().put("kind", it.kind).put("steps", it.steps).put("seconds", it.seconds.toDouble()).put("splats", it.splats) })
            File(dir, "project.json").writeText(o.toString(2))
        }

        companion object {
            fun read(dir: File): Project? {
                val f = File(dir, "project.json").takeIf { it.isFile } ?: return null
                val o = JSONObject(f.readText())
                val a = o.getJSONArray("runs")
                return Project(o.optInt("maxSplats", 600_000), (0 until a.length()).map {
                    val r = a.getJSONObject(it)
                    Run(r.getString("kind"), r.getInt("steps"), r.optDouble("seconds", 0.0).toFloat(), r.optInt("splats", 0))
                })
            }
        }
    }

    companion object {
        /** The project folder inside a view's folder. */
        const val PROJECT_FOLDER = "project"
        /** The view's points as a plain PLY, shown above the cards before training (Memap Desktop window). */
        const val PREVIEW = "preview.ply"

        /**
         * Copies the prepared scan in [work] to [dir], leaving out what Train more and the view don't
         * need: depth frames and the raw copies kept for refining, the trainer, and the splats (in the view's folder).
         * The keyframes' own small depth files stay (blown-out sky masks when writing training inputs).
         */
        fun keepProject(work: File, dir: File) {
            val root = work.canonicalFile
            root.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(root).invariantSeparatorsPath
                val skip = rel.startsWith("depth/") || rel.endsWith(".depth") && !rel.startsWith("keyframes/") || ".raw." in rel || rel.endsWith(".full.bin") ||
                    rel.startsWith("memap-splat-train") || rel == "splats.ply" || rel.startsWith("splat/") && !rel.startsWith("splat/frames/") ||
                    rel == "settings.json"
                if (!skip) f.copyTo(File(dir, rel), overwrite = true)
            }
        }

        private fun centreKey(x: Float, y: Float, z: Float): Long =
            (x.toRawBits().toLong() * 73856093L) xor (y.toRawBits().toLong() * 19349663L) xor (z.toRawBits().toLong() shl 21)

        private fun resource(path: String): String =
            Pipeline::class.java.classLoader.getResourceAsStream(path)!!.bufferedReader().use { it.readText() }

        private fun writeJpeg(img: BufferedImage, f: File, q: Float) {
            val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
            val p = writer.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = q }
            ImageIO.createImageOutputStream(f).use { out ->
                writer.output = out
                writer.write(null, IIOImage(img, null, null), p)
            }
            writer.dispose()
        }

        /** [name] without the characters Windows and macOS don't allow in file names. */
        /** The shared 3D view in a view folder: the newest .html (named after the scan). */
        fun viewPage(dir: File): File? = dir.listFiles { f -> f.isFile && f.name.endsWith(".html") }?.maxByOrNull { it.lastModified() }

        fun safeName(name: String): String = name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]+"""), "-").trim(' ', '.').ifEmpty { "Scan" }

        /** [parent]/[name], or "[name] 2", "[name] 3"... if taken. */
        private fun freshFolder(parent: File, name: String): File {
            var f = File(parent, "$name 3D")
            var n = 2
            while (f.exists()) f = File(parent, "$name 3D ${n++}")
            f.mkdirs()
            return f
        }
    }
}
