package com.example.e3navigator.core

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Turns ARCore camera poses into forward progress along the current corridor segment, and decides
 * when to trust them over step counting.
 *
 * Why "progress" and not "distance travelled": on a lanyard the camera swings, and in a crowd the
 * user zig-zags. Adding up every camera movement would count all of that. Instead:
 *  - At the start of each route segment the app calls [resetOrigin]. Progress is measured from
 *    that point.
 *  - For the first [axisLockM] metres progress is the straight-line distance from the origin.
 *    After that, progress is the position projected onto the corridor direction
 *    (origin -> farthest point reached). Sideways movement (swing, dodging, stepping into a door
 *    recess) adds almost nothing; walking back (e.g. "you passed it, turn around") gives
 *    NEGATIVE progress.
 *  - Progress is reported in steps of at least [chunkM], so millimetre jitter never adds up.
 *  - Only horizontal position is used (ARCore's y axis is up), so up-and-down bounce never counts.
 *
 * Hand-over with step counting (no double counting, no lost distance):
 *  - When tracking is lost, the part-chunk walked since the last report is reported at once,
 *    then step counting takes over.
 *  - When tracking returns, the distance walked during the gap was already covered by steps, so
 *    progress is re-based (the gap is not reported again).
 *  - If no pose arrives for [staleMs] (app paused, camera stalled) ARCore is not trusted.
 *  - A position jump of more than [jumpRejectM] between two frames (ARCore re-localising) is
 *    removed rather than counted.
 *
 * [pathTotalM] keeps the old "sum of 0.5 m camera moves" figure, for comparison in the logs only.
 */
class ArOdometryFusion(
    private val chunkM: Double = 0.5,
    private val jumpRejectM: Double = 2.0,
    private val staleMs: Long = 500,
    private val axisLockM: Double = 2.0,
) {
    private var tracking = false
    private var lastPoseMs = Long.MIN_VALUE / 2

    private var lastX = Double.NaN
    private var lastZ = Double.NaN
    private var originX = Double.NaN
    private var originZ = Double.NaN
    private var axisX = 0.0
    private var axisZ = 0.0
    private var axisLocked = false
    private var farthestM = 0.0
    private var originPending = true
    /** Progress already reported since the origin. */
    private var reported = 0.0
    private var rebaseOnNextPose = false

    private var pathAnchorX = Double.NaN
    private var pathAnchorZ = Double.NaN

    /** Old metric: sum of horizontal camera moves in 0.5 m chunks (diagnostic only). */
    var pathTotalM = 0.0
        private set
    /** Signed progress reported to navigation since the app started. */
    var progressTotalM = 0.0
        private set
    /** Part-chunks reported at tracking loss (should be small; for the log). */
    var flushedM = 0.0
        private set
    var rejectedJumps = 0
        private set
    var trackingLosses = 0
        private set

    /** Progress along the current segment from its origin (for the log). */
    val segmentProgressM: Double
        get() = if (originPending || lastX.isNaN()) 0.0 else progressAt(lastX, lastZ, lock = false)

    /** True when ARCore distance should be used and step counting ignored. */
    fun isHealthy(nowMs: Long): Boolean = tracking && nowMs - lastPoseMs <= staleMs

    /** A new route segment started: measure progress from here, along a new direction. */
    fun resetOrigin() {
        originPending = true
        axisLocked = false
        farthestM = 0.0
        reported = 0.0
    }

    /**
     * One ARCore frame. x/z = horizontal camera position (ARCore world, metres; y is up).
     * Returns signed forward progress to report now (0.0 if none).
     */
    fun onPose(nowMs: Long, x: Double, z: Double, isTracking: Boolean): Double {
        if (!isTracking) {
            if (!tracking) return 0.0
            tracking = false
            trackingLosses++
            rebaseOnNextPose = true
            pathAnchorX = Double.NaN
            // Report the part-chunk walked since the last report, so dropouts do not lose distance.
            if (originPending || lastX.isNaN()) return 0.0
            val residual = progressAt(lastX, lastZ, lock = false) - reported
            if (abs(residual) < 0.05 || abs(residual) >= chunkM) return 0.0
            reported += residual
            flushedM += residual
            progressTotalM += residual
            return residual
        }

        if (tracking && !lastX.isNaN()) {
            val jx = x - lastX
            val jz = z - lastZ
            if (hypot(jx, jz) > jumpRejectM) {
                // Re-localisation jump: shift the reference points by the jump so it is not counted.
                rejectedJumps++
                originX += jx; originZ += jz
                pathAnchorX += jx; pathAnchorZ += jz
            }
        }
        tracking = true
        lastPoseMs = nowMs
        lastX = x
        lastZ = z

        // Diagnostic path length (the old method).
        if (pathAnchorX.isNaN()) { pathAnchorX = x; pathAnchorZ = z } else {
            val d = hypot(x - pathAnchorX, z - pathAnchorZ)
            if (d >= chunkM && d <= jumpRejectM) { pathTotalM += d; pathAnchorX = x; pathAnchorZ = z }
        }

        if (originPending) {
            originPending = false
            originX = x; originZ = z
            axisLocked = false
            farthestM = 0.0
            reported = 0.0
            rebaseOnNextPose = false
            return 0.0
        }
        val p = progressAt(x, z, lock = true)
        if (rebaseOnNextPose) {
            // The gap was walked on step counting; do not report it again.
            rebaseOnNextPose = false
            reported = p
            return 0.0
        }
        val d = p - reported
        if (abs(d) < chunkM) return 0.0
        reported = p
        progressTotalM += d
        return d
    }

    /**
     * The corridor direction is the direction from the origin to the farthest point reached so far
     * (once at least [axisLockM] away). Walking forward keeps refining it, so an early sideways
     * dodge does not tilt it for the rest of the segment; walking back does not change it, so
     * backward movement shows as negative progress.
     */
    private fun progressAt(x: Double, z: Double, lock: Boolean): Double {
        val dx = x - originX
        val dz = z - originZ
        val dist = hypot(dx, dz)
        if (lock && dist >= axisLockM && dist > farthestM) {
            farthestM = dist
            axisX = dx / dist; axisZ = dz / dist
            axisLocked = true
        }
        return if (axisLocked) dx * axisX + dz * axisZ else dist
    }
}
