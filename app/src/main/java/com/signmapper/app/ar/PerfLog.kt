package com.signmapper.app.ar

import android.os.Build
import android.os.PowerManager

/**
 * How smoothly a scan ran, one line every 5 s of recording (perf.csv in the scan folder and zip).
 * Tells apart what slows the camera on long scans: ARCore's own update (tracking, markers), the
 * app's work per frame, memory, or the phone heating up. Written on the render thread.
 */
class PerfLog {
    private val csv = StringBuilder(HEADER)
    private var windowStart = 0L
    private var lastCall = 0L
    private var lastCameraNs = 0L
    private var frames = 0
    private var cameraFrames = 0
    private var updateSum = 0L
    private var updateMax = 0L
    private var workSum = 0L
    private var workMax = 0L
    private var stalls = 0
    private var gapMax = 0L
    private val partMax = LongArray(3) // slowest depth points, keyframe candidate, cloud upload

    /** Time one piece of the frame's work took ([DEPTH], [KEYFRAME] or [CLOUD]), to find the slow one. */
    fun part(which: Int, ns: Long) { if (ns > partMax[which]) partMax[which] = ns }

    /** Android's heat status and 10 s headroom forecast at the last [flush] (-1 / NaN if unknown). */
    var thermal = -1
        private set
    var headroom = Float.NaN
        private set

    /** Camera frames a second over the last 5 s ([flush]). */
    var cameraFps = 0f
        private set

    /** One recorded frame: how long session.update() and the app's own work took, in ns. Returns true when 5 s are up. */
    fun frame(updateNs: Long, workNs: Long, cameraNs: Long): Boolean {
        val now = System.nanoTime()
        if (windowStart == 0L) windowStart = now
        if (lastCall != 0L) {
            val gap = now - lastCall
            if (gap > STALL_NS) stalls++
            if (gap > gapMax) gapMax = gap
        }
        lastCall = now
        if (cameraNs != lastCameraNs) { cameraFrames++; lastCameraNs = cameraNs }
        frames++
        updateSum += updateNs; if (updateNs > updateMax) updateMax = updateNs
        workSum += workNs; if (workNs > workMax) workMax = workNs
        return now - windowStart >= WINDOW_NS
    }

    /** Writes the line for the last 5 s and starts the next. */
    @Synchronized
    fun flush(t: Float, power: PowerManager?, markers: Int, points: Int, keyframes: Int, fps: Int, stills: Int = -1, stillsUnused: Int = -1) {
        val secs = (System.nanoTime() - windowStart) / 1e9
        val rt = Runtime.getRuntime()
        thermal = power?.currentThermalStatus ?: -1
        headroom = if (power != null && Build.VERSION.SDK_INT >= 30) power.getThermalHeadroom(10) else Float.NaN
        cameraFps = (cameraFrames / secs).toFloat()
        fun ms(ns: Long) = String.format(java.util.Locale.US, "%.1f", ns / 1e6)
        csv.append(String.format(java.util.Locale.US, "%.0f,%d,%.1f,%.1f,", t, fps, frames / secs, cameraFrames / secs))
            .append(ms(updateSum / maxOf(1, frames))).append(',').append(ms(updateMax)).append(',')
            .append(ms(workSum / maxOf(1, frames))).append(',').append(ms(workMax)).append(',')
            .append(stalls).append(',').append(ms(gapMax)).append(',')
            .append(thermal).append(',').append(String.format(java.util.Locale.US, "%.2f", headroom)).append(',')
            .append((rt.totalMemory() - rt.freeMemory()) / 1_000_000).append(',')
            .append(markers).append(',').append(points).append(',').append(keyframes).append(',')
            .append(ms(partMax[DEPTH])).append(',').append(ms(partMax[KEYFRAME])).append(',').append(ms(partMax[CLOUD])).append(',')
            .append(stills).append(',').append(stillsUnused).append('\n')
        partMax.fill(0)
        windowStart = System.nanoTime()
        frames = 0; cameraFrames = 0; updateSum = 0; updateMax = 0; workSum = 0; workMax = 0; stalls = 0; gapMax = 0
    }

    @Synchronized
    fun text(): String = csv.toString()

    /** Between camera sessions (pause), so the gap isn't counted as a stall. */
    fun pause() { lastCall = 0L; windowStart = 0L }

    companion object {
        const val DEPTH = 0
        const val KEYFRAME = 1
        const val CLOUD = 2
        private const val WINDOW_NS = 5_000_000_000L
        private const val STALL_NS = 50_000_000L // a visible hitch: 3+ frames at 60 fps
        /**
         * thermal: Android's status, 0 none, 1 light, 2 moderate, 3 severe (the phone slows down), 4+ worse.
         * headroom: forecast for 10 s ahead, 1.0 = throttling starts (NaN if not reported).
         */
        /** stills / stills_without_pose: 12 MP stills kept, and JPEGs with no matching frame (-1 = toggle off). */
        const val HEADER = "t_s,target_fps,drawn_fps,camera_fps,update_ms_avg,update_ms_max,work_ms_avg,work_ms_max," +
            "stalls_over_50ms,longest_gap_ms,thermal,headroom,memory_mb,markers_tracking,points,keyframes," +
            "depth_ms_max,keyframe_ms_max,cloud_upload_ms_max,stills,stills_without_pose\n"
    }
}
