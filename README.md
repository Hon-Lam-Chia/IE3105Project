# E3 Navigator: IE3105 G03 Concept C prototype

A native Android app (Kotlin) for hybrid visual-inertial navigation along the predefined E3 route:
**Cheers → E3-06-02 → male toilet → back to E3-06-02**.

- **Motion sensors** count steps and detect turns between landmarks (dead reckoning).
- **Camera + on-device OCR** reads existing room plates and corrects the accumulated error.
- **Spoken cues and vibration** give the next instruction, through any Bluetooth (bone-conduction) headset.
- **Fail-safe:** when position uncertainty exceeds a limit, directions stop and the user is told localisation is lost, until a plate is recognised again.

Everything runs offline on the phone. Camera frames are processed in memory and never stored.

> ⚠️ **The route distances and landmarks in `app/src/main/assets/routes/e3_route.json` are placeholders** (20 m → right turn → 12 m → E3-06-02 → 15 m → toilet). Replace them with your survey (Step 4 below) before any route test.

---

## 1. Build and install (about 30 minutes the first time)

You need a Windows/Mac laptop, an Android phone (Android 8.0+) and a USB **data** cable.

1. Install **Android Studio** (developer.android.com/studio). Accept the default SDK components.
2. Unzip this folder. In Android Studio choose **File → Open** and select the `E3Navigator` folder (the one containing `settings.gradle.kts`).
3. Wait for **Gradle sync** to finish (bottom status bar; the first sync downloads several hundred MB). If Android Studio offers to **upgrade the Android Gradle Plugin**, accept it.
4. On the phone: **Settings → About phone → tap Build number 7 times**, then **Developer options → USB debugging = on** (menu names vary by brand). Plug in and accept the "Allow USB debugging" prompt.
5. Select the phone in Android Studio's device dropdown and press the green **Run ▶** button.
6. On first launch, allow **Camera** and **Physical activity** permissions.

**Run the logic tests:** in the Project panel, right-click `app/src/test/java` → **Run 'Tests in java'**. There are 28 tests, including simulated full-route walks, false turns, wrong turns, missed landmarks, and lost-then-relocalised cases. They run on the laptop and need no phone.

---

## 2. First check: do the sensors work on *your* phone?

Open the app and scroll to the grey debug panel (under the camera preview):

| Line | What to check |
|---|---|
| `Steps counter=… hw=… accel=… using=… last=…` | Walk 10 steps. `counter` should rise by ~10 and `last` read "0s ago". `hw` (Android step detector) and `accel` (app's detector) show what each saw; `using` is the one navigation trusts. If it goes quiet while the other keeps counting, the app switches automatically. |
| `Heading` | Turn on the spot. The value should change by ~90° for a quarter turn. |
| `OCR` | Point the camera at a printed `E3-06-02`. The text should appear within a second. |

The **hw/accel side-by-side counts** are deliberate: the app logs both on every walk, so you can report which detector is more accurate for your Section 7 validation.

**If steps or distance stay at zero:** tap **Sensor diagnostic**, walk exactly 30 counted steps, and tap it again. It logs every raw step-detector, step-counter and rotation-vector event to `logs/sensors_*.csv` (a pre-flight sensor/permission check is at the top) and opens the share sheet.

| CSV shows | Meaning |
|---|---|
| No `STEP_DETECTOR` rows | Sensor missing or Physical activity permission refused; the app falls back to its accelerometer detector |
| Rows arrive in late bursts | Batching by the phone's firmware |
| `detector` ≈ 30 | Sensors are fine; check the step length in Settings |
| `detector` well below 30 | The detector misses this gait (try slower, and with the cane); compare with `accel` in the debug panel |

## 3. Calibrate step length (per tester, chest-mounted)

1. Mark a measured 10 m (or 20 m) on the floor; type the distance into *Measured walk (m)*.
2. Wear the phone in the chest harness, tap **Calibrate step**, walk the distance, tap **Stop**.
3. The step length is saved and shown in Settings. Repeat 3× and use the average if the results vary.

**Adaptive step length:** the same calibration walk also calibrates the adaptive model (Weinberg, L = K·bounce^¼). Each step's length then comes from how hard it bounces, so short shuffling steps in a crowd count as short. It's on by default once calibrated; turn it off under Settings to compare. The `step` rows in the log record each step's length and bounce for your accuracy analysis: do 10 measured walks with it on and 10 with it off, normal and stop-start.

## 4. Survey the route (fills in `e3_route.json`)

1. Stand at Cheers with the phone on the chest harness. Tap **Reset counter**.
2. Walk the route. At every junction, every plate you want as a landmark, and every waypoint, stop and tap **Survey mark**. Each mark logs step count, estimated distance, heading and the last OCR text.
3. Tap **Share log** and send the CSV to yourself. Filter `event = survey_mark`. The differences in `distance_est` give segment lengths and landmark positions. Cross-check with a measuring tape or wheel for the report.
4. Edit `app/src/main/assets/routes/e3_route.json`:
   - one **segment** per straight stretch; `endAction` is `TURN_LEFT`, `TURN_RIGHT`, `CONTINUE` or `ARRIVE`
   - `landmarks[].positionM` = distance from segment start to the point **beside** the plate
   - `text` = exactly what's printed; `confirmsArrival: true` on the destination plate
   - `announce` (optional) = what to say when passing it ("Passing E3-06-01"), which covers the "inform the user which tutorial room they are between" requirement
   - the return leg uses `"startTurn": "AROUND"`
   - `arrivalSide` (`LEFT`/`RIGHT`) on an ARRIVE segment: the app says "on your left" and, at the door, asks the user to **turn and face the door** so the camera can read the plate (E3 door plates sit in side recesses and can't be read while walking straight)
   - `sightingDistanceM` on a landmark: how far *before* the sign the user is when it's read. Use `0` for door plates read by facing the door, and ~4–6 for ceiling EXIT signs facing down the corridor
   - `maxSigmaM` on a segment: allows more uncertainty on a long corridor with no decision points before guidance stops (default 3 m)
   - a destination with no readable text (e.g. the pictogram-only toilet door) has no `confirmsArrival` landmark and is reached by step count

**Updating the route without rebuilding** (report §9.2.3): copy a `route.json` to the phone at `Android/data/com.example.e3navigator/files/route.json` over USB. It overrides the built-in file; delete it to go back.

## 5. Optional: calibrate plate range

By default the app assumes a plate is read from 2.5 m away (`Assumed sighting distance`). For better arrival accuracy: stand exactly 2.0 m from a route plate, point the camera at it until `Plate … h=` appears in the debug panel, then tap **Calibrate plate**. The app then estimates distance from the text's size in the image.

**EXIT sign at the end of S2 (recommended).** Stand on the corridor centre line exactly 6.0 m from the end doors, phone in its normal wearing position, enter 6.0 as the plate distance, wait until the debug panel shows `Plate EXIT h=…`, then tap **Calibrate plate**. Because the EXIT landmark has `"rangeFromSize": true`, this sets the EXIT sign's own calibration (it does not change the door-plate setting). Check it: walk towards the doors and listen for "End of the corridor in about N metres".

---

## 6. Using it (sighted tester first)

**The user never needs the screen.** Worn on the chest with the camera facing forward, the screen faces his body, so the app is driven entirely by buttons he can find by touch, and everything is spoken:

| Control | Action |
|---|---|
| **Volume up, tap** | Start · continue after a waypoint · repeat the current instruction |
| **Volume up, hold** | Louder |
| **Volume down, tap** | "Where am I?": destination, distance left, next manoeuvre |
| **Volume down, hold 2 s** | Stop navigation |
| **Headset play/pause button, or a Bluetooth camera-shutter remote** | Same as volume up, tap |

- When the app opens, it **speaks these controls**. Before the phone is strapped on, the **whole screen** is also a Start button and works with TalkBack.
- During navigation **all touches are ignored** (the lanyard or his chest can't press anything) and the screen is dimmed. A sighted tester can unlock it by holding a finger on the screen for 3 seconds.
- **Optional remote:** a Bluetooth camera-shutter remote (about S$5–10) clipped to the strap or cane handle gives an easy-to-find button. It sends "volume up", so it works with no setup.

**Test with real users:** ask a tester wearing a blindfold, *with a sighted team member walking alongside*, to start, check where they are, continue and stop, using only the buttons. Record how long each takes and any mistakes. That gives you usability evidence for the report.

**What he hears:**
- At a junction: *"Stop. Turn left now."* As soon as the turn is detected: *"Good. Now walk straight ahead."* Turning on the spot is easier to detect reliably than turning while walking through a crowd.
- **Distances are only exact when the app is confident** (uncertainty ±2 m or less). Otherwise it says *"The left turn is coming up soon. Slow down."* and, at the turn, *"Stop, and turn left when your cane finds the opening."* If a sign is read after a vague cue, the exact cue follows.
- On long stretches, every 15 m: *"Keep going straight. About 30 metres to the left turn."* Distances are rounded to 5 m when uncertain.

**Screen layout (Maps-style):**
- **Green banner (top):** the next manoeuvre arrow, the distance to it, and a "Then ↑" chip for the step after. The banner turns **red** when the app is lost or the user has turned off the corridor.
- **Map:** a schematic of the surveyed route, heading-up. The blue line is the leg to the next waypoint, the grey line is what you've already walked, and the red pins are waypoints. The light-blue halo around the arrow is the position uncertainty (±σ): it grows as you walk and shrinks when a sign is read.
- **Right-hand buttons:** 🔊 repeat the instruction, 🧭 toggle the whole-route overview, ⚙ testing tools (calibration, survey marks, settings, debug readout).
- **Bottom bar:** ✕ stop, ETA to the next waypoint at 0.9 m/s, and Start or Continue.
- **Bottom left:** a small camera preview.

The banner and the voice come from the same guidance logic (`core/Guidance.kt`, unit-tested), so what testers see is what the user hears.


- **START NAVIGATION** at Cheers, facing along the corridor.
- At each waypoint the app says "You have arrived…". Press **volume up** (or the CONTINUE button) to go on.
- **Volume up (short press)** at any other time repeats the current instruction. **Hold volume up** to make the speech louder; volume down works as normal.
- **Loudness:** speech plays at the phone's *media* volume. When navigation starts, the app raises media volume to 30% only if it's lower (so a muted phone still speaks) and otherwise leaves it alone; change this under Settings → "Minimum volume at start" (0 = never change it). Hold volume up to make it louder. With a Bluetooth headset, also check the headset's own volume. Measure the loudest cue at the ear and keep it within your 75 dB requirement (§5).
- **Safety:** run the first trials with sighted teammates checking every instruction (report §9.3). This is an unvalidated prototype and must not be relied on for independent navigation.

---

## 6b. Fixes after the 29 Oct test walks (what the logs showed)

The logged walks showed the phone on the lanyard swinging and twisting (camera direction changing at 60–160°/s, sometimes hanging face-down). That caused most of the problems, and **a fixed chest mount is the main fix**. Software changes made in response:

| Problem on 29 Oct | Cause in the log | Change |
|---|---|---|
| "You may have turned off the corridor" over and over, "turn back" with no direction | phone twists counted as turns | twists must last 1.2 s (was 0.7 s) and persist for 3 steps before any warning; the warning says which way and how far ("Turn left, about a quarter turn"); no warning repeats within 4 s; "Good. You are facing along the corridor again" when fixed |
| "Wrong way. Turn back, then turn right" | no direction | "Wrong way. The route goes right. Turn around / Turn right, about a quarter turn" |
| "Location uncertain" 25+ times a minute | reminder every 8 counted moves | every 15 s, and says what to do: face the nearest door on your left or right, or face along the corridor |
| Lost while standing at the end wall; "end of the corridor" 5× in 3 s | shuffling steps grew the uncertainty; reminder per step | steps at the wall add no uncertainty; reminder after 5 s, then 10 s, then every 20 s |
| Position went backwards at the wall (55 → 49.8 m) | camera moved back as he turned on the spot | backward camera movement only counts when he has been told to walk back |
| No "turn right now" after "in about 2 metres, turn right" | he reached the corner before the estimate did and stood still | standing still 3 s near the turn: "If your cane finds an opening on your right, turn right now" |
| ARCore distance unreliable | tracking flickered on/off several times a second; position jumps | ARCore is trusted only after 1.5 s of uninterrupted tracking; a jump of more than 0.3 m between frames counts as a tracking loss; nothing is counted twice |
| (found in replay) a blurred E3-06-02 read once as E3-06-07, a plate 55 m away | — | a sign implying an impossible jump (more than 4× uncertainty + 3 m) is ignored and logged as `landmark_implausible` |
| Toilet announced ~2 m late | walkway length 16 m was a video guess | S3/S4 13.5 m (best guess: tape-measure it) |
| E3-06-07 read at the corridor end but not used | not in the route | E3-06-07 (corner) and "M&E Services Duct" (just before the toilet) added as landmarks |

These were checked by replaying the 29 Oct logs (logged steps, heading and signs at their real times; ARCore movement not replayed) through the new code: on the full-route walk the app spoke 18 times instead of 38, with no false "off the corridor" warnings and no "Location uncertain" at the end wall. A replay is only an approximation of a new walk.

**Before the next walk:** fit a chest mount; do the 10 m step calibration in the testing tools (the walks used the uncalibrated 0.65 m default); tape-measure the walkway (toilet door to corner) and S2.

---

## 6c. Fixes after the 29 Oct evening walk

| Problem | Cause in the log | Change |
|---|---|---|
| Corner turns not recognised (end of the long corridor: 2 minutes at the wall; toilet → corridor corner: lost for the whole return corridor) | he turned gradually (90° over ~6 s); the turn detector's reference followed the slow turn instead of detecting it | the reference only follows the heading while within 20° of it; heading smoothed against swing; once past 60° a turn keeps holding while above 45°. On the logged headings both corners are now detected (the left turn 2 min earlier) |
| "E-3-June-0-2" | text-to-speech reads E3-06-02 as a date | room numbers are spoken digit by digit: "E 3, zero six, zero two" (screen and logs unchanged) |
| Toilet found by distance only | no sign in the route | EXIT sign beside the toilet (read from ~3 m along the walkway) corrects the distance; the door label "E3-06 MALE" (read on every walk when facing the door) confirms arrival, so the toilet now works like E3-06-02: "Stop and turn left to face the door so I can read the sign". "FEMALE" never matches. |
| Return corridor walked "Location uncertain" | lost at the corner; E3-06-06/07 were read but not on the return leg | E3-06-07 and E3-06-06 added at the start of the return corridor (rough positions: measure them); when lost at the corner, reading either resumes guidance; the EXIT seen at the walkway corner corrects the distance to the turn |
| Risk: EXIT signs exist at Cheers, the corridor end and the toilet | — | a sign that appears in several places never moves a lost user to another part of the route; while lost, only the current or next segment can be recovered to |

**Other classroom plates:** in all logged walks no plate was ever read while walking straight; they are read only when he faces a door. The app uses them when he does (E3-06-06/07 at the corner, 01 / 03+ around E3-06-02).

**Still to measure:** walkway length (toilet door to corner), positions of E3-06-06 and E3-06-07 from the corner, and the 10 m step calibration.

---

## 6d. Measured route (2 Nov 2026)

The route file now uses the team's corridor layout instead of video estimates:

| Segment | Was | Measured |
|---|---|---|
| S1 Cheers → E3-06-02 (first door) | 18.0 m | 13.95 m (second door 20.09 m) |
| S2 E3-06-02 → walkway turn | 55 m | 50.17 m (turn = walkway centre, 64.12 m from Cheers; end wall 1.7 m further) |
| S3 turn → male toilet | 13.5 m | 14.07 m (walkway EXIT 1.68 m beyond the toilet) |
| S4 toilet → main corridor | 13.5 m | 14.07 m |
| S5 main corridor → E3-06-02 (second door, met first) | 47 m | 44.03 m (first door 6.1 m further) |

- Every door of E3-06-03 … 07 (two each) is a landmark at its measured position on the long corridor, both directions. Whenever he faces one, the position is corrected.
- E3-06-02's two doors both confirm arrival. If he arrives at the second door, the long corridor starts 6.1 m further on. Walking past the first door without its sign being read no longer triggers "you walked past it" before the second door; he is prompted again there.
- While lost before a destination that must be confirmed, the app never skips ahead to the next segment (room order handles "you passed it").
- Fire-hose cabinets (21.0 m and 44.9 m from Cheers, left wall going out) are recorded in the route notes but not used: they have no readable text.
- Tests now load the real `e3_route.json` (`RouteFile.kt`), so the tests always check the route that ships.

**Do the 10 m step calibration before the next walk.** With measured distances, the step length is now the main source of error: the uncalibrated 0.65 m default made the app count about 17.5–18 m to E3-06-02 on every walk.

---

## 6e. Fixes after the 2 Nov afternoon walks

| Problem on 2 Nov | Cause in the log | Change |
|---|---|---|
| "You may have passed the right turn" at the walkway corner (twice), then "Location uncertain" | turning around at the toilet was seen as only -75/-101 degrees; when the about-turn was assumed, that partial rotation was kept, cancelling the real +77 degree corner turn | the partial rotation is discarded when the about-turn is assumed; also, the expected turn made within 15 s of "you may have passed the turn" is accepted ("Good, you have turned") |
| Stops too early or too late when an EXIT sign is read | each EXIT read was taken as "4 m before the sign", but EXIT signs are readable from ~15 m away to beneath them (pulled him back up to 5 m) | EXIT signs only limit the estimate ("he cannot be past the sign") unless their size is calibrated; then they give a measured distance |
| "E3-06-02 on your left" about 2 steps after the door | the cue fired within 1 m of the door centre and "Stop" was the third sentence | "Stop. E3-06-02 should be here on your left…" now starts with "Stop" and comes 0.8 m earlier; turn cues likewise; "coming up" cues 0.8 m earlier too |
| E3-06-10 read ~20 times at the corner but ignored | rooms 10-15 not in the route | rooms 10-15 added on the opposite wall (positions from the layout drawing, +/-1.3 m). Reading one recovers or corrects the position; reading E3-06-15 while looking for E3-06-02 gives "That is E3-06-15, on the other side of the corridor. Turn around to face E3-06-02." |
| "That is E3-06-03. E3-06-02 is the next door ahead" 3 times in 5 s | spoken on every read | once per plate per segment |
| (replay) "Location uncertain" while searching the toilet door | shuffling there grew the uncertainty | no "uncertain" while at the destination door looking for its sign |

**The step length is still the uncalibrated 0.65 m.** Please do the 10 m calibration in the testing tools: it is now the largest remaining error.

---

## 7. How it works (maps to report §8–9)

```
core/            pure Kotlin, no Android code, unit-tested
  RouteModel.kt        segments, end actions, landmarks
  NavConfig.kt         EVERY tunable number (thresholds, tolerances)
  StepDetector.kt      accelerometer peak detector (alternative to Android's)
  TurnDetector.kt      sustained heading change → turn event; ignores brief dodges
  LandmarkMatcher.kt   OCR text → landmark (O/D/0, I/1, S/5, G/6, T/7 … confusions handled; never fuzzy-matches E3-06-02 to E3-06-03)
  Odometry.kt          ARCore poses → forward progress along the corridor; decides when to trust it
  NavigationEngine.kt  position estimate + state machine + fail-safe
sensing/         Android sensors (F2): step detectors, game rotation vector heading, CameraX + ML Kit OCR, ARCore tracking (ArTracker.kt)
feedback/        TextToSpeech + vibration (F7)
data/            route JSON loader, settings, CSV logger, raw sensor diagnostic logger
MainActivity.kt  wiring + debug/testing UI
```

**Position estimate.** Position is the current segment plus the distance along it, with an uncertainty σ:
- each step: `s += step length`, `σ = σ_fix + 0.10 × distance since last fix`
- confirmed plate: 1-D Kalman update with σ_plate = 1.0 m. If the plate disagrees wildly with the step estimate, the camera wins.
- confirmed junction turn: σ is reset to ≤ 1.0 m (the junction itself is a position fix)
- `σ > 3.0 m` → **LOST**: directions stop, "Location uncertain, please stop", reminder every 8 steps, resume when a plate is confirmed

**Distance from the camera (ARCore), steps as fallback.** On phones with Google Play Services for AR (the Galaxy A55 has it), ARCore tracks the phone's movement from camera features plus the motion sensors (visual-inertial odometry). It is not fooled by short steps, shuffling in a crowd or a bouncing lanyard the way step counting is.
- It measures **forward progress along the current corridor**, not the camera's whole path: progress is the camera's position projected onto the corridor direction (from the segment's start to the farthest point reached). Lanyard swing, zig-zagging round people and stepping into a door recess add almost nothing; walking back gives negative progress. Reported in 0.5 m steps (jitter never adds up); height is ignored; a jump of more than 2 m between frames (ARCore re-localising) is removed. See `core/Odometry.kt` and its tests.
- While ARCore is tracking, step lengths are ignored and σ grows at 3 % of distance (`arDriftFraction`) instead of 10 %, so the precise "In about 2 metres" cues last much longer between plates.
- When ARCore loses tracking (camera blocked by people, blank wall, too dark, phone flipped) or sends nothing for 0.5 s, step counting takes over. The part-metre walked just before the loss is reported first (so dropouts lose nothing), and when tracking returns the gap is not counted again. Logged as `odometry_source` events.
- ARCore owns the camera in this mode and hands the same frames to the sign reader, so the small camera preview is black. Untick **Use ARCore camera tracking** in Settings to go back to CameraX + steps (e.g. to compare the two).
- The 3 % figure is a placeholder: measure it with the ARCore on/off walks in §8.

**Arriving at E3-06-02 (doors whose sign must be read).** The phone faces forward, so a door plate is only readable when he turns to face the door. Arrival is declared when the E3-06-02 plate is read (or, rarely, when the position is known to ±1 m):
1. At the estimated spot: "E3-06-02 should be here on your left. Stop and turn left to face the door so I can read the sign."
2. Standing 5 s without the sign being read: "I can't read the sign yet. Take one small step forward, then face the door again." (twice; any movement restarts the 5 s).
3. Then: "I can't confirm E3-06-02 from the sign. Use your cane to find the door. If it is the right door, press volume up to confirm." A tap of volume up (or the headset/shutter button) confirms.
4. **Room numbers in order** (rooms E3-06-01 … 07 from Cheers to the far end; `beforeTargetPlates` / `pastTargetPlates` in the route file). Reading another room's plate never moves the position; it tells which side of E3-06-02 he is on:
   - a plate **before** it (01 on the way out; 07 … 03 on the way back): "That is E3-06-01. E3-06-02 is the next door ahead. Keep walking slowly." The "you may have walked past" alarm is held off for 6 m more, and he is prompted to face the door again 1.5 m on.
   - a plate **after** it (03+ on the way out; 01 on the way back): "That is E3-06-03. You have passed E3-06-02. Turn around; it is the next door behind you." Steps then count backwards (ARCore measures the direction itself), and the door is announced on the other side ("on your right").
   - this also recovers from LOST if he turns to a door after "You may have walked past E3-06-02".
5. The log's `arrived` row says how: `source=sign|distance|manual|distance_no_sign`, `wait_ms` (time from the first prompt), `retries`, `backtracked`.

**End of the corridor (EXIT sign).** The hanging EXIT sign above the end doors faces him, so it is read while walking straight. Without calibration it is assumed read from 4 m. Calibrate it (§5) and the distance comes from the text size, up to 15 m: "End of the corridor in about 9 metres."

**End of the corridor.** Segments marked `"endsAtWall": true` (S2, which ends at the wall before the toilet corridor) cannot be "overshot": position is held at the end, and every 4 steps the user hears "You are at the end of the corridor. Turn left."

**Confidence levels** (report §7, safe localisation failure). Logged as `confidence` events on every change, and shown in the debug panel:

| Level | Condition (NavConfig) | What the user hears |
|---|---|---|
| HIGH | σ ≤ 2.0 m (`preciseCueMaxSigmaM`) | Exact distances: "In about 2 metres, turn left." / "Stop. Turn left now." |
| MEDIUM | 2.0 m < σ ≤ limit | No distances: "The left turn is coming up soon. Slow down." / "Turn left when your cane finds the opening." |
| LOW (LOST) | σ > `maxSigmaM` (3 m; 7 m on long featureless corridors) | No directions: "Location uncertain. Please stop…" until a sign is read |

The thresholds are placeholders until the drift tests in §8 are done; set them from the measured spread.

**Turn logic.** A rotation only changes the route segment if it is (1) within 4 m + σ of the expected junction, (2) in the expected direction (±45°), and (3) followed by 3 steps without being undone. A rotation ≥ 60° *away* from a junction triggers "You may have turned off the corridor" (e.g. into a seminar-room entrance). Steps still count while off course, and after 6 steps without a turn back the warning clears (the phone twisted on its mount, not the user). A wrong-direction turn at the junction triggers "Wrong way". If the gyro misses a turn but the camera reads a plate on the next segment, the turn is inferred.

**Plates.** A plate must be read in 2 frames within 1.5 s (one misread frame is not enough), and must be on the current or next segment.

**Cues** (report §5): turn announced at 2.5 m ("In about 2 metres, turn right") and again at 0.5 m ("Turn right now"). Arrival is declared within 1.0 m of the waypoint, and only if σ ≤ 1 m or the destination plate was read. Walking > 2 m + σ past a turn or destination triggers an alert.

All of these numbers are in `NavConfig.kt`; the most important are also editable in the app's Settings.

---

## 8. Validation tests for Section 5 / §9.2 (use the CSV logs)

**What the `odo` row is for.** Once a second while navigating, the log gets one `odo` row with, side by side: `src` (which distance is in use), `ar_tracking` and `ar_reason`, `ar_progress_total` (camera, forward progress), `ar_path_total` (camera, old whole-path method), `ar_flushed`, `ar_losses`, `ar_jumps`, `step_distance` and `steps` (step counting, always computed even when ignored), `steps_ignored`, OCR counts for that second (`ocr_frames`, `ocr_text`, `ocr_landmark`, `ocr_plate`, `ocr_ms`), `top_bright_max`, camera `pitch` (+ = up) and `swing` (°/s). Each OCR frame also gets an `ocr_frame` row, and every new piece of text read gets an `ocr` row (all text, not only room numbers). Use **Survey mark** at each tape-measured point for ground truth.

**Discovery walk (do this first, ARCore on, phone on the lanyard).** Walk the whole route once at normal pace without turning to doors. Afterwards, from the CSV:
- `ocr` rows: which texts were read while walking straight, and at what `pos_m`. Any text read on 2+ walks at the same place is a candidate landmark.
- `ocr_frame` rows: plot `top_bright` against time on S2. Regular peaks (one per ceiling light panel) mean ceiling-light counting is feasible; a flat line with `pitch` below about −10° means the camera never sees the ceiling on the lanyard.
- `odo` rows: how often `ar_tracking` is false and why (`ar_reason`), and how `swing` relates to it.

**ARCore vs steps.** Walk the tape-measured S2 corridor 3 times with ARCore on and 3 times with it off (Settings checkbox). For each, note the true distance and the app's `pos_m` at the end. Compare the error per metre: that is the real `arDriftFraction` and `driftFraction`. Repeat once at a busy time to see how often `odometry_source` falls back to steps.

Every action is logged to `Android/data/com.example.e3navigator/files/logs/*.csv`. New file per navigation run; use **Share log** to export. Columns: `wall_time, elapsed_ms, event, state, segment, pos_m, sigma_m, steps, heading_deg, detail`.

| Requirement (report) | Test | Log events to analyse |
|---|---|---|
| Position error ≤ ±2 m | 10× measured 20 m walks: normal, slow, stop-start, short steps, **with a cane**, and at 3 phone positions. Tap Survey mark at the finish line. Report the spread, not just the mean: it is the basis for `driftFraction`. | `survey_mark` distance_est vs true distance; compare `step` vs `step_alt` counts |
| Drift between fixes | Walk between two known plates; note σ and the correction when the second is read | `position_fix`, `large_correction` (how far dead reckoning carries before the camera must correct it) |
| Turn detection ≥ 95% | Walk the junction 20× | `turn_detected`, `turn_accepted`, `turn_committed` |
| False turns | Walk the straight with deliberate dodges and stops | `turn_ignored`, `off_course` (should be rare for small dodges) |
| Landmark recognition ≥ 90% within 5 m | Walk past each plate 10× at normal speed | `ocr`, `landmark_confirmed` (range in detail) |
| Instruction latency ≤ 1 s (§9.2) / 500 ms (§5) | Any run | `tts_latency` (request → speech start), `ocr` ms= (OCR processing time) |
| Turn cue 2–3 m before the turn | Mark the floor; note where the cue is heard | `cue_turn_soon` remaining= |
| Arrival within 0.5–1.0 m | Measure where "You have arrived" is heard vs the door | `arrived` |
| Lost alert within 5 s | Cover the camera and walk | `lost` |
| Battery ≥ 60 min | Continuous run from 100% | (note battery % at start/end) |

---

## 9. Known limitations and next steps

- **Not yet run on a real phone.** The core logic is unit-tested on a laptop, but the Android layer (camera, sensors, speech) needs its first on-device test. Expect to tune thresholds in `NavConfig.kt` (especially `TurnDetector` 60°/700 ms and the accelerometer step thresholds) after your first corridor walks.
- Placeholder route geometry (see top).
- The app must stay in the foreground with the screen on (the layout keeps the screen awake). Background camera use is out of scope for the prototype.
- OCR is Latin-script ML Kit. Pictogram-only signs (e.g. a toilet icon without words) cannot be read; pick text plates as landmarks.
- The sighting-distance assumption (2.5 m) limits arrival accuracy until the plate calibration is done.
- Lateral deviation (drifting sideways within a corridor) is not measured. Only rotations away from the corridor are detected.

## 10. Suggested team split

| Workstream | Files |
|---|---|
| Route survey and data | `assets/routes/e3_route.json`, survey procedure (§4) |
| Motion tracking | `core/StepDetector.kt`, `core/TurnDetector.kt`, `sensing/MotionSensors.kt` |
| Computer vision | `sensing/TextScanner.kt`, `core/LandmarkMatcher.kt` |
| Navigation engine | `core/NavigationEngine.kt`, `core/NavConfig.kt`, tests |
| Integration, audio and testing | `MainActivity.kt`, `feedback/`, `data/NavLogger.kt`, §8 test runs |

Put the project on GitHub (Android Studio: **Git → Share Project on GitHub**) so each person works on a branch.
