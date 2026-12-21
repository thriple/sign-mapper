package com.signmapper.desktop

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.signmapper.app.export.KeyframeInfo
import com.signmapper.app.geo.PhotoAlign
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.FloatBuffer
import javax.imageio.ImageIO

/**
 * Learned feature matching for photo alignment (DECISIONS.md "Learned matching"): ALIKED keypoints
 * and LightGlue matching, as ONNX models run by ONNX Runtime (CUDA on Windows where it can, else the
 * CPU; CoreML on the Mac only with -Dmemap.coreml=on). Asked only for keyframe pairs ORB matched
 * poorly, within a time limit. A GPU that fails mid-run hands over to the CPU; any other failure
 * turns it off for the rest of the run and photo alignment carries on with ORB alone.
 */
class LearnedMatch private constructor(
    private val dir: File,
    private val env: OrtEnvironment,
    private var detector: OrtSession,
    private var matcher: OrtSession,
    /** The GPU the sessions use ("CUDA", "CoreML"), or null for the CPU. */
    private var accel: String?,
    private val cpuSessions: () -> kotlin.Pair<OrtSession, OrtSession>,
    private val log: (String) -> Unit,
) : PhotoAlign.Learned, AutoCloseable {
    private class Feats(val kpts: FloatArray, val desc: FloatArray, val n: Int, val wFrac: Float)

    private val cache = HashMap<String, Feats?>()
    private val limitMs = (System.getProperty("memap.learnedMinutes")?.toDoubleOrNull() ?: LIMIT_MINUTES) * 60_000
    private var started = 0L
    private var detectMs = 0L
    private var matchMs = 0L
    private var pairs = 0
    private var off = false

    override fun matches(a: KeyframeInfo, b: KeyframeInfo): FloatArray? {
        if (off) return null
        if (started == 0L) started = System.currentTimeMillis()
        if (System.currentTimeMillis() - started > limitMs) {
            off = true
            log("Learned matching: time limit reached after $pairs pairs")
            return null
        }
        return try {
            pair(a, b)
        } catch (e: Throwable) {
            // A GPU that fails mid-run (CoreML did on the Mac): carry on on the CPU, this pair again.
            val gpu = accel
            if (gpu != null && runCatching { toCpu() }.isSuccess) {
                log("Learned matching: $gpu failed (${firstLine(e)}), carrying on on the CPU")
                runCatching { pair(a, b) }.getOrElse { stop(it) }
            } else stop(e)
        }
    }

    private fun pair(a: KeyframeInfo, b: KeyframeInfo): FloatArray {
        val fa = feats(a) ?: return FloatArray(0)
        val fb = feats(b) ?: return FloatArray(0)
        val t = System.currentTimeMillis()
        val out = match(fa, fb)
        matchMs += System.currentTimeMillis() - t
        pairs++
        return out
    }

    private fun toCpu() {
        val (d, m) = cpuSessions()
        runCatching { detector.close() }
        runCatching { matcher.close() }
        detector = d; matcher = m; accel = null
    }

    private fun stop(e: Throwable): FloatArray? {
        off = true
        log("Learned matching stopped: ${firstLine(e)}")
        return null
    }

    override fun timeUsed(): Float =
        if (started == 0L) 0f else ((System.currentTimeMillis() - started) / limitMs).toFloat().coerceIn(0f, 1f)

    /** Matched points in fractions of the width: model coordinates are -1..1 across the padded square. */
    private fun match(fa: Feats, fb: Feats): FloatArray {
        val inputs = mapOf(
            "kpts0" to tensor(fa.kpts, longArrayOf(1, fa.n.toLong(), 2)),
            "kpts1" to tensor(fb.kpts, longArrayOf(1, fb.n.toLong(), 2)),
            "desc0" to tensor(fa.desc, longArrayOf(1, fa.n.toLong(), DESC.toLong())),
            "desc1" to tensor(fb.desc, longArrayOf(1, fb.n.toLong(), DESC.toLong())),
        )
        try {
            matcher.run(inputs).use { r ->
                @Suppress("UNCHECKED_CAST")
                val m = r.get(0).value as Array<LongArray>
                val out = FloatArray(m.size * 4)
                for ((k, row) in m.withIndex()) {
                    val i = row[0].toInt(); val j = row[1].toInt()
                    out[4 * k] = (fa.kpts[2 * i] + 1) / 2 * fa.wFrac
                    out[4 * k + 1] = (fa.kpts[2 * i + 1] + 1) / 2 * fa.wFrac
                    out[4 * k + 2] = (fb.kpts[2 * j] + 1) / 2 * fb.wFrac
                    out[4 * k + 3] = (fb.kpts[2 * j + 1] + 1) / 2 * fb.wFrac
                }
                return out
            }
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    /** The keyframe's best [TOP] keypoints and descriptors (cached), or null if its picture won't load. */
    private fun feats(k: KeyframeInfo): Feats? = cache.getOrPut(k.file) {
        val t = System.currentTimeMillis()
        val src = ImageIO.read(File(dir, k.file)) ?: return@getOrPut null
        // Scaled so the long side is SIZE, top-left in a SIZE×SIZE square (the model's input).
        val s = SIZE.toDouble() / maxOf(src.width, src.height)
        val w = maxOf(1, (src.width * s).toInt()); val h = maxOf(1, (src.height * s).toInt())
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        img.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            drawImage(src, 0, 0, w, h, null)
            dispose()
        }
        val px = img.getRGB(0, 0, w, h, null, 0, w)
        val chw = FloatArray(3 * SIZE * SIZE)
        for (y in 0 until h) for (x in 0 until w) {
            val c = px[y * w + x]
            val o = y * SIZE + x
            chw[o] = (c shr 16 and 255) / 255f
            chw[SIZE * SIZE + o] = (c shr 8 and 255) / 255f
            chw[2 * SIZE * SIZE + o] = (c and 255) / 255f
        }
        val image = tensor(chw, longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong()))
        val feats = image.use {
            detector.run(mapOf("image" to it)).use { r ->
                @Suppress("UNCHECKED_CAST")
                val kp = r.get(0).value as Array<FloatArray>
                @Suppress("UNCHECKED_CAST")
                val ds = r.get(1).value as Array<FloatArray>
                val sc = r.get(2).value as FloatArray
                val best = sc.indices.sortedByDescending { sc[it] }.take(TOP)
                val kpts = FloatArray(best.size * 2)
                val desc = FloatArray(best.size * DESC)
                for ((n, i) in best.withIndex()) {
                    kpts[2 * n] = kp[i][0]; kpts[2 * n + 1] = kp[i][1]
                    System.arraycopy(ds[i], 0, desc, n * DESC, DESC)
                }
                // The square is SIZE wide; the picture is w wide: fraction of width = square fraction × SIZE / w.
                Feats(kpts, desc, best.size, SIZE.toFloat() / w)
            }
        }
        detectMs += System.currentTimeMillis() - t
        feats
    }

    private fun tensor(data: FloatArray, shape: LongArray) = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)

    override fun close() {
        if (cache.isNotEmpty() || pairs > 0) {
            log("Learned matching: %d pictures (%.2f s each), %d pairs (%.2f s each)".format(
                cache.size, detectMs / 1000.0 / maxOf(1, cache.size), pairs, matchMs / 1000.0 / maxOf(1, pairs)))
        }
        runCatching { detector.close() }
        runCatching { matcher.close() }
    }

    companion object {
        const val DETECTOR = "aliked-n16rot-top2k-640.onnx"
        const val MATCHER = "lightglue_for_aliked.onnx"
        private const val SIZE = 640
        private const val TOP = 1000
        private const val DESC = 128
        private const val LIMIT_MINUTES = 10.0

        /** The models folder: `-Dmemap.models=`, else `models` next to the app's jar. */
        fun modelsDir(): File? {
            System.getProperty("memap.models")?.let { return File(it).takeIf { f -> File(f, MATCHER).isFile } }
            val jar = runCatching { File(LearnedMatch::class.java.protectionDomain.codeSource.location.toURI()) }.getOrNull()
            return jar?.parentFile?.let { File(it, "models") }?.takeIf { File(it, DETECTOR).isFile && File(it, MATCHER).isFile }
        }

        /**
         * Half the logical cores (one per physical core on most machines): extra threads add little
         * speed to these models but run every core flat out for minutes, which overheats some PCs.
         * `-Dmemap.learnedThreads=` overrides.
         */
        private fun threads() = System.getProperty("memap.learnedThreads")?.toIntOrNull()?.coerceAtLeast(1)
            ?: maxOf(1, Runtime.getRuntime().availableProcessors() / 2)

        private fun firstLine(e: Throwable) = e.message?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: e.toString()

        /** One blank picture through the detector, so a CUDA problem shows here, not mid-run. */
        private fun warmUp(env: OrtEnvironment, detector: OrtSession) {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(3 * SIZE * SIZE)), longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())).use {
                detector.run(mapOf("image" to it)).close()
            }
        }

        /**
         * Folders holding NVIDIA's CUDA and cuDNN libraries on Windows, for the PATH of the scan steps:
         * the CUDA installer sets CUDA_PATH (its DLLs in bin, or bin\x64 from CUDA 13), but cuDNN's
         * installer puts its own somewhere under Program Files\NVIDIA\CUDNN\v9.x\bin (a folder per
         * CUDA version, sometimes with x64 inside) without adding them to the PATH. Found by the DLL
         * each needs, CUDA 13's cuDNN first, newest first.
         */
        fun cudaDirs(): List<String> {
            fun holding(root: File, dll: String, depth: Int = 3): List<File> {
                if (depth < 0 || !root.isDirectory) return emptyList()
                val here = if (File(root, dll).isFile) listOf(root) else emptyList()
                val below = root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }?.flatMap { holding(it, dll, depth - 1) }.orEmpty()
                return here + below
            }
            val cuda = System.getenv("CUDA_PATH")?.let { holding(File(it, "bin"), "cublas64_13.dll", 1) }.orEmpty()
            val pf = System.getenv("ProgramFiles") ?: "C:\\Program Files"
            val cudnn = File(pf, "NVIDIA\\CUDNN").listFiles()?.filter { it.name.startsWith("v9") }?.sortedByDescending { it.name }
                ?.flatMap { holding(File(it, "bin"), "cudnn64_9.dll") }.orEmpty()
                .sortedByDescending { d -> d.path.split('\\', '/').any { it.startsWith("13") } }
            return (cuda + cudnn).map { it.path }.distinct()
        }

        /** Ready to match keyframes in [dir], or null (no models, or ONNX Runtime won't start: logged). */
        fun open(dir: File, log: (String) -> Unit): LearnedMatch? {
            if (System.getProperty("memap.learned") == "off") return null
            val models = modelsDir() ?: run { log("Learned matching: no models found, using ORB only"); return null }
            return try {
                // Warnings (CoreML's partitions and the like) would otherwise fill the window's log.
                val env = OrtEnvironment.getEnvironment(ai.onnxruntime.OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR)
                val mac = System.getProperty("os.name").lowercase().contains("mac")
                // The Mac uses the CPU unless asked: CoreML took only parts of the models (30 and 176
                // pieces), ran slower than the CPU (1.7 s a picture) and failed after 20 pairs.
                val gpu = when {
                    mac -> "CoreML".takeIf { System.getProperty("memap.coreml") == "on" }
                    System.getProperty("memap.cuda") != "off" &&
                        OrtEnvironment.getAvailableProviders().contains(ai.onnxruntime.OrtProvider.CUDA) -> "CUDA"
                    else -> null
                }
                fun options(accel: String?) = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(threads())
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setSessionLogLevel(ai.onnxruntime.OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR)
                    when (accel) {
                        "CoreML" -> addCoreML()
                        "CUDA" -> addCUDA(0)
                    }
                }
                fun sessions(accel: String?): kotlin.Pair<OrtSession, OrtSession> {
                    val d = env.createSession(File(models, DETECTOR).path, options(accel))
                    val m = runCatching { env.createSession(File(models, MATCHER).path, options(accel)) }
                        .getOrElse { d.close(); throw it }
                    if (accel != null) runCatching { warmUp(env, d) }.onFailure { d.close(); m.close(); throw it }
                    return d to m
                }
                // CUDA needs NVIDIA's CUDA 13 and cuDNN 9 libraries on the PATH (cudaDirs); without them it falls back to the CPU.
                var used = gpu
                val pair = if (gpu != null) {
                    runCatching { sessions(gpu) }.getOrElse { e ->
                        log("Learned matching: $gpu unavailable (${firstLine(e)})")
                        if (gpu == "CUDA") {
                            log("Learned matching: needs CUDA 13 and cuDNN 9; CUDA folders found: ${cudaDirs().ifEmpty { listOf("none") }.joinToString("; ")}")
                        }
                        used = null
                        sessions(null)
                    }
                } else sessions(null)
                log("Learned matching: ALIKED + LightGlue on ${used ?: "CPU"}, ${threads()} CPU threads")
                LearnedMatch(dir, env, pair.first, pair.second, used, { sessions(null) }, log)
            } catch (e: Throwable) {
                log("Learned matching unavailable: ${firstLine(e)}")
                null
            }
        }
    }
}
