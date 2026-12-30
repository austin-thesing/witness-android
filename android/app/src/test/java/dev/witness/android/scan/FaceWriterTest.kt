package dev.witness.android.scan

import com.google.ar.core.AugmentedFace
import com.google.ar.core.Pose
import com.google.ar.core.TrackingState
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

class FaceWriterTest {
    @get:Rule val directory = TemporaryFolder()
    private val folder get() = directory.root.resolve("face")
    private fun info() = JSONObject(folder.resolve("info.json").readText())
    private fun data(name: String) = ByteBuffer.wrap(folder.resolve(name).readBytes()).order(ByteOrder.LITTLE_ENDIAN)

    private class TestFace : AugmentedFace() {
        var state = TrackingState.TRACKING
        val xyz = FloatBuffer.wrap(floatArrayOf(1f, 2f, 3f, 0f, 0f, 0f, 1f, 0f, 0f))
        val uv = FloatBuffer.wrap(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f))
        val triangles = ShortBuffer.wrap(shortArrayOf(0, 1, 2))
        override fun getTrackingState() = state
        override fun getMeshVertices() = xyz
        override fun getMeshTextureCoordinates() = uv
        override fun getMeshTriangleIndices() = triangles
        override fun getCenterPose() = Pose(floatArrayOf(1f, 2f, -5f), floatArrayOf(0f, 0f, 1f, 0f))
    }

    @Test fun transformsFaceLocalVerticesAndCopiesNativeBuffersBeforeNextUpdate() {
        val writer = FaceWriter(directory.root)
        val face = TestFace()
        writer.capture(face, 1_000_000_000)
        face.xyz.put(0, 4f)
        face.uv.put(0, 0.5f)
        face.triangles.put(0, 2)
        writer.capture(face, 1_500_000_000)
        assertTrue(writer.finish().isEmpty())
        assertEquals(2, writer.count)
        assertEquals(0, face.xyz.position())
        assertEquals(3, info().getInt("vertex_count"))
        assertEquals(1, info().getInt("triangle_count"))
        val vertices = data("vertices.bin")
        assertEquals(72, vertices.remaining())
        assertArrayEquals(floatArrayOf(0f, 0f, -2f), FloatArray(3) { vertices.float }, 0f)
        assertEquals(-3f, vertices.getFloat(36), 0f)
        val uv = data("uv.bin")
        assertEquals(24, uv.remaining())
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), FloatArray(6) { uv.float }, 0f)
        val triangles = data("triangles.bin")
        assertArrayEquals(shortArrayOf(0, 1, 2), ShortArray(3) { triangles.short })
        val rows = folder.resolve("frames.csv").readLines()
        assertEquals(3, rows.size)
        assertEquals(listOf("1", "1.5", "36", "36"), rows[2].split(',').take(4))
        assertEquals(listOf("1.0", "2.0", "-5.0", "1.0"), rows[2].split(',').takeLast(4))
    }

    @Test fun missingOrInvalidGeometryLeavesGapsAndCanRecover() {
        val writer = FaceWriter(directory.root)
        val face = TestFace()
        writer.capture(null, 1_000_000_000)
        face.state = TrackingState.PAUSED
        writer.capture(face, 2_000_000_000)
        face.state = TrackingState.TRACKING
        face.triangles.put(2, -1)
        writer.capture(face, 3_000_000_000)
        face.triangles.put(2, 2)
        writer.capture(face, 4_000_000_000)
        face.xyz.put(1, Float.NaN)
        writer.capture(face, 5_000_000_000)
        face.xyz.put(1, 2f)
        writer.capture(face, 6_000_000_000)
        assertTrue(writer.finish().isNotEmpty())
        assertEquals(2, info().getInt("frames"))
        assertEquals(4, info().getInt("missing"))
        assertEquals(2, info().getInt("invalid"))
        val rows = folder.resolve("frames.csv").readLines().drop(1)
        assertEquals(listOf("3,4.0,0,36", "5,6.0,36,36"), rows.map { it.split(',').take(4).joinToString(",") })
    }

    @Test fun noFaceReportsMissingWithoutFabricatingVertices() {
        val writer = FaceWriter(directory.root)
        writer.capture(null, 1_000_000_000)
        assertTrue(writer.finish().single().contains("No face"))
        assertEquals(0, info().getInt("frames"))
        assertEquals(1, info().getInt("missing"))
        assertFalse(folder.resolve("vertices.bin").exists())
    }

    @Test fun fileFailureIsReportedWithoutThrowingIntoTheVideoRecorder() {
        folder.writeText("occupied")
        val writer = FaceWriter(directory.root)
        writer.capture(TestFace(), 1_000_000_000)
        assertTrue(writer.finish().any { it.contains("write failed") })
        assertEquals(0, writer.count)
        assertEquals("occupied", folder.readText())
    }
}
