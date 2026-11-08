package com.example.e3navigator.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Arriving at E3-06-02: reading the plate, room-number order (01 before, 03+ after), what happens
 * when the sign cannot be read, and the EXIT-sign distance estimate.
 */
class ArrivalTest {
    private val rooms = (1..7).map { "E3-06-0$it" }

    private val route = Route(
        id = "E3TEST", name = "E3 test",
        segments = listOf(
            Segment(
                "S1", "Cheers", "E3-06-02", 18.0, EndAction.ARRIVE,
                arrivalSide = TurnDir.LEFT,
                beforeTargetPlates = listOf("E3-06-01"),
                pastTargetPlates = rooms.drop(2),
                landmarks = listOf(Landmark("L1", "E3-06-02", 18.0, confirmsArrival = true, sightingDistanceM = 0.0)),
            ),
            Segment(
                "S2", "E3-06-02", "the end of the corridor", 30.0, EndAction.TURN_LEFT,
                endsAtWall = true, maxSigmaM = 7.0,
                landmarks = listOf(
                    Landmark("L2", "EXIT", 30.0, announce = "End of the corridor in about {distance}.",
                        sightingDistanceM = 4.0, rangeFromSize = true),
                    Landmark("L2b", "E3-06-07", 30.0, sightingDistanceM = 0.0),
                ),
            ),
            Segment(
                "S3", "the main corridor", "E3-06-02", 25.0, EndAction.ARRIVE,
                arrivalSide = TurnDir.RIGHT, maxSigmaM = 7.0,
                beforeTargetPlates = rooms.drop(2).reversed(),
                pastTargetPlates = listOf("E3-06-01"),
                landmarks = listOf(Landmark("L3", "E3-06-02", 25.0, confirmsArrival = true, sightingDistanceM = 0.0)),
            ),
        ),
    )

    private class Harness(route: Route, config: NavConfig = NavConfig()) {
        val outputs = ArrayList<NavOutput>()
        var t = 0L
        val engine = NavigationEngine(route, config) { outputs += it }

        fun start() = engine.start(t)
        fun steps(n: Int) = repeat(n) { t += 550; engine.onStep(t) }
        fun walkTo(metres: Double) {
            while (engine.snapshot().positionM + engine.config.stepLengthM <= metres + 1e-9) steps(1)
        }
        fun see(text: String, frames: Int = 2, heightFraction: Double = 0.0) = repeat(frames) {
            t += 300; engine.onText(listOf(TextObservation(text, heightFraction)), t)
        }
        fun pause(ms: Long) { var left = ms; while (left > 0) { t += 1000; left -= 1000; engine.onTick(t) } }
        fun speech() = outputs.filterIsInstance<NavOutput.Speak>().map { it.text }
        fun said(fragment: String) = speech().any { it.contains(fragment, ignoreCase = true) }
        fun saidCount(fragment: String) = speech().count { it.contains(fragment, ignoreCase = true) }
        fun log(event: String) = outputs.filterIsInstance<NavOutput.Log>().lastOrNull { it.event == event }?.detail
        fun snap() = engine.snapshot()
    }

    @Test
    fun readingThePlateArrivesAndLogsTheSource() {
        val h = Harness(route)
        h.start()
        h.walkTo(18.0)
        assertTrue(h.said("Stop. E3-06-02 should be here on your left. Turn left to face the door"))
        assertEquals(NavState.TRACKING, h.snap().state) // ±2.3 m: not by distance alone
        h.see("Tutorial Room (E3-06-02)")
        assertEquals(NavState.AWAITING_CONTINUE, h.snap().state)
        assertTrue(h.log("arrived")!!.contains("source=sign"))
    }

    @Test
    fun signNotReadGivesTwoRetriesThenManualConfirm() {
        val h = Harness(route)
        h.start()
        h.walkTo(18.0)
        h.pause(5000)
        assertEquals(1, h.saidCount("Hold the phone up in front of you, facing the door"))
        h.pause(5000)
        assertEquals(1, h.saidCount("Take one small step forward, then hold the phone up"))
        assertFalse(h.engine.manualConfirmAvailable)
        h.pause(5000)
        assertTrue(h.said("Use your cane to find the door"))
        assertTrue(h.engine.manualConfirmAvailable)
        assertTrue(h.engine.confirmArrivalManually())
        assertEquals(NavState.AWAITING_CONTINUE, h.snap().state)
        assertTrue(h.log("arrived")!!.contains("source=manual"))
    }

    @Test
    fun movingRestartsTheSignTimer() {
        val h = Harness(route)
        h.start()
        h.walkTo(18.0)
        h.pause(4000)
        h.steps(1) // the small step
        h.pause(4000)
        assertFalse(h.said("I can't read the sign yet"))
        h.pause(1000)
        assertTrue(h.said("I can't read the sign yet"))
    }

    @Test
    fun plateBeforeTargetExtendsTheSearchInsteadOfLost() {
        // Steps over-counted: the app thinks he is at E3-06-02 but he is facing E3-06-01.
        val h = Harness(route)
        h.start()
        h.walkTo(18.0)
        h.see("E3-06-01")
        assertTrue(h.said("That is E3-06-01. E3-06-02 is the next door ahead. Keep walking slowly"))
        h.steps(9) // 5.9 m more: normally "you may have walked past"
        assertEquals(NavState.TRACKING, h.snap().state)
        assertEquals(2, h.saidCount("E3-06-02 should be here on your left")) // looks again further on
        h.see("E3-06-02")
        assertEquals(NavState.AWAITING_CONTINUE, h.snap().state)
    }

    @Test
    fun withoutTheBeforePlateWalkingOnIsAnOvershoot() {
        val h = Harness(route)
        h.start()
        h.walkTo(18.0)
        h.steps(9) // 5.9 m on
        assertEquals(NavState.LOST, h.snap().state)
    }

    @Test
    fun platePastTargetTurnsHimAroundAndBack() {
        val h = Harness(route)
        h.start()
        h.walkTo(19.0)
        h.see("E3-06-03")
        assertTrue(h.said("That is E3-06-03. You have passed E3-06-02. Turn around; it is the next door behind you"))
        assertTrue(h.snap().backtracking)
        val sPast = h.snap().positionM
        h.steps(3) // walking back: steps now count backwards
        assertTrue(h.snap().positionM < sPast)
        assertTrue(h.said("E3-06-02 should be here on your right")) // door is on the other side now
        h.see("E3-06-02")
        assertEquals(NavState.AWAITING_CONTINUE, h.snap().state)
        assertTrue(h.log("arrived")!!.contains("backtracked=true"))
    }

    @Test
    fun platePastTargetRecoversFromLost() {
        val h = Harness(route)
        h.start()
        h.walkTo(18.0)
        h.steps(9)
        assertEquals(NavState.LOST, h.snap().state)
        h.see("E3-06-04")
        assertEquals(NavState.TRACKING, h.snap().state)
        assertTrue(h.snap().backtracking)
        assertTrue(h.said("You have passed E3-06-02. Turn around; it is behind you"))
    }

    @Test
    fun cameraOdometryIsSignedWhileWalkingBack() {
        val h = Harness(route)
        h.start()
        h.walkTo(19.0)
        h.see("E3-06-03")
        val s0 = h.snap().positionM
        h.t += 500; h.engine.onDisplacement(h.t, -0.6, 0.03)
        assertEquals(s0 - 0.6, h.snap().positionM, 1e-9)
        h.t += 500; h.engine.onDisplacement(h.t, 0.5, 0.03)
        assertEquals(s0 - 0.1, h.snap().positionM, 1e-9)
    }

    @Test
    fun returnLegUsesFallingRoomNumbers() {
        val h = Harness(route)
        h.start()
        h.walkTo(18.0); h.see("E3-06-02"); h.engine.continueAfterArrival()
        h.walkTo(30.0); h.engine.onTurn(TurnEvent(TurnDir.LEFT, -90.0, h.t)); h.steps(3)
        assertEquals(2, h.snap().segmentIndex)
        h.walkTo(20.0)
        h.see("E3-06-05") // a door well before: vibration only, no speech
        assertFalse(h.said("That is E3-06-05"))
        h.see("E3-06-03") // the door just before E3-06-02
        assertTrue(h.said("That is E3-06-03. E3-06-02 is the next door ahead"))
        h.see("E3-06-01", frames = 0)
        assertFalse(h.snap().backtracking)
    }

    @Test
    fun exitSignSizeGivesDistanceToTheEndOfTheCorridor() {
        val key = LandmarkMatcher.normalise("EXIT")
        // calib 0.6: EXIT text at 6 % of the image height => 10 m away
        val h = Harness(route, NavConfig(signSizeCalib = mapOf(key to 0.6)))
        h.start()
        h.walkTo(18.0); h.see("E3-06-02"); h.engine.continueAfterArrival()
        h.walkTo(16.0) // really 20 m in: steps under-counted
        h.see("EXIT", heightFraction = 0.06)
        assertTrue(h.snap().positionM > 19.0)
        assertTrue(h.speech().toString(), h.said("End of the corridor in about 10 metres") || h.said("End of the corridor in about 11 metres"))
    }

    @Test
    fun exitSignWithoutCalibrationUsesTheFixedSightingDistance() {
        val h = Harness(route)
        h.start()
        h.walkTo(18.0); h.see("E3-06-02"); h.engine.continueAfterArrival()
        h.walkTo(26.0)
        h.see("EXIT", heightFraction = 0.06)
        assertEquals(26.0, h.snap().positionM, 0.7) // fused with "read from 4 m": 30 - 4
    }

    @Test
    fun newSegmentChangesTheEpochForOdometry() {
        val h = Harness(route)
        h.start()
        val e0 = h.engine.segmentEpoch
        h.walkTo(18.0); h.see("E3-06-02"); h.engine.continueAfterArrival()
        assertEquals(e0 + 1, h.engine.segmentEpoch)
    }

    @Test
    fun signsReadOnTheTwentyNinthMatch() {
        // Exact OCR output from the 29 Oct log.
        assertTrue(LandmarkMatcher.matches("Faculty of Engineering (E3-06-07) Active Learning Room", "E3-06-07"))
        assertFalse(LandmarkMatcher.matches("Faculty of Engineering (E3-06-07) Active Learning Room", "E3-06-02"))
        assertTrue(LandmarkMatcher.matches("M&E Services Duct", "M&E Services Duct"))
        assertTrue(LandmarkMatcher.matches("Faculty of Englneerlng (E3-06-02) Tutorlal Room", "E3-06-02"))
        assertFalse(LandmarkMatcher.matches("(E060) Tutorial Room", "E3-06-02"))
    }

    @Test
    fun misreadPlateFarAwayIsIgnored() {
        // 29 Oct: at the E3-06-02 door one blurred read gave "E3-06-07", a plate 55 m down the corridor.
        val h = Harness(route)
        h.start()
        h.walkTo(18.0); h.see("E3-06-02"); h.engine.continueAfterArrival()
        h.steps(2)
        h.see("Faculty of Engineering (E3-06-07) Tutorial Room")
        assertTrue(h.snap().positionM < 3.0)
        assertFalse(h.said("Turn left now"))
        assertTrue(h.outputs.filterIsInstance<NavOutput.Log>().any { it.event == "landmark_implausible" })
    }

    @Test
    fun atTheDoorHeIsAskedToHoldThePhoneUpAndToldWhenToLowerIt() {
        val h = Harness(route)
        h.start()
        h.walkTo(18.0)
        assertTrue(h.said("hold the phone up towards it so I can read the sign"))
        h.see("E3-06-02")
        assertTrue(h.said("You can lower the phone"))
    }

    @Test
    fun cameraPointingAtTheFloorWhileASignIsNeeded() {
        val h = Harness(route)
        h.start()
        h.steps(5)
        h.t += 1000; h.engine.onCameraPitch(h.t, -60.0) // walking normally: no sign needed, say nothing
        h.t += 3000; h.engine.onCameraPitch(h.t, -60.0)
        assertFalse(h.said("pointing at the floor"))
        h.walkTo(18.0) // at the door, waiting for the sign
        h.t += 1000; h.engine.onCameraPitch(h.t, -50.0)
        assertFalse(h.said("pointing at the floor")) // a moment's dip is fine
        h.t += 2000; h.engine.onCameraPitch(h.t, -50.0)
        assertTrue(h.said("The camera is pointing at the floor. Lift the phone so it faces forward"))
        h.t += 1000; h.engine.onCameraPitch(h.t, 5.0)
        h.t += 1000; h.engine.onCameraPitch(h.t, -50.0)
        h.t += 2000; h.engine.onCameraPitch(h.t, -50.0)
        assertEquals(1, h.saidCount("pointing at the floor")) // not repeated within 15 s
    }

    @Test
    fun lostMessageAsksForThePhoneToBeHeldUp() {
        assertTrue(NavigationEngine.LOST_MESSAGE.contains("hold the phone up in front of you"))
    }
}
