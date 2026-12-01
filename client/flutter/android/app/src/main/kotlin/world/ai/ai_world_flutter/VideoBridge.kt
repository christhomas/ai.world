package world.ai.ai_world_flutter

import android.app.Activity
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.nio.ByteBuffer
import kotlin.math.ceil

/**
 * Presents Annex B H.264 access units directly to an Android decoder surface.
 *
 * The decoder runs in asynchronous mode on a display-priority thread, so a decoded frame is
 * scheduled the moment it exists instead of when the next network frame happens to arrive.
 * Each frame is released for one display refresh of its own, at the capture spacing plus the
 * smallest delay that recent arrival jitter allows.
 */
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
    private var previousPtsUs = -1L
    private var previousArrivalNs = 0L

    // Access units wait here until the decoder offers an input buffer.
    private class Pending(val bytes: ByteArray, val ptsUs: Long, val accepted: () -> Unit)
    private val waiting = ArrayDeque<Pending>()
    private val inputs = ArrayDeque<Int>()

    // Presentation clock: the capture timestamp plus an offset, placed on the display's refreshes.
    private var refreshNs = 16_666_667L
    private var vsyncNs = 0L
    private var vsyncWanted = false
    private var offsetNs = Long.MIN_VALUE
    private var lastSlotNs = 0L
    private val delays = LongArray(120)
    private var delayCount = 0

    // Diagnostics, logged every five seconds.
    private val arrivals = LongArray(64)
    private val arrivalPts = LongArray(64)
    private var arrivalAt = 0
    private val queued = LongArray(64)
    private val queuedPts = LongArray(64)
    private var queuedAt = 0
    private var previousRenderNs = 0L
    private var started = 0L
    private var rendered = 0
    private var lateFrames = 0
    private var droppedFrames = 0
    private val sourceGaps = ArrayList<Long>()
    private val arrivalGaps = ArrayList<Long>()
    private val renderGaps = ArrayList<Long>()
    private val decodeTimes = ArrayList<Long>()
    private val waitTimes = ArrayList<Long>()
    private val displayDelays = ArrayList<Long>()

    private val vsync = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (vsyncNs != 0L) {
                val gap = frameTimeNanos - vsyncNs
                // Learn the real refresh period; ignore skipped callbacks.
                if (gap in 8_000_000L..25_000_000L) refreshNs = (refreshNs * 15 + gap) / 16
            }
            vsyncNs = frameTimeNanos
            if (vsyncWanted) Choreographer.getInstance().postFrameCallback(this)
        }
    }

    init {
        @Suppress("DEPRECATION")
        val rate = activity.windowManager.defaultDisplay.refreshRate
        if (rate in 20f..240f) refreshNs = (1_000_000_000.0 / rate).toLong()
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
                        // Reply once the decoder has taken the frame, so the host's frame window
                        // counts frames the TV has accepted rather than frames sitting in a queue.
                        "frame" -> { enqueue(requireNotNull(bytes)) { main.post { result.success(null) } }; return@post }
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

    private fun configure(bytes: ByteArray): MediaCodec? {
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
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)
        // Android 9 has no KEY_LOW_LATENCY (API 30). Realtime priority (API 23) is the portable
        // request; the vendor keys are harmless where unknown.
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (frameRate > 0) {
            format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate)
        }
        format.setInteger("low-latency", 1)
        format.setInteger("vdec-lowlatency", 1)
        for ((type, buffer) in parameters) format.setByteBuffer("csd-${type - 7}", buffer)
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                if (decoder !== codec) return
                inputs.addLast(index)
                feed(codec)
            }
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (decoder !== codec) return
                present(codec, index, info)
            }
            override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) {
                if (decoder !== codec) return
                Log.w("AIWorldVideo", "Decoder failed, waiting for the next keyframe", error)
                // Release outside the codec's own callback.
                handler.post { if (decoder === codec) resetDecoder() }
            }
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
        }, handler)
        codec.configure(format, checkNotNull(surface), null, 0)
        codec.setOnFrameRenderedListener({ _, ptsUs, now -> if (decoder === codec) measure(codec, ptsUs, now) }, handler)
        decoder = codec
        codec.start()
        if (!vsyncWanted) {
            vsyncWanted = true
            Choreographer.getInstance().postFrameCallback(vsync)
        }
        return codec
    }

    private fun enqueue(bytes: ByteArray, accepted: () -> Unit) {
        val size = bytes.size - timestampBytes
        check(size in 1..1024 * 1024)
        val now = System.nanoTime()
        val ptsUs = if (timestampBytes > 0) ByteBuffer.wrap(bytes).long else now / 1000L
        check(ptsUs > previousPtsUs && ptsUs <= Long.MAX_VALUE / 1000L) { "Invalid video timestamp" }
        if (previousArrivalNs != 0L) {
            if (timestampBytes > 0) sourceGaps.add((ptsUs - previousPtsUs) * 1000L)
            arrivalGaps.add(now - previousArrivalNs)
        }
        previousArrivalNs = now
        previousPtsUs = ptsUs
        val codec = decoder ?: configure(bytes) ?: return accepted()
        if (waiting.size >= 30) {
            // Half a second the decoder has not taken: start again from the next keyframe.
            Log.w("AIWorldVideo", "Decoder stalled, waiting for the next keyframe")
            resetDecoder()
            return accepted()
        }
        arrivals[arrivalAt] = now
        arrivalPts[arrivalAt] = ptsUs
        arrivalAt = (arrivalAt + 1) % arrivals.size
        waiting.addLast(Pending(bytes, ptsUs, accepted))
        feed(codec)
    }

    private fun feed(codec: MediaCodec) {
        while (waiting.isNotEmpty() && inputs.isNotEmpty()) {
            val frame = waiting.removeFirst()
            val index = inputs.removeFirst()
            val size = frame.bytes.size - timestampBytes
            val input = checkNotNull(codec.getInputBuffer(index))
            input.clear()
            input.put(frame.bytes, timestampBytes, size)
            queued[queuedAt] = System.nanoTime()
            queuedPts[queuedAt] = frame.ptsUs
            queuedAt = (queuedAt + 1) % queued.size
            codec.queueInputBuffer(index, 0, size, frame.ptsUs, 0)
            frame.accepted()
        }
    }

    private fun present(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            codec.releaseOutputBuffer(index, false)
            return
        }
        val now = System.nanoTime()
        arrivalOf(info.presentationTimeUs)?.let { waitTimes.add(now - it) }
        for (i in queued.indices) if (queuedPts[i] == info.presentationTimeUs && queued[i] != 0L) decodeTimes.add(now - queued[i])
        if (timestampBytes == 0) {
            codec.releaseOutputBuffer(index, true)
            return
        }
        val ptsNs = info.presentationTimeUs * 1000L
        // How far behind its capture time this frame became ready, on an arbitrary common clock.
        val ready = now - ptsNs
        delays[delayCount % delays.size] = ready
        delayCount++
        if (offsetNs == Long.MIN_VALUE || ready - offsetNs > 100_000_000L || offsetNs - ready > 150_000_000L) {
            // First frame, or a long stall: start again rather than replaying a backlog.
            offsetNs = ready + refreshNs / 2
            lastSlotNs = 0L
        } else if (delayCount % 15 == 0 && delayCount >= delays.size / 2) {
            // Hold just enough delay for nearly every recent frame to be ready on time. Rising
            // is immediate; falling is gradual so the picture does not visibly speed up.
            val recent = delays.copyOf(minOf(delayCount, delays.size)).apply { sort() }
            val target = recent[(recent.size * 95) / 100] + 2_000_000L
            offsetNs = if (target > offsetNs) target else offsetNs - minOf(offsetNs - target, 1_000_000L)
        }
        var slot = snap(ptsNs + offsetNs)
        val earliest = snap(now + refreshNs / 4)
        if (slot < earliest) {
            lateFrames++
            slot = earliest
        }
        if (lastSlotNs != 0L && slot <= lastSlotNs + refreshNs / 2) {
            // Never let two frames share a refresh: the compositor would keep only one.
            slot = lastSlotNs + refreshNs
        }
        if (slot - (ptsNs + offsetNs) > 3 * refreshNs) {
            // Too far behind its schedule: skip it so the picture catches up.
            droppedFrames++
            codec.releaseOutputBuffer(index, false)
            return
        }
        lastSlotNs = slot
        // Release a little before the refresh, as the platform's own video players do.
        codec.releaseOutputBuffer(index, slot - refreshNs * 8 / 10)
    }

    /** The display refresh closest to [timeNs]. */
    private fun snap(timeNs: Long): Long {
        if (vsyncNs == 0L) return timeNs
        val periods = Math.floorDiv(timeNs - vsyncNs + refreshNs / 2, refreshNs)
        return vsyncNs + periods * refreshNs
    }

    private fun arrivalOf(ptsUs: Long): Long? {
        for (i in arrivals.indices) if (arrivalPts[i] == ptsUs && arrivals[i] != 0L) return arrivals[i]
        return null
    }

    private fun measure(codec: MediaCodec, ptsUs: Long, now: Long) {
        if (started == 0L) started = now
        if (previousRenderNs != 0L && now > previousRenderNs) renderGaps.add(now - previousRenderNs)
        previousRenderNs = now
        arrivalOf(ptsUs)?.let { displayDelays.add(now - it) }
        rendered++
        val ms = (now - started) / 1_000_000L
        if (ms >= 5000) {
            Log.i("AIWorldVideo", "VIDEO_RATE frames=$rendered interval=${ms}ms decoder=${codec.name} " +
                "refresh=${refreshNs / 1000}us offset=${(offsetNs.coerceAtLeast(0) / 1000)}us")
            Log.i("AIWorldVideo", "VIDEO_CADENCE ms p50/p95/p99/max " +
                "source=${gaps(sourceGaps)} arrival=${gaps(arrivalGaps)} render=${gaps(renderGaps)} " +
                "decode=${gaps(decodeTimes)} arrival_to_decoded=${gaps(waitTimes)} arrival_to_display=${gaps(displayDelays)} late=$lateFrames dropped=$droppedFrames")
            started = now
            rendered = 0
            lateFrames = 0
            droppedFrames = 0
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
        vsyncWanted = false
        Choreographer.getInstance().removeFrameCallback(vsync)
        surface = null
    }

    private fun resetDecoder() {
        val codec = decoder
        decoder = null
        if (codec != null) runCatching { codec.release() }
        for (frame in waiting) frame.accepted()
        waiting.clear()
        inputs.clear()
        offsetNs = Long.MIN_VALUE
        lastSlotNs = 0L
        delayCount = 0
        arrivals.fill(0L)
        previousPtsUs = -1L
        previousArrivalNs = 0L
        previousRenderNs = 0L
        started = 0L
        rendered = 0
        lateFrames = 0
        droppedFrames = 0
        sourceGaps.clear()
        arrivalGaps.clear()
        renderGaps.clear()
        decodeTimes.clear()
        waitTimes.clear()
        queued.fill(0L)
        displayDelays.clear()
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
