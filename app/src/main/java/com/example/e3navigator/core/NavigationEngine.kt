package com.example.e3navigator.core

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class NavState { IDLE, TRACKING, AWAITING_CONTINUE, LOST, FINISHED }

/**
 * How much the engine may claim about position (report §7, safe localisation failure).
 *  HIGH   σ ≤ preciseCueMaxSigmaM: exact distances ("In about 2 metres, turn left", "Stop. Turn left now.")
 *  MEDIUM above that: approximate cues only ("coming up soon", "turn when your cane finds the opening")
 *  LOW    σ above the segment limit (state LOST): no directions, ask the user to stop until a sign is read
 */
enum class Confidence { HIGH, MEDIUM, LOW }

enum class HapticKind { TURN_SOON, TURN_NOW, CONFIRM, WARNING, ARRIVED }

/** Everything the engine wants the app to do. The engine itself never touches Android APIs. */
sealed interface NavOutput {
    data class Speak(val text: String, val urgent: Boolean = false) : NavOutput
    data class Haptic(val kind: HapticKind) : NavOutput
    data class Log(val event: String, val detail: String = "") : NavOutput
}

data class NavSnapshot(
    val state: NavState,
    val segmentIndex: Int,
    val segmentId: String,
    val segmentFrom: String,
    val segmentTo: String,
    val positionM: Double,
    val segmentLengthM: Double,
    val sigmaM: Double,
    val totalSteps: Int,
    val netTurnDeg: Double,
    val turnPending: Boolean,
    val offCourse: Boolean,
    val awaitingStartTurn: Boolean,
    val lastLandmark: String?,
    val confidence: Confidence = Confidence.HIGH,
    /** Walking back towards a destination he passed. */
    val backtracking: Boolean = false,
)

/**
 * Hybrid visual-inertial route tracker (report Concept C, functions F3–F9).
 *
 * Position is one-dimensional: the current route segment plus the distance walked along it.
 *  - Steps move the estimate forward and grow its uncertainty (dead reckoning, F3).
 *  - Confirmed landmarks correct the estimate with a 1-D Kalman update (F4).
 *  - A turn is accepted only near the expected junction, in the expected direction, and
 *    after further steps confirm it (route-constrained turn detection).
 *  - When uncertainty exceeds the limit, directions stop until a landmark is seen again (F9).
 *
 * All calls must come from a single thread. Time is passed in explicitly so the engine can
 * be tested with simulated walks.
 */
class NavigationEngine(
    val route: Route,
    var config: NavConfig,
    private val out: (NavOutput) -> Unit,
) {
    private class PendingTurn(val sigmaAtTurn: Double) {
        var driftM = 0.0
        var steps = 0
        var distM = 0.0
    }

    var state = NavState.IDLE
        private set

    private var segIndex = 0
    private var s = 0.0
    private var sigmaFix = 0.0
    /** Uncertainty accumulated since the last fix, in metres (sum of step length x drift fraction). */
    private var driftAccum = 0.0
    private var totalSteps = 0
    private var netTurn = 0.0
    private var pending: PendingTurn? = null
    private var offCourse = false
    private var offCourseSteps = 0
    /** A rotation away from the corridor that has not yet lasted long enough to warn about. */
    private var offCoursePending = false
    private var offCoursePendingSteps = 0
    private var lastWarningMs = Long.MIN_VALUE / 2
    private var lastWallCueMs = Long.MIN_VALUE / 2
    private var wallCues = 0
    private var lastLostCueMs = Long.MIN_VALUE / 2
    private var lostReason = ""
    private var lostAtMs = 0L
    private var awaitingStartTurn = false
    private var startTurnSteps = 0
    private var startTurnDist = 0.0
    private var startTurnDrift = 0.0
    private var wallSteps = 0
    private var lastProgressS = 0.0
    private var lostSteps = 0
    private var carrySigma = 0.0
    /** Where the next segment starts, if he arrived at a later door of the destination room. */
    private var carryOffset = 0.0

    // Per-segment announcement flags
    private var announcedSoon = false
    private var announcedNow = false
    private var announcedNear = false
    /** The "coming up" cue was given vaguely; a later sign fix may upgrade it to an exact distance. */
    private var approachCueWasVague = false
    private var arrivalLandmarkSeen = false

    // Arrival at a door whose sign must be read
    /** He passed the destination (a later room plate was read) and is walking back to it. */
    private var backtrack = false
    private var backtrackUsed = false
    /** Extra walking allowed before "you may have passed it", after the plate just before the destination. */
    private var overshootExtraM = 0.0
    /** Re-give the "should be here, face the door" prompt once s reaches this (NaN = off). */
    private var rearmAtS = Double.NaN
    private var signWaitStartMs = -1L
    private var signWaitFirstMs = -1L
    private var signRetries = 0
    private var manualOffered = false
    private var manualArrival = false
    private val orderCooldown = HashMap<String, Long>()
    /** Signs read from a distance with a fixed (guessed) sighting distance already used on this pass. */
    private val distantSignsUsed = HashSet<String>()
    /** Room-order plates already spoken about on this segment (2 Nov: said 3 times in 5 s). */
    private val orderPlatesSpoken = HashSet<String>()

    /** Latest time seen on any input (steps, text, ticks), for timers. */
    private var lastNowMs = 0L
    /** Last time the user moved (a step or camera-measured movement). */
    private var lastMoveMs = 0L

    /** Increases every time a route segment starts (the app re-bases camera odometry on it). */
    var segmentEpoch = 0
        private set

    private val announcedLandmarks = HashSet<String>()
    private val lastFixAt = HashMap<String, Long>()
    private var confirmer = LandmarkConfirmer(config.landmarkMinHits, config.landmarkWindowMs)
    private var lastLandmark: String? = null

    val segment: Segment get() = route.segments[segIndex]

    /** Current 1-sigma position uncertainty in metres. */
    val sigma: Double get() = sigmaFix + driftAccum

    val confidence: Confidence
        get() = when {
            state == NavState.LOST -> Confidence.LOW
            sigma <= config.preciseCueMaxSigmaM -> Confidence.HIGH
            else -> Confidence.MEDIUM
        }
    private var loggedConfidence = Confidence.HIGH

    /** Logs every change of confidence level, so the CSV shows where on the route each level applied. */
    private fun noteConfidence() {
        val c = confidence
        if (c == loggedConfidence) return
        log("confidence", "${loggedConfidence}->$c sigma=${fmt(sigma)} s=${fmt(s)}")
        loggedConfidence = c
    }

    // ------------------------------------------------------------------ control

    fun start(nowMs: Long) {
        confirmer = LandmarkConfirmer(config.landmarkMinHits, config.landmarkWindowMs)
        confirmer.clear()
        announcedLandmarks.clear()
        lastFixAt.clear()
        lastLandmark = null
        totalSteps = 0
        state = NavState.TRACKING
        log("nav_start", "route=${route.id} t=$nowMs stepLength=${config.stepLengthM}")
        speak("Navigation started.")
        beginSegment(0, 0.0, config.startSigmaM, 0.0, speakInstruction = true)
        loggedConfidence = confidence
    }

    fun stop() {
        state = NavState.IDLE
        pending = null
        log("nav_stop")
    }

    /** User confirms they are ready to continue after arriving at a waypoint. */
    fun continueAfterArrival() {
        if (state != NavState.AWAITING_CONTINUE) return
        state = NavState.TRACKING
        // Arrived at the room's second door (past the first): the next segment starts that far on.
        beginSegment(segIndex + 1, carryOffset, carrySigma, 0.0, speakInstruction = true)
    }

    /** Spoken status on demand (e.g. a "repeat" button). */
    fun repeatInstruction() {
        when (state) {
            NavState.IDLE -> speak("Navigation is not running.")
            NavState.TRACKING -> speak(guidanceSummary())
            NavState.AWAITING_CONTINUE -> speak("You are at ${segment.to}. $CONTINUE_PROMPT")
            NavState.LOST -> speak(LOST_MESSAGE)
            NavState.FINISHED -> speak("Navigation complete. You are at ${segment.to}.")
        }
    }

    // ------------------------------------------------------------------ inputs

    /**
     * One detected step. [stepLengthM] is the per-step length from the adaptive step model;
     * null = use the calibrated average. [driftFraction] is how unreliable this source of distance
     * is (uncertainty grows by length x fraction); null = step counting's [NavConfig.driftFraction].
     * Camera-based odometry (ARCore) passes a much smaller value.
     */
    fun onStep(nowMs: Long, stepLengthM: Double? = null, driftFraction: Double? = null) {
        lastNowMs = maxOf(lastNowMs, nowMs)
        step(stepLengthM, driftFraction, signed = false)
        noteConfidence()
    }

    /**
     * Movement measured by the camera (ARCore), already signed along the segment: positive =
     * forward along the route, negative = walking back. Unlike a step, the direction is known.
     */
    fun onDisplacement(nowMs: Long, forwardM: Double, driftFraction: Double? = null) {
        lastNowMs = maxOf(lastNowMs, nowMs)
        step(forwardM, driftFraction, signed = true)
        noteConfidence()
    }

    /** Called about once a second by the app: timers that run while the user stands still. */
    fun onTick(nowMs: Long) {
        lastNowMs = maxOf(lastNowMs, nowMs)
        if (state == NavState.LOST && nowMs - lastLostCueMs >= config.lostReminderMs) {
            lastLostCueMs = nowMs
            speak(LOST_MESSAGE, urgent = true)
            return
        }
        if (state != NavState.TRACKING || pending != null) return
        stoppedNearTurnCue(nowMs)
        val seg = segment
        if (seg.endAction != EndAction.ARRIVE || !seg.hasArrivalLandmark || !announcedNow || manualOffered) return
        if (signWaitStartMs < 0) signWaitStartMs = nowMs
        if (nowMs - maxOf(signWaitStartMs, lastMoveMs) < config.signWaitMs) return
        signWaitStartMs = nowMs
        if (signRetries < config.signRetries) {
            signRetries++
            log("sign_wait_retry", "n=$signRetries s=${fmt(s)} sigma=${fmt(sigma)}")
            phoneLiftAsked = true
            speak(if (signRetries == 1)
                "I can't read the sign yet. Hold the phone up in front of you, facing the door, and keep it still."
            else "I still can't read the sign. Take one small step forward, then hold the phone up towards the door again.")
        } else {
            manualOffered = true
            log("manual_confirm_offered", "s=${fmt(s)} sigma=${fmt(sigma)}")
            haptic(HapticKind.WARNING)
            speak("I can't confirm ${seg.to} from the sign. Use your cane to find the door. " +
                "If it is the right door, press volume up to confirm.")
        }
    }

    /**
     * "In about 2 metres, turn right" was given, and now he has stood still near the turn: he has
     * probably reached it and the distance estimate is a little short. Tell him to turn if his
     * cane finds the opening, rather than waiting for the estimate to catch up.
     */
    private fun stoppedNearTurnCue(nowMs: Long) {
        if (offCourse || awaitingStartTurn) return
        val seg = segment
        val dir = seg.expectedEndTurn ?: return
        if (!announcedSoon || announcedNow || lastMoveMs <= 0L) return
        if (nowMs - lastMoveMs < config.stoppedTurnCueMs) return
        val remaining = seg.lengthM - s
        if (remaining > config.turnAnnounceM + sigma + 1.0) return
        announcedNow = true
        val w = turnWord(dir)
        haptic(HapticKind.TURN_NOW)
        speak("If your cane finds an opening on your $w, turn $w now.", urgent = true)
        log("cue_turn_now_stopped", "remaining=${fmt(remaining)} sigma=${fmt(sigma)}")
    }

    /** True while standing at a destination door waiting for its sign to be read. */
    val waitingForSign: Boolean
        get() = state == NavState.TRACKING && segment.endAction == EndAction.ARRIVE &&
            segment.hasArrivalLandmark && announcedNow

    private var lowPitchSinceMs = -1L
    private var lastPitchCueMs = Long.MIN_VALUE / 2
    /** He has been asked to hold the phone up; tell him when he can let go. */
    private var phoneLiftAsked = false

    /**
     * Camera tilt (degrees, + = up), fed about once a second. While a sign is needed (at a door,
     * or lost) and the camera points at the floor, tell him to lift the phone.
     */
    fun onCameraPitch(nowMs: Long, pitchDeg: Double) {
        lastNowMs = maxOf(lastNowMs, nowMs)
        val signNeeded = state == NavState.LOST || waitingForSign
        if (!signNeeded || pitchDeg > config.lowPitchDeg) {
            lowPitchSinceMs = -1L
            return
        }
        if (lowPitchSinceMs < 0) lowPitchSinceMs = nowMs
        if (nowMs - lowPitchSinceMs < config.lowPitchMs || nowMs - lastPitchCueMs < config.pitchCueCooldownMs) return
        lastPitchCueMs = nowMs
        phoneLiftAsked = true
        log("cue_lift_phone", "pitch=${fmt(pitchDeg)} state=$state")
        speak("The camera is pointing at the floor. Lift the phone so it faces forward.", urgent = true)
    }

    /** True when the user may confirm arrival himself (the sign could not be read). */
    val manualConfirmAvailable: Boolean get() = state == NavState.TRACKING && manualOffered

    /** The user confirms he is at the destination door. Returns false if not offered. */
    fun confirmArrivalManually(): Boolean {
        if (!manualConfirmAvailable) return false
        manualArrival = true
        log("manual_confirm", "s=${fmt(s)} sigma=${fmt(sigma)}")
        arrive()
        return true
    }

    private fun step(stepLengthM: Double?, driftFraction: Double?, signed: Boolean) {
        // Camera odometry going backwards while he is not walking back is the lanyard swinging or
        // him turning on the spot (the camera sits in front of his body), not real movement.
        if (signed && !backtrack && (stepLengthM ?: 0.0) < 0.0) return
        totalSteps++
        when (state) {
            NavState.LOST -> {
                lostSteps++
                if (config.lostReminderSteps > 0 && lostSteps % config.lostReminderSteps == 0) {
                    speak(LOST_MESSAGE, urgent = true)
                }
                return
            }
            NavState.TRACKING -> Unit
            else -> return
        }
        val rawLen = stepLengthM ?: config.stepLengthM
        // Steps carry no direction: while walking back to a passed destination they count backwards.
        val stepLen = if (!signed && backtrack) -rawLen else rawLen
        val stepDrift = abs(stepLen) * (driftFraction ?: config.driftFraction)
        if (abs(stepLen) > 0.0) lastMoveMs = lastNowMs

        if (awaitingStartTurn) {
            startTurnSteps++
            startTurnDist += stepLen
            startTurnDrift += stepDrift
            if (startTurnSteps < config.startTurnGraceSteps) return
            // User walked off without a detected start turn: assume it was made before "continue".
            awaitingStartTurn = false
            log("start_turn_assumed", "steps=$startTurnSteps net_discarded=${fmt(netTurn)}")
            // He is now facing along the segment. Forget the partial rotation seen while turning,
            // or the real turn at the end of the segment no longer adds up (2 Nov: a -75 degree
            // partial about-turn cancelled the +77 degree corner turn, twice).
            netTurn = 0.0
            s += startTurnDist
            driftAccum += startTurnDrift
            checkProgress()
            return
        }

        pending?.let { p ->
            p.steps++
            p.distM += stepLen
            p.driftM += stepDrift
            driftAccum += stepDrift
            if (p.steps >= config.turnConfirmSteps) commitTurn(p)
            return
        }

        // Always count the distance. A rotation away from the corridor is usually the phone twisting
        // on its mount or a dodge; if he really left the corridor, the uncertainty and overshoot checks catch it.
        val seg0 = segment
        val newS = (s + stepLen).coerceAtLeast(0.0)
        if (seg0.endsAtWall && newS > seg0.lengthM) {
            // A corridor that ends at a wall: he physically cannot walk past the end, so the estimate
            // cannot either. Steps there are shuffling at the wall: they add no uncertainty (that
            // used to push him into "location uncertain" while standing at the wall).
            s = seg0.lengthM
            wallSteps++
            val w = seg0.expectedEndTurn?.let { turnWord(it) }
            // 5 s, then 10 s, then every 20 s: he is searching for the turn, not ignoring it.
            val interval = config.wallReminderMs * (1L shl minOf(wallCues, 2))
            if (w != null && pending == null && wallSteps >= 2 && lastNowMs - lastWallCueMs >= interval) {
                lastWallCueMs = lastNowMs
                wallCues++
                haptic(HapticKind.TURN_NOW)
                speak("You are at the end of the corridor. Turn $w.", urgent = true)
                log("cue_at_wall", "steps_at_wall=$wallSteps")
            }
        } else {
            driftAccum += stepDrift
            s = newS
        }
        if (offCoursePending && ++offCoursePendingSteps >= config.offCourseConfirmSteps) {
            offCoursePending = false
            offCourse = true
            offCourseSteps = 0
            log("off_course", "net=${fmt(netTurn)} s=${fmt(s)} (rotation lasted ${config.offCourseConfirmSteps} steps)")
            warn("You may be facing off the corridor. ${correction(-netTurn)}")
        }
        else if (offCourse && ++offCourseSteps >= config.offCourseTimeoutSteps) {
            offCourse = false
            offCoursePending = false
            netTurn = 0.0
            log("off_course_timeout", "steps=$offCourseSteps (assuming the phone twisted, not the user)")
        }

        // Route-specific checks first, so "you passed the turn" wins over the generic message.
        if (!offCourse) checkProgress()
        // Not while he is already at the destination door looking for its sign: shuffling there grows
        // the uncertainty, and "Location uncertain" would interrupt the door search (2 Nov replay).
        if (state == NavState.TRACKING && sigma > (segment.maxSigmaM ?: config.maxSigmaM) && !waitingForSign) {
            goLost("uncertainty", LOST_MESSAGE)
        }
    }

    fun onTurn(ev: TurnEvent) {
        lastNowMs = maxOf(lastNowMs, ev.timestampMs)
        log("turn_event", "dir=${ev.direction} angle=${fmt(ev.angleDeg)} s=${fmt(s)} sigma=${fmt(sigma)} state=$state")
        // Told "you may have passed the turn", then he makes exactly that turn a few seconds later:
        // he was just past the corner (steps over-counted). Accept it (2 Nov 15:04: the turn came 2 s after the warning).
        val expectedTurn = segment.expectedEndTurn
        if (state == NavState.LOST && lostReason == "overshoot_turn" && expectedTurn != null &&
            ev.timestampMs - lostAtMs <= config.lateTurnAcceptMs && matchesTurn(ev.angleDeg, expectedTurn)
        ) {
            log("late_turn_accepted", "angle=${fmt(ev.angleDeg)} after_ms=${ev.timestampMs - lostAtMs}")
            state = NavState.TRACKING
            lostSteps = 0
            haptic(HapticKind.CONFIRM)
            beginSegment(segIndex + 1, 0.0, config.turnFixSigmaM * 2, 0.0, speakInstruction = false)
            speak("Good, you have turned. Walk straight ahead.")
            segment.startInstruction?.let { speak(it) }
            return
        }
        if (state != NavState.TRACKING) return
        netTurn += ev.angleDeg
        val seg = segment

        if (awaitingStartTurn) {
            if (seg.startTurn != null && matchesTurn(netTurn, seg.startTurn)) {
                awaitingStartTurn = false
                netTurn = 0.0
                log("start_turn_done", "dir=${seg.startTurn}")
                haptic(HapticKind.CONFIRM)
                speak("Good. Walk straight ahead.")
            }
            return
        }

        val expected = seg.expectedEndTurn
        if (expected != null && abs(seg.lengthM - s) <= config.turnWindowM + sigma) {
            if (matchesTurn(netTurn, expected)) {
                if (pending == null) {
                    pending = PendingTurn(sigma)
                    offCourse = false
                    offCoursePending = false
                    log("turn_accepted", "net=${fmt(netTurn)} s=${fmt(s)}")
                    haptic(HapticKind.CONFIRM)
                    speak("Good. Now walk straight ahead.")
                }
            } else {
                if (pending != null) {
                    pending = null
                    log("turn_cancelled", "net=${fmt(netTurn)}")
                }
                if (abs(netTurn) >= config.offCourseDeg) {
                    log("wrong_turn", "net=${fmt(netTurn)} expected=$expected")
                    val needed = (if (expected == TurnDir.LEFT) -90.0 else 90.0) - netTurn
                    warn("Wrong way. The route goes ${turnWord(expected)}. ${correction(needed)}")
                }
            }
            return
        }

        // Turning to face the destination door (plates sit on doors in side recesses) is expected.
        if (seg.endAction == EndAction.ARRIVE && abs(seg.lengthM - s) <= config.turnWindowM + sigma) {
            log("turn_at_waypoint", "net=${fmt(netTurn)} s=${fmt(s)}")
            return
        }

        // Not at a junction where a turn is expected.
        if (abs(netTurn) >= config.offCourseDeg) {
            if (offCourse) {
                // Still facing away (or further away): repeat which way to turn, not too often.
                warn("You are still facing off the corridor. ${correction(-netTurn)}")
            } else if (!offCoursePending) {
                // Wait a few steps: a phone twisting on a lanyard looks exactly like this for a moment.
                offCoursePending = true
                offCoursePendingSteps = 0
                log("off_course_candidate", "net=${fmt(netTurn)} s=${fmt(s)}")
            }
        } else if (offCourse) {
            offCourse = false
            offCoursePending = false
            log("back_on_route", "net=${fmt(netTurn)}")
            haptic(HapticKind.CONFIRM)
            speak("Good. You are facing along the corridor again.")
        } else {
            if (offCoursePending) log("off_course_candidate_cleared", "net=${fmt(netTurn)}")
            offCoursePending = false
            log("turn_ignored", "net=${fmt(netTurn)} s=${fmt(s)}")
        }
    }

    /** OCR results from one camera frame. */
    fun onText(observations: List<TextObservation>, nowMs: Long) {
        lastNowMs = maxOf(lastNowMs, nowMs)
        if (state != NavState.TRACKING && state != NavState.LOST) return
        val countedThisFrame = HashSet<String>() // one hit per landmark per frame, however many text boxes match
        for (obs in observations) {
            val candidates = ArrayList<Pair<Int, Landmark>>()
            route.segments.forEachIndexed { i, seg ->
                seg.landmarks.forEach { lm -> if (LandmarkMatcher.matches(obs.text, lm)) candidates += i to lm }
            }
            if (candidates.isEmpty()) continue
            val chosen = chooseCandidate(candidates)
            if (chosen == null) {
                log("landmark_out_of_sequence", "text=${obs.text}")
                continue
            }
            if (!countedThisFrame.add(chosen.second.id)) continue
            if (confirmer.hit(chosen.second.id, nowMs)) {
                handleLandmark(chosen.first, chosen.second, obs.heightFraction, nowMs)
            }
        }
        handleRoomOrder(observations, nowMs)
        noteConfidence()
    }

    // ------------------------------------------------------------------ internals

    /**
     * Room numbers in order (e.g. E3-06-01 ... 07): seeing another room's plate tells which side of
     * the destination he is on. Order only; plate positions are not needed.
     */
    private fun handleRoomOrder(observations: List<TextObservation>, nowMs: Long) {
        if (state != NavState.TRACKING && state != NavState.LOST) return
        val seg = segment
        if (seg.endAction != EndAction.ARRIVE) return
        if (seg.beforeTargetPlates.isEmpty() && seg.pastTargetPlates.isEmpty()) return
        val counted = HashSet<String>()
        for (o in observations) {
            for (p in seg.beforeTargetPlates) {
                if (LandmarkMatcher.matches(o.text, p) && counted.add(p) && confirmOrder(p, nowMs)) {
                    onBeforePlate(seg, p)
                    return
                }
            }
            for (p in seg.pastTargetPlates) {
                if (LandmarkMatcher.matches(o.text, p) && counted.add(p) && confirmOrder(p, nowMs)) {
                    onPastPlate(seg, p)
                    return
                }
            }
        }
    }

    private fun confirmOrder(plate: String, nowMs: Long): Boolean {
        if (!confirmer.hit("order:$plate", nowMs)) return false
        val last = orderCooldown[plate]
        if (last != null && nowMs - last < config.landmarkCooldownMs) return false
        orderCooldown[plate] = nowMs
        return true
    }

    /** A plate BEFORE the destination: not there yet. */
    private fun onBeforePlate(seg: Segment, plate: String) {
        val adjacent = plate == seg.beforeTargetPlates.last()
        val firstTime = orderPlatesSpoken.add(plate)
        log("plate_before_target", "plate=$plate adjacent=$adjacent s=${fmt(s)} sigma=${fmt(sigma)} state=$state backtrack=$backtrack")
        haptic(HapticKind.CONFIRM)
        val ahead = seg.arrivalSide?.let { " on your ${turnWord(it)}" } ?: ""
        if (state == NavState.LOST) {
            if (!adjacent) {
                speak("That is $plate. ${seg.to} is further ahead.")
                return
            }
            relocaliseNearTarget(seg.lengthM - config.pastPlateOffsetM, backwards = false)
            speak("That is $plate. ${seg.to} is the next door ahead$ahead. Walk slowly.")
            return
        }
        if (backtrack) {
            // Walked back too far: the destination is behind him again.
            relocaliseNearTarget(seg.lengthM - config.pastPlateOffsetM, backwards = false)
            speak("That is $plate. You have gone back past ${seg.to}. Turn around; it is the next door.", urgent = true)
            return
        }
        val nearTarget = announcedNow || seg.lengthM - s <= config.arrivalToleranceM + 1.0
        if (nearTarget) {
            // The estimate says "here", but this is the door before: keep looking a little further.
            overshootExtraM = config.beforePlateAllowanceM
            rearmAtS = s + 1.5
            signRetries = 0
            signWaitStartMs = -1L
            if (firstTime) speak("That is $plate. ${seg.to} is the next door ahead. Keep walking slowly.")
        } else if (adjacent && firstTime) {
            speak("That is $plate. ${seg.to} is the next door ahead.")
        }
    }

    /** A plate AFTER the destination: he has passed it, so turn around and walk back. */
    private fun onPastPlate(seg: Segment, plate: String) {
        val adjacent = plate == seg.pastTargetPlates.first()
        log("plate_past_target", "plate=$plate adjacent=$adjacent s=${fmt(s)} sigma=${fmt(sigma)} state=$state")
        haptic(HapticKind.WARNING)
        if (backtrack && state == NavState.TRACKING) return // already walking back
        val sPast = seg.lengthM + config.pastPlateOffsetM
        relocaliseNearTarget(if (state == NavState.LOST) sPast else maxOf(s, sPast), backwards = true)
        val where = if (adjacent) "it is the next door behind you" else "it is behind you"
        speak("That is $plate. You have passed ${seg.to}. Turn around; $where.", urgent = true)
    }

    private fun relocaliseNearTarget(sNew: Double, backwards: Boolean) {
        val wasLost = state == NavState.LOST
        state = NavState.TRACKING
        lostSteps = 0
        s = sNew.coerceAtLeast(0.0)
        if (wasLost) {
            sigmaFix = config.orderFixSigmaM
            driftAccum = 0.0
        }
        pending = null
        offCourse = false
        offCoursePending = false
        awaitingStartTurn = false
        netTurn = 0.0
        backtrack = backwards
        if (backwards) backtrackUsed = true
        overshootExtraM = if (backwards) 0.0 else config.beforePlateAllowanceM
        rearmAtS = Double.NaN
        announcedNow = false
        announcedNear = true
        signRetries = 0
        signWaitStartMs = -1L
        manualOffered = false
        log("relocalised_by_room_order", "s=${fmt(s)} sigma=${fmt(sigma)} backtrack=$backwards wasLost=$wasLost")
    }

    private fun chooseCandidate(cands: List<Pair<Int, Landmark>>): Pair<Int, Landmark>? {
        if (cands.isEmpty()) return null
        fun priority(segI: Int): Int? = when {
            segI == segIndex -> 0
            // Lost before reaching a destination that must be confirmed (E3-06-02, the toilet):
            // never skip ahead to the next segment. Room order handles "you passed it".
            segI == segIndex + 1 && state == NavState.LOST && segment.endAction == EndAction.ARRIVE -> null
            segI == segIndex + 1 -> 1
            // Lost: the current or next segment only (handled above), never an earlier or a far
            // later one. The return leg passes the same rooms as the outward leg: reading E3-06-06
            // when lost on the way out must not jump to the return leg.
            state == NavState.LOST -> null
            else -> null
        }
        // Same priority (e.g. two EXIT signs on one segment): take the one nearest the current estimate.
        fun gap(c: Pair<Int, Landmark>): Double =
            if (c.first == segIndex) abs(c.second.positionM - (c.second.sightingDistanceM ?: config.sightingDistanceM) - s) else c.second.positionM
        // Lost: a sign that also appears elsewhere (EXIT) may only correct the current segment.
        val usable = if (state == NavState.LOST) cands.filter { it.first == segIndex || !it.second.repeatedElsewhere } else cands
        return usable.mapNotNull { c -> priority(c.first)?.let { it to c } }
            .minWithOrNull(compareBy<Pair<Int, Pair<Int, Landmark>>> { it.first }.thenBy { gap(it.second) })?.second
    }

    private fun handleLandmark(segI: Int, lm: Landmark, heightFraction: Double, nowMs: Long) {
        val last = lastFixAt[lm.id]
        if (last != null && nowMs - last < config.landmarkCooldownMs) return
        lastFixAt[lm.id] = nowMs

        val calibrated = lm.rangeFromSize && heightFraction > 0 &&
            (config.signSizeCalib[LandmarkMatcher.normalise(lm.text)] ?: 0.0) > 0
        val range = lm.readRangeM
        if (range != null && range.size == 2 && !calibrated) {
            boundByLandmark(segI, lm, range[0], range[1])
            return
        }
        val d = sightingDistance(lm, heightFraction)
        val sObs = (lm.positionM - d).coerceAtLeast(0.0)
        // A sign seen from far off (EXIT) keeps being read as he walks towards it. With a fixed,
        // guessed sighting distance every read says "3 m before it" and dragged the position back
        // (29 Oct: 53.7 m pulled towards 51 m at the corridor end). Use only the first read per pass,
        // unless the distance is measured from the text size.
        val fixedDistance = (lm.sightingDistanceM ?: 0.0) > 0.0 && d == lm.sightingDistanceM
        if (fixedDistance && segI == segIndex && state == NavState.TRACKING && lm.id in distantSignsUsed) {
            log("landmark_repeat_ignored", "id=${lm.id} s=${fmt(s)}")
            return
        }
        if (fixedDistance) distantSignsUsed += lm.id
        lastLandmark = lm.text
        log("landmark_confirmed", "id=${lm.id} text=${lm.text} seg=${route.segments[segI].id} sObs=${fmt(sObs)} s=${fmt(s)} sigma=${fmt(sigma)} range=${fmt(d)} state=$state")

        val lmSigma = lm.sigmaM ?: config.landmarkSigmaM
        if (state == NavState.LOST) {
            if (segI != segIndex) {
                beginSegment(segI, sObs, lmSigma, 0.0, speakInstruction = false)
            } else {
                s = sObs
                sigmaFix = lmSigma
                driftAccum = 0.0
                netTurn = 0.0
                pending = null
                offCourse = false
                offCoursePending = false
                awaitingStartTurn = false
                backtrack = false
            }
            state = NavState.TRACKING
            lostSteps = 0
            if (lm.confirmsArrival) arrivalLandmarkSeen = true
            announcedLandmarks += lm.id
            log("relocalised", "seg=${segment.id} s=${fmt(s)}")
            haptic(HapticKind.CONFIRM)
            if (phoneLiftAsked && !lm.confirmsArrival) {
                phoneLiftAsked = false
                speak("Got it. You can lower the phone.")
            }
            speak("Location confirmed. " + (renderAnnounce(lm)?.let { "$it " } ?: "") + guidanceSummary())
            checkProgress()
            return
        }

        // TRACKING
        if (segI == segIndex) {
            if (pending != null) {
                log("landmark_ignored", "turn pending")
                return
            }
            if (!fuse(sObs, lmSigma)) return
            oppositeSideHint(lm)
        } else if (segI == segIndex + 1) {
            val seg = segment
            val nearEnd = s >= seg.lengthM - config.turnWindowM - sigma
            val canAdvance = pending != null ||
                seg.endAction == EndAction.CONTINUE ||
                (seg.expectedEndTurn != null && nearEnd)
            if (!canAdvance) {
                log("landmark_out_of_sequence", "id=${lm.id}")
                return
            }
            if (pending == null && seg.expectedEndTurn != null) log("turn_inferred_from_landmark", "id=${lm.id}")
            val hadTurn = pending != null || seg.expectedEndTurn != null
            beginSegment(segI, sObs, lmSigma, 0.0, speakInstruction = false)
            if (hadTurn) speak("You have turned.")
            route.segments[segI].startInstruction?.let { speak(it) }
        } else {
            log("landmark_out_of_sequence", "id=${lm.id}")
            return
        }

        if (lm.confirmsArrival) arrivalLandmarkSeen = true
        if (lm.announce != null && announcedLandmarks.add(lm.id)) renderAnnounce(lm)?.let { speak(it) }
        checkProgress()
    }

    /**
     * A sign readable over a stretch [minM, maxM] before it: he is somewhere in that stretch.
     * Correct the position only if the estimate is outside it.
     */
    private fun boundByLandmark(segI: Int, lm: Landmark, minM: Double, maxM: Double) {
        lastLandmark = lm.text
        if (state != NavState.TRACKING || segI != segIndex || pending != null) {
            log("landmark_bound_ignored", "id=${lm.id} seg=${route.segments[segI].id} state=$state")
            return
        }
        val lo = lm.positionM - maxM
        val hi = lm.positionM - minM
        val target = when {
            s > hi -> hi
            s < lo -> lo
            else -> null
        }
        if (target == null) {
            log("landmark_bound_ok", "id=${lm.id} s=${fmt(s)} within ${fmt(lo)}..${fmt(hi)}")
            return
        }
        log("landmark_bound_applied", "id=${lm.id} s=${fmt(s)} -> ${fmt(target)} (readable ${fmt(lo)}..${fmt(hi)})")
        // A bound is a hard physical limit ("he cannot be past the sign"), but not a precise fix: move
        // the estimate to the limit and leave the uncertainty as it is, so it cannot by itself make
        // the estimate good enough to "arrive" without the door sign (2 Nov replay).
        s = target
        checkProgress()
    }

    /** 1-D Kalman update of the along-segment position with a landmark observation. False = rejected. */
    private fun fuse(sObs: Double, obsSigma: Double = config.landmarkSigmaM): Boolean {
        val priorVar = sigma * sigma
        val obsVar = obsSigma * obsSigma
        val innovation = sObs - s
        if (abs(innovation) > config.maxFixJumpSigmas * sigma + config.maxFixJumpExtraM) {
            log("landmark_implausible", "sObs=${fmt(sObs)} s=${fmt(s)} sigma=${fmt(sigma)} (would jump ${fmt(innovation)} m: misread?)")
            return false
        }
        if (abs(innovation) > 3.0 * sqrt(priorVar + obsVar)) {
            // The camera reading is far more trustworthy than a badly drifted step count.
            log("large_correction", "from=${fmt(s)} to=${fmt(sObs)}")
            s = sObs
            sigmaFix = obsSigma
        } else {
            val k = priorVar / (priorVar + obsVar)
            s += k * innovation
            sigmaFix = sqrt((1 - k) * priorVar)
        }
        driftAccum = 0.0
        log("position_fix", "s=${fmt(s)} sigma=${fmt(sigma)}")
        if (approachCueWasVague && sigma <= config.preciseCueMaxSigmaM) {
            // Now we know better: allow the exact "in about N metres" cue.
            approachCueWasVague = false
            announcedSoon = false
            announcedNear = false
        }
        return true
    }

    private fun checkProgress() {
        if (state != NavState.TRACKING || pending != null || awaitingStartTurn || offCourse) return
        val seg = segment
        val remaining = seg.lengthM - s
        // Exact distances only when the estimate is good; otherwise vaguer wording, given earlier.
        val precise = sigma <= config.preciseCueMaxSigmaM
        // The "coming up" cue leads the "Stop" cue (which itself comes stopLeadM early) by about 2 m.
        val announceAt = config.turnAnnounceM + config.stopLeadM + if (precise) 0.0 else sigma
        progressCue(seg, remaining, precise)

        when (seg.endAction) {
            EndAction.TURN_LEFT, EndAction.TURN_RIGHT -> {
                val w = turnWord(seg.expectedEndTurn!!)
                val turnNowAt = config.turnNowM + config.stopLeadM
                if (!announcedSoon && remaining <= announceAt && remaining > turnNowAt) {
                    announcedSoon = true
                    haptic(HapticKind.TURN_SOON)
                    approachCueWasVague = !precise
                    speak(if (precise) "In about ${metres(remaining)}, turn $w." else "The $w turn is coming up soon. Slow down.")
                    log("cue_turn_soon", "remaining=${fmt(remaining)}")
                }
                if (!announcedNow && remaining <= turnNowAt) {
                    announcedNow = true
                    announcedSoon = true
                    haptic(HapticKind.TURN_NOW)
                    speak(
                        if (precise) "Stop. Turn $w now."
                        else "Stop. The $w turn should be here. Turn $w when your cane finds the opening.",
                        urgent = true,
                    )
                    log("cue_turn_now", "remaining=${fmt(remaining)}")
                }
                if (!seg.endsAtWall && -remaining > config.overshootM + sigma) {
                    goLost("overshoot_turn", "You may have passed the $w turn. Please stop.")
                }
            }
            EndAction.CONTINUE -> {
                if (remaining <= 0) {
                    if (segIndex == route.segments.lastIndex) finish()
                    else beginSegment(segIndex + 1, -remaining, sigmaFix, driftAccum, speakInstruction = true)
                }
            }
            EndAction.ARRIVE -> {
                if (backtrack) {
                    checkBacktrackArrival(seg, remaining)
                    return
                }
                if (announcedNow && !rearmAtS.isNaN() && s >= rearmAtS) {
                    // Read the plate before the destination; now far enough on to look again.
                    announcedNow = false
                    rearmAtS = Double.NaN
                    signRetries = 0
                    manualOffered = false
                }
                val side = seg.arrivalSide?.let { " on your ${turnWord(it)}" } ?: ""
                val stopAt = config.arrivalToleranceM + config.stopLeadM
                if (!announcedNear && remaining <= announceAt && remaining > stopAt) {
                    announcedNear = true
                    approachCueWasVague = !precise
                    speak(cap(if (precise) "${seg.to} is about ${metres(remaining)} ahead$side."
                        else "${seg.to} is coming up soon$side. Slow down."))
                    log("cue_approaching", "remaining=${fmt(remaining)}")
                }
                // Destinations with no readable sign (e.g. a pictogram-only toilet door) arrive by steps alone.
                if (remaining <= config.arrivalToleranceM &&
                    (sigma <= config.arrivalMaxSigmaM || arrivalLandmarkSeen || !seg.hasArrivalLandmark)
                ) {
                    arrive()
                    return
                }
                if (!announcedNow && remaining <= stopAt) {
                    announcedNow = true
                    // "Stop" first: the rest of the sentence takes a few seconds to say.
                    val prompt = seg.arrivalSide?.let {
                        "Stop. ${cap(seg.to)} should be here$side. Turn ${turnWord(it)} to face the door, " +
                            "and hold the phone up towards it so I can read the sign."
                    } ?: "${cap(seg.to)} should be just ahead. Slow down while I look for the sign."
                    if (seg.arrivalSide != null && seg.hasArrivalLandmark) phoneLiftAsked = true
                    speak(cap(prompt))
                    // A second door of the same room further on: if this one's sign is not read and he
                    // walks on, prompt again there.
                    nextDoorS(seg)?.let { rearmAtS = if (rearmAtS.isNaN()) it - config.arrivalToleranceM else minOf(rearmAtS, it - config.arrivalToleranceM) }
                    signWaitStartMs = lastNowMs
                    if (signWaitFirstMs < 0) signWaitFirstMs = lastNowMs
                    log("cue_looking_for_waypoint", "sigma=${fmt(sigma)}")
                }
                if (-remaining > config.overshootM + sigma + overshootExtraM + laterDoorsM(seg)) {
                    goLost("overshoot_waypoint", "You may have walked past ${seg.to}. Please stop.")
                }
            }
        }
    }

    /** Extra length covered by later doors of the destination room (E3-06-02 has two, 6.1 m apart). */
    private fun laterDoorsM(seg: Segment): Double =
        (seg.landmarks.filter { it.confirmsArrival }.maxOfOrNull { it.positionM } ?: seg.lengthM)
            .minus(seg.lengthM).coerceAtLeast(0.0)

    /** Position of a later door of the destination room (past the target door), if any. */
    private fun nextDoorS(seg: Segment): Double? =
        seg.landmarks.filter {
            it.confirmsArrival && it.positionM > seg.lengthM + 0.5 && it.positionM > s + config.arrivalToleranceM
        }.minOfOrNull { it.positionM }

    /**
     * While waiting at the destination door, he faced the door on the other side of the corridor
     * (e.g. E3-06-15 opposite E3-06-02): say so, once.
     */
    private fun oppositeSideHint(lm: Landmark) {
        val seg = segment
        val want = seg.arrivalSide ?: return
        val side = lm.side ?: return
        if (!waitingForSign || lm.confirmsArrival) return
        val facingWant = if (backtrack) opposite(want) else want
        if (side == facingWant || !orderPlatesSpoken.add("opposite:" + lm.text)) return
        log("opposite_side_plate", "id=${lm.id}")
        speak("That is ${lm.text}, on the other side of the corridor. Turn around to face ${seg.to}.", urgent = true)
    }

    /** Walking back to a destination he passed (direction reversed, so the door is on the other side). */
    private fun checkBacktrackArrival(seg: Segment, remaining: Double) {
        if (abs(remaining) <= config.arrivalToleranceM &&
            (sigma <= config.arrivalMaxSigmaM || arrivalLandmarkSeen || !seg.hasArrivalLandmark)
        ) {
            arrive()
            return
        }
        if (!announcedNow && abs(remaining) <= config.arrivalToleranceM) {
            announcedNow = true
            signWaitStartMs = lastNowMs
            if (signWaitFirstMs < 0) signWaitFirstMs = lastNowMs
            val side = seg.arrivalSide?.let { turnWord(opposite(it)) }
            speak(
                if (side != null) "Stop. ${seg.to} should be here on your $side. Turn $side to face the door, " +
                    "and hold the phone up towards it so I can read the sign."
                else "Stop. ${seg.to} should be here. Face the door and hold the phone up towards it so I can read the sign.",
                urgent = true,
            )
            log("cue_looking_for_waypoint", "backtrack sigma=${fmt(sigma)}")
        }
        if (remaining > config.overshootM + sigma) {
            goLost("overshoot_backtrack", "You may have walked back past ${seg.to}. Please stop.")
        }
    }

    /** Spoken correction for a signed rotation still needed (degrees, + = right). */
    private fun correction(neededDeg: Double): String {
        val c = TurnDetector.angleDiff(neededDeg, 0.0)
        return when {
            abs(c) >= 135.0 -> "Turn around, then walk straight."
            abs(c) >= 30.0 -> "Turn ${if (c > 0) "right" else "left"}, about a quarter turn, then walk straight."
            c > 0 -> "Turn slightly right."
            else -> "Turn slightly left."
        }
    }

    /** A warning, at most once per [NavConfig.warningCooldownMs] so a twisting phone cannot make it chatter. */
    private fun warn(text: String) {
        if (lastNowMs - lastWarningMs < config.warningCooldownMs) {
            log("warning_suppressed", text)
            return
        }
        lastWarningMs = lastNowMs
        haptic(HapticKind.WARNING)
        speak(text, urgent = true)
    }

    private fun opposite(d: TurnDir): TurnDir = when (d) {
        TurnDir.LEFT -> TurnDir.RIGHT
        TurnDir.RIGHT -> TurnDir.LEFT
        TurnDir.AROUND -> TurnDir.AROUND
    }

    /** Announcement text; "{distance}" becomes the distance left on the segment (skipped when a turn cue is due anyway). */
    private fun renderAnnounce(lm: Landmark): String? {
        val a = lm.announce ?: return null
        if (!a.contains("{distance}")) return a
        val remaining = segment.lengthM - s
        if (remaining <= config.turnAnnounceM || sigma > config.preciseCueMaxSigmaM) return null
        return a.replace("{distance}", metres(remaining))
    }

    /** "Still on track" update every [NavConfig.progressIntervalM] on long stretches. */
    private fun progressCue(seg: Segment, remaining: Double, precise: Boolean) {
        if (s - lastProgressS < config.progressIntervalM) return
        lastProgressS = s
        if (remaining <= config.turnAnnounceM + 5.0 + (if (precise) 0.0 else sigma)) return
        val target = when (seg.endAction) {
            EndAction.TURN_LEFT, EndAction.TURN_RIGHT -> "the ${turnWord(seg.expectedEndTurn!!)} turn"
            EndAction.ARRIVE -> seg.to
            EndAction.CONTINUE -> "the end of this section"
        }
        val dist = if (precise) metres(remaining) else "${((remaining / 5.0).roundToInt() * 5).coerceAtLeast(5)} metres"
        speak("Keep going straight. About $dist to $target.")
        log("cue_progress", "remaining=${fmt(remaining)} sigma=${fmt(sigma)}")
    }

    private fun commitTurn(p: PendingTurn) {
        val next = segIndex + 1
        val sStart = p.distM
        log("turn_committed", "steps_after=${p.steps}")
        haptic(HapticKind.CONFIRM)
        beginSegment(next, sStart, minOf(p.sigmaAtTurn, config.turnFixSigmaM), p.driftM, speakInstruction = true)
    }

    private fun arrive() {
        val seg = segment
        carrySigma = minOf(sigma, config.landmarkSigmaM)
        val overrun = s - seg.lengthM
        carryOffset = if (arrivalLandmarkSeen && overrun >= 1.5) overrun else 0.0
        haptic(HapticKind.ARRIVED)
        val source = when {
            arrivalLandmarkSeen -> "sign"
            manualArrival -> "manual"
            !seg.hasArrivalLandmark -> "distance_no_sign"
            else -> "distance"
        }
        val waited = if (signWaitFirstMs >= 0) lastNowMs - signWaitFirstMs else -1L
        log("arrived", "waypoint=${seg.to} s=${fmt(s)} sigma=${fmt(sigma)} source=$source wait_ms=$waited " +
            "retries=$signRetries backtracked=$backtrackUsed")
        val letGo = if (phoneLiftAsked) " You can lower the phone." else ""
        phoneLiftAsked = false
        if (segIndex == route.segments.lastIndex) {
            finish((seg.arrivalMessage ?: "You have arrived at ${seg.to}.") + letGo)
        } else {
            state = NavState.AWAITING_CONTINUE
            speak((seg.arrivalMessage ?: "You have arrived at ${seg.to}.") + letGo + " " + CONTINUE_PROMPT)
        }
    }

    private fun finish(message: String? = null) {
        state = NavState.FINISHED
        log("finished")
        speak(listOfNotNull(message, "Navigation complete.").joinToString(" "))
    }

    private fun goLost(reason: String, message: String) {
        lostReason = reason
        lostAtMs = lastNowMs
        state = NavState.LOST
        phoneLiftAsked = true
        pending = null
        lostSteps = 0
        offCoursePending = false
        lastLostCueMs = lastNowMs
        log("lost", "reason=$reason s=${fmt(s)} sigma=${fmt(sigma)}")
        haptic(HapticKind.WARNING)
        speak(message, urgent = true)
    }

    /** [drift] = uncertainty already accumulated since the last fix (metres). */
    private fun beginSegment(i: Int, sStart: Double, sigmaFixNew: Double, drift: Double, speakInstruction: Boolean) {
        segIndex = i
        s = sStart
        sigmaFix = sigmaFixNew
        driftAccum = drift
        netTurn = 0.0
        pending = null
        offCourse = false
        offCoursePending = false
        announcedSoon = false
        announcedNow = false
        announcedNear = false
        approachCueWasVague = false
        arrivalLandmarkSeen = false
        backtrack = false
        backtrackUsed = false
        overshootExtraM = 0.0
        rearmAtS = Double.NaN
        signWaitStartMs = -1L
        signWaitFirstMs = -1L
        signRetries = 0
        manualOffered = false
        manualArrival = false
        orderCooldown.clear()
        distantSignsUsed.clear()
        orderPlatesSpoken.clear()
        segmentEpoch++
        val seg = segment
        awaitingStartTurn = seg.startTurn != null
        startTurnSteps = 0
        startTurnDist = 0.0
        startTurnDrift = 0.0
        wallSteps = 0
        wallCues = 0
        lastProgressS = sStart
        log("segment_start", "seg=${seg.id} ${seg.from}->${seg.to} s=${fmt(s)} sigma=${fmt(sigma)}")
        if (speakInstruction) seg.startInstruction?.let { speak(it) }
    }

    private fun guidanceSummary(): String {
        val seg = segment
        val remaining = seg.lengthM - s
        return when {
            awaitingStartTurn && seg.startTurn != null -> "Turn ${turnWord(seg.startTurn)}, then walk straight."
            seg.expectedEndTurn != null && remaining > 0.5 ->
                "Walk straight. Turn ${turnWord(seg.expectedEndTurn!!)} in about ${metres(remaining)}."
            seg.expectedEndTurn != null -> "Turn ${turnWord(seg.expectedEndTurn!!)} now."
            seg.endAction == EndAction.ARRIVE && remaining > 0.5 ->
                "Walk straight. ${cap(seg.to)} in about ${metres(remaining)}."
            seg.endAction == EndAction.ARRIVE -> "${cap(seg.to)} should be just ahead."
            else -> "Walk straight."
        }
    }

    private fun matchesTurn(net: Double, dir: TurnDir): Boolean {
        val tol = config.turnMatchToleranceDeg
        return when (dir) {
            TurnDir.LEFT -> abs(net + 90.0) <= tol
            TurnDir.RIGHT -> abs(net - 90.0) <= tol
            TurnDir.AROUND -> abs(abs(net) - 180.0) <= tol
        }
    }

    private fun sightingDistance(lm: Landmark, heightFraction: Double): Double = when {
        lm.rangeFromSize && heightFraction > 0 && (config.signSizeCalib[LandmarkMatcher.normalise(lm.text)] ?: 0.0) > 0 ->
            (config.signSizeCalib.getValue(LandmarkMatcher.normalise(lm.text)) / heightFraction)
                .coerceIn(config.minSightingDistanceM, config.maxSignRangeM)
        lm.sightingDistanceM != null -> lm.sightingDistanceM
        config.plateSizeCalib > 0 && heightFraction > 0 ->
            (config.plateSizeCalib / heightFraction).coerceIn(config.minSightingDistanceM, config.maxSightingDistanceM)
        else -> config.sightingDistanceM
    }

    fun snapshot() = NavSnapshot(
        state = state,
        segmentIndex = segIndex,
        segmentId = segment.id,
        segmentFrom = segment.from,
        segmentTo = segment.to,
        positionM = s,
        segmentLengthM = segment.lengthM,
        sigmaM = sigma,
        totalSteps = totalSteps,
        netTurnDeg = netTurn,
        turnPending = pending != null,
        offCourse = offCourse,
        awaitingStartTurn = awaitingStartTurn,
        lastLandmark = lastLandmark,
        confidence = confidence,
        backtracking = backtrack,
    )

    private fun speak(text: String, urgent: Boolean = false) = out(NavOutput.Speak(text, urgent))
    private fun haptic(kind: HapticKind) = out(NavOutput.Haptic(kind))
    private fun log(event: String, detail: String = "") = out(NavOutput.Log(event, detail))

    companion object {
        const val CONTINUE_PROMPT = "Press volume up when you are ready to continue."
        const val LOST_MESSAGE = "Location uncertain. Please stop. Face the nearest door on your left or right, " +
            "or face along the corridor, and hold the phone up in front of you so I can read a sign."

        private fun fmt(x: Double) = String.format(java.util.Locale.US, "%.2f", x)

        private fun cap(t: String) = t.replaceFirstChar { it.uppercaseChar() }

        private fun metres(x: Double): String {
            val m = x.roundToInt().coerceAtLeast(1)
            return if (m == 1) "1 metre" else "$m metres"
        }
    }
}
