package com.example.e3navigator.core

/**
 * Every tunable number in the navigation logic lives here, so the team can adjust and
 * report them (Section 5 / 9.2 of the report) without touching the algorithms.
 */
data class NavConfig(
    // ---- Dead reckoning ----
    /** Calibrated step length. Overwritten by the in-app calibration. */
    val stepLengthM: Double = 0.65,
    /** Position uncertainty grows by this fraction of the distance walked since the last fix. */
    val driftFraction: Double = 0.10,
    /** Uncertainty at the known starting point. */
    val startSigmaM: Double = 0.5,
    /** Above this uncertainty the system stops giving directions (fail-safe, F9). */
    val maxSigmaM: Double = 3.0,

    // ---- Landmarks (camera) ----
    /** Measurement uncertainty of a confirmed sign sighting. */
    val landmarkSigmaM: Double = 1.0,
    /** Assumed distance from user to plate when it is read (used when plateSizeCalib == 0). */
    val sightingDistanceM: Double = 2.5,
    /**
     * Optional size-based range estimate: distance = plateSizeCalib / (text box height / image height).
     * Calibrate in survey mode by reading a plate from a measured distance. 0 = disabled.
     */
    val plateSizeCalib: Double = 0.0,
    /**
     * Per-sign size calibration for landmarks with rangeFromSize (key: normalised sign text, e.g.
     * "EXIT"): distance = value / (text height / image height). Set in the testing tools.
     */
    val signSizeCalib: Map<String, Double> = emptyMap(),
    /** Longest distance trusted from a sign-size estimate. */
    val maxSignRangeM: Double = 15.0,
    val minSightingDistanceM: Double = 0.5,
    val maxSightingDistanceM: Double = 6.0,
    /** A landmark is confirmed after this many OCR hits ... */
    val landmarkMinHits: Int = 2,
    /** ... within this time window. */
    val landmarkWindowMs: Long = 1500,
    /**
     * While tracking, a sign that would move the position by more than
     * maxFixJumpSigmas x uncertainty + maxFixJumpExtraM is treated as a misread and ignored
     * (29 Oct: one blurred read of E3-06-02 came out as E3-06-07, a plate 55 m away).
     */
    val maxFixJumpSigmas: Double = 4.0,
    val maxFixJumpExtraM: Double = 3.0,
    /** After a fix from a landmark, ignore further fixes from the same landmark for this long. */
    val landmarkCooldownMs: Long = 2000,

    // ---- Turns ----
    /** A detected turn is only accepted within this distance (+ current uncertainty) of the junction. */
    val turnWindowM: Double = 4.0,
    /** Steps that must follow an accepted turn before the route advances to the next segment. */
    val turnConfirmSteps: Int = 3,
    /** Uncertainty after a confirmed junction turn (the junction itself is a position fix). */
    val turnFixSigmaM: Double = 1.0,
    /** Tolerance when comparing net rotation to the expected 90/180 degrees. */
    val turnMatchToleranceDeg: Double = 45.0,
    /** Net rotation that counts as "user has turned off the corridor". */
    val offCourseDeg: Double = 60.0,
    /**
     * A rotation away from the corridor must last this many steps before "you may be facing off the
     * corridor" is spoken. On a lanyard the phone twists for a moment all the time; those are ignored.
     */
    val offCourseConfirmSteps: Int = 3,
    /** Clear an "off the corridor" warning after this many steps without a turn back (phone twisted, not the user). */
    val offCourseTimeoutSteps: Int = 6,
    /** Do not repeat a "wrong way" / "off the corridor" instruction more often than this. */
    val warningCooldownMs: Long = 4000,
    /** If the user walks this many steps without making a required start turn, assume it was already made. */
    val startTurnGraceSteps: Int = 4,

    // ---- Guidance timing (report §5: announce 2–3 m before a change of direction) ----
    val turnAnnounceM: Double = 2.5,
    val turnNowM: Double = 0.5,
    /** Alert when the user is this far past a turn/destination (report §5: 2 m boundary). */
    val overshootM: Double = 2.0,
    /** Arrival is declared within this distance of the waypoint (report §5: 0.5–1.0 m). */
    val arrivalToleranceM: Double = 1.0,
    /** Arrival by dead reckoning alone requires uncertainty at or below this. */
    val arrivalMaxSigmaM: Double = 1.0,
    /**
     * "Stop" cues (at a door, at a turn) are given this much earlier than the target, because
     * speaking takes time and he keeps walking while it does (2 Nov: "E3-06-02 on your left"
     * came about 2 steps after the door).
     */
    val stopLeadM: Double = 0.8,
    /** Exact distances ("in about 2 metres") only when uncertainty is at most this; otherwise "coming up soon". */
    val preciseCueMaxSigmaM: Double = 2.0,
    /** "Keep going straight, about N metres to …" every this many metres on long stretches. */
    val progressIntervalM: Double = 15.0,
    /** At a dead-end wall, repeat "turn left" at most this often while he shuffles there. */
    val wallReminderMs: Long = 5000,
    /**
     * After "In about 2 metres, turn right", if he stands still this long near the turn, say
     * "If your cane finds an opening on your right, turn right now" (he has probably reached it
     * and the distance estimate is short).
     */
    val stoppedTurnCueMs: Long = 3000,
    /** Uncertainty growth per metre when distance comes from ARCore camera tracking (steps use [driftFraction]). */
    val arDriftFraction: Double = 0.03,
    // ---- Arrival at a door whose sign must be read ----
    /** Standing still this long at the door without the sign being read triggers the next prompt. */
    val signWaitMs: Long = 5000,
    /** "Take one small step forward, then face the door again" this many times before offering a manual confirm. */
    val signRetries: Int = 2,
    /** After the plate just before the destination is read, allow this much extra walking before "you may have passed it". */
    val beforePlateAllowanceM: Double = 6.0,
    /** When a plate after the destination is read, he is assumed at least this far past it. */
    val pastPlateOffsetM: Double = 2.0,
    /**
     * While waiting to read a door sign, or while lost: if the camera points this far below level
     * (degrees, negative = down) for [lowPitchMs], tell him to lift the phone. On a lanyard the
     * phone often hangs pointing at the floor (29 Oct logs: below -39 degrees 10 % of the time).
     */
    val lowPitchDeg: Double = -25.0,
    val lowPitchMs: Long = 2000,
    val pitchCueCooldownMs: Long = 15000,
    /** A turn in the expected direction this soon after "you may have passed the turn" is accepted. */
    val lateTurnAcceptMs: Long = 15000,
    /** Uncertainty after relocalising from room-number order (rough: the door spacing is not surveyed). */
    val orderFixSigmaM: Double = 2.5,

    /** While localisation is lost, repeat the instruction this often (time, not steps: steps were too frequent). */
    val lostReminderMs: Long = 15000,
    /** Old step-based lost reminder; 0 = off. */
    val lostReminderSteps: Int = 0,
)
