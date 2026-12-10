package com.signmapper.app.splat

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.signmapper.app.data.ScanStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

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
) {
    val fraction: Float get() = if (total > 0) iter.toFloat() / total else 0f

    fun toJson(): JSONObject = JSONObject().apply {
        put("state", state.name); put("iter", iter); put("total", total); put("splats", splats)
        put("seconds", seconds.toDouble()); put("checkpointIter", checkpointIter)
        put("checkpointSeconds", checkpointSeconds.toDouble()); note?.let { put("note", it) }
    }

    /** Short text for the scan list and viewer. */
    fun label(): String = when (state) {
        SplatState.QUEUED -> "Splats queued"
        SplatState.TRAINING -> "Splats ${(fraction * 100).toInt()}%"
        SplatState.PAUSED -> "Splats paused at ${(fraction * 100).toInt()}%" + (note?.let { ": $it" } ?: "")
        SplatState.DONE -> "Splats ready (${formatSeconds(seconds)})"
        SplatState.FAILED -> "Splats failed" + (note?.let { ": $it" } ?: "")
    }

    companion object {
        fun fromJson(o: JSONObject) = SplatStatus(
            state = runCatching { SplatState.valueOf(o.getString("state")) }.getOrDefault(SplatState.FAILED),
            iter = o.optInt("iter"), total = o.optInt("total"), splats = o.optInt("splats"),
            seconds = o.optDouble("seconds", 0.0).toFloat(), checkpointIter = o.optInt("checkpointIter"),
            checkpointSeconds = o.optDouble("checkpointSeconds", 0.0).toFloat(),
            note = if (o.has("note")) o.getString("note") else null,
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
     * Training settings: Brush's own names plus Memap's (see native/memap-splat/src/lib.rs).
     * PocketGS-style short run from the soft starting splats; growth on with a cap. Tuned on scan 8 at
     * 480 px (SPLAT_PLAN.md); 960 px is half the keyframe size.
     */
    const val SETTINGS = """{"total-train-iters": 500, "max-resolution": 960, "max-splats": 300000, "sh-degree": 1, "export-every": 50}"""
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
        onlyWhileCharging = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("charging", false)
    }

    /** Queues scans for training (again, from the start, if they already have splats). */
    fun start(context: Context, scanIds: Collection<String>, whileCharging: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("charging", whileCharging).apply()
        onlyWhileCharging = whileCharging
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
                    ?: SplatStatus(SplatState.QUEUED))
            }
            saveQueue(context, q)
        }
        schedule(context)
    }

    /** Stops and forgets a scan's training (or its finished splats). */
    fun cancel(context: Context, scanId: String) {
        synchronized(lock) { saveQueue(context, queue(context) - scanId) }
        statuses.remove(scanId)
        // The worker notices the scan left the queue at its next step and stops; it then deletes the folder.
        if (current != scanId) ScanStore(context).splatDir(scanId).deleteRecursively()
    }

    /** The scan the worker is training now. */
    @Volatile var current: String? = null

    /** Called by the worker when a scan is finished or failed. */
    fun finish(context: Context, scanId: String) = synchronized(lock) { saveQueue(context, queue(context) - scanId) }

    private fun schedule(context: Context) {
        val constraints = Constraints.Builder().setRequiresCharging(onlyWhileCharging).build()
        val request = OneTimeWorkRequestBuilder<SplatWorker>().setConstraints(constraints).build()
        // A running worker picks up new scans from the queue; an appended one just finds the queue empty.
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }
}
