package app.nearlane.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Range
import android.util.Size
import android.view.Display
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.nearlane.core.VideoStart
import app.nearlane.core.VideoState
import kotlin.math.max
import kotlin.math.roundToInt

typealias Deliver = (data: ByteArray, keyframe: Boolean, turns: Int) -> Unit

private const val BITRATE = 8_000_000
private const val FRAMES_PER_SECOND = 30

/** Compresses whatever is drawn on [surface] to H.264. */
private class Encoder(size: Size, share: Double, repeat: Boolean, private val deliver: (ByteArray, Boolean) -> Unit, private val failed: () -> Unit) {
    private val thread = HandlerThread("video-encoder").apply { start() }
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val surface: Surface
    @Volatile private var released = false
    /** SPS and PPS. Sent again with every keyframe, so the Mac can start at any of them. */
    private var parameters = ByteArray(0)

    init {
        try {
            codec.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) { if (!released) failed() }
                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    if (released) return
                    try {
                        val data = ByteArray(info.size)
                        codec.getOutputBuffer(index)?.apply { position(info.offset); limit(info.offset + info.size); get(data) }
                        codec.releaseOutputBuffer(index, false)
                        if (data.isEmpty()) return
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) { parameters = data; return }
                        val keyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        deliver(if (keyframe) parameters + data else data, keyframe)
                    } catch (_: IllegalStateException) { if (!released) failed() }
                }
            }, Handler(thread.looper))
            codec.configure(format(size, share, repeat), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            codec.start()
        } catch (e: Exception) { release(); throw e }
    }

    private fun format(size: Size, share: Double, repeat: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, (BITRATE * share).roundToInt())
        setInteger(MediaFormat.KEY_FRAME_RATE, FRAMES_PER_SECOND)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        // Written into the stream. Without it the Mac has to guess, and gets colors slightly wrong.
        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        // Hints. Encoders that don't know them ignore them.
        setInteger(MediaFormat.KEY_LATENCY, 1)
        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, FRAMES_PER_SECOND.toFloat())
        // A still screen draws nothing. Repeating the last picture lets it sharpen up.
        if (repeat) setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000)
    }

    fun keyframe() = set(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
    fun setBitrate(share: Double) = set(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, (BITRATE * share).roundToInt())
    private fun set(key: String, value: Int) {
        if (!released) try { codec.setParameters(Bundle().apply { putInt(key, value) }) } catch (_: IllegalStateException) {}
    }

    fun release() {
        released = true
        // Also frees the surface.
        codec.release()
        thread.quitSafely()
    }

    companion object {
        /** The closest size to [wanted] this phone can compress, no longer than [longest] on its longer side. */
        fun fit(wanted: Size, longest: Int): Size {
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val video = try { codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities } finally { codec.release() } ?: return Size(640, 480)
            for (limit in listOf(longest, 1280, 960, 640)) {
                val scale = minOf(1.0, limit.toDouble() / max(wanted.width, wanted.height))
                fun side(length: Int, step: Int) = max(2, (length * scale / step).roundToInt()) * step
                val size = Size(side(wanted.width, max(2, video.widthAlignment)), side(wanted.height, max(2, video.heightAlignment)))
                if (video.isSizeSupported(size.width, size.height)) return size
            }
            return Size(640, 480)
        }
    }
}

/** The whole screen. */
class ScreenCapture(private val context: Context, private val consent: Intent, private val deliver: Deliver, private val end: (String) -> Unit) : Picture {
    private val main = Handler(Looper.getMainLooper())
    private val displays = context.getSystemService(DisplayManager::class.java)
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var encoder: Encoder? = null
    private var size = Size(0, 0)
    private var share = 1.0

    private val rotation = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) { if (id == Display.DEFAULT_DISPLAY) resize(screen()) }
    }

    override fun start() {
        val projection = context.getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, consent) ?: return end(VideoState.FAILED)
        this.projection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            // Stopped from Android's own controls, or because the phone was locked.
            override fun onStop() = end(VideoState.STOPPED)
            // Android 14 and later, when the phone is turned.
            override fun onCapturedContentResize(width: Int, height: Int) = resize(Size(width, height))
        }, main)
        size = Encoder.fit(screen(), LONGEST)
        val encoder = encoder(size)
        this.encoder = encoder
        display = projection.createVirtualDisplay("Nearlane", size.width, size.height, context.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, encoder.surface, null, main)
        if (Build.VERSION.SDK_INT < 34) displays.registerDisplayListener(rotation, main)
    }

    private fun encoder(size: Size) = Encoder(size, share, repeat = true, { data, keyframe -> deliver(data, keyframe, 0) }) { main.post { end(VideoState.FAILED) } }

    private fun screen(): Size {
        val point = Point()
        @Suppress("DEPRECATION") displays.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(point)
        return Size(point.x, point.y)
    }

    private fun resize(content: Size) {
        val display = display ?: return
        val new = Encoder.fit(content, LONGEST)
        if (new == size || content.width <= 0 || content.height <= 0) return
        val old = encoder
        val next = try { encoder(new) } catch (_: Exception) { return end(VideoState.FAILED) }
        size = new
        encoder = next
        display.resize(new.width, new.height, context.resources.displayMetrics.densityDpi)
        display.surface = next.surface
        old?.release()
    }

    override fun stop() {
        displays.unregisterDisplayListener(rotation)
        display?.release()
        display = null
        encoder?.release()
        encoder = null
        projection?.stop()
        projection = null
    }

    override fun keyframe() { encoder?.keyframe() }
    override fun setBitrate(share: Double) { this.share = share; encoder?.setBitrate(share) }

    private companion object { const val LONGEST = 1920 }
}

/** The back or front camera. The Mac turns the picture upright, so nothing is lost by rotating it here. */
class CameraCapture(private val context: Context, private var facing: String, private val deliver: Deliver, private val end: (String) -> Unit) : Picture, LifecycleOwner {
    private val main = Handler(Looper.getMainLooper())
    private val executor = ContextCompat.getMainExecutor(context)
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry
    private var cameras: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var encoder: Encoder? = null
    private var share = 1.0
    @Volatile private var turns = 0
    private var stopped = false

    /** Follows how the phone is held, even with rotation locked. */
    private val held = object : OrientationEventListener(context) {
        override fun onOrientationChanged(degrees: Int) {
            if (degrees == ORIENTATION_UNKNOWN) return
            val now = preview?.targetRotation ?: return
            // Only once it is clearly turned, so a phone held at an angle doesn't flicker between two.
            val current = when (now) { Surface.ROTATION_270 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_90 -> 270; else -> 0 }
            val away = Math.floorMod(degrees - current + 180, 360) - 180
            if (away in -60..60) return
            preview?.targetRotation = when (degrees) { in 45..134 -> Surface.ROTATION_270; in 135..224 -> Surface.ROTATION_180; in 225..314 -> Surface.ROTATION_90; else -> Surface.ROTATION_0 }
        }
    }

    override fun start() {
        registry.currentState = Lifecycle.State.RESUMED
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (stopped) return@addListener
            try { cameras = future.get(); bind() } catch (_: Exception) { end(VideoState.FAILED) }
        }, executor)
        held.enable()
    }

    private fun bind() {
        val cameras = cameras ?: return
        val wanted = if (facing == VideoStart.FRONT) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val other = if (facing == VideoStart.FRONT) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val camera = if (cameras.hasCamera(wanted)) wanted else other
        val preview = Preview.Builder()
            .setTargetFrameRate(Range(FRAMES_PER_SECOND, FRAMES_PER_SECOND))
            .setTargetRotation(this.preview?.targetRotation ?: Surface.ROTATION_0)
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build())
            .build()
        preview.setSurfaceProvider(executor, ::provide)
        this.preview = preview
        cameras.unbindAll()
        cameras.bindToLifecycle(this, camera, preview).cameraInfo.cameraState.observe(this) { state ->
            // Android recovers from the others by itself, such as another app using the camera for a moment.
            if (state.error?.type == CameraState.ErrorType.CRITICAL) end(VideoState.FAILED)
        }
    }

    private fun provide(request: SurfaceRequest) {
        if (stopped) { request.willNotProvideSurface(); return }
        val next = try {
            Encoder(request.resolution, share, repeat = false, { data, keyframe -> deliver(data, keyframe, turns) }) { main.post { end(VideoState.FAILED) } }
        } catch (_: Exception) {
            request.willNotProvideSurface()
            return end(VideoState.FAILED)
        }
        encoder = next
        request.setTransformationInfoListener(executor) { turns = it.rotationDegrees / 90 }
        // The camera may still draw on it until this runs.
        request.provideSurface(next.surface, executor) { next.release(); if (encoder === next) encoder = null }
    }

    fun setFacing(facing: String) {
        if (facing == this.facing) return
        this.facing = facing
        try { bind() } catch (_: Exception) { end(VideoState.FAILED) }
    }

    override fun stop() {
        stopped = true
        held.disable()
        cameras?.unbindAll()
        registry.currentState = Lifecycle.State.DESTROYED
    }

    override fun keyframe() { encoder?.keyframe() }
    override fun setBitrate(share: Double) { this.share = share; encoder?.setBitrate(share) }
}
