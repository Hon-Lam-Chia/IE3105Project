package com.example.e3navigator

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import android.opengl.GLSurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import com.example.e3navigator.core.ArOdometryFusion
import com.example.e3navigator.core.GuidanceBuilder
import com.example.e3navigator.core.Landmark
import com.example.e3navigator.core.LandmarkMatcher
import com.example.e3navigator.core.NavOutput
import com.example.e3navigator.core.NavState
import com.example.e3navigator.core.NavigationEngine
import com.example.e3navigator.core.Route
import com.example.e3navigator.core.StepFusion
import com.example.e3navigator.core.StepLengthModel
import com.example.e3navigator.core.TextObservation
import com.example.e3navigator.core.TurnDetector
import com.example.e3navigator.data.AppSettings
import com.example.e3navigator.data.NavLogger
import com.example.e3navigator.data.RouteLoader
import com.example.e3navigator.data.SensorDiagnosticLogger
import java.io.File
import com.example.e3navigator.feedback.Haptics
import com.example.e3navigator.feedback.Speaker
import com.example.e3navigator.sensing.ArTracker
import com.example.e3navigator.sensing.FrameStats
import com.example.e3navigator.sensing.MotionSensors
import com.example.e3navigator.sensing.StepSource
import com.example.e3navigator.sensing.TextScanner
import com.example.e3navigator.ui.ManeuverView
import com.example.e3navigator.ui.RouteMapView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

/**
 * Wires the Android sensors, camera, speech and logging to the pure-Kotlin NavigationEngine.
 * All engine calls happen on the main thread.
 */
class MainActivity : AppCompatActivity(), MotionSensors.Listener, ArTracker.Listener {

    private lateinit var settings: AppSettings
    private lateinit var logger: NavLogger
    private lateinit var speaker: Speaker
    private lateinit var haptics: Haptics
    private lateinit var sensors: MotionSensors
    private lateinit var diagnostics: SensorDiagnosticLogger
    private lateinit var diagButton: Button
    private var diagReport = ""
    private var scanner: TextScanner? = null

    // ARCore camera tracking (distance). Step counting takes over whenever it is not healthy.
    private var arTracker: ArTracker? = null
    private var arView: GLSurfaceView? = null
    private val arFusion = ArOdometryFusion()
    /** True while ARCore (not CameraX) owns the camera. */
    private var arMode = false
    private var arHealthy = false
    private var arDistanceM = 0.0
    private var arStatus = "off"
    private var arFailure: String? = null
    private var stepsIgnoredForAr = 0
    private var lastArEpoch = -1

    // Per-second counters for the "odo" experiment row (reset every second)
    private var secOcrFrames = 0
    private var secOcrTextFrames = 0
    private var secOcrLandmarkFrames = 0
    private var secOcrPlateFrames = 0
    private var secOcrMs = 0L
    private var secTopBrightMax = 0.0
    private val secondTicker = object : Runnable {
        override fun run() {
            onSecondTick()
            handler.postDelayed(this, 1000)
        }
    }
    private var engine: NavigationEngine? = null
    private var route: Route? = null
    // 1.2 s hold: on a lanyard the phone twists for a moment all the time (29 Oct logs); real turns last longer.
    private val turnDetector = TurnDetector(holdMs = 1200)

    // Views
    private lateinit var statusText: TextView
    private lateinit var startOverlay: View
    private lateinit var touchShield: View
    private var mediaSession: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private var shieldUnlocked = false
    private var volDownStopFired = false
    private lateinit var continueButton: Button
    private lateinit var debugText: TextView
    private lateinit var routeText: TextView
    private lateinit var calibButton: Button
    private lateinit var calibDistance: EditText
    private lateinit var plateDistance: EditText
    private lateinit var stepLengthEdit: EditText
    private lateinit var sightingEdit: EditText
    private lateinit var plateCalibEdit: EditText
    private lateinit var maxSigmaEdit: EditText
    private lateinit var driftEdit: EditText
    private lateinit var hardwareStepCheck: CheckBox
    private lateinit var adaptiveStepCheck: CheckBox
    private lateinit var dimCheck: CheckBox
    private lateinit var arCheck: CheckBox
    private lateinit var stepModel: StepLengthModel
    private var counterDistanceM = 0.0
    private var lastStepLengthM = 0.0
    private val calibAmplitudes = ArrayList<Double?>()
    private lateinit var guidanceVolumeEdit: EditText

    // Maps-style navigation screen
    private lateinit var mapView: RouteMapView
    private lateinit var banner: LinearLayout
    private lateinit var maneuverIcon: ManeuverView
    private lateinit var distanceText: TextView
    private lateinit var titleText: TextView
    private lateinit var subtitleText: TextView
    private lateinit var thenChip: LinearLayout
    private lateinit var thenIcon: ManeuverView
    private lateinit var stopButton: ImageButton
    private lateinit var etaText: TextView
    private lateinit var etaDetail: TextView
    private lateinit var toolsPanel: View

    // Live readings for the debug panel / tools
    private var heading: Double? = null
    private var counterSteps = 0
    private var hardwareStepsSeen = 0
    private var accelStepsSeen = 0
    private var calibrating = false
    private var calibSteps = 0
    private var lastOcrText = ""
    private var lastOcrMs = 0L
    private var lastLoggedOcr = ""
    private var lastMatchText = ""
    private var lastMatchHeight = 0.0
    private var lastMatchLandmark: Landmark? = null
    private var lastUiUpdate = 0L

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onPermissionsResult() }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // Hardware volume keys adjust the media stream (which the speech uses), not the ringer.
        volumeControlStream = AudioManager.STREAM_MUSIC
        bindViews()

        settings = AppSettings(this)
        stepModel = StepLengthModel(settings.stepLengthM, settings.weinbergK, settings.adaptiveSteps)
        logger = NavLogger(this).also { it.startNew("session") }
        speaker = Speaker(this) { text, ms ->
            runOnUiThread { logger.log("tts_latency", engine?.snapshot(), heading, "ms=$ms text=$text") }
        }.also { it.rate = settings.speechRate }
        haptics = Haptics(this)
        sensors = MotionSensors(this, this)
        diagnostics = SensorDiagnosticLogger(this)
        fillSettingsFields()

        try {
            val loaded = RouteLoader.load(this)
            route = loaded.route
            engine = NavigationEngine(loaded.route, settings.toConfig(), ::onNavOutput)
            mapView.setRoute(loaded.route)
            routeText.text = "Route: ${loaded.route.name} (${loaded.route.segments.size} segments, " +
                "${"%.1f".format(Locale.US, loaded.route.totalLengthM)} m)\nSource: ${loaded.source}"
        } catch (e: Exception) {
            routeText.text = "ROUTE FILE ERROR: ${e.message}"
            statusText.text = "Route file error. Open the testing tools for details."
            startOverlay.isEnabled = false
        }

        if (!sensors.hasHeading) {
            Toast.makeText(this, "This phone has no rotation sensor: turn detection unavailable", Toast.LENGTH_LONG).show()
        }

        askPermissions()
        setupMediaSession()
        handler.postDelayed(secondTicker, 1000)
        speaker.speak(WELCOME)
        updateUi(force = true)
    }

    override fun onResume() {
        super.onResume()
        if (hasPermission(Manifest.permission.CAMERA)) {
            sensors.start()
            if (scanner != null) startVision()
        }
    }

    override fun onPause() {
        super.onPause()
        sensors.stop()
        arTracker?.pause()
        if (diagnostics.running) {
            diagnostics.stop()
            diagButton.text = "Sensor diagnostic"
        }
        logger.log("app_paused", engine?.snapshot(), heading)
        logger.flush()
    }

    override fun onDestroy() {
        super.onDestroy()
        mediaSession?.release()
        handler.removeCallbacksAndMessages(null)
        arTracker?.close()
        scanner?.shutdown()
        speaker.shutdown()
        logger.close()
    }

    // ------------------------------------------------------------------ permissions

    private fun askPermissions() {
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) needed += Manifest.permission.ACTIVITY_RECOGNITION
        val missing = needed.filter { !hasPermission(it) }
        if (missing.isEmpty()) onPermissionsResult() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun onPermissionsResult() {
        val activityOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || hasPermission(Manifest.permission.ACTIVITY_RECOGNITION)
        sensors.hardwareStepsPermitted = activityOk
        stepFusion.reset(preferHardwareSteps)
        if (!activityOk) Toast.makeText(this, "Activity permission refused: using accelerometer step detection", Toast.LENGTH_LONG).show()

        if (hasPermission(Manifest.permission.CAMERA)) {
            if (scanner == null) {
                scanner = TextScanner(this, findViewById<PreviewView>(R.id.previewView), ::onText) { msg ->
                    logger.log("camera_error", engine?.snapshot(), heading, msg)
                    statusText.text = msg
                }
            }
            startVision()
            sensors.stop()
            sensors.start()
        } else {
            statusText.text = "Camera permission is required."
            speaker.speak("Camera permission is required.")
        }
        updateUi(force = true)
    }

    // ------------------------------------------------------------------ camera: ARCore or CameraX

    /**
     * Start the camera in the right mode. ARCore mode: ARCore owns the camera, measures distance and
     * feeds images to the sign reader. Otherwise (setting off, phone unsupported, ARCore failed):
     * CameraX + OCR, and distance from step counting.
     */
    private fun startVision() {
        val sc = scanner ?: return
        if (settings.useArCore && ArTracker.isSupported(this)) {
            val tracker = arTracker ?: createArTracker()
            if (tracker.running || tracker.resume()) {
                if (!arMode) {
                    sc.stopCamera()
                    findViewById<View>(R.id.previewView).visibility = View.INVISIBLE
                    arMode = true
                    logger.log("vision_mode", engine?.snapshot(), heading, "arcore")
                }
                return
            }
        } else if (settings.useArCore) {
            arStatus = "not supported on this phone"
        }
        // Fallback
        if (arMode || arTracker?.running == true) arTracker?.pause()
        arMode = false
        arHealthy = false
        findViewById<View>(R.id.previewView).visibility = View.VISIBLE
        sc.start()
        logger.log("vision_mode", engine?.snapshot(), heading, "camerax status=$arStatus")
    }

    private fun createArTracker(): ArTracker {
        val gl = GLSurfaceView(this)
        findViewById<FrameLayout>(R.id.cameraCard).addView(
            gl, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        arView = gl
        return ArTracker(this, gl, this).also { arTracker = it }
    }

    /** Called when the ARCore setting is changed in the testing tools. */
    private fun applyVisionSetting() {
        if (!settings.useArCore && arTracker != null) {
            arTracker?.pause()
            arMode = false
            arHealthy = false
            arStatus = "off"
        }
        startVision()
    }

    // ARCore callbacks arrive on the GL thread: hop to the main thread for the engine.
    override fun onArPose(timeMs: Long, x: Double, z: Double, tracking: Boolean, failure: String?) {
        handler.post { handleArPose(timeMs, x, z, tracking, failure) }
    }

    override fun onArImage(image: android.media.Image, rotationDegrees: Int): Boolean =
        scanner?.recogniseExternal(image, rotationDegrees) ?: false

    override fun onArStatus(message: String) {
        handler.post {
            if (message == arStatus) return@post // frame errors can repeat every frame
            arStatus = message
            logger.log("arcore_status", engine?.snapshot(), heading, message)
            if (arMode && message.startsWith("ARCore unavailable")) {
                // Fall back to CameraX + step counting for this session.
                arMode = false
                startVisionFallbackOnly()
            }
        }
    }

    private fun startVisionFallbackOnly() {
        arTracker?.pause()
        arMode = false
        arHealthy = false
        findViewById<View>(R.id.previewView).visibility = View.VISIBLE
        scanner?.start()
        logger.log("vision_mode", engine?.snapshot(), heading, "camerax (ARCore failed)")
    }

    private fun handleArPose(timeMs: Long, x: Double, z: Double, tracking: Boolean, failure: String?) {
        if (!arMode) return
        // Each new route segment is a new straight corridor: measure progress along it from here.
        val epoch = engine?.segmentEpoch ?: -1
        if (epoch != lastArEpoch) {
            lastArEpoch = epoch
            arFusion.resetOrigin()
        }
        val d = arFusion.onPose(timeMs, x, z, tracking)
        val healthy = arFusion.isHealthy(timeMs)
        arFailure = failure
        if (healthy != arHealthy) {
            arHealthy = healthy
            logger.log("odometry_source", engine?.snapshot(), heading,
                if (healthy) "arcore" else "steps reason=${failure ?: "stale"}")
        }
        if (d != 0.0) {
            arDistanceM += d
            // Signed: negative when walking back (e.g. after "you have passed it, turn around").
            engine?.onDisplacement(timeMs, d, settings.toConfig().arDriftFraction)
            logger.log("ar_move", engine?.snapshot(), heading, "d=${fmt(d, 3)} total=${fmt(arDistanceM, 2)} seg_progress=${fmt(arFusion.segmentProgressM, 2)}")
            updateUi()
        }
    }

    /**
     * Once a second: engine timers (waiting at a door for the sign) and one "odo" row in the log
     * comparing camera distance, step distance, tracking state and OCR rates (for the experiments).
     */
    private fun onSecondTick() {
        val now = SystemClock.elapsedRealtime()
        val e = engine
        if (e != null && isNavigating()) {
            e.onCameraPitch(now, sensors.cameraPitchDeg)
            e.onTick(now)
            val snap = e.snapshot()
            val ocrAvg = if (secOcrFrames > 0) secOcrMs / secOcrFrames else -1
            logger.log("odo", snap, heading,
                "src=${if (arDistanceActive(now)) "arcore" else "steps"} ar_mode=$arMode ar_tracking=$arHealthy " +
                "ar_reason=${arFailure ?: "-"} ar_progress_total=${fmt(arFusion.progressTotalM, 2)} " +
                "ar_seg_progress=${fmt(arFusion.segmentProgressM, 2)} ar_path_total=${fmt(arFusion.pathTotalM, 2)} " +
                "ar_flushed=${fmt(arFusion.flushedM, 2)} ar_losses=${arFusion.trackingLosses} ar_jumps=${arFusion.rejectedJumps} " +
                "step_distance=${fmt(counterDistanceM, 2)} steps=$counterSteps steps_ignored=$stepsIgnoredForAr " +
                "ocr_frames=$secOcrFrames ocr_text=$secOcrTextFrames ocr_landmark=$secOcrLandmarkFrames " +
                "ocr_plate=$secOcrPlateFrames ocr_ms=$ocrAvg top_bright_max=${fmt(secTopBrightMax, 3)} " +
                "pitch=${fmt(sensors.cameraPitchDeg, 0)} swing=${fmt(sensors.swingDps, 0)} backtrack=${snap.backtracking}")
            updateUi(force = true)
        }
        secOcrFrames = 0; secOcrTextFrames = 0; secOcrLandmarkFrames = 0; secOcrPlateFrames = 0
        secOcrMs = 0; secTopBrightMax = 0.0
    }

    /** True when camera tracking is measuring distance right now (step lengths are then ignored). */
    private fun arDistanceActive(nowMs: Long): Boolean = arMode && arFusion.isHealthy(nowMs)

    private fun hasPermission(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ sensor inputs

    private val preferHardwareSteps: Boolean
        get() = settings.useHardwareStepDetector && sensors.hasHardwareStepDetector && sensors.hardwareStepsPermitted

    /** Picks Android's or the app's step detector, switching automatically if the active one goes silent. */
    private val stepFusion = StepFusion(preferHardware = false)
    private var lastStepMs = 0L

    override fun onStep(source: StepSource, timeMs: Long) {
        if (source == StepSource.HARDWARE) hardwareStepsSeen++ else accelStepsSeen++
        val fs = if (source == StepSource.HARDWARE) StepFusion.Source.HARDWARE else StepFusion.Source.ACCEL
        val counts = stepFusion.onStep(fs, timeMs)
        stepFusion.lastSwitch?.let { (from, to) ->
            logger.log("step_source_switch", engine?.snapshot(), heading, "$from -> $to (active detector went silent)")
        }
        if (!counts) {
            logger.log("step_alt", engine?.snapshot(), heading, "source=$source")
            return
        }
        lastStepMs = timeMs
        counterSteps++
        val amp = sensors.amplitude.take()
        val len = stepModel.length(amp)
        lastStepLengthM = len
        counterDistanceM += len
        if (calibrating) { calibSteps++; calibAmplitudes += amp }
        // ARCore measures distance while it is tracking; steps only fill the gaps (crowd, blank wall, dark).
        val usedForDistance = !arDistanceActive(timeMs)
        if (usedForDistance) engine?.onStep(timeMs, len) else stepsIgnoredForAr++
        logger.log("step", engine?.snapshot(), heading,
            "source=$source len=${fmt(len, 3)} amp=${amp?.let { fmt(it, 3) } ?: "-"} distance=${if (usedForDistance) "steps" else "arcore"}")
        updateUi()
    }

    override fun onHeading(timeMs: Long, headingDeg: Double) {
        heading = headingDeg
        turnDetector.onHeading(timeMs, headingDeg)?.let { ev ->
            logger.log("turn_detected", engine?.snapshot(), heading, "dir=${ev.direction} angle=${"%.1f".format(Locale.US, ev.angleDeg)}")
            engine?.onTurn(ev)
            updateUi(force = true)
        }
        updateUi()
    }

    private fun onText(observations: List<TextObservation>, raw: String, processingMs: Long, stats: FrameStats) {
        val now = SystemClock.elapsedRealtime()
        val flat = raw.replace('\n', ' ').trim()
        if (flat.isNotEmpty()) {
            lastOcrText = flat
            lastOcrMs = now
        }
        // Which route signs, and which room plates (any E3-06 room, for order), are in this frame?
        var landmarkHit = false
        var plateHit = false
        route?.let { r ->
            for (o in observations) {
                for (seg in r.segments) {
                    for (lm in seg.landmarks) {
                        if (LandmarkMatcher.matches(o.text, lm)) {
                            landmarkHit = true
                            lastMatchText = lm.text
                            lastMatchHeight = o.heightFraction
                            lastMatchLandmark = lm
                        }
                    }
                    if ((seg.beforeTargetPlates + seg.pastTargetPlates).any { LandmarkMatcher.matches(o.text, it) }) plateHit = true
                }
            }
        }
        secOcrFrames++
        if (flat.isNotEmpty()) secOcrTextFrames++
        if (landmarkHit) secOcrLandmarkFrames++
        if (plateHit) secOcrPlateFrames++
        secOcrMs += processingMs
        secTopBrightMax = maxOf(secTopBrightMax, stats.topBrightFraction)
        if (isNavigating() || diagnostics.running) {
            logger.log("ocr_frame", engine?.snapshot(), heading,
                "ms=$processingMs lines=${observations.size} chars=${flat.length} landmark=$landmarkHit plate=$plateHit " +
                "top_bright=${fmt(stats.topBrightFraction, 3)} top_mean=${fmt(stats.topMean, 0)} " +
                "pitch=${fmt(sensors.cameraPitchDeg, 0)} swing=${fmt(sensors.swingDps, 0)} src=${if (arMode) "arcore" else "camerax"}")
        }
        // Discovery: log ALL text read (not only room numbers), to find signs readable while walking straight.
        if (flat.isNotEmpty() && flat != lastLoggedOcr) {
            lastLoggedOcr = flat
            logger.log("ocr", engine?.snapshot(), heading, "ms=$processingMs text=$flat")
        }
        engine?.onText(observations, now)
        updateUi()
    }

    // ------------------------------------------------------------------ engine outputs

    private fun onNavOutput(o: NavOutput) {
        val snap = engine?.snapshot()
        when (o) {
            is NavOutput.Speak -> {
                speaker.speak(o.text, o.urgent)
                statusText.text = o.text
                logger.log("speak", snap, heading, o.text)
            }
            is NavOutput.Haptic -> haptics.play(o.kind)
            is NavOutput.Log -> logger.log(o.event, snap, heading, o.detail)
        }
        updateUi(force = true)
    }

    // ------------------------------------------------------------------ buttons

    private fun bindViews() {
        statusText = findViewById(R.id.statusText)
        startOverlay = findViewById(R.id.startOverlay)
        touchShield = findViewById(R.id.touchShield)
        continueButton = findViewById(R.id.continueButton)
        debugText = findViewById(R.id.debugText)
        routeText = findViewById(R.id.routeText)
        calibButton = findViewById(R.id.calibButton)
        calibDistance = findViewById(R.id.calibDistance)
        plateDistance = findViewById(R.id.plateDistance)
        stepLengthEdit = findViewById(R.id.stepLength)
        sightingEdit = findViewById(R.id.sightingDistance)
        plateCalibEdit = findViewById(R.id.plateCalib)
        maxSigmaEdit = findViewById(R.id.maxSigma)
        driftEdit = findViewById(R.id.drift)
        hardwareStepCheck = findViewById(R.id.hardwareStepCheck)
        adaptiveStepCheck = findViewById(R.id.adaptiveStepCheck)
        dimCheck = findViewById(R.id.dimCheck)
        arCheck = findViewById(R.id.arCheck)
        guidanceVolumeEdit = findViewById(R.id.guidanceVolume)
        findViewById<View>(R.id.volumeUpButton).setOnClickListener { adjustVolume(AudioManager.ADJUST_RAISE) }
        findViewById<View>(R.id.volumeDownButton).setOnClickListener { adjustVolume(AudioManager.ADJUST_LOWER) }
        mapView = findViewById(R.id.mapView)
        banner = findViewById(R.id.banner)
        maneuverIcon = findViewById(R.id.maneuverIcon)
        distanceText = findViewById(R.id.distanceText)
        titleText = findViewById(R.id.titleText)
        subtitleText = findViewById(R.id.subtitleText)
        thenChip = findViewById(R.id.thenChip)
        thenIcon = findViewById(R.id.thenIcon)
        stopButton = findViewById(R.id.stopButton)
        etaText = findViewById(R.id.etaText)
        etaDetail = findViewById(R.id.etaDetail)
        toolsPanel = findViewById(R.id.toolsPanel)
        findViewById<View>(R.id.cameraCard).clipToOutline = true

        startOverlay.setOnClickListener { startNavigation() }
        findViewById<View>(R.id.overlayToolsButton).setOnClickListener { toolsPanel.visibility = View.VISIBLE; updateUi(force = true) }
        setupTouchShield()
        stopButton.setOnClickListener { stopNavigation() }
        continueButton.setOnClickListener { engine?.continueAfterArrival() }
        findViewById<View>(R.id.repeatButton).setOnClickListener {
            if (engine?.state == NavState.IDLE) speaker.speak("Press start to begin navigation.") else engine?.repeatInstruction()
        }
        findViewById<View>(R.id.overviewButton).setOnClickListener { mapView.overview = !mapView.overview }
        findViewById<View>(R.id.toolsButton).setOnClickListener { toolsPanel.visibility = View.VISIBLE; setDimmed(false); updateUi(force = true) }
        findViewById<View>(R.id.closeToolsButton).setOnClickListener { toolsPanel.visibility = View.GONE; updateUi(force = true) }
        calibButton.setOnClickListener { toggleCalibration() }
        findViewById<Button>(R.id.plateCalibButton).setOnClickListener { calibratePlate() }
        findViewById<Button>(R.id.markButton).setOnClickListener { surveyMark() }
        findViewById<Button>(R.id.resetStepsButton).setOnClickListener {
            counterSteps = 0; counterDistanceM = 0.0; hardwareStepsSeen = 0; accelStepsSeen = 0
            logger.log("counter_reset", engine?.snapshot(), heading)
            updateUi(force = true)
        }
        findViewById<Button>(R.id.shareButton).setOnClickListener { shareLog() }
        diagButton = findViewById(R.id.diagButton)
        diagButton.setOnClickListener { toggleDiagnostics() }
        findViewById<Button>(R.id.saveButton).setOnClickListener { saveSettings() }
    }

    private fun startNavigation() {
        val e = engine ?: return
        if (e.state != NavState.IDLE && e.state != NavState.FINISHED) return
        e.config = settings.toConfig()
        turnDetector.reset()
        logger.startNew("nav")
        ensureGuidanceVolume()
        logger.log("config", null, heading, e.config.toString().replace(",", ";"))
        e.start(SystemClock.elapsedRealtime())
        shieldUnlocked = false
        setDimmed(true)
        updateUi(force = true)
    }

    private fun stopNavigation() {
        val e = engine ?: return
        if (e.state == NavState.IDLE) return
        e.stop()
        speaker.speak("Navigation stopped.", urgent = true)
        statusText.text = "Navigation stopped."
        logger.startNew("session")
        mapView.overview = true
        setDimmed(false)
        updateUi(force = true)
    }

    /** Raise media volume to the configured level if it is lower (never lowers it). */
    private fun ensureGuidanceVolume() {
        val pct = settings.guidanceVolumePct
        if (pct <= 0) return
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = (max * pct / 100.0).toInt().coerceIn(1, max)
        val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (current < target) {
            try {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            } catch (e: SecurityException) {
                // e.g. Do Not Disturb policy; leave the volume as it is
            }
        }
        logger.log("volume", null, heading, "media=$current->${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/$max target=$pct%")
    }

    /** During navigation volume up is "continue/repeat", so the app offers its own volume step. */
    private fun adjustVolume(direction: Int) {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
    }

    private fun toggleCalibration() {
        if (!calibrating) {
            calibrating = true
            calibSteps = 0
            calibAmplitudes.clear()
            calibButton.text = "Stop"
            val d = calibDistance.text.toString().toDoubleOrNull() ?: 10.0
            speaker.speak("Walk exactly ${fmt(d, 0)} metres at your normal pace, then tap stop.")
            logger.log("calib_start", null, heading, "distance=$d")
        } else {
            calibrating = false
            calibButton.text = "Calibrate step"
            val d = calibDistance.text.toString().toDoubleOrNull() ?: 10.0
            if (calibSteps < 5) {
                speaker.speak("Only $calibSteps steps detected. Calibration not saved.")
                return
            }
            val len = d / calibSteps
            settings.stepLengthM = len
            stepModel.fixedM = len
            val k = StepLengthModel.calibrateK(d, calibAmplitudes)
            if (k != null) { settings.weinbergK = k; stepModel.k = k }
            logger.log("calib_adaptive", null, heading, "k=${k?.let { fmt(it, 4) } ?: "not enough bounce data"}")
            stepLengthEdit.setText(fmt(len, 3))
            engine?.config = settings.toConfig()
            speaker.speak("Step length ${fmt(len, 2)} metres from $calibSteps steps." +
                if (k != null) " Adaptive step length calibrated." else " Not enough movement data for adaptive steps; using a fixed length.")
            logger.log("calib_done", null, heading, "distance=$d steps=$calibSteps stepLength=${fmt(len, 3)}")
        }
    }

    private fun calibratePlate() {
        val d = plateDistance.text.toString().toDoubleOrNull()
        if (d == null || lastMatchHeight <= 0.0) {
            Toast.makeText(this, "Point the camera at a route plate first", Toast.LENGTH_SHORT).show()
            return
        }
        val calib = d * lastMatchHeight
        val lm = lastMatchLandmark
        if (lm != null && lm.rangeFromSize) {
            // A sign facing down the corridor (EXIT): its own calibration, used for "end of the corridor in N metres".
            settings.signSizeCalib = settings.signSizeCalib + (LandmarkMatcher.normalise(lm.text) to calib)
        } else {
            settings.plateSizeCalib = calib
            plateCalibEdit.setText(fmt(calib, 4))
        }
        engine?.config = settings.toConfig()
        logger.log("plate_calib", engine?.snapshot(), heading, "plate=$lastMatchText distance=$d height=${fmt(lastMatchHeight, 4)} calib=${fmt(calib, 4)}")
        Toast.makeText(this, "Plate calibration = ${fmt(calib, 4)}", Toast.LENGTH_SHORT).show()
    }

    private fun surveyMark() {
        val detail = "counterSteps=$counterSteps distance_est=${fmt(counterDistanceM, 2)} " +
            "hw=$hardwareStepsSeen accel=$accelStepsSeen lastOcr=$lastOcrText"
        logger.log("survey_mark", engine?.snapshot(), heading, detail)
        logger.flush()
        Toast.makeText(this, "Marked at $counterSteps steps", Toast.LENGTH_SHORT).show()
    }

    /** Raw sensor CSV: walk 30 counted steps between start and stop, then compare the counts. */
    private fun toggleDiagnostics() {
        if (!diagnostics.running) {
            val report = diagnostics.start()
            diagReport = report.toString()
            diagButton.text = "Stop sensor diagnostic"
            logger.log("diag_start", engine?.snapshot(), heading, diagReport.replace("\n", "; "))
            speaker.speak("Sensor diagnostic started. Walk exactly 30 steps, then tap stop.")
        } else {
            val f = diagnostics.stop()
            diagButton.text = "Sensor diagnostic"
            val result = "detector=${diagnostics.detectorSteps} counter=${diagnostics.counterSteps}"
            diagReport = "Last run: $result\n${f?.name ?: ""}"
            logger.log("diag_stop", engine?.snapshot(), heading, "$result file=${f?.name}")
            speaker.speak("Sensor diagnostic stopped. Step detector ${diagnostics.detectorSteps}, step counter ${diagnostics.counterSteps}.")
            if (f != null && !isFinishing) shareFile(f)
        }
        updateUi(force = true)
    }

    private fun shareLog() {
        logger.flush()
        logger.file?.let { shareFile(it) }
    }

    private fun shareFile(f: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share ${f.name}"))
    }

    private fun fillSettingsFields() {
        stepLengthEdit.setText(fmt(settings.stepLengthM, 3))
        sightingEdit.setText(fmt(settings.sightingDistanceM, 2))
        plateCalibEdit.setText(fmt(settings.plateSizeCalib, 4))
        maxSigmaEdit.setText(fmt(settings.maxSigmaM, 2))
        driftEdit.setText(fmt(settings.driftFraction, 3))
        hardwareStepCheck.isChecked = settings.useHardwareStepDetector
        adaptiveStepCheck.isChecked = settings.adaptiveSteps
        dimCheck.isChecked = settings.dimWhileNavigating
        arCheck.isChecked = settings.useArCore
        guidanceVolumeEdit.setText(settings.guidanceVolumePct.toString())
    }

    private fun saveSettings() {
        stepLengthEdit.text.toString().toDoubleOrNull()?.let { settings.stepLengthM = it }
        sightingEdit.text.toString().toDoubleOrNull()?.let { settings.sightingDistanceM = it }
        plateCalibEdit.text.toString().toDoubleOrNull()?.let { settings.plateSizeCalib = it }
        maxSigmaEdit.text.toString().toDoubleOrNull()?.let { settings.maxSigmaM = it }
        driftEdit.text.toString().toDoubleOrNull()?.let { settings.driftFraction = it }
        settings.useHardwareStepDetector = hardwareStepCheck.isChecked
        stepFusion.reset(preferHardwareSteps)
        settings.adaptiveSteps = adaptiveStepCheck.isChecked
        settings.dimWhileNavigating = dimCheck.isChecked
        if (settings.useArCore != arCheck.isChecked) {
            settings.useArCore = arCheck.isChecked
            applyVisionSetting()
        }
        setDimmed(isNavigating() && !shieldUnlocked)
        stepModel.fixedM = settings.stepLengthM
        stepModel.adaptive = settings.adaptiveSteps
        guidanceVolumeEdit.text.toString().toIntOrNull()?.let { settings.guidanceVolumePct = it }
        engine?.config = settings.toConfig()
        logger.log("settings_saved", engine?.snapshot(), heading, settings.toConfig().toString().replace(",", ";"))
        Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------ physical controls
    //
    // While worn, the screen faces the user's chest, so everything is done with buttons he can find
    // by touch on the edge of the phone (or a headset / Bluetooth remote button):
    //   Volume up (tap)          start · continue after a waypoint · repeat instruction
    //   Volume up (hold)         louder
    //   Volume down (tap)        "where am I?" status
    //   Volume down (hold 2 s)   stop navigation
    //   Headset / remote button  same as volume up tap

    /** The one "do the next thing" action. */
    private fun primaryAction() {
        val e = engine ?: return
        when (e.state) {
            NavState.IDLE, NavState.FINISHED -> startNavigation()
            NavState.AWAITING_CONTINUE -> e.continueAfterArrival()
            // The sign could not be read: he found the door with his cane and confirms it.
            else -> if (!e.confirmArrivalManually()) e.repeatInstruction()
        }
        updateUi(force = true)
    }

    /** Spoken summary of where the user is and what comes next. */
    private fun statusAction() {
        val e = engine
        val r = route
        if (e == null || r == null) return
        val snap = e.snapshot()
        if (snap.state == NavState.IDLE || snap.state == NavState.FINISHED) {
            speaker.speak(WELCOME, urgent = true)
            return
        }
        val g = GuidanceBuilder.build(r, snap, settings.toConfig().arrivalToleranceM)
        val parts = mutableListOf<String>()
        when (snap.state) {
            NavState.LOST -> parts += "Location uncertain. Please stop. Face the nearest door on your left or right, or face along the corridor, and hold the phone up in front of you so I can read a sign."
            NavState.AWAITING_CONTINUE -> parts += "You are at ${snap.segmentTo}. Press volume up to continue."
            NavState.TRACKING -> if (e.manualConfirmAvailable) {
                parts += "I could not read the sign for ${snap.segmentTo}. If you are at the door, press volume up to confirm."
            } else {
                parts += "Heading to ${g.destination}, about ${g.remainingToDestinationM.toInt()} metres away."
                parts += g.distanceM?.let { d -> if (d >= 1.5) "${g.title} in about ${d.toInt()} metres." else "${g.title} now." }
                    ?: "${g.title}."
            }
            else -> {
                parts += "Heading to ${g.destination}, about ${g.remainingToDestinationM.toInt()} metres away."
                parts += g.distanceM?.let { d -> if (d >= 1.5) "${g.title} in about ${d.toInt()} metres." else "${g.title} now." }
                    ?: "${g.title}."
            }
        }
        speaker.speak(parts.joinToString(" "), urgent = true)
        logger.log("status_request", snap, heading)
    }

    private fun isNavigating(): Boolean = engine?.state.let { it != null && it != NavState.IDLE && it != NavState.FINISHED }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val held = event != null && event.repeatCount > 0
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (held) { if (event!!.repeatCount % 3 == 0) adjustVolume(AudioManager.ADJUST_RAISE) }
                else event?.startTracking()
                return true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (!held) { volDownStopFired = false; event?.startTracking(); return true }
                if (!volDownStopFired && event!!.eventTime - event.downTime >= 2000) {
                    volDownStopFired = true
                    if (isNavigating()) stopNavigation() else adjustVolume(AudioManager.ADJUST_LOWER)
                }
                return true
            }
            // Bluetooth camera-shutter remotes, wired headset buttons
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (!held) primaryAction()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Taps are handled on release, so that holding a key can mean something else. */
    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val tap = event != null && !event.isCanceled && event.eventTime - event.downTime < 500
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> { if (tap) primaryAction(); return true }
            KeyEvent.KEYCODE_VOLUME_DOWN -> { if (tap && !volDownStopFired) statusAction(); return true }
        }
        return super.onKeyUp(keyCode, event)
    }

    /** Bluetooth headset (e.g. bone-conduction) play/pause button = primary action. */
    private fun setupMediaSession() {
        val session = MediaSession(this, "E3Navigator")
        session.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val ke: KeyEvent? = if (Build.VERSION.SDK_INT >= 33) {
                    mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION") mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                }
                if (ke != null && ke.action == KeyEvent.ACTION_DOWN && ke.repeatCount == 0) {
                    logger.log("headset_button", engine?.snapshot(), heading, "key=${ke.keyCode}")
                    primaryAction()
                }
                return true
            }
        })
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE)
                .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                .build()
        )
        session.isActive = true
        mediaSession = session
    }

    /** During navigation every touch is swallowed. Testers unlock by holding a finger on the screen for 3 s. */
    private fun setupTouchShield() {
        val unlock = Runnable {
            shieldUnlocked = true
            touchShield.visibility = View.GONE
            setDimmed(false)
            Toast.makeText(this, "Screen unlocked for testing", Toast.LENGTH_SHORT).show()
            logger.log("screen_unlocked", engine?.snapshot(), heading)
        }
        touchShield.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> handler.postDelayed(unlock, 3000)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> handler.removeCallbacks(unlock)
            }
            true
        }
    }

    /** Dim the screen while worn: nobody can see it, it saves battery, and it doesn't glow on the user's chest. */
    private fun setDimmed(dim: Boolean) {
        val lp = window.attributes
        lp.screenBrightness = if (dim && settings.dimWhileNavigating) 0.02f else android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    // ------------------------------------------------------------------ UI

    private fun updateUi(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastUiUpdate < 200) return
        lastUiUpdate = now
        val e = engine
        val snap = e?.snapshot()
        val navigating = e != null && e.state != NavState.IDLE && e.state != NavState.FINISHED
        startOverlay.visibility = if (navigating || toolsPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        touchShield.visibility = if (navigating && !shieldUnlocked && toolsPanel.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        stopButton.visibility = if (navigating) View.VISIBLE else View.INVISIBLE
        continueButton.visibility = if (e?.state == NavState.AWAITING_CONTINUE) View.VISIBLE else View.GONE
        val r = route
        if (e != null && r != null && snap != null) {
            mapView.update(snap)
            updateBanner(r, snap)
        }
        if (toolsPanel.visibility != View.VISIBLE) return

        val ocrAge = if (lastOcrMs == 0L) "-" else "${(now - lastOcrMs) / 1000}s ago"
        debugText.text = buildString {
            if (snap != null) {
                appendLine("State    ${snap.state}${if (snap.offCourse) " (OFF COURSE)" else ""}${if (snap.turnPending) " (turn pending)" else ""}${if (snap.awaitingStartTurn) " (awaiting start turn)" else ""}")
                appendLine("Segment  ${snap.segmentIndex + 1}: ${snap.segmentFrom} -> ${snap.segmentTo}")
                appendLine("Position ${fmt(snap.positionM, 1)} / ${fmt(snap.segmentLengthM, 1)} m   ±${fmt(snap.sigmaM, 2)} m  ${snap.confidence}")
                appendLine("Net turn ${fmt(snap.netTurnDeg, 0)}°   Last landmark ${snap.lastLandmark ?: "-"}")
            }
            val sinceStep = if (lastStepMs == 0L) "never" else "${(now - lastStepMs) / 1000}s ago"
            appendLine("Steps    counter=$counterSteps  hw=$hardwareStepsSeen  accel=$accelStepsSeen  using=${stepFusion.active}  last=$sinceStep")
            appendLine("Distance ${fmt(counterDistanceM, 1)} m  last step ${fmt(lastStepLengthM, 2)} m  " +
                (if (stepModel.isAdaptiveActive) "adaptive (K=${fmt(stepModel.k, 3)})" else "fixed ${fmt(settings.stepLengthM, 3)} m") +
                (if (calibrating) "  CALIBRATING ($calibSteps)" else ""))
            appendLine("ARCore   " + (if (!arMode) "off ($arStatus)" else if (arHealthy) "TRACKING  ${fmt(arDistanceM, 1)} m, segment ${fmt(arFusion.segmentProgressM, 1)} m, ${stepsIgnoredForAr} steps ignored" else "not tracking (${arFailure ?: "waiting"}) -> using steps"))
            appendLine("Camera   pitch ${fmt(sensors.cameraPitchDeg, 0)}°  swing ${fmt(sensors.swingDps, 0)}°/s" +
                (if (snap?.backtracking == true) "   WALKING BACK to ${snap.segmentTo}" else "") +
                (if (engine?.manualConfirmAvailable == true) "   waiting for manual confirm" else ""))
            appendLine("Heading  ${heading?.let { fmt(it, 0) + "°" } ?: "-"} (${sensors.headingSensorName})")
            appendLine("OCR      ${lastOcrText.take(60)} ($ocrAge)")
            if (lastMatchText.isNotEmpty()) appendLine("Plate    $lastMatchText  h=${fmt(lastMatchHeight, 4)}")
            if (diagnostics.running) appendLine("Diag     RUNNING detector=${diagnostics.detectorSteps} counter=${diagnostics.counterSteps}")
            if (diagReport.isNotEmpty()) append(diagReport)
        }
    }

    /** Instruction banner + bottom ETA bar, from the same guidance the voice uses. */
    private fun updateBanner(r: Route, snap: com.example.e3navigator.core.NavSnapshot) {
        val g = GuidanceBuilder.build(r, snap, settings.toConfig().arrivalToleranceM)
        maneuverIcon.maneuver = g.maneuver
        distanceText.visibility = if (g.distanceM != null) View.VISIBLE else View.GONE
        distanceText.text = g.distanceM?.let { distanceLabel(it) } ?: ""
        titleText.text = g.title
        subtitleText.text = g.subtitle ?: ""
        subtitleText.visibility = if (g.subtitle.isNullOrEmpty()) View.GONE else View.VISIBLE
        val colour = Color.parseColor(if (g.warning) "#C5221F" else "#188038")
        (banner.background.mutate() as? GradientDrawable)?.setColor(colour)
        thenChip.visibility = if (g.then != null && !g.warning) View.VISIBLE else View.GONE
        g.then?.let { thenIcon.maneuver = it }
        banner.contentDescription = listOfNotNull(g.distanceM?.let { "In ${distanceLabel(it)}" }, g.title, g.subtitle).joinToString(". ")

        if (snap.state == NavState.IDLE || snap.state == NavState.FINISHED) {
            etaText.text = minutesLabel(r.totalLengthM)
            etaDetail.text = "${r.totalLengthM.toInt()} m · ${r.name}"
        } else {
            etaText.text = minutesLabel(g.remainingToDestinationM)
            val arriveAt = SimpleDateFormat("HH:mm", Locale.getDefault())
                .format(Date(System.currentTimeMillis() + (g.remainingToDestinationM / WALK_SPEED_MPS * 1000).toLong()))
            etaDetail.text = "${g.remainingToDestinationM.toInt()} m · $arriveAt\nto ${g.destination}"
        }
    }

    private fun distanceLabel(m: Double) = if (m < 1.5) "Now" else "${m.toInt()} m"

    private fun minutesLabel(m: Double): String {
        val min = ceil(m / WALK_SPEED_MPS / 60.0).toInt().coerceAtLeast(1)
        return "$min min"
    }

    private fun fmt(x: Double, decimals: Int) = String.format(Locale.US, "%.${decimals}f", x)

    companion object {
        /** Typical walking speed of a cane user, for ETA only. */
        const val WALK_SPEED_MPS = 0.9

        const val WELCOME = "E3 Navigator is ready. Fasten the phone on your chest with the camera facing forward. " +
            "Then press the upper volume button to start. During the walk, press it again to repeat an instruction, " +
            "or after arriving, to continue. Press the lower volume button to hear where you are. " +
            "Hold the lower volume button for two seconds to stop."
    }
}
