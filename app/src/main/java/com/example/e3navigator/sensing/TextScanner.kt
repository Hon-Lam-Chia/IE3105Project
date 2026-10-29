package com.example.e3navigator.sensing

import android.os.SystemClock
import android.util.Size
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.example.e3navigator.core.TextObservation
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Camera + on-device OCR (function F2, visual part).
 *
 * CameraX delivers frames; ML Kit reads text. Frames are processed in memory only and never
 * saved or transmitted (report §9.4 Privacy / PDPA).
 *
 * [onText] is called on the main thread with every text line found (plus multi-line blocks
 * joined), each with its height as a fraction of the image height for range estimation.
 */
class TextScanner(
    private val activity: AppCompatActivity,
    private val previewView: PreviewView,
    private val onText: (observations: List<TextObservation>, rawText: String, processingMs: Long, stats: FrameStats) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile var enabled = true
    @Volatile private var lastRunMs = 0L

    fun start() {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val selector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    )
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(selector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(executor) { proxy -> analyze(proxy) }
                provider.unbindAll()
                provider.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                onError("Camera failed to start: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    @OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        val media = proxy.image
        if (!enabled || media == null || now - lastRunMs < MIN_INTERVAL_MS) {
            proxy.close()
            return
        }
        lastRunMs = now
        recognise(media, proxy.imageInfo.rotationDegrees, proxy.width, proxy.height) { proxy.close() }
    }

    /** True while an ARCore-supplied image is being read (only one at a time). */
    @Volatile private var externalBusy = false

    /**
     * Read text from a camera image supplied by ARCore (AR mode, where CameraX is not running).
     * Returns false (caller closes the image) if busy or disabled; otherwise closes it when done.
     */
    fun recogniseExternal(image: android.media.Image, rotationDegrees: Int): Boolean {
        if (!enabled || externalBusy) return false
        externalBusy = true
        recognise(image, rotationDegrees, image.width, image.height) {
            try { image.close() } catch (e: Exception) {}
            externalBusy = false
        }
        return true
    }

    /** Stop CameraX (ARCore takes the camera over). */
    fun stopCamera() {
        try { ProcessCameraProvider.getInstance(activity).get().unbindAll() } catch (e: Exception) {}
    }

    private fun recognise(media: android.media.Image, rotation: Int, w: Int, h: Int, done: () -> Unit) {
        val start = SystemClock.elapsedRealtime()
        val stats = try { topBandStats(media, rotation) } catch (e: Exception) { FrameStats(-1.0, -1.0) }
        val uprightHeight = (if (rotation % 180 == 0) h else w).toDouble()
        val input = try { InputImage.fromMediaImage(media, rotation) } catch (e: Exception) {
            onError("OCR image error: ${e.message}"); done(); return
        }
        recognizer.process(input)
            .addOnSuccessListener { text ->
                val obs = ArrayList<TextObservation>()
                for (block in text.textBlocks) {
                    var maxH = 0.0
                    for (line in block.lines) {
                        val lh = (line.boundingBox?.height() ?: 0) / uprightHeight
                        maxH = maxOf(maxH, lh)
                        obs += TextObservation(line.text, lh)
                    }
                    if (block.lines.size > 1) obs += TextObservation(block.text.replace('\n', ' '), maxH)
                }
                onText(obs, text.text, SystemClock.elapsedRealtime() - start, stats)
            }
            .addOnFailureListener { e -> onError("OCR error: ${e.message}") }
            .addOnCompleteListener { done() }
    }

    /**
     * Brightness of the top 15 % of the upright image (where ceiling lights appear when the camera
     * tilts up). Logged per frame so the team can see whether light panels show up as regular
     * peaks while walking: the evidence for or against counting ceiling lights.
     */
    private fun topBandStats(image: android.media.Image, rotation: Int): FrameStats {
        val plane = image.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixStride = plane.pixelStride
        val w = image.width
        val h = image.height
        // Upright top band, in sensor coordinates. Rotating 90 degrees clockwise puts the left columns on top.
        val (x0, x1, y0, y1) = when (((rotation % 360) + 360) % 360) {
            90 -> listOf(0, (w * 0.15).toInt(), 0, h)
            180 -> listOf(0, w, (h * 0.85).toInt(), h)
            270 -> listOf((w * 0.85).toInt(), w, 0, h)
            else -> listOf(0, w, 0, (h * 0.15).toInt())
        }
        var n = 0
        var bright = 0
        var sum = 0L
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val v = buf.get(y * rowStride + x * pixStride).toInt() and 0xFF
                sum += v
                if (v >= 240) bright++
                n++
                x += 8
            }
            y += 8
        }
        return if (n == 0) FrameStats(-1.0, -1.0) else FrameStats(bright.toDouble() / n, sum.toDouble() / n)
    }

    fun shutdown() {
        executor.shutdown()
        recognizer.close()
    }

    companion object {
        /** At most ~4 OCR runs per second: enough at walking speed, and saves battery. */
        const val MIN_INTERVAL_MS = 250L
    }
}

/** Per-frame image statistics for the experiment logs (-1 = not available). */
data class FrameStats(
    /** Fraction of near-white pixels in the top band of the upright image (ceiling lights). */
    val topBrightFraction: Double,
    /** Mean brightness 0..255 of the top band. */
    val topMean: Double,
)
