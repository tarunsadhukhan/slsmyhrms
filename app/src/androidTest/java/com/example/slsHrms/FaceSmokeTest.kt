package com.example.slsHrms

import android.content.Intent
import android.graphics.Bitmap
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.slsHrms.face.FaceEngine
import com.example.slsHrms.face.FaceFrameAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.sqrt

/**
 * On-device smoke test for the live face pipeline (run.ps1 -> connectedDebugAndroidTest):
 *  - the bundled MobileFaceNet loads and yields unit-length, deterministic embeddings
 *  - both live face screens open, bind the camera and push real frames through
 *    ImageProxy -> upright bitmap -> ML Kit detector without crashing
 */
@RunWith(AndroidJUnit4::class)
class FaceSmokeTest {

    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before
    fun grantCamera() {
        // No GrantPermissionRule dependency needed: shell grant via UiAutomation.
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("pm grant ${ctx.packageName} android.permission.CAMERA").close()
    }

    @Test
    fun modelLoadsAndProducesUnitEmbedding() {
        assertTrue("mobilefacenet.tflite missing from assets", FaceEngine.isAvailable(ctx))
        val bmp = Bitmap.createBitmap(FaceEngine.INPUT_SIZE, FaceEngine.INPUT_SIZE, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(0xFF8899AA.toInt())
        val e = FaceEngine.embed(ctx, bmp)!!
        assertEquals(192, e.size)
        assertEquals(1f, sqrt(e.sumOf { (it * it).toDouble() }).toFloat(), 1e-3f)
        assertEquals(1f, FaceEngine.cosine(e, FaceEngine.embed(ctx, bmp)!!), 1e-4f)
        // The averaged template of identical samples is that sample.
        assertEquals(1f, FaceEngine.cosine(e, FaceEngine.averageEmbeddings(listOf(e, e, e))), 1e-4f)
    }

    @Test
    fun enrolScreenOpensAndAnalysesCameraFrames() = assertScreenRunsCamera(
        Intent(ctx, FaceEnrollActivity::class.java)
            .putExtra(FaceEnrollActivity.EXTRA_BRANCH_ID, 1)
            .putExtra(FaceEnrollActivity.EXTRA_EMP_CODE, "SMOKE")
            .putExtra(FaceEnrollActivity.EXTRA_EMP_NAME, "Smoke Test")
    )

    @Test
    fun recogniseScreenOpensAndAnalysesCameraFrames() = assertScreenRunsCamera(
        Intent(ctx, FaceValidateActivity::class.java)
            .putExtra(FaceValidateActivity.EXTRA_BRANCH_ID, 1)
    )

    private fun assertScreenRunsCamera(intent: Intent) {
        val before = FaceFrameAnalyzer.framesAnalyzed.get()
        ActivityScenario.launch<android.app.Activity>(intent).use { s ->
            s.onActivity { }                       // main thread has finished onCreate
            assertEquals(Lifecycle.State.RESUMED, s.state)
            // Camera bind is async; give it a few seconds of real frames.
            val deadline = System.currentTimeMillis() + 8_000
            while (FaceFrameAnalyzer.framesAnalyzed.get() - before < 5 && System.currentTimeMillis() < deadline) {
                Thread.sleep(200)
            }
            assertEquals("screen died while the camera was running", Lifecycle.State.RESUMED, s.state)
        }
        val frames = FaceFrameAnalyzer.framesAnalyzed.get() - before
        assertTrue("camera pipeline analysed only $frames frames in 8 s", frames >= 5)
    }
}
