package world.ai.ai_world_flutter

internal data class LegacyMeshPart(val vertices: FloatArray, val indices: ShortArray)

/** GLES 2 guarantees unsigned-short indices. Split only meshes whose indices exceed that range. */
internal fun legacyMeshParts(vertices: FloatArray, indices: IntArray): List<LegacyMeshPart> {
    val limit = 65536
    val stride = 16
    if (indices.all { it < limit }) {
        return listOf(LegacyMeshPart(vertices, ShortArray(indices.size) { indices[it].toShort() }))
    }
    val parts = mutableListOf<LegacyMeshPart>()
    val local = mutableMapOf<Int, Int>()
    val vertexData = FloatArray(limit * stride)
    val indexData = ShortArray(indices.size)
    var count = 0
    fun flush() {
        if (count == 0) return
        parts += LegacyMeshPart(vertexData.copyOf(local.size * stride), indexData.copyOf(count))
        local.clear()
        count = 0
    }

    for (triangle in indices.indices step 3) {
        // Leave room for a whole triangle, so its vertices always stay in the same draw.
        if (local.size > limit - 3) flush()
        for (corner in triangle until minOf(triangle + 3, indices.size)) {
            val source = indices[corner]
            val index = local.getOrPut(source) {
                local.size.also { vertices.copyInto(vertexData, it * stride, source * stride, (source + 1) * stride) }
            }
            indexData[count++] = index.toShort()
        }
    }
    flush()
    return parts
}

internal fun legacyVertexShader(animation: String) = """
precision highp float;
attribute vec3 aPosition, aNormal, aColor, aPivot;
attribute float aMaterial, aJoint;
uniform mat4 uMvp;
uniform bool uUseModel;
uniform mat4 uModel;
uniform mat3 uModelNormal;
uniform vec3 uTint;
uniform float uTime;
uniform vec3 uAmbient, uSky, uGround, uCameraPos;
uniform mediump vec3 uLook;
uniform vec4 uSunDirections[4], uSunColours[4], uPointPositions[4], uPointColours[4];
uniform vec2 uFogRange;
varying mediump vec3 vWorld, vFront, vBack;
varying mediump float vMaterial, vFog;
$animation
vec3 lit(vec3 n, vec3 p) {
    vec3 light = uAmbient + mix(uGround, uSky, n.y * 0.5 + 0.5);
    for (int i = 0; i < 4; ++i) {
        light += uSunColours[i].rgb * max(dot(n, uSunDirections[i].xyz), 0.0);
        vec3 delta = uPointPositions[i].xyz - p;
        float distance = max(length(delta), 0.01);
        float cutoff = uPointPositions[i].w;
        float attenuation = 1.0 / max(pow(distance, uPointColours[i].w), 0.01);
        if (cutoff > 0.0) {
            float ratio = distance / cutoff;
            float edge = max(1.0 - ratio * ratio * ratio * ratio, 0.0);
            attenuation *= edge * edge;
        }
        light += uPointColours[i].rgb * attenuation * max(dot(n, delta / distance), 0.0);
    }
    return aColor * uTint * light * 0.318309886;
}
void main() {
    vec3 p = animate(aPosition, aJoint, aPivot, uTime);
    vec3 n = aNormal;
    if (uUseModel) {
        p = (uModel * vec4(p, 1.0)).xyz;
        n = uModelNormal * n;
    }
    n = normalize(n);
    vWorld = p;
    vMaterial = aMaterial;
    vFront = aMaterial > 2.5 ? aColor * uTint : lit(n, p);
    vBack = aMaterial > 2.5 ? aColor * uTint : lit(-n, p);
    vFog = uFogRange.y > uFogRange.x
        ? smoothstep(uFogRange.x, uFogRange.y, dot(p - uCameraPos, uLook)) : 0.0;
    gl_Position = uMvp * vec4(p, 1.0);
}
"""

internal const val LEGACY_FRAGMENT_SHADER = """
precision mediump float;
varying vec3 vWorld, vFront, vBack;
varying float vMaterial, vFog;
uniform vec3 uHero, uEmissive, uFogColour;
uniform mediump vec3 uLook;
uniform float uCutOn, uOpacity, uDoubleSided;
void main() {
    if (uCutOn > 0.5 && vMaterial > 0.5 && vMaterial < 1.5 && vWorld.y > uHero.y + 1.0) {
        vec3 d = vWorld - uHero;
        float along = dot(d, uLook);
        float radius = 5.5 * clamp((-along - 1.2) / 4.0, 0.0, 1.0);
        if (radius > 0.0 && length(d - along * uLook) < radius) discard;
    }
    vec3 linear = (uDoubleSided > 0.5 && !gl_FrontFacing ? vBack : vFront) + uEmissive;
    vec3 srgb = max(1.055 * pow(max(linear, vec3(0.0)), vec3(0.416667)) - 0.055, 12.92 * min(linear, vec3(0.0031308)));
    gl_FragColor = vec4(mix(srgb, uFogColour, vFog), uOpacity);
}
"""
