package world.ai.ai_world_flutter

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.flutter.view.TextureRegistry

/** Presents Annex B H.264 access units directly to an Android decoder surface. */
internal class VideoBridge(messenger: BinaryMessenger, private val textures: TextureRegistry) {
    private val channel = MethodChannel(messenger, "world.ai/video")
    private val thread = HandlerThread("ai-world-video").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private var texture: TextureRegistry.SurfaceTextureEntry? = null
    private var surface: Surface? = null
    private var decoder: MediaCodec? = null
    private var started = 0L
    private var rendered = 0

    init {
        channel.setMethodCallHandler { call, result ->
            val width = call.argument<Int>("width")
            val height = call.argument<Int>("height")
            val bytes = call.argument<ByteArray>("bytes")
            val entry = if (call.method == "open") textures.createSurfaceTexture() else null
            handler.post {
                try {
                    val response = when (call.method) {
                        "open" -> open(requireNotNull(entry), requireNotNull(width), requireNotNull(height))
                        "frame" -> { enqueue(requireNotNull(bytes)); null }
                        "close" -> { closeDecoder(); null }
                        else -> throw IllegalArgumentException("Unknown video operation")
                    }
                    main.post { result.success(response) }
                } catch (error: Exception) {
                    closeDecoder()
                    main.post { result.error("video", error.message, null) }
                }
            }
        }
    }

    private fun open(entry: TextureRegistry.SurfaceTextureEntry, width: Int, height: Int): Long {
        closeDecoder()
        texture = entry
        require(width in 1..1920 && height in 1..1080)
        entry.surfaceTexture().setDefaultBufferSize(width, height)
        val target = Surface(entry.surfaceTexture())
        surface = target
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        decoder = codec
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)
        codec.configure(format, target, null, 0)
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
        return entry.id()
    }

    private fun enqueue(bytes: ByteArray) {
        val codec = checkNotNull(decoder)
        check(bytes.isNotEmpty() && bytes.size <= 1024 * 1024)
        drain(codec)
        val index = codec.dequeueInputBuffer(15_000)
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
            codec.releaseOutputBuffer(output, info.size > 0)
        }
    }

    private fun closeDecoder() {
        val codec = decoder
        decoder = null
        if (codec != null) runCatching { codec.release() }
        surface?.release()
        surface = null
        texture?.let { entry -> main.post { entry.release() } }
        texture = null
        started = 0L
        rendered = 0
    }

    fun dispose() {
        channel.setMethodCallHandler(null)
        handler.post {
            closeDecoder()
            thread.quitSafely()
        }
    }
}
