package io.github.crackster.slgr

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Display
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4OrientationData
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import androidx.media3.muxer.WebmMuxer
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What the video can be. [relativeSize] = size of the video compared with H.264 at the same quality. */
class VideoFormat(val title: String, val mime: String, val extension: String, val relativeSize: Double) {
    companion object {
        val ALL = listOf(
            VideoFormat("MP4 (H.264)", MediaFormat.MIMETYPE_VIDEO_AVC, "mp4", 1.0),
            VideoFormat("MP4 (H.265)", MediaFormat.MIMETYPE_VIDEO_HEVC, "mp4", 0.6),
            VideoFormat("MP4 (AV1)", MediaFormat.MIMETYPE_VIDEO_AV1, "mp4", 0.6),
            VideoFormat("MP4 (VP9)", MediaFormat.MIMETYPE_VIDEO_VP9, "mp4", 0.6),
            VideoFormat("MKV (H.264)", MediaFormat.MIMETYPE_VIDEO_AVC, "mkv", 1.0),
            VideoFormat("MKV (H.265)", MediaFormat.MIMETYPE_VIDEO_HEVC, "mkv", 0.6),
            VideoFormat("WebM (VP9)", MediaFormat.MIMETYPE_VIDEO_VP9, "webm", 0.6),
            VideoFormat("WebM (VP8)", MediaFormat.MIMETYPE_VIDEO_VP8, "webm", 1.0),
        )
    }
}

/**
 * Records video.mp4 (or video.webm) and the table "frames".
 *
 *   camera (CameraX) --Surface--> encoder (MediaCodec) --> video file (Mp4Muxer, WebmMuxer)
 *                                         \--> frames.csv
 *
 * Why not CameraX's own Recorder class? It shifts all timestamps so that the MP4 starts
 * at 0 and does not tell us the original ones, and it may drop frames silently. Here we
 * see every encoded frame with its capture timestamp, so row N in frames.csv is exactly
 * frame N in video.mp4. To get that, we use CameraX's Preview output but hand it the
 * encoder's input Surface instead of a Surface on the screen.
 *
 * Why Mp4Muxer instead of Android's MediaMuxer? MediaMuxer can stop at 4 GB (about 45
 * minutes) and leaves an unplayable file after a crash. Mp4Muxer has neither problem.
 */
// OptIn = "yes, I know these library functions may change in a future version"
@OptIn(ExperimentalCamera2Interop::class, UnstableApi::class)
class VideoRecorder(
    private val context: Context,
    private val dir: File,
    private val framesCsv: DataFile,
    private val onMessage: (String) -> Unit,
) {
    // Results for session.json
    @Volatile var width = 0; private set
    @Volatile var height = 0; private set
    @Volatile var rotationDegrees = 0; private set
    @Volatile var frameCount = 0L; private set
    @Volatile var firstFrameNs = 0L; private set
    @Volatile var lastFrameNs = 0L; private set
    @Volatile var timestampSource = "unknown"; private set
    @Volatile var writeFailed = false; private set
    @Volatile var format = VideoFormat.ALL.first { it.title == Settings.videoFormat.get(context) }; private set
    val fileName get() = "video.${format.extension}"
    /** The rate the user asked for. */
    val wantedFps = Settings.videoFps.get(context).toIntOrNull() ?: 30
    /** The rate in the file: the wanted one, or less if the camera cannot do it. Set by openCamera(). */
    private var fps = wantedFps
    /** The rate of the camera. If it is faster than [fps], the encoder leaves frames out. */
    @Volatile var cameraFps = wantedFps; private set
    val cameraName = if (CameraChoice.isFront(context)) "front" else "rear"
    val clock = ClockFixer()

    private val selector = CameraChoice.selector(context)
    private var cameraErrorShown = false
    private var cameraState: LiveData<CameraState>? = null
    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null           // feeds the encoder
    private var screenPicture: ImageAnalysis? = null   // feeds the picture on the screen
    @Volatile private var stopping = false

    private val codecThread = HandlerThread("encoder").apply { start() }
    @Volatile private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private val surfaceUsers = AtomicInteger(0)   // camera sessions still holding the Surface
    private val endOfStream = CountDownLatch(1)

    // Only touched on the encoder thread (and after it has ended)
    private var muxer: Muxer? = null
    private var track = 0
    private var firstPtsUs = 0L
    private var lastPtsUs = 0L
    private var skipping = false   // after a pause, until the next full picture
    private var pausedAtFirst = 0L
    private var pausedAtLast = 0L

    /** Number of intervals / time between the first and the last frame, without the pauses in between. */
    fun averageFps(): Double {
        val ns = lastFrameNs - firstFrameNs - (pausedAtLast - pausedAtFirst)
        return if (frameCount < 2 || ns <= 0) 0.0 else (frameCount - 1) * 1e9 / ns
    }

    // --------------------------------------------------------------- start

    /** Main thread. The camera opens in the background, frames follow a moment later. */
    fun start(owner: LifecycleOwner) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!stopping) {
                try {
                    openCamera(owner, future.get())
                } catch (e: Exception) {
                    Log.e(TAG, "camera failed", e)
                    onMessage("Camera failed, NO VIDEO: ${e.message}")
                }
            }
        }, context.mainExecutor)
    }

    private fun openCamera(owner: LifecycleOwner, provider: ProcessCameraProvider) {
        this.provider = provider
        val info = Camera2CameraInfo.from(selector.filter(provider.availableCameraInfos).first())

        timestampSource =
            when (info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)) {
                CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "realtime"
                else -> "unknown"
            }

        val fpsRange = chooseFps(info)
        cameraFps = fpsRange.upper
        fps = minOf(wantedFps, cameraFps)
        var wanted = chooseSize(info)
        if (wanted == null && format !== VideoFormat.ALL[0]) {
            onMessage("This phone cannot record ${format.title}, using ${VideoFormat.ALL[0].title}")
            format = VideoFormat.ALL[0]
            wanted = chooseSize(info)
        }
        val size = wanted ?: Size(1280, 720)
        val shape = if (size.width * 3 == size.height * 4) AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        else AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        val resolution = ResolutionSelector.Builder()
            .setAspectRatioStrategy(shape)
            .setResolutionStrategy(
                ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            )
            .build()
        val builder = Preview.Builder()
            .setResolutionSelector(resolution)
            .setTargetFrameRate(fpsRange)

        CameraOptions.extend(Camera2Interop.Extender(builder), info, context)
        val preview = builder.build()
        this.preview = preview
        preview.setSurfaceProvider(context.mainExecutor, ::onSurfaceRequested)

        provider.unbindAll()
        val camera = provider.bindToLifecycle(owner, selector, preview)

        // Add the picture for the screen second: CameraX keeps the video resolution that is
        // already chosen and refuses if the phone cannot do both. The video matters more.
        try {
            val picture = PreviewFeed.newUseCase()
            provider.bindToLifecycle(owner, selector, picture)
            screenPicture = picture
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "no preview while recording", e)
        }

        CameraOptions.apply(camera, context, withTorch = true)

        // The MP4 stores the sensor's landscape picture plus a "rotate by N degrees" note.
        val display = context.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY)
        rotationDegrees = camera.cameraInfo.getSensorRotationDegrees(display.rotation)

        cameraState = camera.cameraInfo.cameraState.also { it.observe(owner, stateObserver) }
    }

    /** E.g. "another app took the camera". CameraX reopens it by itself when possible. */
    private val stateObserver = Observer<CameraState> { state ->
        val error = state.error
        if (error != null) {
            onMessage("Camera error ${error.code}, video interrupted")
            cameraErrorShown = true
        } else if (state.type == CameraState.Type.OPEN && cameraErrorShown) {
            onMessage("")   // recovered
            cameraErrorShown = false
        }
    }

    /** The wanted size, or the next smaller one that camera and encoder can do at this rate. null = none. */
    private fun chooseSize(info: Camera2CameraInfo): Size? {
        val all = listOf(Size(3840, 2160), Size(2560, 1440), Size(1920, 1080), Size(1280, 720), Size(640, 480))
        val candidates = when (Settings.videoSize.get(context)) {
            "Largest" -> all
            "720p" -> all.drop(3)
            "480p" -> all.drop(4)
            else -> all.drop(2)
        }
        val map = info.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(MediaCodec::class.java) ?: emptyArray()
        val maxNsPerFrame = 1_000_000_000L / cameraFps + 1_000_000L
        return candidates.firstOrNull { size ->
            size in sizes && map!!.getOutputMinFrameDuration(MediaCodec::class.java, size) <= maxNsPerFrame &&
                encoderName(size) != null
        }
    }

    /**
     * The camera's frame rate range for the wanted rate:
     *  1. exactly that rate, if the camera has it;
     *  2. else a faster one, from which the encoder keeps the wanted number of frames. A whole multiple
     *     (30 for 10 fps) keeps every n-th frame, so the gaps stay even. A fixed range (30-30) is better
     *     than a free one (7-30): in the dark the camera would slow down;
     *  3. else (the camera is slower than wanted) its fastest.
     */
    private fun chooseFps(info: Camera2CameraInfo): Range<Int> {
        val ranges = info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList()
        if (ranges.isNullOrEmpty()) return Range(wantedFps, wantedFps)
        return ranges.filter { it.upper == wantedFps }.maxByOrNull { it.lower }
            ?: ranges.filter { it.upper > wantedFps }
                .minWithOrNull(compareBy({ it.upper % wantedFps != 0 }, { it.lower != it.upper }, { it.upper }))
            ?: ranges.maxWith(compareBy({ it.upper }, { it.lower }))
    }

    /** Bits per second: by size, then scaled by frame rate and the quality setting. */
    private fun bitRate(size: Size): Int {
        val base = when {
            size.height >= 2160 -> 45_000_000
            size.height >= 1440 -> 20_000_000
            size.height >= 1080 -> 12_000_000
            size.height >= 720 -> 6_000_000
            else -> 2_500_000
        }
        val quality = when (Settings.videoQuality.get(context)) { "Low" -> 0.5; "High" -> 2.0; else -> 1.0 }
        // Few frames per second are mostly full pictures, which need more bits each.
        return (base * quality * format.relativeSize * maxOf(fps, 10) / 30).toInt()
    }

    /** The phone's first encoder that can do this size, or null if none can. */
    private fun encoderName(size: Size): String? =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(encoderFormat(size))

    private fun encoderFormat(size: Size): MediaFormat {
        val f = MediaFormat.createVideoFormat(format.mime, size.width, size.height)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitRate(size))
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        // The camera is faster than wanted: the encoder takes only [fps] pictures per second.
        if (cameraFps > fps) f.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)   // keeps frames in capture order
        return f
    }

    /** CameraX asks: "where should I put the pictures?" Answer: into the encoder. */
    private fun onSurfaceRequested(request: SurfaceRequest) {
        if (stopping) {
            request.willNotProvideSurface()
            return
        }
        try {
            // The camera may ask again after an interruption; keep using the same encoder then.
            if (codec == null) startEncoder(request.resolution)
        } catch (e: Exception) {
            Log.e(TAG, "encoder failed", e)
            onMessage("Video encoder failed, NO VIDEO: ${e.message}")
            request.willNotProvideSurface()
            return
        }
        if (request.resolution != Size(width, height)) {
            onMessage("Camera changed resolution, NO VIDEO")
            request.willNotProvideSurface()
            return
        }
        surfaceUsers.incrementAndGet()
        // The last lambda runs when the camera is done with the Surface.
        request.provideSurface(inputSurface!!, Runnable::run) { surfaceUsers.decrementAndGet() }
    }

    private fun startEncoder(size: Size) {
        // A phone can have several encoders: open the one that chooseSize() found suitable.
        val name = encoderName(size)
        val c = if (name != null) MediaCodec.createByCodecName(name)
        else MediaCodec.createEncoderByType(format.mime)
        c.setCallback(codecCallback, Handler(codecThread.looper))
        c.configure(encoderFormat(size), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = c.createInputSurface()
        c.start()
        width = size.width
        height = size.height
        codec = c
    }

    // ------------------------------------------- encoder output (encoder thread)

    private val codecCallback = object : MediaCodec.Callback() {

        /** Comes once, before the first frame, with the headers of the video (e.g. SPS/PPS). */
        override fun onOutputFormatChanged(codec: MediaCodec, output: MediaFormat) {
            if (muxer != null) return
            try {
                val path = File(dir, fileName).path
                val m: Muxer = when (format.extension) {
                    "webm" -> WebmMuxer.Builder(SeekableMuxerOutput.of(path)).build()   // no rotation note; see session.json
                    "mkv" -> MkvMuxer(File(path), rotationDegrees)
                    else -> Mp4Muxer.Builder(SeekableMuxerOutput.of(path)).build()
                        .apply { addMetadataEntry(Mp4OrientationData(rotationDegrees)) }
                }
                val headers = listOf("csd-0", "csd-1").mapNotNull { output.getByteBuffer(it) }.map { buffer ->
                    ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }
                }
                track = m.addTrack(
                    Format.Builder()
                        .setSampleMimeType(format.mime)
                        .setWidth(width)
                        .setHeight(height)
                        .setInitializationData(headers)
                        .setLanguage("und")   // undefined; WebmMuxer insists on a language
                        .build()
                )
                muxer = m
            } catch (e: Exception) {
                failWriting(e)
            }
        }

        /** One call = one encoded frame. */
        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                val isHeader = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                val isFull = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                val m = muxer
                if (info.size > 0 && !isHeader && m != null && !writeFailed) {
                    // presentationTimeUs = capture time of this frame, set by the camera.
                    val t = clock.toElapsed(info.presentationTimeUs * 1000)
                    // Most frames only store the difference to the one before. So after a pause we
                    // must begin with a full picture.
                    if (Status.pausedAt(t)) skipping = true
                    else if (!skipping || isFull) writeFrame(m, codec.getOutputBuffer(index)!!, info, t)
                }
                codec.releaseOutputBuffer(index, false)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "encoder already stopped", e)
            } catch (e: Exception) {
                failWriting(e)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) endOfStream.countDown()
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "encoder error", e)
            onMessage("Video encoder error, video stopped: ${e.message}")
            endOfStream.countDown()
        }

        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}   // input is a Surface
    }

    private fun writeFrame(m: Muxer, data: ByteBuffer, info: MediaCodec.BufferInfo, t: Long) {
        if (frameCount == 0L) {
            firstPtsUs = info.presentationTimeUs
            firstFrameNs = t
            pausedAtFirst = Status.pausedNs
        } else if (skipping) {   // close the gap in the video
            firstPtsUs += info.presentationTimeUs - lastPtsUs - 1_000_000L / fps
        }
        skipping = false
        lastPtsUs = info.presentationTimeUs
        m.writeSampleData(track, data, BufferInfo(info.presentationTimeUs - firstPtsUs, info.size, info.flags))
        framesCsv.line("$frameCount,$t")
        lastFrameNs = t
        pausedAtLast = Status.pausedNs
        frameCount++
    }

    /** After a pause: ask for a full picture at once. */
    fun resume() {
        try {
            codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (e: IllegalStateException) {
            Log.w(TAG, "no full picture on request", e)   // one comes every second anyway
        }
    }

    private fun failWriting(e: Exception) {
        Log.e(TAG, "cannot write video", e)
        writeFailed = true
    }

    // ---------------------------------------------------------------- stop

    /** Step 1 of stopping, on the main thread: close the camera. */
    fun stopCamera() {
        stopping = true
        cameraState?.removeObserver(stateObserver)
        preview?.let { provider?.unbind(it) }
        screenPicture?.let { provider?.unbind(it) }
    }

    /** Step 2, on a background thread: get the last frames out and finish the MP4. Blocks. */
    fun finish() {
        // Wait (max 2 s) until the camera has let go of the encoder's Surface.
        for (i in 1..100) {
            if (surfaceUsers.get() == 0) break
            Thread.sleep(20)
        }
        val c = codec
        if (c != null) {
            try {
                c.signalEndOfInputStream()
                endOfStream.await(3, TimeUnit.SECONDS)
                c.stop()
            } catch (e: IllegalStateException) {
                Log.w(TAG, "encoder was already stopped", e)
            }
        }
        codecThread.quitSafely()
        codecThread.join()
        c?.release()
        inputSurface?.release()
        try {
            muxer?.close()   // writes the final index; without it the MP4 is not complete
        } catch (e: Exception) {
            failWriting(e)
            onMessage("Could not finish $fileName: ${e.message}")
        }
    }

    private companion object {
        const val TAG = "SLGR"
    }
}
