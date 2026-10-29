package com.example.e3navigator.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class OdometryTest {
    /**
     * Feeds 30 frames per second while the user walks [metres] forward at [speed] m/s.
     * [pose] maps (time ms, forward distance) to the camera's (x, z) position.
     */
    private fun walk(
        f: ArOdometryFusion, startMs: Long, metres: Double, speed: Double = 1.2,
        pose: (Long, Double) -> Pair<Double, Double> = { t, fwd -> 0.03 * sin(t / 300.0) to fwd },
    ): Pair<Double, Long> {
        var t = startMs
        var fwd = 0.0
        var total = 0.0
        // Stand still for 2 s first, so ARCore has tracked long enough to be trusted.
        val (x0, z0) = pose(t, 0.0)
        repeat(60) { t += 33; total += f.onPose(t, x0, z0, true) }
        while (fwd < metres) {
            t += 33
            fwd += speed * 0.033
            val (x, z) = pose(t, fwd)
            total += f.onPose(t, x, z, true)
        }
        return total to t
    }

    @Test
    fun straightWalkMeasuresDistance() {
        val f = ArOdometryFusion()
        val (d, _) = walk(f, 0, 20.0)
        assertEquals(20.0, d, 0.6) // within one reporting chunk
    }

    @Test
    fun standingStillJitterAddsNothing() {
        val f = ArOdometryFusion()
        val rnd = java.util.Random(1)
        var total = 0.0
        var t = 0L
        repeat(30 * 60) { // one minute of 5 mm jitter
            t += 33
            total += f.onPose(t, rnd.nextGaussian() * 0.005, rnd.nextGaussian() * 0.005, true)
        }
        assertEquals(0.0, total, 1e-9)
    }

    @Test
    fun turningOnTheSpotAddsNothing() {
        // Phone on the chest, ~15 cm in front of the body's turning axis: two full turns.
        val f = ArOdometryFusion()
        var total = 0.0
        var t = 0L
        for (i in 0..240) {
            t += 33
            val a = i / 240.0 * 4 * PI
            total += f.onPose(t, 0.15 * sin(a), 0.15 * cos(a), true)
        }
        assertEquals(0.0, total, 1e-9)
    }

    @Test
    fun lanyardSwingIsNotCounted() {
        // Swinging 8 cm forward/back and 10 cm sideways at walking frequency.
        val f = ArOdometryFusion()
        val (d, _) = walk(f, 0, 20.0) { t, fwd ->
            0.10 * sin(t / 1000.0 * 2 * PI * 1.8) to fwd + 0.08 * sin(t / 1000.0 * 2 * PI * 1.8 + 1.0)
        }
        assertEquals(20.0, d, 0.6)
    }

    @Test
    fun zigZagCountsOnlyForwardProgress() {
        // Dodging people: 0.6 m left and right every 2 m. The camera path is ~17 % longer than the corridor.
        val f = ArOdometryFusion()
        val (d, _) = walk(f, 0, 20.0) { _, fwd ->
            val phase = (fwd % 4.0) / 4.0
            val lateral = if (phase < 0.5) -0.6 + 2.4 * phase else 1.8 - 2.4 * phase
            lateral to fwd
        }
        assertEquals(20.0, d, 0.7)
        assertTrue("old path method over-counts: ${f.pathTotalM}", f.pathTotalM > 22.0)
    }

    @Test
    fun walkingBackGivesNegativeProgress() {
        val f = ArOdometryFusion()
        val (fwd, t1) = walk(f, 0, 10.0)
        var back = 0.0
        var t = t1
        var z = 10.0
        while (z > 6.0) { t += 33; z -= 1.2 * 0.033; back += f.onPose(t, 0.0, z, true) }
        assertEquals(6.0, fwd + back, 0.6)
        assertTrue(back < -3.0)
    }

    @Test
    fun newSegmentMeasuresAlongNewDirection() {
        val f = ArOdometryFusion()
        walk(f, 0, 10.0)
        f.resetOrigin()
        // Turned left: now walking along -x from (0, 10).
        val (d, _) = walk(f, 20_000, 8.0) { _, fwd -> -fwd to 10.0 }
        assertEquals(8.0, d, 0.6)
    }

    @Test
    fun poseJumpIsNotMovementAndMustRestabilise() {
        val f = ArOdometryFusion()
        var t = 0L
        repeat(60) { t += 33; f.onPose(t, 0.0, 0.0, true) }
        assertTrue(f.isHealthy(t))
        t += 33
        assertEquals(0.0, f.onPose(t, 0.0, 5.0, true), 1e-9) // 5 m in one frame: re-localisation
        assertEquals(1, f.rejectedJumps)
        assertFalse(f.isHealthy(t)) // steps take over until it has tracked steadily again
        var total = 0.0
        var z = 5.0
        repeat(30) { t += 33; z += 0.04; total += f.onPose(t, 0.0, z, true) } // 1 s: not yet trusted
        assertEquals(0.0, total, 1e-9)
        repeat(40) { t += 33; z += 0.04; total += f.onPose(t, 0.0, z, true) }
        assertTrue(f.isHealthy(t))
        assertTrue(total > 0.4) // counts again, but not the untrusted part
        assertTrue(total < 1.2)
    }

    @Test
    fun smallerJumpsThanAStepAreAlsoRejected() {
        // 0.5 m between two frames 33 ms apart is 15 m/s: not walking.
        val f = ArOdometryFusion()
        var t = 0L
        repeat(60) { t += 33; f.onPose(t, 0.0, 0.0, true) }
        t += 33
        assertEquals(0.0, f.onPose(t, 0.0, 0.5, true), 1e-9)
        assertEquals(1, f.rejectedJumps)
    }

    @Test
    fun flickeringTrackingIsNeverTrustedAndNothingIsCountedTwice() {
        // As logged on 29 Oct: tracking on/off every ~150 ms while walking.
        val f = ArOdometryFusion()
        var t = 0L
        var z = 0.0
        var total = 0.0
        var healthyFrames = 0
        repeat(600) { i ->
            t += 33; z += 0.04
            total += f.onPose(t, 0.0, z, (i / 5) % 2 == 0)
            if (f.isHealthy(t)) healthyFrames++
        }
        assertEquals(0, healthyFrames)
        assertEquals(0.0, total, 1e-9) // all of it was step counting's job
    }

    @Test
    fun dropoutReportsThePartChunkSoNothingIsLost() {
        val f = ArOdometryFusion()
        val (before, t1) = walk(f, 0, 10.3)
        val flushed = f.onPose(t1 + 33, 0.0, 10.3, false)
        assertEquals(10.3, before + flushed, 0.08)
        assertTrue(abs(flushed) < 0.5)
    }

    @Test
    fun fallsBackWhenTrackingLostAndDoesNotCountTheGap() {
        val f = ArOdometryFusion()
        val (_, t1) = walk(f, 0, 5.0)
        assertTrue(f.isHealthy(t1))
        f.onPose(t1 + 33, 0.0, 5.0, false) // crowd blocks the camera
        assertFalse(f.isHealthy(t1 + 33))
        // tracking resumes 8 m further on: the gap was covered by step counting, not re-counted here
        var t = t1 + 6000
        var z = 13.0
        var total = f.onPose(t, 0.0, z, true)
        repeat(60) { t += 33; z += 0.04; total += f.onPose(t, 0.0, z, true) }
        assertTrue(f.isHealthy(t))
        // only the movement after it became trusted again is reported: < the 2.4 m walked since resuming
        assertTrue(total < 1.0)
    }

    @Test
    fun staleTrackingIsNotTrusted() {
        val f = ArOdometryFusion()
        var t = 0L
        repeat(60) { t += 33; f.onPose(t, 0.0, 0.0, true) }
        assertTrue(f.isHealthy(t + 400))
        assertFalse(f.isHealthy(t + 800))
    }
}
