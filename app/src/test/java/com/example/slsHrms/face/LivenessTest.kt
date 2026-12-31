package com.example.slsHrms.face

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The gate that keeps a held-up photo off the clock. */
class LivenessTest {

    private fun Liveness.eyes(open: Float, id: Int = 1) = update(id, open, open)

    @Test
    fun aStillPhotoNeverBlinks() {
        val gate = Liveness()
        // A photo: eyes open, forever.
        repeat(50) { assertFalse(gate.eyes(0.99f)) }
        assertFalse(gate.isAlive())
    }

    @Test
    fun blinkNeedsShutThenOpenAgain() {
        val gate = Liveness()
        assertFalse(gate.eyes(0.95f))
        assertFalse("eyes shut alone is not a blink yet", gate.eyes(0.05f))
        assertTrue(gate.eyes(0.95f))
        assertTrue("stays open while the same face is tracked", gate.eyes(0.95f))
    }

    @Test
    fun halfLiddedFramesAreNeitherShutNorOpen() {
        val gate = Liveness()
        repeat(20) { assertFalse(gate.eyes(0.5f)) }
    }

    @Test
    fun aDifferentFaceHasToBlinkForItself() {
        val gate = Liveness()
        gate.eyes(0.95f); gate.eyes(0.05f)
        assertTrue(gate.eyes(0.95f))
        // Person swaps out (new tracking id) and holds up a phone.
        assertFalse(gate.eyes(0.95f, id = 2))
        assertFalse(gate.isAlive())
    }

    @Test
    fun missingClassifierValuesKeepTheCurrentVerdict() {
        val gate = Liveness()
        gate.eyes(0.95f); gate.eyes(0.05f); gate.eyes(0.95f)
        assertTrue(gate.update(1, null, null))
        gate.reset()
        assertFalse(gate.update(1, null, null))
    }

    @Test
    fun promptIsEmptyOnceThePersonIsThrough() {
        val gate = Liveness()
        assertEquals(Liveness.PROMPT, gate.prompt())
        gate.eyes(0.95f); gate.eyes(0.05f); gate.eyes(0.95f)
        assertEquals("", gate.prompt())
    }
}
