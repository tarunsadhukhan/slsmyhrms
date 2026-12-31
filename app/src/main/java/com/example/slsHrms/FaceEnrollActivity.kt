package com.example.slsHrms

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.core.content.ContextCompat
import com.example.slsHrms.databinding.ActivityFaceEnrollBinding
import com.example.slsHrms.face.FaceCamera
import com.example.slsHrms.face.FacePrefs
import com.example.slsHrms.face.FaceEngine
import com.example.slsHrms.face.FaceFrameAnalyzer
import com.example.slsHrms.face.FaceGallery
import com.example.slsHrms.face.FaceOverlayView
import com.google.mlkit.vision.face.Face
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Live face enrolment for on-boarding.
 *
 * Tap CAPTURE, hold still: [REQUIRED_SAMPLES] embeddings are taken a few
 * hundred ms apart and averaged into one template, which is far more stable
 * than a single photo. Then one full-resolution still is taken and cropped to a
 * head-and-shoulders portrait — that JPEG goes to the server, whose dlib needs a
 * much bigger face than the 480x640 analysis frames carry.
 */
class FaceEnrollActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_BRANCH_ID = "BRANCH_ID"
        const val EXTRA_EMP_CODE = "EMP_CODE"
        const val EXTRA_EMP_NAME = "EMP_NAME"
        /** FloatArray — L2-normalised average of the samples. */
        const val EXTRA_TEMPLATE = "TEMPLATE"
        /** Absolute path of the JPEG of the best sample's full frame. */
        const val EXTRA_PHOTO_PATH = "PHOTO_PATH"
        /** "Name (code)" when this face already matches a different enrolled employee. */
        const val EXTRA_DUPLICATE_OF = "DUPLICATE_OF"
        /** That employee's code alone. */
        const val EXTRA_DUPLICATE_CODE = "DUPLICATE_CODE"

        private const val REQUIRED_SAMPLES = 5
        private const val SAMPLE_INTERVAL_MS = 350L
        // Enrolment wants a close-up: stricter than the 14 % the recogniser accepts.
        private const val MIN_FACE_RATIO = 0.22f
    }

    private lateinit var binding: ActivityFaceEnrollBinding
    private lateinit var executor: ExecutorService
    private var analyzer: FaceFrameAnalyzer? = null
    private var imageCapture: ImageCapture? = null
    private var branchId = 0
    private var empCode = ""

    // Touched from both the UI thread and the analysis thread.
    private val samples = ArrayList<FloatArray>()
    @Volatile private var collecting = false
    @Volatile private var lastSampleTime = 0L
    @Volatile private var bestFrame: Bitmap? = null
    @Volatile private var bestFaceWidth = 0

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera() else {
            Toast.makeText(this, "Camera permission is required", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFaceEnrollBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Shop-floor use: the screen must not dim/lock mid-scan.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        branchId = intent.getIntExtra(EXTRA_BRANCH_ID, 0)
        empCode = intent.getStringExtra(EXTRA_EMP_CODE).orEmpty()
        val empName = intent.getStringExtra(EXTRA_EMP_NAME).orEmpty()
        binding.tvTitle.text = "Enrol: " + empName.ifEmpty { empCode }
        executor = Executors.newSingleThreadExecutor()

        if (!FaceEngine.isAvailable(this)) {
            Toast.makeText(this, "Face model missing — cannot enrol on this build", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        binding.btnCapture.setOnClickListener {
            synchronized(samples) { samples.clear() }
            bestFrame = null
            bestFaceWidth = 0
            collecting = true
            binding.btnCapture.isEnabled = false
            binding.tvStatus.text = "Hold still…"
        }
        binding.btnFlipCamera.setOnClickListener {
            FacePrefs.setUseFront(this, !FacePrefs.useFront(this))
            startCamera()
        }
        binding.btnClose.setOnClickListener { finish() }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val a = FaceFrameAnalyzer(::handleFrame).also { analyzer = it }
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build().also { imageCapture = it }
        FaceCamera.start(
            this, binding.previewView, executor, a, FacePrefs.useFront(this),
            imageCapture = capture,
            onBound = { front -> binding.overlay.mirrored = front },
            onError = { msg -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        )
    }

    /** Analysis thread, every frame. */
    private fun handleFrame(frame: Bitmap, faces: List<Face>) {
        if (faces.isEmpty()) {
            binding.overlay.clear()
            if (!collecting) runOnUiThread { binding.tvStatus.text = "No face in view" }
            return
        }
        // Enrol one person at a time: the biggest face in view.
        val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
        val usable = FaceEngine.isUsable(face, frame.width, MIN_FACE_RATIO)
        val soFar = synchronized(samples) { samples.size }
        binding.overlay.setResults(
            frame.width, frame.height,
            listOf(FaceOverlayView.Box(face.boundingBox, if (collecting) "$soFar/$REQUIRED_SAMPLES" else "", usable))
        )

        if (!collecting) {
            runOnUiThread {
                binding.tvStatus.text = if (usable) "Ready — tap Capture" else "Move closer and face the camera"
            }
            return
        }
        if (!usable) return

        // Space samples out so we capture slightly different poses.
        val now = System.currentTimeMillis()
        if (now - lastSampleTime < SAMPLE_INTERVAL_MS) return
        lastSampleTime = now

        val aligned = FaceEngine.align(frame, face) ?: return
        val embedding = FaceEngine.embed(this, aligned) ?: return

        if (face.boundingBox.width() > bestFaceWidth) {
            bestFaceWidth = face.boundingBox.width()
            bestFrame = frame
        }
        val count = synchronized(samples) { samples.add(embedding); samples.size }
        runOnUiThread { binding.tvStatus.text = "Captured $count / $REQUIRED_SAMPLES" }

        if (count >= REQUIRED_SAMPLES) {
            collecting = false
            analyzer?.paused = true
            finishEnrol()
        }
    }

    /** Still on the analysis thread: gallery lookup, still capture and JPEG write stay off the UI. */
    private fun finishEnrol() {
        val template = FaceEngine.averageEmbeddings(synchronized(samples) { ArrayList(samples) })

        val duplicate = runCatching { FaceGallery.match(this, branchId, template) }.getOrNull()
            ?.takeIf { it.verdict == FaceGallery.Verdict.ACCEPT && !it.empCode.equals(empCode, ignoreCase = true) }

        runOnUiThread { binding.tvStatus.text = "Taking photo…" }
        val capture = imageCapture
        if (capture == null) { deliver(template, duplicate, bestFrame); return }
        capture.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val still = try { FaceEngine.decodeStill(image) } catch (e: Exception) { null } finally { image.close() }
                deliver(template, duplicate, still ?: bestFrame)
            }
            override fun onError(exc: ImageCaptureException) {
                deliver(template, duplicate, bestFrame)   // the analysis frame is better than nothing
            }
        })
    }

    private fun deliver(template: FloatArray, duplicate: FaceGallery.Match?, photoBitmap: Bitmap?) {
        val photo = File(File(filesDir, "face_photos").also { it.mkdirs() }, "face_${System.currentTimeMillis()}.jpg")
        photoBitmap?.let { bmp ->
            val portrait = FaceEngine.portraitCrop(bmp)
            photo.outputStream().use { portrait.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        }
        val data = Intent()
            .putExtra(EXTRA_TEMPLATE, template)
            .putExtra(EXTRA_PHOTO_PATH, photo.absolutePath)
            .putExtra(EXTRA_DUPLICATE_OF, duplicate?.let { "${it.empName} (${it.empCode})" })
            .putExtra(EXTRA_DUPLICATE_CODE, duplicate?.empCode)
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            setResult(RESULT_OK, data)
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::executor.isInitialized) executor.shutdown()
    }
}
