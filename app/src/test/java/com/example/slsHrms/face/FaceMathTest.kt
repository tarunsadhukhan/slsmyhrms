package com.example.slsHrms.face

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/** The pure-math half of the live enrol/recognise pipeline. */
class FaceMathTest {

    @Test
    fun averageEmbeddings_isUnitLengthAndPointsBetweenSamples() {
        val a = FaceEngine.l2Normalise(floatArrayOf(1f, 0f, 0f))
        val b = FaceEngine.l2Normalise(floatArrayOf(0f, 1f, 0f))
        val avg = FaceEngine.averageEmbeddings(listOf(a, b))

        val norm = sqrt(avg.sumOf { (it * it).toDouble() })
        assertEquals(1.0, norm, 1e-5)
        // Equidistant from both samples, closer to each than they are to each other.
        assertEquals(FaceEngine.cosine(avg, a), FaceEngine.cosine(avg, b), 1e-5f)
        assertTrue(FaceEngine.cosine(avg, a) > FaceEngine.cosine(a, b))
    }

    @Test
    fun cosine_ofIdenticalVectorsIsOne() {
        val v = FaceEngine.l2Normalise(floatArrayOf(0.3f, -0.4f, 0.5f))
        assertEquals(1f, FaceEngine.cosine(v, v), 1e-5f)
    }
}
