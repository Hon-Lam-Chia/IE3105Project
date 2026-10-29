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
    private val rooms = (1..7).map { "E3-06-0$it" }
    private val route = Route("E3", "E3", listOf(
        Segment("S1", "Cheers", "E3-06-02", 18.0, EndAction.ARRIVE, arrivalSide = TurnDir.LEFT,
            beforeTargetPlates = listOf("E3-06-01"), pastTargetPlates = rooms.drop(2),
            landmarks = listOf(Landmark("L1", "E3-06-02", 18.0, confirmsArrival = true, sightingDistanceM = 0.0))),
        Segment("S2", "E3-06-02", "the end of the corridor", 55.0, EndAction.TURN_LEFT, startTurn = TurnDir.RIGHT,
            maxSigmaM = 7.0, endsAtWall = true, landmarks = listOf(
                Landmark("L2", "EXIT", 55.0, sightingDistanceM = 4.0, rangeFromSize = true, repeatedElsewhere = true,
                    announce = "End of the corridor in about {distance}."),
                Landmark("L2b", "E3-06-07", 55.0, sightingDistanceM = 0.0))),
        Segment("S3", "the end of the corridor", "the male toilet", 13.5, EndAction.ARRIVE, arrivalSide = TurnDir.LEFT,
            arrivalMessage = "You are at the male toilet. The door is on your left.", landmarks = listOf(
                Landmark("L4", "M&E Services Duct", 12.5, aliases = listOf("Services Duct", "M&E Services"), sightingDistanceM = 0.0, sigmaM = 2.0),
                Landmark("L4b", "EXIT", 13.5, sightingDistanceM = 3.0, rangeFromSize = true, repeatedElsewhere = true),
                Landmark("L4c", "E3-06 MALE", 13.5, aliases = listOf("E3-06 MAL"), confirmsArrival = true, sightingDistanceM = 0.0))),
        Segment("S4", "the male toilet", "the main corridor", 13.5, EndAction.TURN_RIGHT, startTurn = TurnDir.AROUND,
            landmarks = listOf(Landmark("L5", "EXIT", 13.5, sightingDistanceM = 1.0, sigmaM = 1.5, repeatedElsewhere = true))),
        Segment("S5", "the main corridor", "E3-06-02", 47.0, EndAction.ARRIVE, arrivalSide = TurnDir.RIGHT, maxSigmaM = 9.0,
            beforeTargetPlates = rooms.drop(2).reversed(), pastTargetPlates = listOf("E3-06-01"), landmarks = listOf(
                Landmark("L6a", "E3-06-07", 1.0, sightingDistanceM = 0.0, sigmaM = 2.0),
                Landmark("L6b", "E3-06-06", 8.0, sightingDistanceM = 0.0, sigmaM = 4.0),
                Landmark("L3", "E3-06-02", 47.0, confirmsArrival = true, sightingDistanceM = 0.0))),
    ))

    private class Harness(route: Route) {
        val outputs = ArrayList<NavOutput>()
        var t = 0L
        val engine = NavigationEngine(route, NavConfig()) { outputs += it }
        fun steps(n: Int) = repeat(n) { t += 550; engine.onStep(t) }
        fun walkTo(m: Double) { while (engine.snapshot().positionM + 0.65 <= m + 1e-9) steps(1) }
        fun turn(dir: TurnDir, a: Double) { t += 1000; engine.onTurn(TurnEvent(dir, a, t)) }
        fun see(text: String) = repeat(2) { t += 300; engine.onText(listOf(TextObservation(text, 0.0)), t) }
        fun said(f: String) = outputs.filterIsInstance<NavOutput.Speak>().any { it.text.contains(f, ignoreCase = true) }
        fun log(e: String) = outputs.filterIsInstance<NavOutput.Log>().lastOrNull { it.event == e }?.detail
        fun snap() = engine.snapshot()
        fun dump() = outputs.joinToString("\n") { when (it) { is NavOutput.Speak -> "SAY " + it.text; is NavOutput.Log -> "LOG " + it.event + " " + it.detail; else -> "" } }

        /** Start and walk to the toilet walkway (segment S3). */
        fun toWalkway() {
            engine.start(t)
            walkTo(18.0); see("Faculty of Engineering (E3-06-02) Tutorial Room"); engine.continueAfterArrival()
            turn(TurnDir.RIGHT, 90.0)
            walkTo(55.0); turn(TurnDir.LEFT, -90.0); steps(3)
        }
    }

    @Test
    fun toiletFoundWithTheExitSignBesideItAndTheDoorLabel() {
        val h = Harness(route)
        h.toWalkway()
        assertEquals("S3", h.snap().segmentId)
        h.walkTo(8.0) // steps under-counted: really 10.5 m along
        h.see("EXIT)")
        assertEquals(10.5, h.snap().positionM, 1.0)
        h.walkTo(13.2)
        assertTrue(h.dump(), h.said("The male toilet is about 2 metres ahead on your left"))
        assertTrue(h.dump(), h.said("the male toilet should be here on your left. Stop and turn left to face the door"))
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
    fun lostAtTheWalkwayCornerRecoversFromTheRoomPlates() {
        // 29 Oct 18:24: the corner turn was missed, "Location uncertain" for the whole return
        // corridor, although E3-06-06 and E3-06-07 were read when he faced the doors.
        val h = Harness(route)
        h.toWalkway()
        h.walkTo(13.0); h.see("E3-06 MALE"); h.engine.continueAfterArrival()
        h.turn(TurnDir.AROUND, 180.0)
        h.walkTo(13.0)
        h.steps(10) // walked on without the turn being detected
        assertEquals(NavState.LOST, h.snap().state)
        h.see("Faculty of Engineering (E3-06-06) Tutorial Room")
        assertEquals(NavState.TRACKING, h.snap().state)
        assertEquals("S5", h.snap().segmentId)
        assertTrue(h.dump(), h.said("Location confirmed"))
    }

    @Test
    fun lostOnTheWayOutDoesNotJumpToTheReturnLeg() {
        val h = Harness(route)
        h.engine.start(h.t)
        h.walkTo(18.0)
        h.steps(10) // walked past E3-06-02
        assertEquals(NavState.LOST, h.snap().state)
        h.see("EXIT") // the EXIT near Cheers, or any EXIT: never moves him to another segment while lost
        assertEquals("S1", h.snap().segmentId)
        assertEquals(NavState.LOST, h.snap().state)
        h.see("Faculty of Engineering (E3-06-06) Tutorial Room") // a later room: he passed E3-06-02
        assertEquals("S1", h.snap().segmentId)
        assertTrue(h.snap().backtracking)
        assertTrue(h.dump(), h.said("You have passed E3-06-02. Turn around"))
    }

    @Test
    fun cornerExitConfirmsTheTurnBackIntoTheMainCorridor() {
        val h = Harness(route)
        h.toWalkway()
        h.walkTo(13.0); h.see("E3-06 MALE"); h.engine.continueAfterArrival()
        h.turn(TurnDir.AROUND, 180.0)
        h.walkTo(10.0) // under-counted: really at the corner
        h.see("EXIT")
        assertTrue(h.dump(), h.snap().positionM > 11.0) // blended with the step count
        assertTrue(h.dump(), h.said("turn right"))
    }
}
