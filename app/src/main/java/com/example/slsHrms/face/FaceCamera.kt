package com.example.slsHrms.face

import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executor

/** Preview + per-frame analysis (+ optional still capture) binding shared by the face screens. */
object FaceCamera {

    /**
     * Binds the requested lens (falling back to the other one if the device lacks it)
     * and reports which lens actually got bound so the overlay can mirror to match.
     */
    fun start(
        activity: AppCompatActivity,
        previewView: PreviewView,
        executor: Executor,
        analyzer: ImageAnalysis.Analyzer,
        front: Boolean,
        imageCapture: ImageCapture? = null,
        onBound: (isFront: Boolean) -> Unit,
        onError: (String) -> Unit
    ) {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                    .also { it.setAnalyzer(executor, analyzer) }
                val useCases: Array<UseCase> = listOfNotNull(preview, analysis, imageCapture).toTypedArray()

                val wanted = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                val other = if (front) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                val isFront = if (provider.hasCamera(wanted)) front else !front

                provider.unbindAll()
                provider.bindToLifecycle(activity, if (isFront == front) wanted else other, *useCases)
                onBound(isFront)
            } catch (e: Exception) {
                onError("Camera error: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(activity))
    }
}
