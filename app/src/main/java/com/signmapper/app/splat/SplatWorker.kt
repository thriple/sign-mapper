package com.signmapper.app.splat

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.signmapper.app.R
import com.signmapper.app.data.ScanStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Trains the queued scans one at a time ([SplatJobs]). Runs as a foreground job with a progress
 * notification where Android allows it. Stops at a checkpoint when the phone gets hot, when the job is
 * stopped (e.g. unplugged with "only while charging") or when the scan is cancelled; a later run resumes
 * from the checkpoint.
 */
class SplatWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val store = ScanStore(context)

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (SplatNative.loadError != null) {
            for (id in SplatJobs.queue(ctx)) {
                SplatJobs.setStatus(ctx, id, SplatStatus(SplatState.FAILED, note = "trainer missing from this build"))
                SplatJobs.finish(ctx, id)
            }
            return Result.failure()
        }
        while (true) {
            val id = SplatJobs.queue(ctx).firstOrNull() ?: return Result.success()
            if (isHot()) {
                pause(id, "phone is hot")
                return Result.retry()
            }
            val name = store.load(id)?.name ?: "Scan"
            showForeground(name, null)
            // A scan that was just finished is processed first (and may be the one queued).
            while (SplatJobs.held && !isStopped) delay(1000)
            when (train(id, name)) {
                Outcome.NEXT -> continue
                Outcome.RETRY_LATER -> return Result.retry()
            }
        }
    }

    private enum class Outcome { NEXT, RETRY_LATER }

    private suspend fun train(id: String, name: String): Outcome {
        val ctx = applicationContext
        val outDir = store.splatDir(id).apply { mkdirs() }
        var before = SplatJobs.statuses[id]
        // Still "training" from an earlier run means the app died mid-run (a crash, or Android killing
        // it). Retry from the checkpoint, but not forever: a run that keeps dying is marked failed.
        if (before?.state == SplatState.TRAINING) {
            val crashes = before.crashes + 1
            if (crashes >= MAX_CRASHES) {
                val why = File(outDir, "crash.txt").takeIf { it.exists() }?.readText()?.take(160)
                SplatJobs.setStatus(ctx, id, before.copy(
                    state = SplatState.FAILED, crashes = crashes,
                    note = "stopped unexpectedly $crashes times" + (why?.let { " ($it)" } ?: "") + "; try a shorter training time",
                ))
                SplatJobs.finish(ctx, id)
                return Outcome.NEXT
            }
            before = before.copy(crashes = crashes)
            SplatJobs.setStatus(ctx, id, before)
        }
        val checkpoint = File(outDir, "checkpoint.ply")
        val resumeIter = before?.checkpointIter?.takeIf { it > 0 && checkpoint.exists() } ?: 0
        val baseSeconds = if (resumeIter > 0) before?.checkpointSeconds ?: 0f else 0f

        // Inputs are written at the start and deleted when training finishes, so a resumed run that
        // continues finished splats ("train more") writes them again.
        if (resumeIter == 0 || !File(store.scanDir(id), "init.ply").exists()) {
            val ok = withContext(Dispatchers.IO) { store.prepareSplatDataset(id) }
            if (!ok) {
                SplatJobs.setStatus(ctx, id, SplatStatus(SplatState.FAILED, note = "no keyframes (scan made before build 18?)"))
                SplatJobs.finish(ctx, id)
                return Outcome.NEXT
            }
        }
        val steps = before?.total?.takeIf { it > 0 } ?: SplatJobs.MIN_STEPS
        val settings = if (resumeIter == 0) SplatJobs.settings(steps)
        else SplatJobs.settings(steps).trimEnd('}', ' ') + """, "resume-ply": "${checkpoint.path}", "start-iter": $resumeIter}"""

        var status = (before ?: SplatStatus(SplatState.TRAINING)).copy(state = SplatState.TRAINING, iter = resumeIter, note = null)
        SplatJobs.setStatus(ctx, id, status)
        SplatJobs.current = id
        var stoppedForHeat = false
        var lastNotified = -1
        // Training time when it got up to speed (a few steps in), to measure speed without the start.
        var warmIter = -1
        var warmSeconds = 0f
        val result = try {
            withContext(Dispatchers.Default) {
                SplatNative.train(store.scanDir(id).path, outDir.path, settings) { iter, total, splats, seconds, _ ->
                    val time = baseSeconds + seconds
                    if (warmIter < 0 && iter >= resumeIter + WARM_STEPS) { warmIter = iter; warmSeconds = time }
                    val checkpointed = iter % EXPORT_EVERY == 0
                    status = status.copy(
                        iter = iter, total = total, splats = splats, seconds = time,
                        checkpointIter = if (checkpointed) iter else status.checkpointIter,
                        checkpointSeconds = if (checkpointed) time else status.checkpointSeconds,
                        // Real progress since the last death: the count starts over.
                        crashes = if (checkpointed && iter >= resumeIter + 2 * EXPORT_EVERY) 0 else status.crashes,
                        // Time left at this run's own speed once it's warm, before that at the last run's.
                        secondsLeft = (total - iter) / (
                            if (warmIter in 0 until iter && time > warmSeconds) (iter - warmIter) / (time - warmSeconds)
                            else SplatJobs.stepsPerSecond(ctx)
                        ).coerceAtLeast(0.01f),
                    )
                    val queued = SplatJobs.inQueue(ctx, id)
                    if (queued) SplatJobs.setStatus(ctx, id, status, persist = checkpointed)
                    val pct = iter * 100 / total.coerceAtLeast(1)
                    if (pct != lastNotified) {
                        lastNotified = pct
                        setForegroundSafely(name, pct, status.left())
                    }
                    if (iter % 10 == 0 && isHot()) stoppedForHeat = true
                    // Pause (the trainer waits here) while a finished scan is processed.
                    while (SplatJobs.held && !isStopped) Thread.sleep(500)
                    !isStopped && !stoppedForHeat && queued
                }
            }
        } finally {
            SplatJobs.current = null
        }

        return when {
            !SplatJobs.inQueue(ctx, id) -> {
                // Cancelled by the user.
                SplatJobs.discard(ctx, id)
                Outcome.NEXT
            }
            result == "finished" -> {
                SplatJobs.setStatus(ctx, id, status.copy(state = SplatState.DONE, iter = status.total, note = null))
                if (warmIter >= 0) SplatJobs.recordSpeed(
                    ctx, status.total - warmIter, status.seconds - warmSeconds,
                    startup = if (resumeIter == 0) warmSeconds - warmIter * (status.seconds - warmSeconds) / (status.total - warmIter).coerceAtLeast(1) else null,
                )
                SplatJobs.finish(ctx, id)
                store.deleteSplatInputs(id) // rebuilt from the scan if needed again
                File(outDir, SplatJobs.PREVIOUS).delete()
                Outcome.NEXT
            }
            result == "cancelled" -> {
                // Stopped by Android or by heat: the checkpoint is at the last reported step.
                status = status.copy(checkpointIter = status.iter, checkpointSeconds = status.seconds)
                pause(id, if (stoppedForHeat) "phone is hot" else if (SplatJobs.onlyWhileCharging) "waiting for charging" else "stopped by Android", status)
                Outcome.RETRY_LATER
            }
            else -> {
                SplatJobs.setStatus(ctx, id, status.copy(state = SplatState.FAILED, note = result.removePrefix("error: ").take(200)))
                SplatJobs.finish(ctx, id)
                Outcome.NEXT
            }
        }
    }

    private fun pause(id: String, why: String, status: SplatStatus? = null) {
        val s = status ?: SplatJobs.statuses[id] ?: SplatStatus(SplatState.QUEUED)
        SplatJobs.setStatus(applicationContext, id, s.copy(state = SplatState.PAUSED, note = why, crashes = 0))
    }

    private fun isHot(): Boolean {
        val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    }

    private suspend fun showForeground(name: String, pct: Int?) {
        try {
            setForeground(foregroundInfo(name, pct))
        } catch (e: Exception) {
            // Android may refuse a foreground job started in the background; training still runs,
            // and if Android stops it, it resumes from the last checkpoint.
        }
    }

    private fun setForegroundSafely(name: String, pct: Int, left: String = "") {
        try {
            setForegroundAsync(foregroundInfo(name, pct, left))
        } catch (e: Exception) { }
    }

    private fun foregroundInfo(name: String, pct: Int?, left: String = ""): ForegroundInfo {
        val ctx = applicationContext
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Making splats", NotificationManager.IMPORTANCE_LOW))
        }
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Making splats: $name")
            .setContentText(if (pct == null) "Preparing" else "$pct%$left")
            .setProgress(100, pct ?: 0, pct == null)
            .setOngoing(true)
            .setSilent(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        return ForegroundInfo(NOTIFICATION_ID, n, type)
    }

    companion object {
        private const val CHANNEL = "splats"
        private const val NOTIFICATION_ID = 4242
        /** Must match "export-every" in [SplatJobs.settings]. */
        const val EXPORT_EVERY = 50
        /** Unexpected deaths in a row before a scan's training is given up. */
        const val MAX_CRASHES = 3
        /** Steps after which training counts as up to speed, for the time estimate. */
        const val WARM_STEPS = 20
    }
}
