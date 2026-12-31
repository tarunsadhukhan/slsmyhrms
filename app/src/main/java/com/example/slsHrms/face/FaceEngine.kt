package com.example.slsHrms.face

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.util.Log
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * On-device face embedding — detect (ML Kit) -> align -> MobileFaceNet embed.
 * Both the live enrolment (FaceEnrollActivity) and the live recogniser
 * (FaceValidateActivity) run every camera frame through here.
 *
 * THE ALIGNMENT CONTRACT v2 (must match tools/offline_sync/mobileface.py exactly,
 * or the device's vectors are not comparable with the server's backfilled ones):
 *   1. take the two eye centres and the two mouth corners from ML Kit
 *   2. rotate about the eye midpoint so the eye line is horizontal
 *   3. square crop of side S = max(eyeDistance / 0.31, eyeToMouth / 0.36),
 *      eye midpoint at (0.5 S, 0.46 S) from the crop's top-left — the ArcFace
 *      112x112 template MobileFaceNet was trained on
 *   4. resize to 112x112 RGB
 *   5. scale pixels to [-1, 1] with (px - 127.5) / 128
 *   6. run MobileFaceNet, L2-normalise the 192-d output
 *
 * v1 cropped "detector box + 20% margin"; ML Kit's box and dlib's box frame a
 * face very differently, so the same face embedded on the two sides agreed at
 * only ~0.28 cosine and unrelated people scored 0.7+. Landmarks are anatomical
 * points both detectors report consistently.
 *
 * The model itself (app/src/main/assets/mobilefacenet.tflite) is NOT in git —
 * it is a ~5 MB binary. [isAvailable] is false without it and both face
 * screens refuse to open — attendance then falls back to manual code entry.
 */
object FaceEngine {

    private const val TAG = "FACE_ENGINE"
    const val MODEL_ASSET = "mobilefacenet.tflite"
    const val INPUT_SIZE = 112
    // Crop geometry, fractions of the square crop side — see the contract above.
    const val EYE_Y = 0.46f
    const val EYE_DIST = 0.31f
    const val EYE_MOUTH = 0.36f

    @Volatile private var interpreter: Interpreter? = null
    @Volatile private var loadAttempted = false
    @Volatile private var outputDim = 192
    @Volatile private var nchw = false

    /** ML Kit detector for the live camera feed: FAST mode + landmarks (eyes -> alignment). */
    val liveDetector by lazy {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                // Eye-open probability, for the blink check in Liveness.
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .setMinFaceSize(0.15f)
                .enableTracking()
                .build()
        )
    }

    fun isAvailable(context: Context): Boolean = load(context) != null

    @Synchronized
    private fun load(context: Context): Interpreter? {
        interpreter?.let { return it }
        if (loadAttempted) return null
        loadAttempted = true
        return try {
            val options = Interpreter.Options().setNumThreads(2)
            // ponytail: no NNAPI delegate. The forward pass is one 112x112 image;
            // CPU at 2 threads is tens of milliseconds, and NNAPI on mixed OEM
            // fleets is a reliability problem, not a speed win.
            val model = mapAsset(context, MODEL_ASSET)
            val created = Interpreter(model, options)
            val outShape = created.getOutputTensor(0).shape()
            outputDim = outShape.last()
            val inShape = created.getInputTensor(0).shape()
            nchw = inShape.size == 4 && inShape[1] == 3
            interpreter = created
            Log.i(TAG, "model loaded, in=${inShape.joinToString()} out=${outShape.joinToString()}")
            created
        } catch (e: Exception) {
            Log.w(TAG, "no on-device face model — offline matching disabled ($e)")
            null
        }
    }

    private fun mapAsset(context: Context, name: String): MappedByteBuffer {
        context.assets.openFd(name).use { fd ->
            FileInputStream(fd.fileDescriptor).use { stream ->
                return stream.channel.map(
                    FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength
                )
            }
        }
    }

    /** Camera frame -> upright bitmap, so face boxes and crops share one coordinate space. */
    fun upright(image: ImageProxy): Bitmap {
        val raw = image.toBitmap()
        val deg = image.imageInfo.rotationDegrees
        if (deg == 0) return raw
        val m = Matrix().apply { postRotate(deg.toFloat()) }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    }

    /** Quality gate: big enough and facing the camera — no enrolling/matching on a bad frame. */
    fun isUsable(face: Face, frameWidth: Int, minWidthRatio: Float = 0.14f): Boolean =
        face.boundingBox.width() >= frameWidth * minWidthRatio &&
            kotlin.math.abs(face.headEulerAngleY) < 22f &&
            kotlin.math.abs(face.headEulerAngleZ) < 22f

    /**
     * Captured still (JPEG ImageProxy) -> upright bitmap no larger than [maxDim].
     * Decoded with inSampleSize so a 12 MP JPEG never becomes a 48 MB bitmap.
     */
    fun decodeStill(image: ImageProxy, maxDim: Int = 1600): Bitmap {
        val buf = image.planes[0].buffer
        val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: throw IllegalStateException("JPEG decode failed")
        val deg = image.imageInfo.rotationDegrees
        if (deg == 0) return bmp
        val m = Matrix().apply { postRotate(deg.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    /** The biggest face in a still, or null. Blocking — off the UI thread. */
    private fun largestFace(bitmap: Bitmap): Face? = try {
        com.google.android.gms.tasks.Tasks.await(
            liveDetector.process(com.google.mlkit.vision.common.InputImage.fromBitmap(bitmap, 0)),
            5, java.util.concurrent.TimeUnit.SECONDS
        ).maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
    } catch (e: Exception) {
        null
    }

    /** Embedding of the biggest face in a still photo; null when none is good enough. Blocking. */
    fun embedPhoto(context: Context, photo: Bitmap): FloatArray? {
        val face = largestFace(photo)?.takeIf { isUsable(it, photo.width) } ?: return null
        return align(photo, face)?.let { embed(context, it) }
    }

    /**
     * Enrolment photo for the server: a head-and-shoulders crop around the largest
     * face, capped at [maxDim]. The server runs dlib on this and stores it as the
     * employee's photo, and dlib wants a big face — a whole 480x640 analysis frame
     * with a 90 px face comes back "No face detected". Falls back to the whole
     * image (capped) when no face is found.
     */
    fun portraitCrop(bitmap: Bitmap, maxDim: Int = 800): Bitmap {
        val face = largestFace(bitmap)
        val src = if (face == null) bitmap else {
            val b = face.boundingBox
            val cx = b.exactCenterX(); val cy = b.exactCenterY()
            val left = (cx - 1.1f * b.width()).toInt().coerceAtLeast(0)
            val right = (cx + 1.1f * b.width()).toInt().coerceAtMost(bitmap.width)
            val top = (cy - 1.3f * b.height()).toInt().coerceAtLeast(0)
            val bottom = (cy + 1.7f * b.height()).toInt().coerceAtMost(bitmap.height)
            Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
        }
        val scale = maxDim.toFloat() / maxOf(src.width, src.height)
        return if (scale >= 1f) src
        else Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true)
    }

    /** Several samples of one person -> one stronger, L2-normalised template. */
    fun averageEmbeddings(list: List<FloatArray>): FloatArray {
        require(list.isNotEmpty())
        val out = FloatArray(list[0].size)
        for (e in list) for (i in out.indices) out[i] += e[i]
        for (i in out.indices) out[i] /= list.size.toFloat()
        return l2Normalise(out)
    }

    // ── Alignment ───────────────────────────────────────────────────────────

    /**
     * Landmark crop (contract v2): rotate on the eye line, square crop sized from
     * the eyes and mouth, eye midpoint at (0.5, [EYE_Y]), scaled to 112x112.
     * Returns null when the eye landmarks are missing.
     */
    fun align(bitmap: Bitmap, face: Face): Bitmap? {
        val e1 = face.getLandmark(FaceLandmark.LEFT_EYE)?.position ?: return null
        val e2 = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position ?: return null
        val ml = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position
        val mr = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position
        val mouth = if (ml != null && mr != null) PointF((ml.x + mr.x) / 2f, (ml.y + mr.y) / 2f) else null
        return align(bitmap, e1, e2, mouth)
    }

    fun align(bitmap: Bitmap, eyeA: PointF, eyeB: PointF, mouth: PointF?): Bitmap {
        // Image-left eye first: mirror-safe, and the same rule as the server.
        val (a, b) = if (eyeA.x <= eyeB.x) eyeA to eyeB else eyeB to eyeA
        val angleDeg = Math.toDegrees(atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble())).toFloat()
        val cx = (a.x + b.x) / 2f
        val cy = (a.y + b.y) / 2f

        // Screen coordinates are y-down, so levelling a +angle tilt means a
        // negative rotate — the mirror of PIL's rotate(+angle) on the server.
        val rotate = Matrix().apply { setRotate(-angleDeg, cx, cy) }
        val eyeDist = kotlin.math.hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()
        var side = eyeDist / EYE_DIST
        if (mouth != null) {
            val m = floatArrayOf(mouth.x, mouth.y)
            rotate.mapPoints(m)
            side = maxOf(side, kotlin.math.abs(m[1] - cy) / EYE_MOUTH)
        }
        val left = cx - 0.5f * side
        val top = cy - EYE_Y * side

        val out = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
        val matrix = Matrix(rotate).apply {
            postTranslate(-left, -top)
            postScale(INPUT_SIZE / side, INPUT_SIZE / side)
        }
        Canvas(out).drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    // ── Embedding ───────────────────────────────────────────────────────────

    // Reused across frames: allocating a 150 KB direct buffer per frame churns the GC.
    private val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
    private val input: ByteBuffer = ByteBuffer
        .allocateDirect(4 * INPUT_SIZE * INPUT_SIZE * 3)
        .order(ByteOrder.nativeOrder())

    /** Aligned 112x112 crop -> L2-normalised embedding, or null without a model. */
    @Synchronized
    fun embed(context: Context, aligned: Bitmap): FloatArray? {
        val tflite = load(context) ?: return null
        aligned.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        input.rewind()

        if (nchw) {
            for (channel in 0..2) {
                for (p in pixels) {
                    val v = when (channel) {
                        0 -> (p shr 16) and 0xFF
                        1 -> (p shr 8) and 0xFF
                        else -> p and 0xFF
                    }
                    input.putFloat((v - 127.5f) / 128f)
                }
            }
        } else {
            for (p in pixels) {
                input.putFloat((((p shr 16) and 0xFF) - 127.5f) / 128f)
                input.putFloat((((p shr 8) and 0xFF) - 127.5f) / 128f)
                input.putFloat(((p and 0xFF) - 127.5f) / 128f)
            }
        }
        input.rewind()

        val output = Array(1) { FloatArray(outputDim) }
        return try {
            tflite.run(input, output)
            l2Normalise(output[0])
        } catch (e: Exception) {
            Log.e(TAG, "inference failed", e)
            null
        }
    }

    fun l2Normalise(vector: FloatArray): FloatArray {
        var sum = 0f
        for (v in vector) sum += v * v
        val norm = sqrt(sum)
        if (norm <= 0f) return vector
        for (i in vector.indices) vector[i] = vector[i] / norm
        return vector
    }

    /** Both sides are L2-normalised, so the dot product is the cosine. */
    fun cosine(a: FloatArray, b: FloatArray, bOffset: Int = 0, dim: Int = a.size): Float {
        var sum = 0f
        for (i in 0 until dim) sum += a[i] * b[bOffset + i]
        return sum
    }
}
