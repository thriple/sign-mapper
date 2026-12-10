package com.signmapper.app.splat

/**
 * The splat trainer in `libmemap_splat.so` (Rust, built from `native/` by CI).
 * Training blocks the calling thread, so call it from a background worker.
 */
object SplatNative {
    fun interface Listener {
        /** Called after every step; psnr is NaN until held-out views are measured. Return false to stop. */
        fun onProgress(iter: Int, total: Int, splats: Int, seconds: Float, psnr: Float): Boolean
    }

    /** Null when the library loaded, else why it didn't. */
    val loadError: String? by lazy {
        try {
            System.loadLibrary("memap_splat")
            null
        } catch (e: Throwable) {
            e.toString()
        }
    }

    /**
     * Trains one scan. [settingsJson] holds Brush's settings by name plus Memap's (see
     * `native/memap-splat/src/lib.rs`). Writes `checkpoint.ply` while running and `splats.ply` at the end
     * into [outDir]. Returns "finished", "cancelled", or "error: …".
     */
    fun train(datasetDir: String, outDir: String, settingsJson: String, listener: Listener): String {
        loadError?.let { return "error: $it" }
        return nativeTrain(datasetDir, outDir, settingsJson, listener)
    }

    @JvmStatic
    private external fun nativeTrain(datasetDir: String, outDir: String, settingsJson: String, listener: Listener): String
}
