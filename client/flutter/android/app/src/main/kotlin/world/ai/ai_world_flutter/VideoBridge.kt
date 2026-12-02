package world.ai.ai_world_flutter

import android.app.Activity
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.nio.ByteBuffer
import kotlin.math.ceil

/** Presents Annex B H.264 access units directly to an Android decoder surface. */
internal class VideoBridge(messenger: BinaryMessenger, private val activity: Activity) {
    private val channel = MethodChannel(messenger, "world.ai/video")
    private val thread = HandlerThread("ai-world-video", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private var view: SurfaceView? = null
    private var surface: Surface? = null
    private var decoder: MediaCodec? = null
    private var dimensions = 0 to 0
    private var frameRate = 0
    private var timestampBytes = 0
    private var clockOffsetNs = 0L
    private var previousPtsUs = -1L
    private var previousArrivalNs = 0L
    private var previousRenderNs = 0L
    private var started = 0L
    private var rendered = 0
    private var lateFrames = 0
    private val sourceGaps = ArrayList<Long>()
    private val arrivalGaps = ArrayList<Long>()
    private val renderGaps = ArrayList<Long>()
    private val decodeTimes = ArrayList<Long>()
    private val queuedAt = LongArray(64)
    private val queuedPts = LongArray(64)
    private var queuedNext = 0

    init {
        channel.setMethodCallHandler { call, result ->
            if (call.method == "open") {
                val width = call.argument<Int>("width") ?: 0
                val height = call.argument<Int>("height") ?: 0
                if (width !in 1..1920 || height !in 1..1080 || view != null) {
                    result.error("video", "Invalid video surface", null)
                } else {
                    val fps = call.argument<Int>("fps") ?: 0
                    open(width, height, fps.coerceIn(0, 60), call.argument<Boolean>("timestamps") == true, result)
                }
                return@setMethodCallHandler
            }
            val bytes = call.argument<ByteArray>("bytes")
            handler.post {
                try {
                    val response = when (call.method) {
                        // True while the decoder waits for a key frame, so the app can ask for one.
                        "frame" -> enqueue(requireNotNull(bytes))
                        "close" -> { closeDecoder(); main.post(::removeView); null }
                        else -> throw IllegalArgumentException("Unknown video operation")
                    }
                    main.post { result.success(response) }
                } catch (error: Exception) {
                    Log.w("AIWorldVideo", "Video ${call.method} failed", error)
                    closeDecoder()
                    main.post { removeView(); result.error("video", error.message, null) }
                }
            }
        }
    }

    private fun open(width: Int, height: Int, fps: Int, timed: Boolean, result: MethodChannel.Result) {
        val screen = SurfaceView(activity)
        view = screen
        screen.setZOrderOnTop(true)
        screen.holder.setFixedSize(width, height)
        screen.holder.addCallback(object : SurfaceHolder.Callback {
            private var replied = false
            override fun surfaceCreated(holder: SurfaceHolder) {
                val target = holder.surface
                val first = !replied
                replied = true
                handler.post {
                    surface = target
                    dimensions = width to height
                    frameRate = fps
                    timestampBytes = if (timed) Long.SIZE_BYTES else 0
                    if (first) main.post { result.success(null) }
                }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                val target = holder.surface
                handler.post { if (surface === target) closeDecoder() }
            }
        })
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        content.addView(screen, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun removeView() {
        val old = view ?: return
        view = null
        (old.parent as? ViewGroup)?.removeView(old)
    }

    private fun configure(bytes: ByteArray, target: Surface): MediaCodec? {
        val starts = ArrayList<Pair<Int, Int>>()
        var at = timestampBytes
        while (at + 3 < bytes.size) {
            val prefix = when {
                bytes[at] != 0.toByte() || bytes[at + 1] != 0.toByte() -> 0
                bytes[at + 2] == 1.toByte() -> 3
                bytes[at + 2] == 0.toByte() && bytes[at + 3] == 1.toByte() -> 4
                else -> 0
            }
            if (prefix == 0) { at++; continue }
            starts.add(at to prefix)
            at += prefix
        }
        val parameters = mutableMapOf<Int, ByteBuffer>()
        var keyFrame = false
        for ((index, start) in starts.withIndex()) {
            if (start.first + start.second >= bytes.size) continue
            val type = bytes[start.first + start.second].toInt() and 31
            if (type == 7 || type == 8) {
                val end = starts.getOrNull(index + 1)?.first ?: bytes.size
                parameters[type] = ByteBuffer.wrap(bytes.copyOfRange(start.first, end))
            }
            if (type == 5) keyFrame = true
        }
        // After recovery, the next IDR with parameter sets can start a fresh decoder.
        if (!keyFrame || parameters.size != 2) return null
        val (width, height) = dimensions
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        decoder = codec
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)
        // Android 9 has no KEY_LOW_LATENCY (API 30); realtime priority (API 23) is what it offers.
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (frameRate > 0) {
            format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate)
        }
        format.setInteger("low-latency", 1)
        format.setInteger("vdec-lowlatency", 1)
        for ((type, buffer) in parameters) format.setByteBuffer("csd-${type - 7}", buffer)
        codec.configure(format, target, null, 0)
        codec.setOnFrameRenderedListener({ _, _, now ->
            if (decoder !== codec) return@setOnFrameRenderedListener
            if (started == 0L) started = now
            if (previousRenderNs != 0L && now > previousRenderNs) renderGaps.add(now - previousRenderNs)
            previousRenderNs = now
            rendered++
            val ms = (now - started) / 1_000_000L
            if (ms >= 5000) {
                Log.i("AIWorldVideo", "VIDEO_RATE frames=$rendered interval=${ms}ms decoder=${codec.name}")
                Log.i("AIWorldVideo", "VIDEO_CADENCE ms p50/p95/p99/max " +
                    "source=${gaps(sourceGaps)} arrival=${gaps(arrivalGaps)} render=${gaps(renderGaps)} decode=${gaps(decodeTimes)} late=$lateFrames")
                started = now
                rendered = 0
                lateFrames = 0
            }
        }, handler)
        codec.start()
        return codec
    }

    private fun enqueue(bytes: ByteArray): Boolean {
        val size = bytes.size - timestampBytes
        check(size in 1..1024 * 1024)
        // A hidden app has no surface to decode onto. Skip its frames, timings included; the first one
        // after it returns asks for a key frame.
        val target = surface ?: return false
        val now = System.nanoTime()
        val ptsUs = if (timestampBytes > 0) ByteBuffer.wrap(bytes).long else now / 1000L
        check(ptsUs > previousPtsUs && ptsUs <= Long.MAX_VALUE / 1000L) { "Invalid video timestamp" }
        if (previousArrivalNs != 0L) {
            if (timestampBytes > 0) sourceGaps.add((ptsUs - previousPtsUs) * 1000L)
            arrivalGaps.add(now - previousArrivalNs)
        }
        previousArrivalNs = now
        previousPtsUs = ptsUs
        val codec = decoder ?: configure(bytes, target) ?: return true
        val until = System.nanoTime() + 500_000_000L
        var index: Int
        do {
            drain(codec)
            index = codec.dequeueInputBuffer(4_000)
        } while (index < 0 && System.nanoTime() < until)
        if (index < 0) {
            Log.w("AIWorldVideo", "Decoder stalled, waiting for the next keyframe")
            resetDecoder()
            return true
        }
        val input = checkNotNull(codec.getInputBuffer(index))
        input.clear()
        input.put(bytes, timestampBytes, size)
        queuedAt[queuedNext] = System.nanoTime()
        queuedPts[queuedNext] = ptsUs
        queuedNext = (queuedNext + 1) % queuedAt.size
        codec.queueInputBuffer(index, 0, size, ptsUs, 0)
        drain(codec)
        handler.postDelayed({ if (decoder === codec) runCatching { drain(codec) } }, 6)
        return false
    }

    private fun drain(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val output = codec.dequeueOutputBuffer(info, 0)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (output < 0) return
            // Time the decoder held this frame, from queueing to output.
            for (i in queuedAt.indices) {
                if (queuedPts[i] == info.presentationTimeUs && queuedAt[i] != 0L) decodeTimes.add(System.nanoTime() - queuedAt[i])
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                codec.releaseOutputBuffer(output, false)
            } else if (timestampBytes == 0) {
                codec.releaseOutputBuffer(output, true)
            } else {
                val now = System.nanoTime()
                val ptsNs = info.presentationTimeUs * 1000L
                val target = ptsNs + clockOffsetNs
                // Rebase after a long stall instead of replaying the backlog in a burst.
                if (clockOffsetNs == 0L || target < now - 80_000_000L || target > now + 90_000_000L) {
                    clockOffsetNs = now + 42_000_000L - ptsNs
                }
                val renderAt = ptsNs + clockOffsetNs
                if (renderAt < now) lateFrames++
                if (renderAt < now - 16_000_000L) {
                    codec.releaseOutputBuffer(output, false)
                } else {
                    codec.releaseOutputBuffer(output, maxOf(now, renderAt))
                }
            }
        }
    }

    private fun gaps(values: MutableList<Long>): String {
        if (values.isEmpty()) return "-"
        values.sort()
        val summary = listOf(.5, .95, .99, 1.0).joinToString("/") {
            (values[ceil(it * values.size).toInt() - 1] / 1_000_000L).toString()
        }
        values.clear()
        return summary
    }

    private fun closeDecoder() {
        resetDecoder()
        surface = null
    }

    private fun resetDecoder() {
        val codec = decoder
        decoder = null
        if (codec != null) runCatching { codec.release() }
        clockOffsetNs = 0L
        previousPtsUs = -1L
        previousArrivalNs = 0L
        previousRenderNs = 0L
        started = 0L
        rendered = 0
        lateFrames = 0
        sourceGaps.clear()
        arrivalGaps.clear()
        renderGaps.clear()
        decodeTimes.clear()
        queuedAt.fill(0L)
    }

    fun dispose() {
        channel.setMethodCallHandler(null)
        handler.post {
            closeDecoder()
            main.post(::removeView)
            thread.quitSafely()
        }
    }
}
