package world.ai.ai_world_flutter

import org.junit.Assert.assertEquals
import org.junit.Test

class LegacyGlTest {
    @Test fun retainsUnsignedShortIndices() {
        val source = FloatArray(65536 * 16)
        val part = legacyMeshParts(source, intArrayOf(0, 32768, 65535)).single()
        assertEquals(listOf(0, 32768, 65535), part.indices.map { it.toInt() and 65535 })
    }

    @Test fun remapsEveryTriangleAcrossTheIndexLimit() {
        val vertices = FloatArray(65538 * 16)
        for (i in 0 until 65538) vertices[i * 16] = i.toFloat()
        val indices = IntArray(65538) { it }
        val parts = legacyMeshParts(vertices, indices)
        assertEquals(2, parts.size)
        assertEquals(indices.toList(), parts.flatMap { part ->
            part.indices.map { part.vertices[(it.toInt() and 65535) * 16].toInt() }
        })
    }
}
