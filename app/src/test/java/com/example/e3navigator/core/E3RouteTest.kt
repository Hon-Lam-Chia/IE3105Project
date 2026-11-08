package com.example.e3navigator.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The real E3 route (a copy of assets/routes/e3_route.json; org.json is not available in JVM
 * tests) with OCR text exactly as logged on the 29 Oct walks.
 */
class E3RouteTest {
    /** The real route file, as shipped in the app. */
    private val route = RouteFile.load()

    private class Harness(route: Route) {
        val outputs = ArrayList<NavOutput>()
        var t = 0L
        val engine = NavigationEngine(route, NavConfig()) { outputs += it }
        fun steps(n: Int) = repeat(n) { t += 550; engine.onStep(t) }
        fun walkTo(m: Double) {
            var guard = 0
            while (engine.snapshot().positionM + 0.65 <= m + 1e-9 && guard++ < 400) steps(1)
        }
        fun turn(dir: TurnDir, a: Double) { t += 1000; engine.onTurn(TurnEvent(dir, a, t)) }
        fun see(text: String) = repeat(2) { t += 300; engine.onText(listOf(TextObservation(text, 0.0)), t) }
        fun said(f: String) = outputs.filterIsInstance<NavOutput.Speak>().any { it.text.contains(f, ignoreCase = true) }
        fun saidCount(f: String) = outputs.filterIsInstance<NavOutput.Speak>().count { it.text.contains(f, ignoreCase = true) }
        fun log(e: String) = outputs.filterIsInstance<NavOutput.Log>().lastOrNull { it.event == e }?.detail
        fun snap() = engine.snapshot()
        fun dump() = outputs.joinToString("\n") { when (it) { is NavOutput.Speak -> "SAY " + it.text; is NavOutput.Log -> "LOG " + it.event + " " + it.detail; else -> "" } }

        /** Cheers to E3-06-02's first door (13.95 m), sign read. */
        fun toFirstDoor() {
            engine.start(t)
            walkTo(14.3); see("Faculty of Engineering (E3-06-02) Tutorial Room")
        }

        /** Start and walk to the toilet walkway (segment S3). */
        fun toWalkway() {
            toFirstDoor(); engine.continueAfterArrival()
            turn(TurnDir.RIGHT, 90.0)
            walkTo(50.0); turn(TurnDir.LEFT, -90.0); steps(3)
        }

        /** ...then to the toilet, and start back (segment S4, turned around). */
        fun toReturnWalkway() {
            toWalkway()
            walkTo(14.3); see("E3-06 MALE"); engine.continueAfterArrival()
            turn(TurnDir.AROUND, 180.0)
        }
    }

    @Test
    fun routeFileHasTheMeasuredGeometry() {
        val l = route.segments.associate { it.id to it.lengthM }
        assertEquals(13.95, l["S1"]!!, 1e-9)  // Cheers to E3-06-02's first door
        assertEquals(50.17, l["S2"]!!, 1e-9)  // to the walkway turn (64.12 m from Cheers)
        assertEquals(14.07, l["S3"]!!, 1e-9)  // turn to the toilet
        assertEquals(44.03, l["S5"]!!, 1e-9)  // turn back to E3-06-02's second door
        assertEquals(2, route.segments[0].landmarks.count { it.confirmsArrival })
    }

    @Test
    fun toiletFoundWithTheExitSignBesideItAndTheDoorLabel() {
        val h = Harness(route)
        h.toWalkway()
        assertEquals("S3", h.snap().segmentId)
        h.walkTo(8.0)
        h.see("EXIT)") // readable along the whole walkway: says nothing about where he is yet
        assertEquals(7.8, h.snap().positionM, 1e-9)
        h.walkTo(14.3)
        assertTrue(h.dump(), h.said("Stop. The male toilet should be here on your left. Turn left to face the door"))
        assertEquals(NavState.TRACKING, h.snap().state) // the door label is needed
        h.see("E3-06 MALE")
        assertEquals(NavState.AWAITING_CONTINUE, h.snap().state)
        assertTrue(h.log("arrived")!!.contains("source=sign"))
    }

    @Test
    fun femaleToiletLabelDoesNotCount() {
        assertFalse(LandmarkMatcher.matches("E3-06 FEMALE", "E3-06 MALE"))
        assertTrue(LandmarkMatcher.matches("E3-06 MALE", "E3-06 MALE"))
        assertTrue(LandmarkMatcher.matches("E3-os MAL E3-06 MALE", "E3-06 MALE"))
    }

    @Test
    fun secondDoorOfE3_06_02AlsoCountsAndTheCorridorStartsThere() {
        val h = Harness(route)
        h.engine.start(h.t)
        h.walkTo(14.3) // first door: sign not read, he walks on
        assertTrue(h.said("E3-06-02 should be here on your left"))
        h.walkTo(20.0)
        assertEquals(NavState.TRACKING, h.snap().state) // no "you walked past it" before the second door
        assertTrue(h.dump(), 2 == h.saidCount("E3-06-02 should be here on your left")) // asked again at the second door
        h.see("E3-06-02")
        assertEquals(NavState.AWAITING_CONTINUE, h.snap().state)
        h.engine.continueAfterArrival()
        assertEquals("S2", h.snap().segmentId)
        assertEquals(6.1, h.snap().positionM, 0.7) // 6.1 m along the corridor already
    }

    @Test
    fun lostAtTheWalkwayCornerRecoversFromTheRoomPlates() {
        // 29 Oct 18:24: the corner turn was missed, "Location uncertain" for the whole return
        // corridor, although E3-06-06 and E3-06-07 were read when he faced the doors.
        val h = Harness(route)
        h.toReturnWalkway()
        h.walkTo(14.0)
        h.steps(14) // walked on without the turn being detected
        assertTrue(h.dump(), NavState.LOST == h.snap().state)
        h.see("Faculty of Engineering (E3-06-06) Tutorial Room")
        assertEquals(NavState.TRACKING, h.snap().state)
        assertEquals("S5", h.snap().segmentId)
        assertTrue(h.dump(), h.said("Location confirmed"))
    }

    @Test
    fun lostOnTheWayOutDoesNotJumpToTheReturnLegOrAhead() {
        val h = Harness(route)
        h.engine.start(h.t)
        h.walkTo(14.3)
        h.steps(18) // walked past both E3-06-02 doors
        assertTrue(h.dump(), NavState.LOST == h.snap().state)
        h.see("EXIT") // any EXIT: never moves him to another segment while lost
        assertEquals("S1", h.snap().segmentId)
        assertEquals(NavState.LOST, h.snap().state)
        h.see("Faculty of Engineering (E3-06-03) Tutorial Room") // on the long corridor too, but he has not arrived yet
        assertEquals("S1", h.snap().segmentId)
        assertTrue(h.snap().backtracking)
        assertTrue(h.dump(), h.said("You have passed E3-06-02. Turn around"))
    }

    @Test
    fun cornerExitConfirmsTheTurnBackIntoTheMainCorridor() {
        val h = Harness(route)
        h.toReturnWalkway()
        h.walkTo(16.0) // over-counted: the EXIT ahead says he cannot be past the corner yet
        h.see("EXIT")
        assertTrue(h.dump(), h.snap().positionM < 15.2)
        assertTrue(h.dump(), h.said("turn right"))
    }

    @Test
    fun returnLegArrivesAtTheFirstE3_06_02DoorMet() {
        val h = Harness(route)
        h.toReturnWalkway()
        h.walkTo(13.5); h.turn(TurnDir.RIGHT, 90.0); h.steps(3)
        assertEquals("S5", h.snap().segmentId)
        h.see("E3-06-04") // facing a door on the way: a measured position fix
        h.walkTo(44.4)
        assertTrue(h.dump(), h.said("E3-06-02 should be here on your right"))
        h.see("Faculty of Engineering (E3-06-02) Tutorial Room")
        assertEquals(NavState.FINISHED, h.snap().state)
    }

    @Test
    fun exitSignReadAgainAndAgainWhileWalkingTowardsItNeverPullsHimBack() {
        // The walkway EXIT is visible from far off and read every few seconds (photo, 2 Nov).
        val h = Harness(route)
        h.toWalkway()
        repeat(6) {
            val before = h.snap().positionM
            h.t += 2500; h.see("EXIT)")
            assertEquals(before, h.snap().positionM, 1e-9)
            h.steps(2)
        }
    }

    // ---------------------------------------------------------------- from the 2 Nov walks

    @Test
    fun exitReadAtTheEndWallDoesNotPullHimBack() {
        // 15:20: at the wall, an EXIT read moved him back to 46 m: "In about 2 metres, turn left".
        val h = Harness(route)
        h.toFirstDoor(); h.engine.continueAfterArrival(); h.turn(TurnDir.RIGHT, 90.0)
        h.walkTo(51.0) // at the wall
        val atWall = h.snap().positionM
        h.see("EXIT")
        assertEquals(atWall, h.snap().positionM, 1e-9)
        assertTrue(h.dump(), !h.said("In about 2 metres, turn left"))
    }

    @Test
    fun walkwayExitOnlyLimitsTheEstimate() {
        // 15:03: an EXIT read on the walkway moved him back from 16.9 m to 11.8 m.
        val h = Harness(route)
        h.toWalkway()
        h.walkTo(16.9) // over-counted, past the toilet
        h.see("EXIT")
        assertEquals(14.6, h.snap().positionM, 0.5) // "at least 1 m before the sign": near the toilet, not 5 m back
    }

    @Test
    fun cornerTurnCountsAfterAnAssumedAboutTurn() {
        // 15:21: turning around at the toilet was seen as only -75 degrees; after the about-turn was
        // assumed, the real +77 degree corner turn did not add up, and he was told he had passed it.
        val h = Harness(route)
        h.toWalkway()
        h.walkTo(14.3); h.see("E3-06 MALE"); h.engine.continueAfterArrival()
        h.turn(TurnDir.LEFT, -75.0) // partial about-turn
        h.steps(5)                  // walks off: about-turn assumed
        h.walkTo(14.0)
        h.turn(TurnDir.RIGHT, 77.0) // the corner
        h.steps(3)
        assertTrue(h.dump(), "S5" == h.snap().segmentId)
        assertFalse(h.said("You may have passed the right turn"))
    }

    @Test
    fun stopComesFirstAndEarly() {
        val h = Harness(route)
        h.engine.start(h.t)
        h.walkTo(12.4) // 1.55 m before the first E3-06-02 door
        assertTrue(h.dump(), h.said("Stop. E3-06-02 should be here on your left"))
    }

    @Test
    fun room10AtTheCornerRecoversTheReturnLeg() {
        // 15:04: "E3-06-10 Blended Learning" read ~20 times at the corner while lost; it was not in the route.
        val h = Harness(route)
        h.toReturnWalkway()
        h.walkTo(14.0); h.steps(14)
        assertEquals(NavState.LOST, h.snap().state)
        h.see("College of Design and Engineering (E3-06-10) Blended Learning")
        assertEquals(NavState.TRACKING, h.snap().state)
        assertEquals("S5", h.snap().segmentId)
    }

    @Test
    fun facingTheWrongSideAtE3_06_02() {
        val h = Harness(route)
        h.engine.start(h.t)
        h.walkTo(14.3) // at the first door, asked to turn left
        h.see("College of Design and Engineering (E3-06-15) Blended Learning") // turned right instead
        assertTrue(h.dump(), h.said("That is E3-06-15, on the other side of the corridor. Turn around to face E3-06-02"))
        h.see("E3-06-02")
        assertEquals(NavState.AWAITING_CONTINUE, h.snap().state)
    }

    @Test
    fun theNextDoorIsSaidOnceNotThreeTimes() {
        val h = Harness(route)
        h.toReturnWalkway()
        h.walkTo(13.5); h.turn(TurnDir.RIGHT, 90.0); h.steps(3)
        h.walkTo(42.0)
        repeat(3) { h.t += 2500; h.see("Faculty of Engineering (E3-06-03) Tutorial Room") }
        assertTrue(h.dump(), 1 == h.saidCount("E3-06-02 is the next door ahead"))
    }

    @Test
    fun turnJustAfterThePassedTheTurnWarningIsAccepted() {
        // 2 Nov 15:04: "You may have passed the right turn" 2 s before his right turn registered.
        val h = Harness(route)
        h.toReturnWalkway()
        h.walkTo(14.0); h.steps(9)
        assertEquals(NavState.LOST, h.snap().state)
        h.turn(TurnDir.RIGHT, 74.0)
        assertEquals(NavState.TRACKING, h.snap().state)
        assertTrue(h.dump(), "S5" == h.snap().segmentId)
        assertTrue(h.dump(), h.said("Good, you have turned"))
    }

    @Test
    fun walkwayExitBoundDoesNotReplaceTheToiletLabel() {
        val h = Harness(route)
        h.toWalkway()
        h.walkTo(16.9)
        h.see("EXIT")
        assertEquals(NavState.TRACKING, h.snap().state) // still waiting for "E3-06 MALE"
        h.see("E3-06 MALE")
        assertTrue(h.log("arrived")!!.contains("source=sign"))
    }

    @Test
    fun noLocationUncertainWhileSearchingTheToiletDoor() {
        val h = Harness(route)
        h.toWalkway()
        h.walkTo(14.3) // "Stop. The male toilet should be here..."
        // shuffling at the door looking for the label (short steps), the EXIT ahead in view now and then
        repeat(40) { i -> h.t += 800; h.engine.onStep(h.t, 0.2); if (i % 8 == 0) h.see("EXIT") }
        assertTrue(h.snap().sigmaM > 3.0) // over the walkway limit: this used to give "Location uncertain"
        assertEquals(NavState.TRACKING, h.snap().state)
        assertFalse(h.said("Location uncertain"))
    }
}
