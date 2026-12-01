package world.ai.ai_world_flutter

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.view.TextureRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class WorldRendererBridge(
    private val textures: TextureRegistry,
    messenger: BinaryMessenger,
    private val gles3: Boolean,
) : MethodChannel.MethodCallHandler {
    private val channel = MethodChannel(messenger, "world.ai/renderer")
    private val renderers = mutableMapOf<Long, GLWorldRenderer>()
    private val main = Handler(Looper.getMainLooper())

    init { channel.setMethodCallHandler(this) }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) =
        PlatformTiming.time("renderer.${call.method}") { handle(call, result) }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        try {
            when (call.method) {
                "supportsCoast" -> result.success(gles3)
                "supportsMeshTransforms" -> result.success(!gles3)
                "create" -> {
                    val width = call.argument<Int>("width") ?: 1
                    val height = call.argument<Int>("height") ?: 1
                    val entry = textures.createSurfaceTexture()
                    try {
                        entry.surfaceTexture().setDefaultBufferSize(width, height)
                        val timing = call.argument<Int>("playtestTiming") == 1
                        if (timing) PlatformTiming.enabled = true
                        val drawOnDemand = call.argument<Int>("drawOnDemand") == 1
                        renderers[entry.id()] = GLWorldRenderer(entry, width, height, gles3, timing, drawOnDemand)
                        result.success(entry.id())
                    } catch (failure: Throwable) {
                        entry.release()
                        throw failure
                    }
                }
                "resize" -> renderer(call).resize(call.argument<Int>("width")!!, call.argument<Int>("height")!!).also { result.success(null) }
                "putMesh" -> {
                    renderer(call).putMesh(call.argument<String>("meshId")!!, call.mesh())
                    result.success(null)
                }
                "applyScene" -> {
                    val renderer = renderer(call)
                    val frame = MethodCall("sceneFrame", call.argument<Map<String, Any>>("frame") ?: error("frame missing"))
                    val projection = frame.argument<FloatArray>("projection") ?: error("projection missing")
                    val world = frame.argument<FloatArray>("world") ?: error("world missing")
                    check(projection.size == 16 && world.size == 16) { "scene camera matrices must have 16 elements" }
                    val cut = MethodCall("cutaway", call.argument<Map<String, Any>>("cutaway") ?: error("cutaway missing"))
                    val rawMeshes = call.argument<List<Map<String, Any>>>("meshes") ?: error("meshes missing")
                    val meshes = rawMeshes.associate { raw ->
                        val mesh = MethodCall("putMesh", raw)
                        (mesh.argument<String>("meshId") ?: error("mesh id missing")) to mesh.mesh()
                    }
                    check(meshes.size == rawMeshes.size) { "duplicate scene mesh" }
                    // every placement in the scene packed into one array: for each mesh its name and
                    // how many it has; for each, a matrix, a normal matrix, a mirror flag and a tint
                    val placementIds = call.argument<List<String>>("placementIds").orEmpty()
                    val placementCounts = call.argument<IntArray>("placementCounts") ?: IntArray(0)
                    val placementData = call.argument<FloatArray>("placementData") ?: FloatArray(0)
                    check(!gles3 || placementIds.isEmpty()) { "mesh transforms are for the legacy renderer" }
                    check(placementCounts.size == placementIds.size && placementCounts.all { it >= 1 } &&
                        placementData.size == placementCounts.sum() * PLACEMENT_FLOATS &&
                        placementData.all { it.isFinite() }) { "invalid mesh transform" }
                    var placementAt = 0
                    val transforms = placementIds.indices.associate { index ->
                        placementIds[index] to List(placementCounts[index]) {
                            val at = placementAt; placementAt += PLACEMENT_FLOATS
                            MeshTransform(placementData.copyOfRange(at, at + 16), placementData.copyOfRange(at + 16, at + 25),
                                placementData[at + 25] != 0f, placementData.copyOfRange(at + 26, at + 29))
                        }
                    }
                    // a mesh's opacity alone, which it draws with as a uniform: nothing to upload again
                    val opacities = call.argument<Map<String, Number>>("opacities").orEmpty().mapValues { (_, value) ->
                        value.toFloat().also { check(it.isFinite() && it >= 0f && it <= 1f) { "invalid mesh opacity" } }
                    }
                    renderer.applyScene(call.argument<Number>("generation")?.toLong() ?: error("generation missing"),
                        call.argument<Boolean>("full") ?: error("full missing"),
                        call.argument<List<String>>("meshIds"), meshes, transforms, opacities,
                        call.argument<List<String>>("removed") ?: error("removed missing"), {
                            renderer.sceneFrame(projection, world, frame.argument<Int>("background") ?: 0x080b18,
                                frame.argument<List<Map<String, Any>>>("lights") ?: emptyList(),
                                frame.argument<Map<String, Any>>("coast"), frame.argument<Map<String, Any>>("fog"),
                                frame.argument<Number>("renderTimeMs")?.toDouble())
                            renderer.cutaway(cut.argument<Boolean>("enabled") == true,
                                cut.number("heroX"), cut.number("heroY"), cut.number("heroZ"))
                        }) { outcome -> main.post {
                            outcome.fold({ result.success(null) }, { result.error("scene-resync", it.message, null) })
                        } }
                }
                "removeMesh" -> renderer(call).removeMesh(call.argument<String>("meshId")!!).also { result.success(null) }
                "camera" -> renderer(call).camera(
                    call.number("targetX"), call.number("targetY"), call.number("targetZ"),
                    call.number("yaw"), call.number("pitch"), call.number("zoom"),
                ).also { result.success(null) }
                "sceneFrame" -> {
                    val projection = call.argument<FloatArray>("projection") ?: error("projection missing")
                    val world = call.argument<FloatArray>("world") ?: error("world missing")
                    check(projection.size == 16 && world.size == 16) { "scene camera matrices must have 16 elements" }
                    val lights = call.argument<List<Map<String, Any>>>("lights") ?: emptyList()
                    renderer(call).sceneFrame(projection, world, call.argument<Int>("background") ?: 0x080b18,
                        lights, call.argument<Map<String, Any>>("coast"), call.argument<Map<String, Any>>("fog"),
                        call.argument<Number>("renderTimeMs")?.toDouble())
                    result.success(null)
                }
                "snapshot" -> renderer(call).snapshot { shot ->
                    // a channel reply belongs to the platform thread, and the pixels were read on the GL one
                    main.post {
                        shot.fold({ result.success(it) }, { result.error("renderer", it.message, null) })
                    }
                }
                "cutaway" -> renderer(call).cutaway(
                    call.argument<Boolean>("enabled") == true,
                    call.number("heroX"), call.number("heroY"), call.number("heroZ"),
                ).also { result.success(null) }
                "dispose" -> {
                    val id = call.argument<Number>("textureId")!!.toLong()
                    renderers.remove(id)?.dispose()
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        } catch (failure: Throwable) {
            android.util.Log.e("AIWorldRenderer", "Renderer request ${call.method} failed", failure)
            result.error("renderer", failure.message, null)
        }
    }

    private fun renderer(call: MethodCall): GLWorldRenderer =
        renderers[call.argument<Number>("textureId")?.toLong()] ?: error("renderer is not alive")

    fun dispose() {
        channel.setMethodCallHandler(null)
        renderers.values.forEach(GLWorldRenderer::dispose)
        renderers.clear()
    }
}

/** The unit vector along (x, y, z), or null for none. */
private fun normalised(x: Float, y: Float, z: Float): FloatArray? {
    val length = kotlin.math.sqrt(x * x + y * y + z * z)
    return if (length > 0f) floatArrayOf(x / length, y / length, z / length) else null
}
private fun MethodCall.number(name: String): Float = (argument<Number>(name) ?: error("$name missing")).toFloat()
/** Three linear channels as Dart sends them; see client/flutter/lib/src/colour.dart. */
private fun List<*>.linear(): FloatArray {
    check(size == 3) { "a linear colour has three channels" }
    return FloatArray(3) { (this[it] as Number).toFloat() }
}

/** Decode all uploads before the render thread is allowed to mutate a scene. */
private fun MethodCall.mesh(): Mesh {
    val vertices = argument<FloatArray>("vertices") ?: error("vertices missing")
    val indices = argument<IntArray>("indices") ?: error("indices missing")
    check(vertices.size % 16 == 0 && indices.size % 3 == 0 &&
        indices.all { it >= 0 && it < vertices.size / 16 }) { "invalid scene mesh buffers" }
    return Mesh(vertices, indices, argument<Boolean>("castShadow") ?: true,
        argument<Boolean>("receiveShadow") ?: true, number("opacity"),
        argument<List<*>>("emissive")?.linear() ?: FloatArray(3), argument<String>("blend") ?: "opaque",
        argument<Boolean>("depthWrite") ?: true, argument<Boolean>("depthTest") ?: true,
        argument<Boolean>("doubleSided") ?: false, argument<Boolean>("backSide") ?: false,
        argument<Int>("renderOrder") ?: 0, argument<Boolean>("transparent") ?: false)
}

private data class Mesh(val vertices: FloatArray, val indices: IntArray,
    val castShadow: Boolean, val receiveShadow: Boolean, val opacity: Float, val emissive: FloatArray,
    val blend: String, val depthWrite: Boolean, val depthTest: Boolean, val doubleSided: Boolean, val backSide: Boolean,
    val renderOrder: Int, val transparent: Boolean)
private data class GpuPart(val vertex: Int, val index: Int, val count: Int)
/** Where a retained mesh stands, and the colour it is tinted, once for each instance it draws. */
private data class MeshTransform(val world: FloatArray, val normal: FloatArray, val mirrored: Boolean,
    val tint: FloatArray = WHITE) {
    companion object { val WHITE = floatArrayOf(1f, 1f, 1f) }
}
private data class GpuMesh(val parts: List<GpuPart>,
    val castShadow: Boolean, val receiveShadow: Boolean, var opacity: Float, val emissive: FloatArray,
    val blend: String, val depthWrite: Boolean, val depthTest: Boolean, val doubleSided: Boolean, val backSide: Boolean,
    val renderOrder: Int, val transparent: Boolean, val localCenter: FloatArray, val localRadius: Float) {
    var center = localCenter
        private set
    /** How far from [center] the mesh reaches, in the world, for culling it against the camera. */
    var radius = localRadius
        private set
    /** Null for geometry already in the world; otherwise one placement per instance drawn. */
    var transforms: List<MeshTransform>? = null
        private set

    fun place(transforms: List<MeshTransform>?) {
        this.transforms = transforms
        if (transforms.isNullOrEmpty()) { center = localCenter; radius = localRadius; return }
        val (x, y, z) = localCenter
        // each instance's own sphere, then one sphere around all of them
        val centres = transforms.map { t -> val m = t.world; FloatArray(3) { axis ->
            m[axis] * x + m[4 + axis] * y + m[8 + axis] * z + m[12 + axis] } }
        val reaches = transforms.map { t -> val m = t.world; localRadius * maxOf(
            sqrt(m[0] * m[0] + m[1] * m[1] + m[2] * m[2]),
            sqrt(m[4] * m[4] + m[5] * m[5] + m[6] * m[6]),
            sqrt(m[8] * m[8] + m[9] * m[9] + m[10] * m[10])) }
        val middle = FloatArray(3) { axis -> centres.sumOf { it[axis].toDouble() }.toFloat() / centres.size }
        center = middle
        radius = centres.indices.maxOf { i ->
            val dx = centres[i][0] - middle[0]; val dy = centres[i][1] - middle[1]; val dz = centres[i][2] - middle[2]
            sqrt(dx * dx + dy * dy + dz * dz) + reaches[i]
        }
    }

    /**
     * Whether any of the mesh's bounding sphere is inside the clip volume of [mvp] (column-major),
     * from the six planes of the matrix (Gribb and Hartmann). The sphere is padded for what the
     * vertex shader moves: swaying plants and flowing water.
     */
    fun inView(mvp: FloatArray): Boolean {
        val reach = radius * 1.1f + 1f
        val (x, y, z) = center
        for (row in 0..2) for (sign in intArrayOf(1, -1)) {
            val a = mvp[3] + sign * mvp[row]; val b = mvp[7] + sign * mvp[4 + row]
            val c = mvp[11] + sign * mvp[8 + row]; val d = mvp[15] + sign * mvp[12 + row]
            val length = sqrt(a * a + b * b + c * c)
            if (length > 0f && (a * x + b * y + c * z + d) / length < -reach) return false
        }
        return true
    }
}

/**
 * The camera the web's sun casts its shadow map through (#512). three.js stands it at the light and
 * points it at the light's target; the web rig fits its orthographic box to the picture every time
 * the view moves (`fitShadow`, src/render/scene.ts), and the frame sends that box with the light.
 */
private class ShadowCamera(val eye: FloatArray, val target: FloatArray,
    val left: Float, val right: Float, val bottom: Float, val top: Float, val near: Float, val far: Float) {
    companion object {
        /** The camera of a light at [world]'s translation shining at [point], or null unless [box] is a whole box. */
        fun of(box: Any?, world: List<Float>, point: List<Float>): ShadowCamera? {
            val bounds = box as? Map<*, *> ?: return null
            fun bound(key: String) = (bounds[key] as? Number)?.toFloat()?.takeIf { it.isFinite() }
            val left = bound("left") ?: return null
            val right = bound("right") ?: return null
            val bottom = bound("bottom") ?: return null
            val top = bound("top") ?: return null
            val near = bound("near") ?: return null
            val far = bound("far") ?: return null
            if (right <= left || top <= bottom || far <= near) return null
            return ShadowCamera(floatArrayOf(world[12], world[13], world[14]), floatArrayOf(point[0], point[1], point[2]),
                left, right, bottom, top, near, far)
        }
    }
}

private class GLWorldRenderer(
    private val entry: TextureRegistry.SurfaceTextureEntry,
    width: Int,
    height: Int,
    private val gles3: Boolean,
    private val timing: Boolean,
    private val drawOnDemand: Boolean,
) {
    private val thread = HandlerThread("ai-world-gles-${entry.id()}").apply { start() }
    private val handler = Handler(thread.looper)
    private val surface = Surface(entry.surfaceTexture())
    private val pending = linkedMapOf<String, Mesh>()
    private val gpu = linkedMapOf<String, GpuMesh>()
    private val meshTransforms = mutableMapOf<String, List<MeshTransform>>()
    private var viewportWidth = width
    private var viewportHeight = height
    private var reportAt = 0L
    private var lastSwappedGeneration = 0L
    private var lastSceneSwapAt = 0L
    private val uploadTimes = mutableListOf<Long>()
    private val issueTimes = mutableListOf<Long>()
    private val swapTimes = mutableListOf<Long>()
    private val drawTimes = mutableListOf<Long>()
    private var program = 0
    /**
     * Uniform and attribute locations, asked of the driver once per program. Each ask is a call
     * through JNI into the driver; asked for every mesh and every part they were a large share of
     * the GL thread's time on the TV, whose GPU had long finished by the swap.
     */
    private val uniformLocations = HashMap<Int, HashMap<String, Int>>()
    private val attributeLocations = HashMap<Int, HashMap<String, Int>>()
    private fun uniformAt(program: Int, name: String): Int =
        uniformLocations.getOrPut(program) { HashMap() }.getOrPut(name) { GLES30.glGetUniformLocation(program, name) }
    private fun attributeAt(program: Int, name: String): Int =
        attributeLocations.getOrPut(program) { HashMap() }.getOrPut(name) { GLES30.glGetAttribLocation(program, name) }
    private var shadowProgram = 0
    private var shadowTexture = 0
    private var coastTexture = 0
    private var coastArea = floatArrayOf(0f, 0f, 0f, 64f)
    private var shadowFrameBuffer = 0
    private var target = floatArrayOf(8f, 0f, 8f)
    private var yaw = .78f
    private var pitch = .72f
    private var zoom = 18f
    private var cutOn = 1f
    private var hero = floatArrayOf(8f, 1f, 8f)
    private val sceneGeneration = SceneGeneration()
    private var sceneMeshOrder: List<String>? = null
    private var sceneValid = true
    private var sceneProjection: FloatArray? = null
    private var sceneRenderTimeSeconds: Float? = null
    private var sceneWorld: FloatArray? = null
    private var background = 0x080b18
    /** Where the shadow map looks from: the shadow-casting directional light, pointing at the scene. */
    private var lightDirection = normalised(-.42f, .82f, -.38f)!!
    /** The web's shadow camera for that light, when the frame says what it is; see [ShadowCamera]. */
    private var shadowCamera: ShadowCamera? = null
    private var ambientLight = floatArrayOf(.35f, .35f, .35f)
    private var skyLight = floatArrayOf(0f, 0f, 0f)
    private var groundLight = floatArrayOf(0f, 0f, 0f)
    /** Up to DIRECTIONAL_LIGHTS: each one's direction, and its colour with 1 in the fourth channel for the one the shadow map is for. */
    private val sunDirections = FloatArray(DIRECTIONAL_LIGHTS * 4).also { lightDirection.copyInto(it) }
    private val sunColours = FloatArray(DIRECTIONAL_LIGHTS * 4).also { floatArrayOf(.65f, .65f, .65f, 1f).copyInto(it) }
    private val pointPositions = FloatArray(16 * 4)
    private val pointColours = FloatArray(16 * 4)
    private var fogColour = floatArrayOf(0f, 0f, 0f)
    private var fogRange = floatArrayOf(0f, 0f)
    private var sunCastsShadow = true
    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var eglSurface = EGL14.EGL_NO_SURFACE
    private val glReleased = AtomicBoolean(false)
    /** Everybody still owed a read-back, so disposal can answer whoever the GL thread did not. */
    private val snapshots = ConcurrentLinkedQueue<(Result<Map<String, Any>>) -> Unit>()
    /**
     * Read-backs whose scene is all in: queued on the GL thread behind every change sent before
     * them, so the frame that answers is drawn after those changes and never before (GL thread only).
     */
    private val armed = mutableListOf<(Result<Map<String, Any>>) -> Unit>()
    private val disposed = AtomicBoolean(false)
    @Volatile private var running = true

    init {
        val ready = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        if (!handler.post {
            try {
                initialize()
            } catch (cause: Throwable) {
                try { releaseGl() } catch (cleanup: Throwable) { cause.addSuppressed(cleanup) }
                failure.set(cause)
            } finally {
                ready.countDown()
            }
            if (failure.get() == null) {
                drawLoop()
                if (!running) releaseGl()
            }
        }) {
            running = false
            thread.quitSafely()
            surface.release()
            error("Could not start renderer thread")
        }
        if (!ready.await(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            running = false
            thread.quitSafely()
            surface.release()
            error("Renderer initialization timed out")
        }
        failure.get()?.let {
            running = false
            thread.quitSafely()
            surface.release()
            throw it
        }
    }

    fun resize(width: Int, height: Int) = post {
        sizeSurface(width, height)
    }
    fun putMesh(id: String, mesh: Mesh) = post {
        pending[id] = mesh
        meshTransforms.remove(id)
    }

    /** One turn on the GL thread: no draw can observe a partially applied generation. */
    fun applyScene(generation: Long, full: Boolean, meshIds: List<String>?, updates: Map<String, Mesh>,
        transforms: Map<String, List<MeshTransform>>, opacities: Map<String, Float>,
        removed: List<String>, globals: () -> Unit, reply: (Result<Unit>) -> Unit) {
        if (!running || !handler.post {
            val outcome = runCatching {
                // a scene that keeps the order it had sends none, and every mesh it names is one held
                sceneGeneration.validate(generation, full, { pending.keys + gpu.keys }, { it in pending || it in gpu },
                    updates.keys, removed, meshIds)
                val order = meshIds?.toHashSet()
                check(transforms.keys.all { if (order != null) it in order else it in pending || it in gpu || it in updates }) {
                    "scene transform names an unknown mesh"
                }
                sceneValid = false
                if (full) {
                    pending.clear()
                    gpu.values.forEach(::deleteMesh)
                    gpu.clear()
                    meshTransforms.clear()
                }
                removed.forEach(::removeMesh)
                pending.putAll(updates)
                updates.keys.forEach { meshTransforms.remove(it) }
                meshTransforms.putAll(transforms)
                transforms.forEach { (id, transform) -> if (id !in pending) gpu[id]?.place(transform) }
                opacities.forEach { (id, opacity) -> if (id !in pending) gpu[id]?.opacity = opacity }
                globals()
                sceneGeneration.commit(generation)
                if (meshIds != null) sceneMeshOrder = meshIds.toList()
                sceneValid = true
                changed = true
            }
            if (outcome.isFailure) { sceneGeneration.invalidate(); sceneValid = false }
            reply(outcome)
        }) reply(Result.failure(IllegalStateException("Scene resync required: renderer is not alive")))
    }
    fun removeMesh(id: String) = post {
        pending.remove(id)
        meshTransforms.remove(id)
        gpu.remove(id)?.let(::deleteMesh)
    }
    fun camera(x: Float, y: Float, z: Float, yaw: Float, pitch: Float, zoom: Float) = post {
        sceneProjection = null; sceneWorld = null; sceneRenderTimeSeconds = null; shadowCamera = null
        target = floatArrayOf(x, y, z); this.yaw = yaw; this.pitch = pitch; this.zoom = zoom.coerceIn(4f, 80f)
    }
    fun sceneFrame(projection: FloatArray, world: FloatArray, sky: Int,
        lights: List<Map<String, Any>>, coast: Map<String, Any>?, fog: Map<String, Any>?, renderTimeMs: Double?) = post {
        sceneProjection = projection.copyOf(); sceneWorld = world.copyOf(); background = sky
        sceneRenderTimeSeconds = renderTimeMs?.takeIf { it.isFinite() && it >= 0.0 }
            ?.let { (it / 1000.0).toFloat() }?.takeIf { it.isFinite() }
        target = floatArrayOf(world[12] - world[8] * 30f, world[13] - world[9] * 30f, world[14] - world[10] * 30f)
        // src/render/graphmount.ts prefers linearColour/linearGroundColour to hexes. Dart mirrors
        // that and applies intensity once (colour.dart); these channels stay linear and unclamped.
        fun colour(node: Map<String, Any>?, key: String = "linear"): FloatArray =
            (node?.get(key) as? List<*>)?.linear() ?: FloatArray(3)
        fun visible(kind: String) = lights.filter { it["kind"] == kind && it["visible"] != false }
        // three.js adds up every light of a kind (#512). Ambient light is one sum in three.js too, and
        // a hemisphere light always points straight up in this game, three.js's default, so the sum
        // of their skies and of their grounds is exact and needs no cap. Neither takes a shadow.
        fun total(kind: String, key: String = "linear") = FloatArray(3).also { sum ->
            visible(kind).forEach { light -> colour(light, key).forEachIndexed { at, value -> sum[at] += value } }
        }
        ambientLight = total("ambient")
        skyLight = total("hemisphere")
        groundLight = total("hemisphere", "linearGround")
        // Directional lights each have a direction, so the shader adds them up itself, up to the cap.
        // There is one shadow map, and it belongs to the first of them that casts a shadow.
        val suns = visible("directional").take(DIRECTIONAL_LIGHTS)
        val shadowed = suns.indexOfFirst { it["castShadow"] == true }
        sunDirections.fill(0f)
        sunColours.fill(0f)
        sunCastsShadow = false
        shadowCamera = null
        suns.forEachIndexed { index, sun ->
            val matrix = (sun["world"] as? List<*>)?.map { (it as Number).toFloat() }
            val point = (sun["target"] as? List<*>)?.map { (it as Number).toFloat() }
            if (matrix == null || point == null || matrix.size != 16 || point.size != 3) return@forEachIndexed
            val direction = normalised(matrix[12] - point[0], matrix[13] - point[1], matrix[14] - point[2])
                ?: return@forEachIndexed
            direction.copyInto(sunDirections, index * 4)
            colour(sun).copyInto(sunColours, index * 4)
            if (index == shadowed) {
                sunColours[index * 4 + 3] = 1f
                sunCastsShadow = true
                lightDirection = direction
                shadowCamera = ShadowCamera.of(sun["shadow"], matrix, point)
            }
        }
        val points = visible("point").take(16)
        pointPositions.fill(0f)
        pointColours.fill(0f)
        points.forEachIndexed { index, point ->
            val matrix = point["world"] as? List<*>
            if (matrix?.size == 16) {
                val offset = index * 4
                pointPositions[offset] = (matrix[12] as Number).toFloat()
                pointPositions[offset + 1] = (matrix[13] as Number).toFloat()
                pointPositions[offset + 2] = (matrix[14] as Number).toFloat()
                pointPositions[offset + 3] = (point["distance"] as? Number)?.toFloat() ?: 0f
                val rgb = colour(point)
                pointColours[offset] = rgb[0]
                pointColours[offset + 1] = rgb[1]
                pointColours[offset + 2] = rgb[2]
                pointColours[offset + 3] = (point["decay"] as? Number)?.toFloat() ?: 2f
            }
        }
        if (fog != null) {
            // sRGB as it stands: three.js mixes fog in after encoding, toward the hex itself
            val rgb = (fog["colour"] as Number).toInt()
            fogColour = floatArrayOf(((rgb shr 16) and 255) / 255f,
                ((rgb shr 8) and 255) / 255f, (rgb and 255) / 255f)
            fogRange = floatArrayOf((fog["near"] as Number).toFloat(), (fog["far"] as Number).toFloat())
        } else fogRange = floatArrayOf(0f, 0f)
        val samples = coast?.get("values") as? ByteArray
        val size = (coast?.get("size") as? Number)?.toInt() ?: 0
        if (gles3 && samples != null && size > 0 && samples.size == size * size) {
            if (coastTexture == 0) {
                val names = IntArray(1); GLES30.glGenTextures(1, names, 0); coastTexture = names[0]
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, coastTexture)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, size, size, 0,
                GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE,
                ByteBuffer.allocateDirect(samples.size).apply { put(samples); position(0) })
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            coastArea = floatArrayOf((coast["x0"] as Number).toFloat(),
                (coast["z0"] as Number).toFloat(), 1f / (coast["span"] as Number).toFloat(),
                (coast["range"] as? Number)?.toFloat() ?: 64f)
        } else coastArea = floatArrayOf(0f, 0f, 0f, 64f)
    }
    fun cutaway(on: Boolean, x: Float, y: Float, z: Float) = post { cutOn = if (on) 1f else 0f; hero = floatArrayOf(x, y, z) }
    /** The next frame drawn after everything already sent, read back before it is swapped away. */
    fun snapshot(reply: (Result<Map<String, Any>>) -> Unit) {
        if (!running) { reply(Result.failure(IllegalStateException("renderer is not alive"))); return }
        snapshots.add(reply)
        // a frame already being drawn when this arrived may be of the scene before it
        if (!handler.post { armed.add(reply) } && snapshots.remove(reply)) {
            reply(Result.failure(IllegalStateException("renderer is not alive")))
        }
    }

    /** Whether the scene, meshes, camera or size changed since the last frame. */
    private var changed = true
    private fun post(block: () -> Unit) {
        if (!running) return
        if (Looper.myLooper() == handler.looper) { changed = true; block() }
        else handler.post { changed = true; block() }
    }

    private fun sizeSurface(width: Int, height: Int) {
        val scale = if (gles3) 1f else minOf(1f, 960f / maxOf(width, height, 1))
        viewportWidth = (width * scale).toInt().coerceIn(1, 4096)
        viewportHeight = (height * scale).toInt().coerceIn(1, 4096)
        entry.surfaceTexture().setDefaultBufferSize(viewportWidth, viewportHeight)
    }

    private fun initialize() {
        sizeSurface(viewportWidth, viewportHeight)
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "No EGL display" }
        check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0)) { "EGL initialization failed" }
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, if (gles3) 24 else 16, EGL14.EGL_RENDERABLE_TYPE,
            if (gles3) EGLExt.EGL_OPENGL_ES3_BIT_KHR else EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE,
        )
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) { "No compatible OpenGL ES configuration" }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, if (gles3) 3 else 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "Could not create OpenGL ES context" }
        eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "Could not create EGL window surface" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "Could not bind GLES surface" }
        // src/render/scene.ts leaves WebGLRenderer at sRGB output and NoToneMapping. This plain
        // target takes the shader's sRGB values; blending happens after that encode, as on the web.
        uniformLocations.clear(); attributeLocations.clear()
        program = if (gles3) link(VERTEX_SHADER, FRAGMENT_SHADER) else link(legacyVertexShader(ANIMATION), LEGACY_FRAGMENT_SHADER)
        if (gles3) {
            shadowProgram = link(SHADOW_VERTEX_SHADER, SHADOW_FRAGMENT_SHADER)
            createShadowTarget()
        }
        android.util.Log.i("AIWorldRenderer", "World renderer initialized with OpenGL ES ${if (gles3) 3 else 2}")
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_CULL_FACE)
    }

    private fun createShadowTarget() {
        val names = IntArray(1)
        GLES30.glGenTextures(1, names, 0); shadowTexture = names[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadowTexture)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_DEPTH_COMPONENT24, 1024, 1024, 0, GLES30.GL_DEPTH_COMPONENT, GLES30.GL_UNSIGNED_INT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_COMPARE_MODE, GLES30.GL_COMPARE_REF_TO_TEXTURE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_COMPARE_FUNC, GLES30.GL_LEQUAL)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glGenFramebuffers(1, names, 0); shadowFrameBuffer = names[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, shadowFrameBuffer)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT, GLES30.GL_TEXTURE_2D, shadowTexture, 0)
        GLES30.glDrawBuffers(1, intArrayOf(GLES30.GL_NONE), 0)
        check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) { "Shadow framebuffer incomplete" }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun deleteMesh(mesh: GpuMesh) {
        mesh.parts.forEach { GLES30.glDeleteBuffers(2, intArrayOf(it.vertex, it.index), 0) }
    }

    private fun uploadPart(vertices: FloatArray, indices: java.nio.Buffer, count: Int): GpuPart {
        val names = IntArray(2)
        GLES30.glGenBuffers(2, names, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, names[0])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.size * 4, vertices.buffer(), GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, names[1])
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, count * if (gles3) 4 else 2, indices, GLES30.GL_STATIC_DRAW)
        return GpuPart(names[0], names[1], count)
    }

    private fun upload() {
        pending.forEach { (id, mesh) ->
            gpu.remove(id)?.let(::deleteMesh)
            val parts = if (gles3) {
                listOf(uploadPart(mesh.vertices, mesh.indices.buffer(), mesh.indices.size))
            } else {
                legacyMeshParts(mesh.vertices, mesh.indices).map { part ->
                    val buffer = ByteBuffer.allocateDirect(part.indices.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
                    buffer.put(part.indices).position(0)
                    uploadPart(part.vertices, buffer, part.indices.size)
                }
            }
            val stride = 16
            val count = mesh.vertices.size / stride
            val center = FloatArray(3)
            for (vertex in 0 until count) for (axis in 0..2) center[axis] += mesh.vertices[vertex * stride + axis]
            if (count > 0) for (axis in 0..2) center[axis] /= count
            var reach = 0f
            for (vertex in 0 until count) {
                val dx = mesh.vertices[vertex * stride] - center[0]
                val dy = mesh.vertices[vertex * stride + 1] - center[1]
                val dz = mesh.vertices[vertex * stride + 2] - center[2]
                reach = maxOf(reach, dx * dx + dy * dy + dz * dz)
            }
            gpu[id] = GpuMesh(parts, mesh.castShadow, mesh.receiveShadow, mesh.opacity, mesh.emissive, mesh.blend,
                mesh.depthWrite, mesh.depthTest, mesh.doubleSided, mesh.backSide, mesh.renderOrder, mesh.transparent, center, sqrt(reach))
                .apply { place(meshTransforms[id]) }
        }
        pending.clear()
    }

    private fun drawLoop() {
        if (!running) return
        if (!sceneValid) { handler.postDelayed(::drawLoop, 16); return }
        // A hosted frame supplies its own shader clock. The previous texture is still current
        // until another scene arrives, unless a resize, camera change or read-back needs a draw.
        if (!changed && armed.isEmpty()) {
            if (gpu.isEmpty()) { handler.postDelayed(::drawLoop, 100); return }
            if (drawOnDemand && sceneRenderTimeSeconds != null) {
                handler.postDelayed(::drawLoop, 16)
                return
            }
        }
        val began = if (timing) System.nanoTime() else 0L
        val uploads = pending.isNotEmpty()
        upload()
        val uploaded = if (timing) System.nanoTime() else 0L
        val now = sceneRenderTimeSeconds ?: (System.nanoTime() / 1_000_000_000.0).toFloat()
        val matrices = matrices()
        if (gles3 && sunCastsShadow) drawShadow(matrices.second, now)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
        // the hex as it stands, as three.js clears a default framebuffer in its output colour space
        GLES30.glClearColor(((background shr 16) and 255) / 255f, ((background shr 8) and 255) / 255f, (background and 255) / 255f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        GLES30.glUseProgram(program)
        uniformMatrix(program, "uMvp", matrices.first)
        uniformMatrix(program, "uLightMvp", matrices.second)
        GLES30.glUniform3fv(uniformAt(program, "uHero"), 1, hero, 0)
        GLES30.glUniform3fv(uniformAt(program, "uLook"), 1, matrices.third, 0)
        GLES30.glUniform1f(uniformAt(program, "uCutOn"), cutOn)
        GLES30.glUniform1f(uniformAt(program, "uTime"), now)
        GLES30.glUniform3fv(uniformAt(program, "uAmbient"), 1, ambientLight, 0)
        GLES30.glUniform3fv(uniformAt(program, "uSky"), 1, skyLight, 0)
        GLES30.glUniform3fv(uniformAt(program, "uGround"), 1, groundLight, 0)
        GLES30.glUniform4fv(uniformAt(program, "uSunDirections[0]"), DIRECTIONAL_LIGHTS, sunDirections, 0)
        GLES30.glUniform4fv(uniformAt(program, "uSunColours[0]"), DIRECTIONAL_LIGHTS, sunColours, 0)
        val pointCount = if (gles3) 16 else 4
        GLES30.glUniform4fv(uniformAt(program, "uPointPositions[0]"), pointCount, pointPositions, 0)
        GLES30.glUniform4fv(uniformAt(program, "uPointColours[0]"), pointCount, pointColours, 0)
        GLES30.glUniform3fv(uniformAt(program, "uCameraPos"), 1, sceneWorld?.copyOfRange(12, 15) ?: floatArrayOf(0f, 0f, 0f), 0)
        GLES30.glUniform3fv(uniformAt(program, "uFogColour"), 1, fogColour, 0)
        GLES30.glUniform2fv(uniformAt(program, "uFogRange"), 1, fogRange, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadowTexture)
        GLES30.glUniform1i(uniformAt(program, "uShadow"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, coastTexture)
        GLES30.glUniform1i(uniformAt(program, "uCoast"), 1)
        GLES30.glUniform4fv(uniformAt(program, "uCoastArea"), 1, coastArea, 0)
        drawMeshes(program, false, matrices.first)
        if (armed.isNotEmpty()) {
            val shot = runCatching { readBack() }
            // whichever of this thread and disposal takes a reply off the list is the one that answers it
            for (reply in armed) if (snapshots.remove(reply)) reply(shot)
            armed.clear()
        }
        // the draw is the calls this thread makes, then the swap, which waits for the GPU to finish
        val issued = if (timing) System.nanoTime() else 0L
        val swapped = EGL14.eglSwapBuffers(display, eglSurface)
        changed = !swapped
        if (timing && swapped && gpu.isNotEmpty()) recordDraw(began, uploaded, issued, uploads)
        handler.postDelayed(::drawLoop, 16)
    }

    private var drawnMeshes = 0
    private var offeredMeshes = 0

    private fun recordDraw(began: Long, uploaded: Long, issued: Long, uploads: Boolean) {
        val done = System.nanoTime()
        val generation = sceneGeneration.last
        if (generation > lastSwappedGeneration) {
            val spacingMs = if (lastSceneSwapAt == 0L) 0L else (done - lastSceneSwapAt) / 1_000_000L
            android.util.Log.i("AIWorldRenderer",
                "TV_SCENE_SWAP generation=$generation interval=${spacingMs}ms")
            lastSwappedGeneration = generation
            lastSceneSwapAt = done
        }
        if (reportAt == 0L) reportAt = began
        if (uploads) uploadTimes.add(uploaded - began)
        drawTimes.add(done - uploaded)
        issueTimes.add(issued - uploaded)
        swapTimes.add(done - issued)
        val ms = (done - reportAt) / 1_000_000L
        if (ms < 5000) return
        fun summary(times: MutableList<Long>): String {
            if (times.isEmpty()) return "-"
            times.sort()
            val median = times[times.size / 2] / 1_000_000L
            val p95 = times[(times.size * 95 + 99) / 100 - 1] / 1_000_000L
            return "${times.size}x/${median}ms/${p95}ms"
        }
        android.util.Log.i("AIWorldRenderer",
            "TV_PIPELINE gl ${viewportWidth}x${viewportHeight} ${ms}ms draw=${summary(drawTimes)} issue=${summary(issueTimes)} swap=${summary(swapTimes)} upload=${summary(uploadTimes)} meshes=$drawnMeshes/$offeredMeshes")
        reportAt = done
        drawTimes.clear()
        uploadTimes.clear()
        issueTimes.clear()
        swapTimes.clear()
    }

    /**
     * The colour buffer just drawn, RGBA8 with the top row first, which is how Dart reads it. Alpha
     * is kept as drawn: Flutter composites this texture over the app, so a pixel that is not opaque
     * is the app showing through the world, and the comparison has to be able to see that.
     */
    private fun readBack(): Map<String, Any> {
        val width = viewportWidth
        val height = viewportHeight
        val row = width * 4
        val pixels = ByteBuffer.allocateDirect(row * height).order(ByteOrder.nativeOrder())
        // whatever an earlier call left behind is not this read's failure
        for (stale in 0 until 16) if (GLES30.glGetError() == GLES30.GL_NO_ERROR) break
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
        val error = GLES30.glGetError()
        check(error == GLES30.GL_NO_ERROR) { "glReadPixels failed with $error" }
        // GL counts rows from the bottom
        val rgba = ByteArray(row * height)
        for (y in 0 until height) {
            pixels.position((height - 1 - y) * row)
            pixels.get(rgba, y * row, row)
        }
        return mapOf("width" to width, "height" to height, "rgba" to rgba)
    }

    private fun drawShadow(lightMvp: FloatArray, time: Float) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, shadowFrameBuffer)
        GLES30.glViewport(0, 0, 1024, 1024)
        GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT)
        GLES30.glUseProgram(shadowProgram)
        uniformMatrix(shadowProgram, "uMvp", lightMvp)
        GLES30.glUniform1f(uniformAt(shadowProgram, "uTime"), time)
        drawMeshes(shadowProgram, true, null)
    }

    /** Draws the meshes; with [view], only those whose bounds reach into that clip volume. */
    private fun drawMeshes(activeProgram: Int, shadow: Boolean, view: FloatArray?) {
        val camera = sceneWorld?.copyOfRange(12, 15) ?: target
        val all = sceneMeshOrder?.mapNotNull { gpu[it] } ?: gpu.values.toList()
        val meshes = if (view == null) all else all.filter { it.inView(view) }
        if (timing && !shadow) { drawnMeshes = meshes.size; offeredMeshes = all.size }
        val ordered = meshes.sortedWith(compareBy<GpuMesh> { it.renderOrder }
            .thenBy { if (it.transparent) 1 else 0 }
            .thenBy { mesh ->
                val dx = mesh.center[0] - camera[0]; val dy = mesh.center[1] - camera[1]; val dz = mesh.center[2] - camera[2]
                val distance = dx * dx + dy * dy + dz * dz
                if (mesh.transparent) -distance else distance
            })
        val useModelLocation = if (gles3) -1 else uniformAt(activeProgram, "uUseModel")
        val modelLocation = if (gles3) -1 else uniformAt(activeProgram, "uModel")
        val normalLocation = if (gles3) -1 else uniformAt(activeProgram, "uModelNormal")
        val tintLocation = if (gles3) -1 else uniformAt(activeProgram, "uTint")
        var previousTransform: MeshTransform? = null
        var firstModel = true
        // the state the last mesh left, so a mesh that wants the same costs no call
        var depthWrite: Boolean? = null; var depthTest: Boolean? = null; var cull = -1; var blend: String? = null
        var opacity = Float.NaN; var receive = Float.NaN; var doubleSided = Float.NaN; var emissive: FloatArray? = null
        fun cullFor(mesh: GpuMesh) {
            val wanted = if (mesh.doubleSided) 0 else if (mesh.backSide) 2 else 1
            if (wanted == cull) return
            if (wanted == 0) GLES30.glDisable(GLES30.GL_CULL_FACE) else {
                if (cull <= 0) GLES30.glEnable(GLES30.GL_CULL_FACE)
                GLES30.glCullFace(if (wanted == 2) GLES30.GL_FRONT else GLES30.GL_BACK)
            }
            cull = wanted
        }
        val opacityLocation = uniformAt(activeProgram, "uOpacity")
        val emissiveLocation = uniformAt(activeProgram, "uEmissive")
        val receiveLocation = uniformAt(activeProgram, "uReceiveShadow")
        val doubleSidedLocation = uniformAt(activeProgram, "uDoubleSided")
        // the vertex layout's attributes, enabled once for the whole pass
        val layout = intArrayOf(attributeAt(activeProgram, "aPosition"), attributeAt(activeProgram, "aNormal"),
            attributeAt(activeProgram, "aColor"), attributeAt(activeProgram, "aMaterial"), attributeAt(activeProgram, "aJoint"),
            attributeAt(activeProgram, "aPivot"), attributeAt(activeProgram, "aFlow"), attributeAt(activeProgram, "aSea"))
        for (location in layout) if (location >= 0) GLES30.glEnableVertexAttribArray(location)
        // a placement, as the legacy shader takes it: null is geometry already in the world
        fun placeModel(transform: MeshTransform?) {
            if (!firstModel && transform === previousTransform) return
            GLES30.glUniform1i(useModelLocation, if (transform == null) 0 else 1)
            if (transform != null) {
                GLES30.glUniformMatrix4fv(modelLocation, 1, false, transform.world, 0)
                GLES30.glUniformMatrix3fv(normalLocation, 1, false, transform.normal, 0)
            }
            GLES30.glUniform3fv(tintLocation, 1, transform?.tint ?: MeshTransform.WHITE, 0)
            GLES30.glFrontFace(if (transform?.mirrored == true) GLES30.GL_CW else GLES30.GL_CCW)
            previousTransform = transform
            firstModel = false
        }
        ordered.forEach { mesh ->
            if (shadow && !mesh.castShadow) return@forEach
            cullFor(mesh)
            if (!shadow) {
                if (depthWrite != mesh.depthWrite) { GLES30.glDepthMask(mesh.depthWrite); depthWrite = mesh.depthWrite }
                if (depthTest != mesh.depthTest) {
                    if (mesh.depthTest) GLES30.glEnable(GLES30.GL_DEPTH_TEST) else GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                    depthTest = mesh.depthTest
                }
                if (blend == mesh.blend) Unit else if (mesh.blend == "opaque") { GLES30.glDisable(GLES30.GL_BLEND); blend = mesh.blend } else {
                    blend = mesh.blend
                    GLES30.glEnable(GLES30.GL_BLEND)
                    // colour as three.js blends it; alpha as Metal does, so the world stays opaque
                    // where water and glass are drawn and Flutter does not show the app through them
                    GLES30.glBlendFuncSeparate(GLES30.GL_SRC_ALPHA,
                        if (mesh.blend == "additive") GLES30.GL_ONE else GLES30.GL_ONE_MINUS_SRC_ALPHA,
                        GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                }
                if (opacity != mesh.opacity) { GLES30.glUniform1f(opacityLocation, mesh.opacity); opacity = mesh.opacity }
                if (emissive == null || !emissive.contentEquals(mesh.emissive)) {
                    GLES30.glUniform3fv(emissiveLocation, 1, mesh.emissive, 0); emissive = mesh.emissive
                }
                val receives = if (mesh.receiveShadow && sunCastsShadow) 1f else 0f
                if (receive != receives) { GLES30.glUniform1f(receiveLocation, receives); receive = receives }
                val sided = if (mesh.doubleSided) 1f else 0f
                if (doubleSided != sided) { GLES30.glUniform1f(doubleSidedLocation, sided); doubleSided = sided }
            }
            mesh.parts.forEach { part ->
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, part.vertex)
                GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, part.index)
                val stride = 16 * 4
                for (i in layout.indices) {
                    if (layout[i] >= 0) GLES30.glVertexAttribPointer(layout[i], LAYOUT_SIZES[i], GLES30.GL_FLOAT, false, stride, LAYOUT_OFFSETS[i])
                }
                val placements = if (shadow || gles3) null else mesh.transforms
                if (placements.isNullOrEmpty()) {
                    if (!shadow && !gles3) placeModel(null)
                    GLES30.glDrawElements(GLES30.GL_TRIANGLES, part.count, if (gles3) GLES30.GL_UNSIGNED_INT else GLES30.GL_UNSIGNED_SHORT, 0)
                } else for (placement in placements) {
                    // a retained instanced node draws its one copy of the geometry once per instance
                    placeModel(placement)
                    GLES30.glDrawElements(GLES30.GL_TRIANGLES, part.count, GLES30.GL_UNSIGNED_SHORT, 0)
                }
            }
        }
        if (!shadow) { GLES30.glDepthMask(true); GLES30.glDisable(GLES30.GL_BLEND); GLES30.glEnable(GLES30.GL_DEPTH_TEST) }
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        if (!gles3) GLES30.glFrontFace(GLES30.GL_CCW)
        GLES30.glCullFace(GLES30.GL_BACK)
    }

    private companion object {
        /** The vertex layout: position, normal, colour, material, joint, pivot, flow, sea; sixteen floats. */
        val LAYOUT_SIZES = intArrayOf(3, 3, 3, 1, 1, 3, 1, 1)
        val LAYOUT_OFFSETS = intArrayOf(0, 3 * 4, 6 * 4, 9 * 4, 10 * 4, 11 * 4, 14 * 4, 15 * 4)
    }

    private fun matrices(): Triple<FloatArray, FloatArray, FloatArray> {
        val cp = cos(pitch)
        val eyeDistance = zoom * 1.35f
        val eye = floatArrayOf(target[0] + cos(yaw) * cp * eyeDistance, target[1] + sin(pitch) * eyeDistance, target[2] + sin(yaw) * cp * eyeDistance)
        val view = FloatArray(16); Matrix.setLookAtM(view, 0, eye[0], eye[1], eye[2], target[0], target[1], target[2], 0f, 1f, 0f)
        val projection = FloatArray(16); val aspect = viewportWidth.toFloat() / viewportHeight
        Matrix.orthoM(projection, 0, -zoom * aspect / 2, zoom * aspect / 2, -zoom / 2, zoom / 2, .1f, 300f)
        val mvp = FloatArray(16); Matrix.multiplyMM(mvp, 0, projection, 0, view, 0)
        val lightView = FloatArray(16); val lightProjection = FloatArray(16)
        val sunCamera = shadowCamera
        if (sunCamera != null) {
            // three.js's DirectionalLightShadow: at the light, looking at its target, through the box the web fitted (#512)
            Matrix.setLookAtM(lightView, 0, sunCamera.eye[0], sunCamera.eye[1], sunCamera.eye[2],
                sunCamera.target[0], sunCamera.target[1], sunCamera.target[2], 0f, 1f, 0f)
            Matrix.orthoM(lightProjection, 0, sunCamera.left, sunCamera.right, sunCamera.bottom, sunCamera.top, sunCamera.near, sunCamera.far)
        } else {
            // a frame that sends no box, or the native camera: a fixed window around what the camera looks at
            Matrix.setLookAtM(lightView, 0,
                target[0]+lightDirection[0]*64, target[1]+lightDirection[1]*64, target[2]+lightDirection[2]*64,
                target[0], target[1], target[2], 0f,1f,0f)
            Matrix.orthoM(lightProjection,0,-32f,32f,-32f,32f,.1f,120f)
        }
        val lightMvp = FloatArray(16); Matrix.multiplyMM(lightMvp,0,lightProjection,0,lightView,0)
        val look = floatArrayOf(target[0]-eye[0], target[1]-eye[1], target[2]-eye[2]); val length = kotlin.math.sqrt(look.sumOf { (it*it).toDouble() }).toFloat()
        for(i in look.indices) look[i] /= length
        val frameProjection = sceneProjection; val frameWorld = sceneWorld
        if (frameProjection != null && frameWorld != null) {
            val inverse = FloatArray(16)
            check(Matrix.invertM(inverse, 0, frameWorld, 0)) { "scene camera matrix is singular" }
            Matrix.multiplyMM(mvp, 0, frameProjection, 0, inverse, 0)
            look[0] = -frameWorld[8]; look[1] = -frameWorld[9]; look[2] = -frameWorld[10]
        }
        return Triple(mvp, lightMvp, look)
    }

    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        running = false
        handler.removeCallbacksAndMessages(null)
        val gone = Result.failure<Map<String, Any>>(IllegalStateException("renderer disposed before the frame was drawn"))
        while (true) (snapshots.poll() ?: break)(gone)
        val done = CountDownLatch(1)
        val cleanupPosted = thread.isAlive && handler.post {
            try { releaseGl() } finally { done.countDown() }
        }
        if (cleanupPosted) done.await(DISPOSAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        thread.quitSafely()
        surface.release()
        entry.release()
    }

    private fun releaseGl() {
        if (!glReleased.compareAndSet(false, true)) return
        val hasDisplay = display != EGL14.EGL_NO_DISPLAY
        val hasContext = context != EGL14.EGL_NO_CONTEXT
        val hasSurface = eglSurface != EGL14.EGL_NO_SURFACE
        if (hasDisplay && hasContext && hasSurface) {
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
            gpu.values.forEach(::deleteMesh)
            if (program != 0) GLES30.glDeleteProgram(program)
            if (shadowProgram != 0) GLES30.glDeleteProgram(shadowProgram)
            if (shadowTexture != 0) GLES30.glDeleteTextures(1, intArrayOf(shadowTexture), 0)
            if (shadowFrameBuffer != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(shadowFrameBuffer), 0)
            if (coastTexture != 0) GLES30.glDeleteTextures(1, intArrayOf(coastTexture), 0)
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        }
        if (hasDisplay && hasSurface) EGL14.eglDestroySurface(display, eglSurface)
        if (hasDisplay && hasContext) EGL14.eglDestroyContext(display, context)
        if (hasDisplay) EGL14.eglTerminate(display)
        gpu.clear()
        uniformLocations.clear(); attributeLocations.clear()
        program = 0; shadowProgram = 0; shadowTexture = 0; shadowFrameBuffer = 0; coastTexture = 0
        display = EGL14.EGL_NO_DISPLAY; context = EGL14.EGL_NO_CONTEXT; eglSurface = EGL14.EGL_NO_SURFACE
    }

    private fun link(vertexSource: String, fragmentSource: String): Int {
        fun compile(kind: Int, source: String): Int {
            val shader = GLES30.glCreateShader(kind); GLES30.glShaderSource(shader, source); GLES30.glCompileShader(shader)
            val ok = IntArray(1); GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val message = GLES30.glGetShaderInfoLog(shader)
                GLES30.glDeleteShader(shader)
                error(message)
            }
            return shader
        }
        var vertex = 0
        var fragment = 0
        var linked = 0
        var complete = false
        try {
            vertex = compile(GLES30.GL_VERTEX_SHADER, vertexSource)
            fragment = compile(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
            linked = GLES30.glCreateProgram()
            GLES30.glAttachShader(linked, vertex); GLES30.glAttachShader(linked, fragment); GLES30.glLinkProgram(linked)
            val ok = IntArray(1); GLES30.glGetProgramiv(linked, GLES30.GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { GLES30.glGetProgramInfoLog(linked) }
            complete = true
            return linked
        } finally {
            if (vertex != 0) GLES30.glDeleteShader(vertex)
            if (fragment != 0) GLES30.glDeleteShader(fragment)
            if (!complete && linked != 0) GLES30.glDeleteProgram(linked)
        }
    }
    private fun uniformMatrix(program: Int, name: String, matrix: FloatArray) = GLES30.glUniformMatrix4fv(uniformAt(program, name), 1, false, matrix, 0)
}

private const val STARTUP_TIMEOUT_MS = 5_000L
/** How many directional lights the shader adds up; FRAGMENT_SHADER's arrays and loop are this long. */
private const val DIRECTIONAL_LIGHTS = 4
/** Floats per packed placement, as `NativeWorldRenderer.placementFloats`: matrix, normal matrix, mirror flag, tint. */
private const val PLACEMENT_FLOATS = 29
private const val DISPOSAL_TIMEOUT_MS = 250L

private fun FloatArray.buffer(): FloatBuffer = ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(this@buffer); position(0) }
private fun IntArray.buffer(): IntBuffer = ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asIntBuffer().apply { put(this@buffer); position(0) }

private const val ANIMATION = """
vec3 animate(vec3 p, float joint, vec3 pivot, float time) {
  if (joint < 0.5) return p;
  float side = (joint == 1.0 || joint == 3.0 || joint == 7.0) ? 1.0 : -1.0;
  float angle = sin(time * 5.0) * 0.48 * side;
  if (joint == 6.0) angle = sin(time * 0.7) * 0.10;
  if (joint == 7.0 || joint == 8.0) angle = sin(time * 7.0) * 0.35 * side;
  vec3 q = p - pivot;
  float c = cos(angle), s = sin(angle);
  if (joint == 7.0 || joint == 8.0) q.yz = mat2(c,-s,s,c) * q.yz;
  else q.xy = mat2(c,-s,s,c) * q.xy;
  return q + pivot;
}
"""
private const val VERTEX_SHADER = """#version 300 es
precision highp float;
in vec3 aPosition; in vec3 aNormal; in vec3 aColor; in float aMaterial; in float aJoint; in vec3 aPivot; in float aFlow; in float aSea;
uniform mat4 uMvp; uniform mat4 uLightMvp; uniform float uTime;
out vec3 vWorld; out vec3 vNormal; out vec3 vColor; out vec4 vShadow; out float vMaterial; out float vFlow; out float vSea;
$ANIMATION
void main(){ vec3 p=animate(aPosition,aJoint,aPivot,uTime); vWorld=p; vNormal=aNormal; vColor=aColor; vMaterial=aMaterial; vFlow=aFlow; vSea=aSea; vShadow=uLightMvp*vec4(p,1); gl_Position=uMvp*vec4(p,1); }
"""
private const val FRAGMENT_SHADER = """#version 300 es
precision highp float;
in vec3 vWorld; in vec3 vNormal; in vec3 vColor; in vec4 vShadow; in float vMaterial; in float vFlow; in float vSea;
uniform highp sampler2DShadow uShadow; uniform vec3 uHero; uniform vec3 uLook; uniform float uCutOn; uniform float uTime; uniform float uOpacity; uniform float uReceiveShadow; uniform float uDoubleSided;
uniform vec3 uAmbient; uniform vec3 uSky; uniform vec3 uGround; uniform vec4 uSunDirections[4]; uniform vec4 uSunColours[4]; uniform vec4 uPointPositions[16]; uniform vec4 uPointColours[16];
uniform vec3 uCameraPos; uniform vec3 uFogColour; uniform vec2 uFogRange;
uniform vec3 uEmissive;
uniform sampler2D uCoast; uniform vec4 uCoastArea;
out vec4 color;
const float RECIPROCAL_PI=0.3183098861837907;
// src/render/scene.ts keeps three.js's NoToneMapping and sRGB output: encode once after lighting.
vec3 encodeSrgb(vec3 c){return mix(pow(c,vec3(0.41666))*1.055-vec3(0.055),c*12.92,lessThanEqual(c,vec3(0.0031308)));}
#define saturate(a) clamp(a,0.0,1.0)
float pow2(float x){return x*x;}
float pow4(float x){float x2=x*x;return x2*x2;}
// three.js r185's getDistanceAttenuation (lights_pars_begin): d^-decay, windowed to nothing at the
// cutoff when there is one. src/render/interior.ts sets intensity 14 and decay 1.4, with no legacy pi.
float attenuation(float d,float cutoff,float decay){
  float f=1.0/max(pow(d,decay),0.01);
  if(cutoff>0.0){f*=pow2(saturate(1.0-pow4(d/cutoff)));}
  return f;
}
vec3 BRDF_Lambert(vec3 diffuseColor){return RECIPROCAL_PI*diffuseColor;}
// RE_Direct_Lambert: attenuation/shadow first, then clamped cosine, then albedo/pi for each light.
vec3 lambertDirect(vec3 lightColour,vec3 lightDirection,vec3 normal,vec3 diffuseColor){
  float dotNL=saturate(dot(normal,lightDirection));
  vec3 irradiance=dotNL*lightColour;
  return irradiance*BRDF_Lambert(diffuseColor);
}
float hash(vec2 p){return fract(sin(dot(floor(p),vec2(12.9898,78.233)))*43758.5453);}
// Kept formula-for-formula with src/render/water.ts by android-water.test.ts.
const float PI2 = 6.283185307179586;
float shoreAt(vec2 w) {
  if (uCoastArea.z <= 0.0) return uCoastArea.w;
  vec2 uv = (w - uCoastArea.xy) * uCoastArea.z;
  float inside = step(0.0, uv.x) * step(uv.x, 1.0) * step(0.0, uv.y) * step(uv.y, 1.0);
  float d = texture(uCoast, clamp(uv, 0.0, 1.0)).r * uCoastArea.w;
  return mix(uCoastArea.w, d, inside);
}
float rippleAt(vec2 w, float t) {
  return sin(dot(w, vec2(0.77, 0.64)) * 1.9 + t * 1.3) * 0.5
    + sin(dot(w, vec2(-0.6, 0.8)) * 2.7 - t * 0.9) * 0.3;
}
float waveAt(vec2 w, float d, float t) {
  float shoreward = sqrt(max(d, 0.0)) * 2.200;
  float refract = 1.0 - smoothstep(uCoastArea.w * 0.4, uCoastArea.w * 0.95, d);
  float p1 = mix(dot(w, vec2(0.80, 0.60)) / 23.0, shoreward, refract);
  float p2 = mix(dot(w, vec2(-0.55, 0.84)) / 16.0, shoreward * 0.61, refract);
  float wob = sin(w.x * 0.021 + t * 0.11) + sin(w.y * 0.017 - t * 0.09);
  float a = sin((p1 + t * 0.30) * PI2 + wob * 0.9);
  float b = sin((p2 + t * 0.19) * PI2 + wob * 1.5 + 2.1);
  float swell = a * 0.62 + b * 0.38;
  float shoal = smoothstep(0.0, 2.6, d) * mix(2.4, 1.0, smoothstep(0.0, 34.0, d));
  return swell * shoal;
}
float shadow(){vec3 q=vShadow.xyz/vShadow.w*.5+.5;if(any(lessThan(q,vec3(0)))||any(greaterThan(q,vec3(1))))return 1.0;float s=0.0;for(int y=-1;y<=1;y++)for(int x=-1;x<=1;x++)s+=texture(uShadow,vec3(q.xy+vec2(x,y)/1024.0,q.z-.002));return s/9.0;}
void main(){if(uCutOn>.5&&vMaterial>.5&&vMaterial<1.5&&vWorld.y>uHero.y+1.0){vec3 d=vWorld-uHero;float along=dot(d,uLook);float across=length(d-along*uLook);float front=clamp((-along-1.2)/4.0,0.0,1.0);if(front>0.0){float hole=5.5*front;float edge=smoothstep(hole-2.5,hole,across);if(edge<hash(gl_FragCoord.xy))discard;}}
// three.js r185's normal_fragment_begin: a double-sided material's back face is lit with its normal turned round (faceDirection)
vec3 n=normalize(vNormal);if(uDoubleSided>0.5&&!gl_FrontFacing)n=-n;vec3 albedo=vColor;float opacity=uOpacity;
// foam whitens the water's own colour before any light reaches it, as the web's water does at color_fragment (src/render/water.ts)
if(vMaterial>1.5&&vMaterial<2.5){
  float t = uTime;
  vec2 alongX = vec2(1.10, 0.0);
  vec2 alongZ = vec2(0.0, 1.10);
  float gShore = mix(uCoastArea.w, shoreAt(vWorld.xz), vSea);
  float h0 = mix(rippleAt(vWorld.xz, t), waveAt(vWorld.xz, gShore, t), vSea);
  float hx = mix(rippleAt(vWorld.xz + alongX, t),
    waveAt(vWorld.xz + alongX, shoreAt(vWorld.xz + alongX), t), vSea);
  float hz = mix(rippleAt(vWorld.xz + alongZ, t),
    waveAt(vWorld.xz + alongZ, shoreAt(vWorld.xz + alongZ), t), vSea);
  vec3 gWave = normalize(vec3((h0 - hx) * 0.045, 1.10, (h0 - hz) * 0.045));
  float deep = smoothstep(1.5, uCoastArea.w * 0.45, gShore);
  albedo *= mix(vec3(0.72, 1.18, 1.06), vec3(0.86, 0.94, 1.10), deep);
  opacity = mix(0.60, 0.88, deep);
  float breaker = smoothstep(1.6, 2.3, h0) * smoothstep(14.0, 2.0, gShore);
  float wash = 1.0 - smoothstep(0.0, 1.1 + h0 * 0.55, gShore);
  float glint = smoothstep(1.0, 1.7, h0) * 0.09;
  float foam = clamp(breaker * 0.45 + wash * 0.7 + glint, 0.0, 1.0) * vSea;
  float fall = fract(vWorld.y * 1.6 - t * 1.8 + sin((vWorld.x + vWorld.z) * 2.0) * 0.2);
  float streak = smoothstep(0.55, 0.7, fall) * (1.0 - smoothstep(0.85, 1.0, fall));
  float white = mix(foam, 0.35 + streak * 0.6, vFlow);
  albedo=mix(albedo,vec3(.95,.98,1.0),white);
  opacity = mix(mix(opacity, 0.94, foam), 0.9, vFlow);
  // World-space wave and geometry normals share the lighting space; match three's faceDirection.
  n = normalize(mix(gWave, n, vFlow)) * (gl_FrontFacing ? 1.0 : -1.0);
}
// three.js r185's lights_fragment_begin: ambient and hemisphere are the indirect term and take no shadow
vec3 lit=uAmbient+mix(uGround,uSky,n.y*.5+.5);
// every directional light; the shadow-casting one is multiplied by its shadow, getShadow at shadowIntensity 1
float shade=mix(1.0,shadow(),uReceiveShadow);
// lights_fragment_begin visits point lights before directional lights; meshlambert adds indirect
// and emissive afterwards. Keep that order instead of multiplying one sum of all light by albedo/pi.
vec3 directDiffuse=vec3(0.0);
for(int i=0;i<16;i++){vec4 p=uPointPositions[i];vec4 q=uPointColours[i];if(all(equal(q.rgb,vec3(0.0))))continue;vec3 l=p.xyz-vWorld;vec3 lightColour=q.rgb*attenuation(length(l),p.w,q.w);directDiffuse+=lambertDirect(lightColour,normalize(l),n,albedo);}
for(int i=0;i<4;i++){vec4 d=uSunDirections[i];vec4 s=uSunColours[i];if(all(equal(s.rgb,vec3(0.0))))continue;vec3 lightColour=s.rgb*(s.w>.5?shade:1.0);directDiffuse+=lambertDirect(lightColour,d.xyz,n,albedo);}
vec3 indirectDiffuse=lit*BRDF_Lambert(albedo);
vec3 c=vMaterial>2.5?albedo:directDiffuse+indirectDiffuse+uEmissive;
c=encodeSrgb(c);if(uFogRange.y>uFogRange.x)c=mix(c,uFogColour,smoothstep(uFogRange.x,uFogRange.y,dot(vWorld-uCameraPos,uLook)));color=vec4(c,opacity);}
"""
private const val SHADOW_VERTEX_SHADER = """#version 300 es
precision highp float; in vec3 aPosition; in float aJoint; in vec3 aPivot; uniform mat4 uMvp; uniform float uTime;
$ANIMATION
void main(){gl_Position=uMvp*vec4(animate(aPosition,aJoint,aPivot,uTime),1);}
"""
private const val SHADOW_FRAGMENT_SHADER = """#version 300 es
precision highp float; void main(){}
"""
