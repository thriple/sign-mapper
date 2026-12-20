package com.signmapper.app.splat

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.signmapper.app.data.ScanStore
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt
import java.io.File
import java.util.concurrent.TimeUnit

enum class SplatState { QUEUED, TRAINING, PAUSED, DONE, FAILED }

/** Where a scan's splat training stands; saved as `splat/status.json` in the scan folder. */
data class SplatStatus(
    val state: SplatState,
    val iter: Int = 0,
    val total: Int = 0,
    val splats: Int = 0,
    /** Training time so far, over all runs (resumes add to it). */
    val seconds: Float = 0f,
    /** Step and training time of the last checkpoint.ply, to resume from. */
    val checkpointIter: Int = 0,
    val checkpointSeconds: Float = 0f,
    /** Why it failed, or what it's waiting for while paused. */
    val note: String? = null,
    /** Times the app died while this scan was training (crash or Android killing it), in a row. */
    val crashes: Int = 0,
    /** Estimated seconds of training left while it runs (not saved; negative when unknown). */
    val secondsLeft: Float = -1f,
) {
    val fraction: Float get() = if (total > 0) iter.toFloat() / total else 0f

    fun toJson(): JSONObject = JSONObject().apply {
        put("state", state.name); put("iter", iter); put("total", total); put("splats", splats)
        put("seconds", seconds.toDouble()); put("checkpointIter", checkpointIter)
        put("checkpointSeconds", checkpointSeconds.toDouble()); note?.let { put("note", it) }; put("crashes", crashes)
    }

    /** Short text for the scan list and viewer. */
    fun label(): String = when (state) {
        SplatState.QUEUED -> "Splats queued"
        SplatState.TRAINING -> "Splats ${(fraction * 100).toInt()}%" + left()
        SplatState.PAUSED -> "Splats paused at ${(fraction * 100).toInt()}%" + (note?.let { ": $it" } ?: "")
        SplatState.DONE -> "Splats ready: ${splats / 1000}k splats, $total steps, ${formatSeconds(seconds)}"
        SplatState.FAILED -> "Splats failed" + (note?.let { ": $it" } ?: "")
    }

    /** Shorter, for the scan list: no counts or notes. */
    fun shortLabel(): String = when (state) {
        SplatState.DONE -> "Splats ready"
        SplatState.FAILED -> "Splats failed"
        SplatState.PAUSED -> "Splats paused at ${(fraction * 100).toInt()}%"
        else -> label()
    }

    /** " · about 6 min left", or nothing before the speed is known. */
    fun left(): String = when {
        secondsLeft < 0f -> ""
        secondsLeft < 60f -> " \u00b7 under a minute left"
        else -> " \u00b7 about ${(secondsLeft / 60f).roundToInt()} min left"
    }

    companion object {
        fun fromJson(o: JSONObject) = SplatStatus(
            state = runCatching { SplatState.valueOf(o.getString("state")) }.getOrDefault(SplatState.FAILED),
            iter = o.optInt("iter"), total = o.optInt("total"), splats = o.optInt("splats"),
            seconds = o.optDouble("seconds", 0.0).toFloat(), checkpointIter = o.optInt("checkpointIter"),
            checkpointSeconds = o.optDouble("checkpointSeconds", 0.0).toFloat(),
            note = if (o.has("note")) o.getString("note") else null,
            crashes = o.optInt("crashes"),
        )

        fun formatSeconds(s: Float): String {
            val t = s.toInt()
            return if (t >= 60) "${t / 60} min ${t % 60} s" else "$t s"
        }
    }
}

/**
 * The splat training queue. Scans wait in `files/splat_queue.json` and one background job
 * ([SplatWorker]) trains them one at a time, oldest first. Statuses are kept in [statuses] for the UI
 * (Compose state, updated by the worker) and saved with each scan so they survive restarts.
 */
object SplatJobs {
    /**
     * Training settings for [steps] steps: Brush's own names plus Memap's (see native/memap-splat/src/lib.rs).
     * Soft starting splats, growth on with a cap; 960 px is half the keyframe size. Brush's learning
     * rates and growth follow the step count, so it's fixed when a scan is queued (kept in its status).
     */
    fun settings(steps: Int) =
        """{"total-train-iters": $steps, "max-resolution": 960, "max-splats": 300000, "sh-degree": 1, "export-every": 50}"""

    /** The shortest run (the stage 2 recipe) and the longest offered. */
    const val MIN_STEPS = 500
    const val MAX_STEPS = 30000

    /** Training time choices in the Make splats dialog, in minutes. */
    val MINUTES = listOf(2.5f, 5f, 10f, 20f, 40f, 60f)

    /** Steps that fit in [minutes] at this phone's measured speed, in whole checkpoints. */
    fun stepsFor(context: Context, minutes: Float): Int {
        val raw = (minutes * 60f - startSeconds(context)) * stepsPerSecond(context)
        return ((raw / 50f).toInt() * 50).coerceIn(MIN_STEPS, MAX_STEPS)
    }

    /**
     * Seconds a run spends before training gets up to speed (the GPU preparing its programs on the
     * first steps), measured on the last finished run; 0 until one has been measured.
     */
    fun startSeconds(context: Context): Float =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat("startSeconds", 0f)

    /** Training speed of the last finished run on this phone (build 34 on a Pixel 6 Pro: 500 steps in 149 s). */
    fun stepsPerSecond(context: Context): Float =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat("stepsPerSecond", 3.3f)

    /**
     * Remembers a finished run's speed for the next time estimate: [steps] trained in [seconds] once
     * up to speed, after [startup] seconds of getting there (null when the run was resumed).
     */
    fun recordSpeed(context: Context, steps: Int, seconds: Float, startup: Float?) {
        if (steps < 100 || seconds < 5f) return
        val e = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat("stepsPerSecond", steps / seconds)
        if (startup != null) e.putFloat("startSeconds", startup.coerceAtLeast(0f))
        e.apply()
    }

    var minutes: Float = MINUTES[0]
        private set
    const val WORK_NAME = "splats"
    private const val PREFS = "splats"

    val statuses = mutableStateMapOf<String, SplatStatus>()
    private val lock = Any()

    private fun queueFile(context: Context) = File(context.filesDir, "splat_queue.json")
    private fun statusFile(context: Context, scanId: String) = File(ScanStore(context).splatDir(scanId), "status.json")

    /** Reads saved statuses; call once at start. */
    fun load(context: Context) {
        val store = ScanStore(context)
        for (scan in store.list()) {
            val f = statusFile(context, scan.id)
            if (!f.exists()) continue
            runCatching { statuses[scan.id] = SplatStatus.fromJson(JSONObject(f.readText())) }
        }
        // Anything still queued needs the worker (e.g. after the app was updated or killed).
        if (queue(context).isNotEmpty()) schedule(context)
    }

    fun queue(context: Context): List<String> = synchronized(lock) {
        runCatching { JSONArray(queueFile(context).readText()).let { a -> List(a.length()) { a.getString(it) } } }
            .getOrDefault(emptyList())
    }

    private fun saveQueue(context: Context, ids: List<String>) = synchronized(lock) {
        val f = queueFile(context)
        val tmp = File(f.path + ".tmp")
        tmp.writeText(JSONArray(ids).toString())
        tmp.renameTo(f)
    }

    fun inQueue(context: Context, scanId: String) = scanId in queue(context)

    /** Saves and shows a status. [persist] false only updates the UI (used for per-step progress). */
    fun setStatus(context: Context, scanId: String, status: SplatStatus, persist: Boolean = true) {
        statuses[scanId] = status
        if (!persist) return
        val f = statusFile(context, scanId)
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(status.toJson().toString())
        tmp.renameTo(f)
    }

    var onlyWhileCharging: Boolean = false
        private set

    fun loadPrefs(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        onlyWhileCharging = prefs.getBoolean("charging", false)
        minutes = prefs.getFloat("minutes", MINUTES[0])
    }

    /**
     * Queues scans for training (again, from the start, if they already have splats), each for about
     * [trainMinutes]. A paused scan resumes with the length it was queued with.
     */
    fun start(context: Context, scanIds: Collection<String>, whileCharging: Boolean, trainMinutes: Float = minutes) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("charging", whileCharging).putFloat("minutes", trainMinutes).apply()
        onlyWhileCharging = whileCharging
        minutes = trainMinutes
        val steps = stepsFor(context, trainMinutes)
        val store = ScanStore(context)
        synchronized(lock) {
            val q = queue(context).toMutableList()
            for (id in scanIds) {
                if (id in q) continue
                val current = statuses[id]
                // A paused run keeps its checkpoint; anything else starts over.
                if (current?.state != SplatState.PAUSED) store.splatDir(id).deleteRecursively()
                q += id
                setStatus(context, id, current?.takeIf { it.state == SplatState.PAUSED }?.copy(state = SplatState.QUEUED)
                    ?: SplatStatus(SplatState.QUEUED, total = steps))
            }
            saveQueue(context, q)
        }
        schedule(context)
    }

    /**
     * Continues a finished scan's training for about [trainMinutes] more: its splats become the
     * checkpoint to resume from, with the extra steps added to its total. The finished splats stay
     * viewable meanwhile, and come back if the extra training is cancelled.
     */
    fun trainMore(context: Context, scanId: String, whileCharging: Boolean, trainMinutes: Float) {
        val done = statuses[scanId]?.takeIf { it.state == SplatState.DONE } ?: return
        val dir = ScanStore(context).splatDir(scanId)
        val splats = File(dir, "splats.ply")
        if (!splats.exists()) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("charging", whileCharging).putFloat("minutes", trainMinutes).apply()
        onlyWhileCharging = whileCharging
        minutes = trainMinutes
        splats.copyTo(File(dir, "checkpoint.ply"), overwrite = true)
        File(dir, PREVIOUS).writeText(done.toJson().toString())
        synchronized(lock) {
            val q = queue(context)
            if (scanId !in q) saveQueue(context, q + scanId)
            setStatus(context, scanId, done.copy(
                state = SplatState.QUEUED, iter = done.total, total = done.total + stepsFor(context, trainMinutes),
                checkpointIter = done.total, checkpointSeconds = done.seconds, crashes = 0, note = null,
            ))
        }
        schedule(context)
    }

    /** Stops and forgets a scan's training (or its finished splats). */
    fun cancel(context: Context, scanId: String) {
        synchronized(lock) { saveQueue(context, queue(context) - scanId) }
        // The worker notices the scan left the queue at its next step and stops; it then discards.
        if (current != scanId) discard(context, scanId) else statuses.remove(scanId)
    }

    /**
     * Throws away a cancelled run: everything, or for "train more" only the extra training (the
     * splats it started from come back as they were).
     */
    fun discard(context: Context, scanId: String) {
        val dir = ScanStore(context).splatDir(scanId)
        val previous = File(dir, PREVIOUS)
        val before = runCatching { SplatStatus.fromJson(JSONObject(previous.readText())) }.getOrNull()
        if (before != null && File(dir, "splats.ply").exists()) {
            File(dir, "checkpoint.ply").delete()
            File(dir, "crash.txt").delete()
            previous.delete()
            setStatus(context, scanId, before)
        } else {
            statuses.remove(scanId)
            dir.deleteRecursively()
        }
    }

    /** In a scan's splat folder while training more: the finished status to go back to. */
    const val PREVIOUS = "previous.json"

    /** The scan the worker is training now. */
    @Volatile var current: String? = null

    private val holds = java.util.concurrent.atomic.AtomicInteger(0)

    /** Training waits while a finished scan is being processed ([hold] until [release]). */
    val held get() = holds.get() > 0
    fun hold() { holds.incrementAndGet() }
    fun release() { holds.updateAndGet { maxOf(0, it - 1) } }

    /** Called by the worker when a scan is finished or failed. */
    fun finish(context: Context, scanId: String) = synchronized(lock) { saveQueue(context, queue(context) - scanId) }

    private fun schedule(context: Context) {
        val constraints = Constraints.Builder().setRequiresCharging(onlyWhileCharging).build()
        // A retry (hot phone, stopped by Android) comes back within a minute or two, not hours.
        val request = OneTimeWorkRequestBuilder<SplatWorker>().setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES).build()
        val wm = WorkManager.getInstance(context)
        // A running worker picks up new scans from the queue; an appended one just finds the queue empty.
        // One that is only waiting (a retry's backoff, or for charging that's no longer wanted) is
        // replaced: appended work would wait behind it, and the scan would sit at "queued".
        val running = current != null || runCatching {
            wm.getWorkInfosForUniqueWork(WORK_NAME).get().any { it.state == WorkInfo.State.RUNNING }
        }.getOrDefault(true)
        wm.enqueueUniqueWork(WORK_NAME, if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, request)
    }
}
