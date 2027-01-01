package com.signmapper.app.scope

import android.content.ContentValues
import android.content.Context
import android.hardware.usb.UsbDevice
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Surface
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.herohan.uvcapp.VideoCapture
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import com.signmapper.app.AppState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * An endoscope (or any standard USB camera) on the USB-C port: live picture and video recording to
 * Movies/Memap, for Memap Desktop's "Open video…". Uses the UVCAndroid library. It only opens the
 * camera, picks a picture size and streams; it never sends the camera any other command.
 *
 * All callbacks arrive on the main thread. One instance per visit to the screen: [release] ends it.
 */
class EndoscopeCamera(private val context: Context) {
    enum class State { NoCamera, Opening, Refused, Failed, Live }

    var state by mutableStateOf(State.NoCamera)
        private set
    var sizes by mutableStateOf<List<Size>>(emptyList())
        private set
    var size by mutableStateOf<Size?>(null)
        private set

    /** When the recording started (elapsedRealtime), null when not recording. */
    var recordingSince by mutableStateOf<Long?>(null)
        private set

    /** From Stop (or unplugging) until the file is finished. */
    var saving by mutableStateOf(false)
        private set
    var lastSaved by mutableStateOf<Uri?>(null)
        private set
    var message by mutableStateOf<String?>(null)
        private set

    private var device: UsbDevice? = null
    private var surface: Surface? = null
    private var released = false
    private var clip: Pair<Uri, ParcelFileDescriptor>? = null

    private val helper: ICameraHelper = CameraHelper().apply {
        // No sound, so no microphone. High bitrate: compression smears the detail the matching needs.
        videoCaptureConfig.setAudioCaptureEnable(false).setBitRate(24_000_000)
    }

    init {
        helper.setStateCallback(object : ICameraHelper.StateCallback {
            override fun onAttach(d: UsbDevice) {
                // Also called again once the permission is given.
                if (device == null) select(d)
            }

            override fun onDeviceOpen(d: UsbDevice, isFirstOpen: Boolean) = helper.openCamera()

            override fun onCameraOpen(d: UsbDevice) {
                sizes = usable(helper.supportedSizeList.orEmpty())
                // The largest size that isn't a slide show.
                val best = sizes.firstOrNull { it.fps >= 15 } ?: sizes.firstOrNull()
                val now = helper.previewSize
                if (best != null && (now == null || !same(best, now))) helper.setPreviewSize(best)
                size = best ?: now
                helper.startPreview()
                surface?.let { helper.addSurface(it, false) }
                state = State.Live
                message = null
            }

            override fun onCameraClose(d: UsbDevice) = stopped()
            override fun onDeviceClose(d: UsbDevice) = stopped()

            override fun onDetach(d: UsbDevice) {
                if (d != device) return
                stopped()
                device = null
                state = State.NoCamera
            }

            override fun onCancel(d: UsbDevice) {
                state = State.Refused
            }

            override fun onError(d: UsbDevice, e: CameraException) {
                stopped()
                state = State.Failed
            }
        })
    }

    private fun same(a: Size, b: Size) = a.width == b.width && a.height == b.height && a.type == b.type && a.fps == b.fps

    /** One entry per picture size, largest first: the fastest, and MJPEG where equal (less USB traffic). */
    private fun usable(all: List<Size>) = all
        .groupBy { it.width to it.height }.values
        .map { g -> g.maxWith(compareBy({ it.fps }, { if (it.type == UVCCamera.UVC_VS_FRAME_MJPEG) 1 else 0 })) }
        .sortedByDescending { it.width * it.height }

    private fun select(d: UsbDevice) {
        device = d
        state = State.Opening
        helper.selectDevice(d)
    }

    /** After "Don't allow" or a failure. */
    fun retry() {
        device?.let(::select)
    }

    fun choose(s: Size) {
        if (state != State.Live || recordingSince != null || saving) return
        helper.stopPreview()
        helper.setPreviewSize(s)
        helper.startPreview()
        size = s
    }

    fun show(s: Surface) {
        surface = s
        if (state == State.Live) {
            helper.removeSurface(s)
            helper.addSurface(s, false)
        }
    }

    fun hide(s: Surface) {
        surface = null
        if (state == State.Live) helper.removeSurface(s)
    }

    fun record() {
        if (state != State.Live || recordingSince != null || saving) return
        val name = "endoscope_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val opened = runCatching {
            val cr = context.contentResolver
            val uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Memap")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            })!!
            uri to cr.openFileDescriptor(uri, "rw")!!
        }.getOrElse {
            message = "Couldn't start a video file: ${it.message}"
            return
        }
        clip = opened
        message = null
        lastSaved = null
        recordingSince = SystemClock.elapsedRealtime()
        helper.startRecording(
            VideoCapture.OutputFileOptions.Builder(opened.second.fileDescriptor).build(),
            object : VideoCapture.OnVideoCaptureCallback {
                override fun onStart() {}
                override fun onVideoSaved(results: VideoCapture.OutputFileResults) = finish(null)
                override fun onError(code: Int, text: String, cause: Throwable?) = finish(text)
            },
        )
    }

    fun stopRecording() {
        if (recordingSince == null) return
        stopped()
        helper.stopRecording()
    }

    /** The recording is ending: by Stop, or because the camera went away (the library then ends the file itself). */
    private fun stopped() {
        if (recordingSince == null) return
        recordingSince = null
        saving = true
    }

    /** Shows the clip to other apps, or removes it when it can't be played. */
    private fun finish(error: String?) {
        val (uri, file) = clip ?: return
        clip = null
        recordingSince = null
        saving = true
        AppState.io.launch {
            // An error is reported before the library has closed the file.
            if (error != null) delay(1000)
            file.close()
            val cr = context.contentResolver
            val plays = runCatching {
                MediaMetadataRetriever().use {
                    it.setDataSource(context, uri)
                    it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong() > 0
                }
            }.getOrDefault(false)
            if (plays) cr.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            else cr.delete(uri, null, null)
            withContext(Dispatchers.Main) {
                saving = false
                lastSaved = uri.takeIf { plays }
                message = when {
                    plays -> "Saved to Movies/Memap"
                    error != null -> "The video couldn't be saved: $error"
                    else -> "The video couldn't be saved: it was too short"
                }
                if (released) Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Leaving the screen or the app: ends a recording (it is still saved) and lets go of the camera. */
    fun release() {
        stopped()
        released = true
        helper.release()
    }
}
