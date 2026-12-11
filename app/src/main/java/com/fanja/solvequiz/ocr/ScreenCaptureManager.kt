package com.fanja.solvequiz.ocr

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import com.fanja.solvequiz.data.QuizStateBus
import com.fanja.solvequiz.data.ScreenTextNode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Layer 2 fallback: On-demand screen capture via MediaProjection + ML Kit Text Recognition v2.
 * Captures frames only when Accessibility UI tree fails (e.g., Canvas, WebView, or image quizzes).
 */
object ScreenCaptureManager {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var captureWidth = 0
    private var captureHeight = 0
    private var captureDensity = 0

    private val captureMutex = Mutex()
    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private var pendingResultCode: Int? = null
    private var pendingData: Intent? = null

    fun isReady(): Boolean = mediaProjection != null

    fun hasTokenOrActive(): Boolean = mediaProjection != null || (pendingResultCode != null && pendingData != null)

    /**
     * Stores the MediaProjection consent token from MainActivity.
     * Actual getMediaProjection() is deferred until OverlayService is in foreground
     * with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION (required on Android 14+).
     */
    fun setProjectionToken(resultCode: Int, data: Intent) {
        pendingResultCode = resultCode
        pendingData = Intent(data)
        QuizStateBus.setScreenCaptureReady(true)
    }

    fun activateIfPending(context: Context) {
        if (mediaProjection != null) return
        val code = pendingResultCode ?: return
        val data = pendingData ?: return
        pendingResultCode = null
        pendingData = null
        initialize(context, code, data)
    }

    fun initialize(context: Context, resultCode: Int, data: Intent) {
        release()
        val appContext = context.applicationContext
        val projectionManager =
            appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, data) ?: return

        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        captureWidth = metrics.widthPixels
        captureHeight = metrics.heightPixels
        captureDensity = metrics.densityDpi

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                release()
            }
        }, Handler(Looper.getMainLooper()))

        val reader = ImageReader.newInstance(
            captureWidth,
            captureHeight,
            PixelFormat.RGBA_8888,
            2
        )
        val display = projection.createVirtualDisplay(
            "SolveQuizCapture",
            captureWidth,
            captureHeight,
            captureDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        )

        mediaProjection = projection
        imageReader = reader
        virtualDisplay = display
        QuizStateBus.setScreenCaptureReady(true)
    }

    /**
     * Grabs the latest screen frame and extracts text lines + bounding boxes using ML Kit.
     */
    suspend fun captureAndRecognize(): List<ScreenTextNode> = captureMutex.withLock {
        val reader = imageReader ?: return emptyList()

        // Flush stale frame and wait briefly for a fresh buffer
        withContext(Dispatchers.Main) {
            reader.acquireLatestImage()?.close()
        }
        delay(60)

        val bitmap = withContext(Dispatchers.IO) {
            val image = reader.acquireLatestImage() ?: return@withContext null
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * captureWidth

                val rawBitmap = Bitmap.createBitmap(
                    captureWidth + rowPadding / pixelStride,
                    captureHeight,
                    Bitmap.Config.ARGB_8888
                )
                rawBitmap.copyPixelsFromBuffer(buffer)

                if (rowPadding == 0) {
                    rawBitmap
                } else {
                    Bitmap.createBitmap(rawBitmap, 0, 0, captureWidth, captureHeight).also {
                        rawBitmap.recycle()
                    }
                }
            } finally {
                image.close()
            }
        } ?: return emptyList()

        return try {
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            val visionText = recognizer.process(inputImage).await()

            val nodes = mutableListOf<ScreenTextNode>()
            for (block in visionText.textBlocks) {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val lineText = line.text.trim()
                    if (lineText.isNotEmpty()) {
                        nodes.add(
                            ScreenTextNode(
                                text = lineText,
                                bounds = Rect(box),
                                isClickable = false
                            )
                        )
                    }
                }
            }
            nodes
        } catch (_: Exception) {
            emptyList()
        } finally {
            bitmap.recycle()
        }
    }

    fun release() {
        pendingResultCode = null
        pendingData = null
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
        QuizStateBus.setScreenCaptureReady(false)
    }
}
