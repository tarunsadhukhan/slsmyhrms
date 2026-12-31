package com.example.slsHrms.face

import android.graphics.Bitmap
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face

/**
 * Runs on every camera frame (analysis thread): upright bitmap -> ML Kit faces.
 * Hands both back so the screen can draw boxes and enrol / match from the same
 * pixels the boxes were measured on — no rotation guesswork downstream.
 */
class FaceFrameAnalyzer(
    private val onResult: (frame: Bitmap, faces: List<Face>) -> Unit
) : ImageAnalysis.Analyzer {

    @Volatile var paused = false

    override fun analyze(image: ImageProxy) {
        if (paused) { image.close(); return }
        try {
            framesAnalyzed.incrementAndGet()
            val frame = FaceEngine.upright(image)
            // Already upright, so rotation is 0: face boxes are in bitmap space.
            val faces = Tasks.await(FaceEngine.liveDetector.process(InputImage.fromBitmap(frame, 0)))
            onResult(frame, faces)
        } catch (_: Exception) {
            // A dropped frame is not worth crashing over.
        } finally {
            image.close()
        }
    }

    companion object {
        /** Frames that reached the detector, process-wide — the on-device smoke test reads it. */
        val framesAnalyzed = java.util.concurrent.atomic.AtomicInteger()
    }
}
