package com.example.slsHrms.face

import com.google.mlkit.vision.face.Face

/**
 * Anti-spoof gate: the face in front has to blink before anything it is
 * matched to leaves the screen. A printed photo, a printout held up to the
 * lens or a frozen frame never blinks, so none of them reach the clock.
 *
 * ponytail: no texture model, no depth, no second camera, no challenge to
 * draw. ML Kit already reports eye-open probability on every frame (the live
 * detector runs with classification on), so this is a short state machine
 * over numbers we are paying for anyway.
 *
 * Ceiling — a *video* of the employee blinking, played on a second phone, is
 * a genuine blink and passes. Stopping that needs an action the recording has
 * not heard asked: draw a challenge at random (blink / smile / turn your head
 * and back) per attempt and require it inside a deadline. The call sites do
 * not change — [update], [prompt], [isAlive] and [reset] are the whole
 * surface — so that upgrade is confined to this file.
 */
class Liveness {

    private var trackingId = Int.MIN_VALUE

    /** Half of the blink: the eyes have been seen shut, awaiting them open again. */
    private var eyesWereShut = false

    @Volatile private var alive = false

    /** Feed the face we are deciding on; returns whether it has blinked. */
    fun update(face: Face): Boolean = update(
        id = face.trackingId ?: -1,
        leftEyeOpen = face.leftEyeOpenProbability,
        rightEyeOpen = face.rightEyeOpenProbability
    )

    /** Primitive form — the whole rule, unit-testable without a camera. */
    fun update(id: Int, leftEyeOpen: Float?, rightEyeOpen: Float?): Boolean {
        if (id != trackingId) reset(id)
        if (alive) return true

        // A null reading (the classifier had nothing to say about this frame)
        // holds the current position rather than losing it.
        val open = eyesOpen(leftEyeOpen, rightEyeOpen)
        if (open != null) {
            if (open < EYES_SHUT) eyesWereShut = true
            else if (eyesWereShut && open > EYES_OPEN) alive = true
        }
        return alive
    }

    fun isAlive(): Boolean = alive

    /** What the operator has to do right now; empty once the gate is open. */
    fun prompt(): String = if (alive) "" else PROMPT

    /** Face left the frame / a different person is in front. */
    fun reset(id: Int = Int.MIN_VALUE) {
        trackingId = id
        eyesWereShut = false
        alive = false
    }

    private fun eyesOpen(left: Float?, right: Float?): Float? =
        if (left == null || right == null) null else (left + right) / 2f

    companion object {
        const val PROMPT = "Blink"

        // Both eyes averaged: below SHUT is a blink, back above OPEN completes it.
        // Wide gap on purpose — half-lidded frames must not count as either.
        private const val EYES_SHUT = 0.35f
        private const val EYES_OPEN = 0.70f
    }
}
