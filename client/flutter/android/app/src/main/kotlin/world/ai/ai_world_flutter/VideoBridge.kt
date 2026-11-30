package world.ai.ai_world_flutter

import android.app.Activity
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.nio.ByteBuffer

/** Presents Annex B H.264 access units directly to an Android decoder surface. */
internal class VideoBridge(messenger: BinaryMessenger, private val activity: Activity) {
    private val channel = MethodChannel(messenger, "world.ai/video")
    private val thread = HandlerThread("ai-world-video").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private var view: SurfaceView? = null
    private var surface: Surface? = null
    private var decoder: MediaCodec? = null
    private var dimensions = 0 to 0
    private var started = 0L
    private var rendered = 0

    init {
        channel.setMethodCallHandler { call, result ->
            if (call.method == "open") {
                val width = call.argument<Int>("width") ?: 0
                val height = call.argument<Int>("height") ?: 0
                if (width !in 1..1920 || height !in 1..1080 || view != null) {
                    result.error("video", "Invalid video surface", null)
                } else open(width, height, result)
                return@setMethodCallHandler
            }
            val bytes = call.argument<ByteArray>("bytes")
            handler.post {
                try {
                    val response = when (call.method) {
                        "frame" -> { enqueue(requireNotNull(bytes)); null }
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

    private fun open(width: Int, height: Int, result: MethodChannel.Result) {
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

    private fun configure(bytes: ByteArray): MediaCodec {
        val (width, height) = dimensions
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        decoder = codec
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)
        format.setInteger("low-latency", 1)
        format.setInteger("vdec-lowlatency", 1)
        val starts = ArrayList<Pair<Int, Int>>()
        var at = 0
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
        for ((index, start) in starts.withIndex()) {
            if (start.first + start.second >= bytes.size) continue
            val type = bytes[start.first + start.second].toInt() and 31
            if (type == 7 || type == 8) {
                val end = starts.getOrNull(index + 1)?.first ?: bytes.size
                format.setByteBuffer("csd-${type - 7}", ByteBuffer.wrap(bytes.copyOfRange(start.first, end)))
            }
        }
        codec.configure(format, checkNotNull(surface), null, 0)
        codec.setOnFrameRenderedListener({ _, _, _ ->
            val now = System.nanoTime()
            if (started == 0L) started = now
            rendered++
            val ms = (now - started) / 1_000_000L
            if (ms >= 5000) {
                Log.i("AIWorldVideo", "VIDEO_RATE frames=$rendered interval=${ms}ms decoder=${codec.name}")
                started = now
                rendered = 0
            }
        }, handler)
        codec.start()
        return codec
    }

    private fun enqueue(bytes: ByteArray) {
        check(bytes.isNotEmpty() && bytes.size <= 1024 * 1024)
        val codec = decoder ?: configure(bytes)
        val until = System.nanoTime() + 500_000_000L
        var index: Int
        do {
            drain(codec)
            index = codec.dequeueInputBuffer(4_000)
        } while (index < 0 && System.nanoTime() < until)
        check(index >= 0) { "The decoder fell behind" }
        val input = checkNotNull(codec.getInputBuffer(index))
        input.clear()
        input.put(bytes)
        codec.queueInputBuffer(index, 0, bytes.size, System.nanoTime() / 1000L, 0)
        drain(codec)
        handler.postDelayed({ if (decoder === codec) runCatching { drain(codec) } }, 6)
    }

    private fun drain(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val output = codec.dequeueOutputBuffer(info, 0)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (output < 0) return
            codec.releaseOutputBuffer(output, info.presentationTimeUs > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)
        }
    }

    private fun closeDecoder() {
        val codec = decoder
        decoder = null
        if (codec != null) runCatching { codec.release() }
        surface = null
        started = 0L
        rendered = 0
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
