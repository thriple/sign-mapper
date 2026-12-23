package com.signmapper.desktop

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

/**
 * Turns a video or a folder of photos into a scan folder, with the bundled Python program
 * (desktop/video/video.py: OpenCV picks the sharp frames, COLMAP finds the cameras and points).
 * The app carries it, with its own Python, as video-tools.zip next to the jar; it is unpacked on
 * first use, which also leaves the Mac's download quarantine behind.
 */
object Video {
    private val windows = System.getProperty("os.name").startsWith("Windows")

    /**
     * Fills [into] from [source]. Its STEPS and PROGRESS lines go to [steps] and [progress] and its
     * STAT values to [stat]; other lines to [log].
     */
    fun read(source: File, into: File, log: (String) -> Unit, steps: (String) -> Unit, progress: (Float) -> Unit, stat: (String, Double) -> Unit) {
        val code = run(listOf(source.absolutePath, into.absolutePath), File(into, "colmap"), log, steps, progress, stat)
        check(code == 0) { "Reading the video failed (exit $code)." }
    }

    /** Whether this copy of the app has the program. */
    fun available() = System.getProperty("memap.python") != null || bundle()?.isFile == true

    /**
     * Finds where the keyframes of the phone scan in [dir] were taken from by their photos alone, sized
     * by the phone's own positions, and writes that to keyframes.json. False when it left them alone.
     */
    fun placeScan(dir: File, log: (String) -> Unit, progress: (Float) -> Unit, stat: (String, Double) -> Unit): Boolean {
        val work = Files.createTempDirectory("memap-place-").toFile()
        try {
            return run(listOf("--scan", dir.absolutePath, work.absolutePath), work, log, {}, progress, stat) == 0
        } finally {
            work.deleteRecursively()
        }
    }

    /** Runs the program; returns 0, or 4 when it changed nothing. Any other ending throws. */
    private fun run(args: List<String>, logDir: File, log: (String) -> Unit, steps: (String) -> Unit, progress: (Float) -> Unit, stat: (String, Double) -> Unit): Int {
        val (python, script) = tools(log)
        val pb = ProcessBuilder(listOf(python.path, "-I", script.path) + args)
        // It stops when its input closes, which happens however this program ends.
        pb.environment()["MEMAP_PARENT"] = "1"
        val errFile = File.createTempFile("memap-video", ".txt")
        try {
            val proc = pb.redirectError(errFile).start()
            var error: String? = null
            proc.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                val rest = line.substringAfter(' ')
                when (line.substringBefore(' ')) {
                    "STEPS" -> steps(rest)
                    "PROGRESS" -> progress(rest.toFloat())
                    "STAT" -> stat(rest.substringBefore(' '), rest.substringAfter(' ').toDouble())
                    "ERROR" -> error = rest
                    else -> log(line)
                }
            }
            val code = proc.waitFor()
            if (code != 0 && code != 4) {
                val why = error ?: run {
                    val tail = errFile.readLines().takeLast(5) + (File(logDir, "log.txt").takeIf { it.isFile }?.readLines()?.takeLast(5) ?: emptyList())
                    "The video tools failed (exit $code). " + tail.joinToString(" ")
                }
                error(why)
            }
            return code
        } finally {
            errFile.delete()
        }
    }

    /** The Python program and the script: `-Dmemap.python` and `-Dmemap.video` for testing, else the bundled ones. */
    private fun tools(log: (String) -> Unit): Pair<File, File> {
        System.getProperty("memap.python")?.let { return File(it) to File(System.getProperty("memap.video")) }
        val zip = bundle()
        check(zip != null && zip.isFile) { "This copy of Memap Desktop can't open videos (video-tools.zip is missing)." }
        val home = File(System.getProperty("user.home"))
        val cache = if (windows) File(System.getenv("LOCALAPPDATA") ?: home.path, "Memap Desktop") else File(home, "Library/Application Support/Memap Desktop")
        // Named after the zip's contents, so an update unpacks its own.
        val dir = File(cache, "video-" + ZipFile(zip).use { z -> java.lang.Long.toHexString(z.stream().mapToLong { it.crc * 31 + it.name.hashCode() }.sum()) })
        if (!dir.isDirectory) {
            log("Setting up the video tools (first time only)")
            cache.listFiles { f -> f.name.startsWith("video-") }?.forEach { it.deleteRecursively() }
            val part = File(cache, "video-part").apply { mkdirs() }
            ZipFile(zip).use { z ->
                for (e in z.entries()) {
                    if (e.isDirectory) continue
                    val f = File(part, e.name).apply { parentFile.mkdirs() }
                    z.getInputStream(e).use { i -> f.outputStream().use { i.copyTo(it) } }
                }
            }
            python(part).setExecutable(true)
            check(part.renameTo(dir)) { "Couldn't set up the video tools in $cache" }
        }
        return python(dir) to File(dir, "video.py")
    }

    private fun bundle() = runCatching { File(File(Pipeline::class.java.protectionDomain.codeSource.location.toURI()).parentFile, "video-tools.zip") }.getOrNull()

    private fun python(dir: File) = File(dir, if (windows) "python/python.exe" else "python/bin/python3.12")
}
