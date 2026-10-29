package com.example.e3navigator.sensing

import android.app.Activity
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.Image
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.view.Surface
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * ARCore motion tracking (visual-inertial odometry) for measuring walked distance with the camera.
 *
 * ARCore owns the camera while it runs, so it also hands camera images to the sign reader (OCR)
 * in place of CameraX. ARCore needs an OpenGL texture for the camera feed even though nothing is
 * drawn, hence the small [GLSurfaceView].
 *
 * All callbacks arrive on the GL thread; the listener must hop to the main thread itself.
 * No camera images are stored or sent anywhere (report §9.4).
 */
class ArTracker(
    private val activity: Activity,
    private val glView: GLSurfaceView,
    private val listener: Listener,
) : GLSurfaceView.Renderer {

    interface Listener {
        /** One camera frame's pose. x/z horizontal position in metres; [failure] explains lost tracking. */
        fun onArPose(timeMs: Long, x: Double, z: Double, tracking: Boolean, failure: String?)

        /** A camera image for OCR. Return true if taken (the receiver must close it), false to skip. */
        fun onArImage(image: Image, rotationDegrees: Int): Boolean

        fun onArStatus(message: String)
    }

    private var session: Session? = null
    private var installRequested = false
    private var textureId = -1
    private var textureSet = false
    private var imageRotation = 90
    private var lastImageMs = 0L

    @Volatile var running = false
        private set

    init {
        glView.preserveEGLContextOnPause = true
        glView.setEGLContextClientVersion(2)
        glView.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        glView.setRenderer(this)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
    }

    companion object {
        /** Quick check without side effects. */
        fun isSupported(context: Context): Boolean =
            try { ArCoreApk.getInstance().checkAvailability(context).isSupported } catch (e: Exception) { false }

        /** OCR frames per second taken from ARCore (each costs CPU). */
        const val OCR_INTERVAL_MS = 250L
    }

    /** Call from onResume. Returns false if ARCore is unavailable (the app then uses CameraX + steps). */
    fun resume(): Boolean {
        try {
            if (session == null) {
                when (ArCoreApk.getInstance().requestInstall(activity, !installRequested)) {
                    ArCoreApk.InstallStatus.INSTALL_REQUESTED -> {
                        installRequested = true
                        listener.onArStatus("Installing Google Play Services for AR")
                        return false
                    }
                    ArCoreApk.InstallStatus.INSTALLED -> Unit
                    else -> Unit
                }
                val s = Session(activity)
                // Highest-resolution CPU image, so room plates are readable.
                val configs = s.getSupportedCameraConfigs(CameraConfigFilter(s))
                configs.maxByOrNull { it.imageSize.width * it.imageSize.height }?.let { s.cameraConfig = it }
                s.configure(Config(s).apply {
                    planeFindingMode = Config.PlaneFindingMode.DISABLED      // not needed; saves battery
                    lightEstimationMode = Config.LightEstimationMode.DISABLED
                    depthMode = Config.DepthMode.DISABLED
                    focusMode = Config.FocusMode.AUTO
                    updateMode = Config.UpdateMode.BLOCKING
                })
                imageRotation = sensorOrientation(s.cameraConfig.cameraId)
                session = s
                textureSet = false
                listener.onArStatus("ARCore ready, image ${s.cameraConfig.imageSize.width}x${s.cameraConfig.imageSize.height}")
            }
            session!!.resume()
            glView.onResume()
            running = true
            return true
        } catch (e: Exception) {
            listener.onArStatus("ARCore unavailable: ${e.javaClass.simpleName} ${e.message ?: ""}")
            session?.close()
            session = null
            running = false
            return false
        }
    }

    fun pause() {
        running = false
        glView.onPause()
        session?.pause()
    }

    fun close() {
        running = false
        session?.close()
        session = null
    }

    private fun sensorOrientation(cameraId: String): Int = try {
        val cm = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cm.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    } catch (e: Exception) { 90 }

    // ------------------------------------------------------------------ GL thread

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        textureSet = false
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        session?.setDisplayGeometry(Surface.ROTATION_0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        if (!running) return
        try {
            if (!textureSet && textureId >= 0) {
                s.setCameraTextureName(textureId)
                textureSet = true
            }
            val frame = s.update()
            val cam = frame.camera
            val now = SystemClock.elapsedRealtime()
            val tracking = cam.trackingState == TrackingState.TRACKING
            val pose = cam.pose
            listener.onArPose(
                now, pose.tx().toDouble(), pose.tz().toDouble(), tracking,
                if (tracking) null else cam.trackingFailureReason.name,
            )
            if (now - lastImageMs >= OCR_INTERVAL_MS) {
                try {
                    val img = frame.acquireCameraImage()
                    if (listener.onArImage(img, imageRotation)) lastImageMs = now else img.close()
                } catch (e: NotYetAvailableException) {
                } catch (e: ResourceExhaustedException) {
                }
            }
        } catch (e: Exception) {
            listener.onArStatus("ARCore frame error: ${e.javaClass.simpleName}")
        }
    }
}
