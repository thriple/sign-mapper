# Decisions

Newest last. Each entry: what was decided, why, and what was ruled out.

## 2026-12-09: Requirements from the user

- **Generalized**, not tied to one job type: building sides, rooms, vehicles.
- **Units:** always write inches; a smaller feet-and-inches version in brackets is welcome. Up to 3 decimals.
- **Voice:** tap a mic button per entry (not always-on listening, which would pick up chatter).
- **Editing later** is needed (double-checking work is common), so marks are stored, not only flattened.
- **Colours** per mark for varied lighting; free **text notes** ("162in tall", "20 inches from bumper").
- **Dictated notes** also convert spoken fractions to decimals.
- **Offline**: no computer or data connection as a middleman; the phone does everything.

## 2026-12-10: Platform and build

- **Native Android, Kotlin + Jetpack Compose.** Mode 2 needs ARCore, which is native; one app holds both modes.
- **Built on GitHub Actions**, APK published to Releases, installed from the phone's browser. There is no Android Studio in the loop, and the development container can't download the Android SDK, so the APK can't be compiled locally.
- **A throwaway signing key (`debug.keystore`) is committed** so every build has the same signature and updates install over older ones without wiping data. It is not a secret and must not be used for a Play Store release.
- **minSdk 29** (Android 10): needed for `ImageDecoder` and saving to the gallery without permissions. The target phone runs much newer Android.
- **Dependencies kept minimal**: Compose, Material 3 with extended icons, coroutines, JUnit. No database (JSON files), no navigation library, no CameraX for mode 1.

## 2026-12-10: Mode 1 design

- **Camera and voice through other apps (intents), not built in.** `ACTION_IMAGE_CAPTURE` gives the full-resolution Pixel camera; `RecognizerIntent` gives Google voice typing with offline support. The app needs no permissions at all. *Ruled out:* CameraX (worse photos, more code), the in-app `SpeechRecognizer` (needs the microphone permission and its own UI).
- **Spoken-number parsing is our own code** (`Measure.kt`), because voice typing returns mixed forms ("42 and 3/8", "forty two and three eighths", "3 8ths", `5'6"`). It is pure Kotlin with unit tests.
- **Speech returns up to 5 alternatives; the first containing a number is used**, which recovers from mishearings like "for tea to".
- **In notes, a single number word on its own is not converted** ("this one" stays as words); anything with a unit, a fraction, a decimal point or several number words is.
- **"in" is not read as inches** in speech (too often the preposition); "inch", "inches" and `"` are.
- **Feet in notes become inches** with feet in brackets ("10 feet" becomes "120 in (10')"), following the inches-always rule.
- **Photos are copied into app storage**, upright and capped at 4096 px on the long edge (the Pixel's 12.5 MP photos fit uncapped). Marks are stored in image pixel coordinates.
- **One renderer** (`MarkRenderer`) draws marks on screen, in exports and in thumbnails, so what you see is what is saved. Sizes are relative to the photo's long edge.
- **Storage is JSON per photo** (`files/photos/<id>/doc.json`), so mode 2 can add fields (pose, pin links) without migrations.
- **The camera original is also copied to `Pictures/Memap/Originals`**, so photos aren't only inside the app (uninstalling the app deletes its storage).
- **Labels are horizontal**, offset beside the line, not rotated along it: easier to read.

## 2026-12-10: Mode 1 tweaks after first use

- **Boxes take two dimensions** ("24 by 12 inches", "24 x 12", "24×12"), labelled `24" x 12"` in the order spoken, with `(2' x 1')` underneath when either side is a foot or more. Separators: "by", "x", "×", "times". A unit said only on the second number applies to both ("2 by 3 feet" is 24 x 36). Lines still take one value; "24 x 12" typed on a line keeps 24.
- **Stored as `inches2`** on the mark (boxes only), so older saved photos still load.
- **Keep the mark in view:** when the photo area shrinks (panel or keyboard opens), the photo pans just enough to show the selected mark and its label. It does not zoom.
- **App icon** is the user's "M" artwork, cropped to the M, with the "Memap" text removed (unreadable at icon size), on the artwork's navy (#0E1528).

## 2026-12-10: Mode 2 direction (not built yet)

- **ARCore instead of photogrammetry.** Reconstructing from video on the phone would take minutes to hours per room, fail often and need a large native port. ARCore gives live 6-DoF tracking, plane detection, depth from motion (no lidar), hit-testing, image markers, and session recording and playback, all offline.
- **Accuracy:** AR drift is typically 1–5%: good for *where* things are, not a replacement for the tape. **Only tape numbers are shown**; no AR-measured distances.
- **One scan per room or exterior side**, grouped into jobs. Long indoor-to-outdoor tours lose tracking at doorways. Joining scans into one map is hard and deferred.
- **Scans and jobs get automatic names** ("Scan 3 – 2:14 PM") and are renamed later; no typing while walking.
- **Markers on doorways** to reduce drift and to connect neighbouring scans (phase 3).
- **The shutter button grabs a ~1080p photo from the AR feed** and auto-pins it with its pose; the user accepted the lower resolution. Switching to the full camera would break tracking.
- **Pins can be placed live and later** (from saved frames), and edited afterwards.
- **Build order:** mode 1 first (usable sooner), then AR, then markers.

## 2026-12-10: Name and markers

- **The app is called Memap** (the user's logo). Visible names changed: app label, home title, `Pictures/Memap` folders, file and build names. The package ID stays `com.signmapper.app` (changing it would install as a separate app and lose saved data) and the repository keeps its name.
- **Markers are random high-contrast patterns, not QR codes.** ARCore's image tracking (Augmented Images) needs many distinct corners and no repeated tiles; QR codes are grids of identical squares and different codes look alike to it. Each marker is a seeded random shape pattern with a thick frame and a big number in one corner (for people, and to break symmetry).
- **One marker per sheet, pattern 7.5 in (190.5 mm) wide.** ARCore detects an image only once it fills a good part of the camera view (Google's guidance: about a quarter of the frame), so bigger markers are found from farther away (roughly arm's length for a full page, versus a few inches for a quarter page). The app will be told the printed size, so pages must be printed at 100%.
- **The pattern files are part of the app** (`assets/markers/`), and the generator is seeded, so printed markers and the app always match. Don't change a pattern after it's been printed and used.
- Not yet verified with Google's image-quality tool (`arcoreimg`), which can't be downloaded here; check detection on the phone when Phase 3 is built.

## 2026-12-10: Phase 3, marker tracking

- **Augmented Images database built at session start** from `assets/markers/*.png`, each 0.1905 m wide; patterns ARCore rejects are skipped. A marker counts only when ARCore reports **full tracking** (not "last known pose").
- **One pose per marker per scan:** the latest, saved when it moves more than 2 cm.
- **Lining up scans turns only about the vertical axis** (plus a shift), from the marker's position and the direction of its printed width. ARCore already aligns Y with gravity, so this keeps a slightly misread marker tilt from tilting a whole room. Math in `geo/Align.kt`, unit-tested.
- **Links are found through any chain of shared markers** (room A to hall to room B), from the scan being viewed. If two scans share several markers, the first shared one is used (no averaging yet).
- **Linked scans are view-only in the viewer**; their pins are edited in their own scan. Nothing is merged on disk, so each scan stays independent.

## 2026-12-10: Mode 2, first version

- **Raw ARCore with OpenGL ES 2**, not SceneView/Sceneform. The drawing needed is simple (camera feed, dots), the ARCore API is stable, and builds can only be checked in CI, so fewer moving parts is safer. ARCore 1.44.0, marked **optional** so the app installs and mode 1 works without it.
- **Camera permission** is now declared. A side effect: the mode 1 camera intent also needs it, so both ask for it first (`withCamera` in `MainActivity.kt`).
- **Crosshair + Pin button** instead of tap-to-place: steadier one-handed, and no accidental pins from touching the screen.
- **Points:** ARCore feature points (confidence ≥ 0.3) plus raw depth every 15th frame (confidence ≥ 200/255, 0.2–5 m, every 2nd pixel), de-duplicated to one point per 4 cm cube, capped at 400k. Enough for a rough plan; not a mesh.
- **No anchors:** pins and photos store plain world coordinates. Simpler; ARCore's small later corrections aren't applied. Revisit if pins visibly drift.
- **Shutter photo** uses the largest CPU image ARCore offers (about 1080p on the Pixel 6 Pro), rotated upright using the sensor orientation. The display-oriented camera pose and the sensor-image intrinsics are saved with it, for later "pin on a photo" work.
- **The AR session survives the photo editor:** it lives in `LiveScan` above the screens; the camera view is rebuilt on return and tracking resumes (ARCore relocalizes).
- **Viewer is plain Compose drawing**, no OpenGL: the plan is a pre-built picture (one cell per 3 cm or more, floor and ceiling bands left out so walls show); the 3D view projects up to 60k sampled points in software.
- **Pins added later in 3D snap to the nearest point** under the finger.
- **Jobs deferred:** scans are a flat list with automatic names, renamed later. Grouping into jobs can come once real use shows how scans are grouped.

## 2026-12-10: After the first AR test

- **Point colours from the camera:** every 3rd frame the CPU camera image is sampled at each new or re-seen point; each point keeps a running average over up to 15 sightings, so colours settle as you walk. Stored in a separate `colors.bin`, so older scans still open (height colours only).
- **No true Gaussian splats.** Training splats needs many passes of GPU optimisation over the whole set of frames; on a phone, offline, from Kotlin, that is hours of work per room and a large new system. Instead the colour view draws each point as a square sized to its 4 cm cell, nearest in front (software depth buffer at half screen resolution). It looks splat-like up close and costs nothing extra while scanning. Revisit only if the colour view isn't enough.
- **Plan straightening:** the plan turns by the angle (0–89°) where the counts of wall points per row and per column are most bunched (walls lined up with the screen). The user can twist it further with two fingers. View only; nothing is saved.
- **Plan zoom ignores the farthest 2% of points** each way, since windows and reflections add stray far points. Pins, photos and markers are always kept in view.
- **Trim by connected groups**, not by distance: space is split into 25 cm cubes; cubes with 4+ points are solid; touching solid cubes form groups; groups with at least 15% of the biggest group's points are kept. Glass gives no points, so what's seen through a window forms its own group and is dropped, while a hall linked through a doorway stays connected. Done in the viewer only (`geo/Trim.kt`), so a wrong trim never loses data; the toggle shows everything.
- **Export as zip with a PLY** so scans can be sent for checking and opened in common 3D tools; the raw files are included untouched.
- **Plan is orthographic** (straight top-down, no perspective); blur in the first office scans came from depth streaks and from shading every cell with points nearly the same. The plan now shades by stacked point count against the 90th-percentile cell (power 0.7), hides cells with 1 point, and capture skips depth samples that jump more than 8% from a neighbour. Checked on the user's two office scans (exports from build 9).
- **Straightening turns by the smallest angle** (-44 to 45 degrees), so a scan that is already nearly straight isn't spun 90 degrees.

## 2026-12-10: Groups and sharing

- **Groups instead of joining**: the user asked for selecting scans in the list, naming the group and colour-coding it. A scan is in at most one group (`groupId` in scan.json); groups (id, name, colour) are in `files/scan_groups.json`; groups with no scans are dropped. Grouping only organises the list; it doesn't change the maps. Long-press now selects (it used to delete); Delete is on the selection bar.
- **Sharing the 3D map as one HTML file**: no app or install needed, works offline, data built into the file (points at 16 bits per axis plus RGB, marked photos as JPEG at up to 1600 px). Written to the share sheet like the zip.
- **iPhones**: an HTML attachment opened straight from Mail or Messages shows in Apple's quick preview, which likely won't run the 3D script. Opening the file in Safari (or from a web link) should work. Apple's own 3D format (USDZ) would preview natively, but Quick Look shows meshes, not point clouds, so it isn't a fit without building a mesh. Not tested on Apple devices yet.

## 2026-12-10: Splats are the target for the 3D view

- The user compared squares, blended discs and stippling on their scans 4 and 5 (same room, quick and slow pass; nearly identical data quality, ~1 cm noise, 2.5 cm spacing). Discs are "big and chunky where recognisability is needed"; splats' flexibility is what's needed. This reverses the earlier "no true splats" note above: on-device splat training became practical in 2026 (PocketGS, Cross3DGS), and processing can be queued for later.
- Plan and status: `SPLAT_PLAN.md`.
- **Keyframe work kept off the render thread** (user saw lag on build 19): the render thread only scores sharpness on a sparse grid and bulk-copies image planes for a new best candidate; conversion and JPEG run in the background.
- **Splat training on the phone, not on a computer** (user: "far more awesome on the phone"): skip the desktop Brush trial and go straight to bundling a trainer in the app.
- **Motion gate for keyframes** (user's idea, after blurry frames in scan 7): predicted smear = turn rate (from ARCore's camera pose, which already fuses the gyro, so no separate sensor listener) × exposure time (`SENSOR_EXPOSURE_TIME`, 1/60 s if missing) × focal length. Over 6 px (about 3 px at the half resolution splat training usually uses) the frame isn't scored or kept. Translation is ignored: indoors, turning dominates blur.
- **Save to Downloads** alongside Share: the share menu alone left the user nowhere to find the zip with the Files app.
- **Brush as the trainer** (user agreed after the engine recheck in SPLAT_PLAN.md): PocketGS and Cross3DGS have no public code. Brush is used through its C interface (`apps/brush-c`: dataset folder in, PLY out), run with few steps and our points as the seed. Unneeded parts are left out: the app UI, CLI, web build, debug logging (rerun), COLMAP reader and the LPIPS loss (29 MB of weights built into the library, off by default). Changes are kept as small patches on a pinned Brush commit so upstream fixes can still be pulled; Apache 2.0 notice kept.

## 2026-12-10: Splats as one plan, one release

- **One plan to the end, no stopgaps** (user): `SPLAT_PLAN.md` stages 1–6 build the final feature; the interim stipple view is dropped. One release when it's done.
- **Pushes no longer publish releases**: every push still runs tests and builds the APK (kept as an artifact on the Actions run); a release is published only by a manual run of the workflow with "release" ticked (`gh api -X POST repos/thriple/sign-mapper/actions/workflows/build.yml/dispatches -f ref=<branch> -F 'inputs[release]=true'`). Reason: work-in-progress pushes shouldn't appear as installable builds.
- **Soft, transparent starting splats** (user: an earlier opaque-disc test looked "like the scene was made of frisbees"): starting splats are flat only in shape (aligned to the surface), Gaussian (no hard edge) and start at low opacity; training sets colour, opacity, size and shape from the photos.
- **All depth is visual** (no lidar on the Pixel 6 Pro): ARCore depth comes from motion, so the seed is coarser and noisier than a laser's. Hence limited splat growth and a possible PocketGS-style stereo step, both decided by measuring held-out keyframes.
- **Brush layout** (stage 1): needed crates copied into `native/crates/` (an untouched copy committed first, cuts after, listed in `native/NOTICE.md`). Brush's own process/orchestration crate is replaced by `memap-splat`, a ~300-line loop over Brush's trainer, so the debug logging, UI messages and LOD steps go with it. Settings travel as JSON using Brush's own names, so every Brush setting is reachable from Kotlin without new JNI code; unknown names are an error.
- **Only arm64-v8a** is built (the Pixel 6 Pro and nearly all current phones); the APK has no 32-bit or x86 trainer.
- **No dense stereo step for now** (stage 2, scan 8): starting shape and growth made no measurable difference; held-out quality is limited by viewpoint gaps (quick turns leave 20–36° holes because the blur gate skips smeared frames). The fix goes into capture (a "Turn slower" hint), not training.
- **Fixed focus while scanning** (user noticed focus hunting): ARCore's `FocusMode.FIXED` (its tracking-tuned distance) instead of autofocus. Very close objects are softer, but focus no longer wanders and every keyframe has the same lens geometry, which splat training assumes.
- **Colour matching in software, not a white-balance lock**: ARCore can only lock white balance and exposure through its Shared Camera mode (a large change to the live scan), so instead each keyframe's per-channel gains are measured against the scan's points (whose colours are averages over many frames) and applied to copies used only for training (`splat/frames/`, deleted when training finishes). Gains are normalised to the median frame and clamped to 0.7–1.4. On scan 8 it took exposure spread from 0.88–1.11 to 0.97–1.01 and red/blue drift from 14 frames over 5% to none; held-out PSNR barely moved (17.37 → 17.41), so it's insurance for scans with stronger drift rather than a visible gain on scan 8.
- **In-app splat view** (stage 4): OpenGL ES 3 in a `GLSurfaceView` under the Compose Canvas, so pins, photos and markers keep their existing drawing and tapping. It reads Brush's `splats.ply` directly (no separate `splats.bin`): 3D covariance and colour precomputed on load, 7 float texels per splat in one RGBA32F texture, one instanced quad per splat, back-to-front order from a 16-bit counting sort on a background thread, redone when the view direction turns by more than about 1°. The camera is the viewer's `Orbit` maths, centred (the photo's off-centre lens point doesn't apply to a free view). Shaders live in `assets/splat/` so the same files were checked in WebGL2: rendered from a keyframe's pose they match Brush's own render of that frame.
- **Training length as a time choice** (user: a multiplier or slider, then "maybe a time limit"): the dialog offers minutes, since that's what the user weighs. Brush's learning-rate decay and growth schedule follow the total step count, so the time is turned into steps when the scan is queued (kept in its status, so a resumed run keeps it) at the speed of the phone's last finished run (default 3.3 steps/s, from build 34: 500 in 149 s); a hard stop at a time limit would cut the schedule short instead. Longer runs sharpen what the camera saw; on scan 8 at 480 px held-out views peaked around 1000 steps (17.56) and fell by 1500 (17.27), so the 2½-minute default stays and the dialog says views from untrodden places improve less. Not yet measured at the phone's 960 px.
- **Splat cropping** (user: "crop out the outliers with the splats too"): two places. (1) Training seeds from `Trim.keep` points only. (2) The viewer's Trimmed chip also crops splats with `Trim.region(margin = 0)`: a splat stays if its own 25 cm cube holds a kept point. On scan 8 (trained 500 steps) that hid 15k of 159k splats, removing haze outside the room and in empty space with nothing visible lost from the room; allowing the neighbouring cubes (margin 1) only hid 5k and left most of the haze. Floaters close to surfaces aren't touched; those are a training/coverage matter.
- **Training crashes can't take the app down in a loop** (user: build 39 crashed on a long training run; cause not known yet, no phone log): the JNI call catches Rust panics (e.g. the GPU library panicking when it runs out of memory) and returns them as an error shown on the status line; a panic hook first writes the message to `splat/crash.txt` so it survives an uncatchable abort. A scan still marked "training" when the worker starts means the app died mid-run; it resumes from the checkpoint, but after 3 deaths in a row without two checkpoints of progress it's marked failed, naming the crash message if there is one. Long runs are the suspect because growth runs until step 15,000 (or 95%) and reaches the 300k splat cap, which the phone had never trained or shown before. The viewer also loads splats without a second full copy, and the app asks for the large heap (`largeHeap`), in case opening a 300k-splat result was the crash.
- **Splats in the HTML file** (stage 5): 17 bytes per splat (position 3×uint16 in the splats' box, log scale 3×uint8 over e^-12..e^3, rotation 4×int8, colour 3×uint8, opacity uint8), base64 in the page; view-dependent colour left out for size. The page compiles the app's own `assets/splat/` shaders (spliced in by `HtmlExport`) and rebuilds the same texture layout in JavaScript, so app and page can't drift apart. Sorting is on the main thread (counting sort, redone when the view turns, at most every 120 ms while turning, then once more when it stops): 2 ms for scan 8's 144k splats on a desktop CPU, so roughly 10–40 ms on a phone up to 300k, which the throttle keeps from stuttering; no Web Worker needed. Checked in headless Chromium (desktop and phone sizes, turning, Points toggle, no console errors).
- **Linked scans' splats** (finishes stage 4): each linked scan's splats are moved by its `YawTransform`. Centres move, covariances turn (R Σ Rᵀ), and the degree-1 view-colour coefficients turn with the view direction: the z and x terms mix by the yaw. The HTML packing turns each rotation by the yaw quaternion instead. Unit tests check these against independently computed results. Cropping with Trimmed uses the shown (trimmed, linked) points, so each room crops to its own points. Only scans whose training is done are included; the viewed scan must have splats for the Splats chip to appear.
- **Release before stages 5–6** (user, 2026-12-10: "I'd rather we just push to a normal release"): the stage 3 test APK from the Actions page was clunky, so a normal release is published with stages 1–4 and the HTML splats follow in a later release.
- **Training queue design** (stage 3): the queue is a file (`files/splat_queue.json`) worked through by one WorkManager job, not one job per scan, so cancelling one scan never cancels the others. A scan's state lives in `splat/status.json`, so it survives restarts. Training reads the scan folder directly as the dataset (no copy of the keyframes). Cancel discards progress; pause (heat, Android, unplugged) keeps the checkpoint.
- **SH degree 1** on the phone: view-dependent colour at low cost (10.7 MB vs 27 MB at degree 3 for scan 8); revisit if surfaces look flat.

## 2026-12-10: UI refinements

- The user said "continue with the UI plan" without picking items, so all eight in `UI_PLAN.md` were
  built in the suggested order, each kept small enough to undo on its own.
- The viewer's ways of looking are one segmented switch (Plan, Points, Splats); everything that only
  changes how the scan is shown (trim, colours, linked scans, splat training) moved into one options
  sheet, so only Add pin sits on the picture.
- One theme (`ui/Theme.kt`) replaces per-screen hex colours. Status colours kept their old values
  (green ready, amber attention, red failed); the accent is a cyan close to the old list text.
- Scan thumbnails come from the middle keyframe, turned upright from the camera pose (keyframes are
  saved in sensor orientation, with no rotation field), and are cached as `thumb.jpg`.

## 2026-12-10: Denser starting splats for sparse scans

- The user's scan 18 (a pet fountain close-up, 1,118 points, 22 keyframes) trained to a blur, and the
  5-minute setting finished early. Cause: one starting splat per point (about 2.5 cm apart) and
  growth every 200 steps only added ~1.5k splats; the 300k cap was never near. More training time or
  a splat-count slider would not have helped.
- Fix: `SplatInit.Settings(minSplats = 50_000)`. When a scan has fewer points, each surface splat
  becomes a k × k grid (k ≤ 6) of smaller splats on the same patch. Same steps, same settings:
  held-out PSNR 23.1 vs 22.4 and SSIM 0.742 vs 0.749 at step 500 (3 held-out frames, mostly plain
  tile), but the pictures differ a lot: the old start is a smeared blob, the split start shows
  the grout lines, the fountain rim and spout, the curtain and the box. Big scans (50k+ points) are
  unchanged.
- No splat-count slider: the count follows from the start and the growth, and the time slider is
  the one knob.
- Follow-up runs on scan 18 (1000 steps, held-out PSNR / SSIM / splats): A old start 24.28 / 0.749 /
  2.7k (blurry); B old start + refine every 50: 24.62 / 0.761 / 45k; C split start (shipped):
  23.66 / 0.753 / 71k; D split + refine every 100: 23.73 / 0.746 / 138k. B, C and D look about
  equally sharp (D a little more on the spout, at twice the splats). Kept C, Brush's refine
  interval unchanged; faster growth is the alternative if split starts misbehave on other scans.

## 2026-12-10: Drift correction with markers

- The user asked for it ("it might help with thick walls"). Scans used to keep only each marker's
  latest pose, which threw away the very thing that measures drift.
- Now: `Scan.sightings` logs every sighting about once a second with its time (seconds since the
  scan's first frame, `clockStartNs`); points get a first-seen time (`times.bin`), pins and photos a
  `t`. Keyframes already had ARCore timestamps.
- `geo/Drift.kt` (pure, tested): sightings of a marker less than 5 s apart are one visit, the last
  sighting of a visit stands for it. A later visit to a marker gives a correction (turn about the
  vertical plus a shift, `Align.between`) that puts it back on its first visit, itself corrected for
  drift up to then. Corrections are blended linearly in time from none at the start of the scan,
  and held after the last return. Gravity keeps "up" right, so no tilt correction. Returns
  more than 1 m or 15° off are ignored as mistaken sightings.
- Applied once, when the scan is finished (`ScanStore.fixDrift`), to points, keyframes, pins, photos
  and markers, so the viewer, linking, splat training and exports all see corrected data. The
  uncorrected points and keyframes are kept beside them. Pins added later in the viewer have no time
  and stay put (they sit on corrected points).
- Limits: only drift between visits to a marker is fixed, and the blend assumes drift grows evenly
  in time. Points are de-duplicated in 4 cm cubes while scanning, so a doubled wall becomes two
  overlapping layers after the fix rather than merging; trimming and splat training handle that.

## 2026-12-10: Filling blank surfaces from ARCore planes

- Plain walls, ceilings and floors came out with few or no points, so splats had nothing to start
  from there. Without lidar, depth needs texture; ARCore's planes are found from textured edges and
  stretched across the blank middle.
- Chosen (user agreed): in the depth pass (every 15th frame), pixels with no confident depth are
  cast onto ARCore's tracked planes (`geo/PlaneFill.kt`, pure and tested); a hit inside a plane's
  outline, 0.2–5 m away, becomes a point coloured from the camera, with the usual 4 cm
  de-duplication and its time for drift correction. If the unsure depth says something stands
  more than 15 cm in front of the plane, the pixel is skipped, so furniture colours aren't painted
  onto the wall behind.
- Not done: guessing flat surfaces after the scan from the points (can bridge doorways and windows),
  or ARCore's smoothed depth (interpolated guesses that bulge). Revisit if planes leave gaps.
- Tuned after the user's scan 6 (build 61): the desk's plane was filled onto the office chair's
  back. The phone was about desk height, so it saw the desk plane nearly edge-on, and the black
  chair gave no depth to check against. Now: no fill when the view meets the plane at less than
  about 25°; any depth, sure or not, must agree with the plane within 15 cm either way (it used
  to reject only things in front); and fill points stay 5 cm inside ARCore's outline.
- Turned off (2026-12-11) after the user's "Front of Shop" scan (outdoors, build 64): the user found
  it "causing more problems than solutions"; the point cloud had sheets that weren't in the photos.
  The code stays (`PlaneFill`, `flatPlanes`) but `collectDepth` gets no planes. Replacement under
  study: dense depth from a monocular network (Depth Anything V2 Small) on keyframes, scaled to
  ARCore's confident points, checked across frames, added only to the splat start (see SPLAT_PLAN).

## 2026-12-11: App size and New Scan start-up

- Build 67's APK was 157 MB: `libmemap_splat.so` 75 MB (stripped; Brush, burn, cubecl and wgpu),
  `classes*.dex` 56 MB (debug build without R8; mostly Compose and the extended icon set), and
  `libturso_sdk_kit.so` + `libturso_sync_sdk_kit.so` 32 MB. The Turso libraries are by-products of
  cubecl's kernel-cache crate that cargo-ndk copies along; `libmemap_splat.so` needs only system
  libraries (readelf), so the workflow deletes them. Left as is: the splat library (intended) and
  the dex (shrinking it needs a release build with R8 and keep rules for the JNI callbacks; not
  worth the risk yet).
- New Scan took seconds to show: ARCore analysed the 8 marker patterns on the main thread on every
  scan. The marker database is now built once and kept ready-made in the app's files
  (`markers-<hash>.imgdb`, rebuilt if the patterns change).

## 2026-12-11: Depth Anything fill tested on the desktop, not added

- Test (user agreed): Depth Anything V2 Small (ONNX, CPU) on every keyframe; depth scaled per frame
  to the scan's own points (robust fit of inverse depth; only points that are nearest within a
  15-pixel window, since farther points show through the gaps of a sparse cloud); candidates only
  in holes, not on depth edges, kept only where another keyframe's depth agrees within 5% and none
  sees through them; 4 cm de-duplication. Held-out frames (every 8th) were left out of the fill.
- Scan 8 (room, 61 frames): 60 frames fit (about half the anchor points within 8%), 37.8k points
  added to 116k, mostly on the plain plaster wall and ceiling. Splats, 1000 steps at 640 px:
  held-out PSNR 17.36 / SSIM 0.573 with the fill vs 17.51 / 0.577 without; pictures look the same
  (same haze, same wall). Front of Shop: 47k added to 293k, mostly on the white wall and asphalt,
  one doubtful spike at the roofline (not trained).
- Verdict: no gain worth 30–60 MB and the extra processing. The splats already cover blank walls
  from the surrounding surfaces; the haze comes from elsewhere. Tools kept in the scratchpad only.

## 2026-12-11: Splat haze cleanup tested on the desktop (not in the app yet)

- Test (user agreed) on scan 8's finished splats (208k), scored on the 8 held-out frames and
  judged by eye from views pulled 1.5 m back and 0.4 m up from each keyframe (where haze shows).
- 1, free-space check: each splat is projected into every keyframe and compared with that frame's
  measured surface (scan points, nearest within about 20 px). A splat clearly in front of the
  surface (by max(15 cm, 8%)) in 2+ frames, and more often in front than on it, sits in space the
  camera saw through and is removed: 11.7k (5.6%). Held-out 17.14 / 0.558 vs 17.51 / 0.577, but
  the pulled-back views lose much of the fog (blue haze over the poster, brown haze over the floor).
- 1+3+4 (also opacity < 5%, oversized > 0.5 m, statistical loners): 46k removed (22%),
  16.89 / 0.551, pictures almost the same as 1 alone. Opacity is not a haze marker here (median
  splat opacity is 11%), so 3 and 4 add nothing.
- Also tried: stricter 1 (one frame, 8 cm): little change. Removing splats > 30 cm from any
  measured point: cuts real far content (black holes at the window). A 50-step re-fit after 1:
  score back to 17.34 but the growth step brings some fog back.
- Left: bright white haze near the window, where ARCore measured no depth, so nothing can be judged.
- The user wasn't convinced by the pictures, so it ships as a **Clear haze slider** (off by default)
  rather than an automatic step: splats are hidden, not deleted, and the user judges on the phone.
  Levels 1–5 hide splats seen through by at least 5, 4, 3, 2, 1 frames (scan 8: 5.1k, 7.2k, 9.4k,
  11.7k, 14.2k of 209k). Level 4 is the tested setting. Opacity, size and loner filters left out
  (no visible gain). The HTML export is unchanged for now.

## 2026-12-11: Flat Surface mode, first desktop test (not in the app)

- Idea (user): for simple interiors and facades, keep only right-angle faces (walls, floor,
  ceiling), drop everything else, snap points onto the faces and make the splats flat. Openings
  (windows, doors) stay open: faces only cover densely measured patches.
- Method tried: wall direction = the turn where points pile up most sharply along both floor axes;
  faces = peaks of the point counts along each axis (walls must stand 2 m tall and 1.5 m wide;
  only the lowest and highest horizontal faces); each point goes to the nearest face within that
  face's own smear (5–12 cm); only face patches with dense coverage count. Phone depth is too
  noisy for per-point surface directions (median flatness 0.15), so they aren't used.
- Squashing already-trained splats onto faces: bad (streaks, missing wall). Training new splats
  from the snapped points (Front of Shop, 800 steps at 480 px): the facade seen from a step back
  is a clean wall instead of fog, but splats still drift off the faces during training, the sky
  turns into blobs, and the truck's sides were taken for faces. Held-out 15.6 vs 18.7.
- Cluttered scans (scan 8 print shop, scan 6 office) give many false faces from shelves and
  furniture. Needs a simple-room scan from the user before going further. Proper flat splats would
  also need the trainer to keep splats on their faces (a Brush change). Tools: scratchpad
  `clean/flat.py`.

## 2026-12-13: Flat Surface mode in the app (user: "push it to a release so I can test it")

- The desktop script was lost with that session's scratchpad, so `geo/FlatFaces.kt` was rebuilt
  from the method above: wall direction by histogram peakiness (0–89°); faces = peaks of 1 cm
  counts smoothed over 5 cm, at least 30 cm apart, standing 3× above the counts 20–50 cm to
  either side (without that, the floor's even spread along the wall axes made dozens of false
  walls); walls 2 m tall and 1.5 m wide, floor and ceiling the lowest and highest faces 1.5 m wide
  both ways; smear = 2 × robust deviation, 5–12 cm; dense patches = 4+ points per 10 cm cell.
- A per-scan switch in View options, off by default. It's shown at once in the plan and Points
  views (the user can judge the faces before training) and seeds the next Make splats / Redo.
  Splats still drift off the faces during training (no trainer change yet).
- Checks: synthetic 5 × 4 m room turned 30° with a door, a table and strays (6 faces, door open,
  table and strays gone); scan 7 (cluttered office): floor and two walls found, 26k of 74k
  points kept, 0.5 s on the desktop.

## 2026-12-13: Cleaner points (user: "the points could be cleaned up better")

- The user chose sightings, averaging and see-through clearing now; TSDF fusion later if walls
  still look fuzzy (TSDF output can seed splats just like points, with better surface directions).
- **Averaging**: each 4 cm cube's point is the running mean of all its samples (was: the first).
- **Sightings**: frames that measured each point (`hits.bin`). A point from one frame goes unless a
  keyframe's depth puts it on a measured surface: with depth sampled about twice a second, a quick
  pass can see a real wall in only one depth frame, so hits alone would thin walls.
- **See-through**: needs depth independent of the points (a stray point is its own nearest
  surface in a depth map made from points), so each keyframe now saves ARCore's raw depth and
  confidence (`kf_NNNN.depth`, ~40 KB). Same margins as Clear haze: in front by max(15 cm, 8%) in
  2+ frames and more often than on the surface → removed.
- Done once when a scan is finished, after drift correction, by rewriting the point files (so the
  viewer, training, Clear haze and exports all get it with no extra code); the full set is kept as
  `*.full.bin`. Old scans have no hits or depth and are left alone. A finished scan's `pause()` no
  longer re-saves points (it would have undone the cleaning).
- Checked here only with unit tests (synthetic wall and cameras); untested on real scans.

## 2026-12-13: Depth fusion (TSDF) with a switch (user: "start and finish the TSDF", "a toggle so I can test both ways")

- Input: every depth frame the capture already reads (every 15th camera frame, about 2 a second)
  is saved with its pose and time (`depth/`, ~40 KB each, capped at 2400). Keyframe depth alone
  (about 0.4 a second) would have been a fifth of the data.
- Fusion when the scan is finished, after drift correction (which also moves the depth poses) and
  point cleaning, on the same background queue: sparse 8³ blocks of 3 cm cells, truncation 9 cm,
  ray-marched updates from each sure depth pixel (same confidence and edge rules as capture), one
  update per cell per frame, weight capped at 100. Surface = sign changes between neighbours with
  3+ frames each (one-frame junk never shows), jumps over 0.8 ignored (two surfaces meeting).
  Then the see-through check (PointClean) against up to 60 of the depth frames; colour from the
  nearest captured point within ~5 cm.
- The switch picks which points `ScanStore.loadPoints` returns, so the views, splat training,
  Clear haze and the export follow it with no other changes; drift and cleaning read the captured
  points (`raw = true`). On by default once built. Old scans have no depth frames.
- Splats from fused points: yes, the fused points seed `init.ply` like any points.
- Checked with unit tests (synthetic room, 48 frames with 2 cm noise: median 6 mm off the walls,
  a one-frame fake surface leaves nothing). Not timed on the phone: the viewer opened straight after
  finishing waits for the fusion (estimate 10–20 s for a 3-minute scan).

## 2026-12-14: Scan 11 (desk, build 83): first real test of cleaning and fusion

- User: "a LOT cleaner both with the points and splats".
- 358 depth frames (160 × 90), 70 keyframes with depth. Captured 26.8k points; hits: 12.5% seen in
  one frame, 70% in 5+ (median 10). Cleaning removed 1,052 (4%): little visible change by itself
  (local-plane roughness 15.6 → 15.7 mm, isolated points 2.7% → 2.7%).
- Fusion: 23.5k points, roughness **3.9 mm** (4× flatter), isolated 0.1%. Covers 80% of the captured
  points within 5 cm (94% within 10 cm); the gaps are less-seen spots (median 7 frames vs 13).
  If gaps matter, lower `extract(minWeight)` from 3 to 2.
- Fusion is the step that made the difference; keep it on by default.

## 2026-12-14: Start button before recording (user: "sometimes I open the camera but I'm not ready")

- Before Start the camera runs and tracks (so the spinner, tracking dot and status still work) but
  the render loop returns before collecting anything; the scan clock starts at Start. Pin and
  photo are disabled and the crosshair hidden until then.
- Closing before Start deletes the scan (nothing could have been recorded), and Home is shown
  instead of an empty viewer.

## 2026-12-14: Small markers 9–16 (user: 4 in markers are easier to carry)

- A second set of new patterns (9–16) at 4 in, rather than shrinking 1–8: markers already printed
  at 7.5 in would otherwise be measured wrong. ARCore needs each image's true width, so the width
  comes from the number (`markerWidth`: 9+ is 4 in). Same generator and seeds; 1–8 unchanged
  (byte-identical PNGs). The marker database cache key changed so phones rebuild it.
- Trade-off: found from about half the distance (~0.5 m), and each sighting's position and angle
  rest on fewer pixels, so fixes from small markers are a little less exact.

## 2026-12-14: Marker error correction (user: "go for all 4")

- **Good views only** (`ArRenderer.trackMarkers`): a sighting counts within 10 marker widths
  (1.9 m big, 1 m small) and within 50° of head-on (the marker's pose +Y is out of the image).
  Farther or steeper views are where ARCore's reading jitters most.
- **Averaging**: sightings are logged at every report (twice a second, cap 2500 per scan); a drift
  visit is the average of its last 1.5 s (`Drift.averagePose`: mean position, sign-aligned mean
  quaternion), and the marker pose kept for linking is the same running average.
- **Print-size check**: ARCore refines each marker's printed width as it tracks (`extentX`); after
  10 sightings, a median more than 8% off the expected width warns once ("reprint at 100%"). Only a
  warning: ARCore's own estimate already drives the pose, so no rescaling is applied. If ARCore
  turns out to report the given width unchanged, the check simply never fires.
- **Linking from every shared marker** (`Align.fit`): with markers at least 0.5 m apart, the turn
  comes from their positions (least squares on the floor plane), far steadier than one marker's
  printed direction; closer together, the mean of their directions. The shift lines up their
  centres. With 3+, a marker more than 25 cm from where the others put it is dropped and the rest
  refitted; with 2 that disagree, the first is used, as before.
- Unit-tested (`AlignTest`, `DriftTest`); the view gate and size check are untested on the phone.

## 2026-12-14: Memap Desktop (user: use the Mac Mini M4 / RTX 3050 PC to make the shared view)

- User's picks: a simple window, train new splats (not reuse the phone's), Mac and Windows together,
  a folder plus a single-file HTML.
- **Kotlin on the JVM with Swing**, compiling the app's pure-Kotlin files in place (no copies), so
  points, cropping, Flat surfaces, colour matching, haze and the HTML page match the phone by
  construction. **The trainer is the same Rust code** (`memap-splat-train`), built natively per
  platform; wgpu picks Metal or Vulkan/DX12. The app copies it into its work folder before running
  it, so it is executable and carries no macOS quarantine from the app bundle.
- **Packaging with jpackage** (bundles its own Java): a dmg for Mac, a zipped app folder for Windows
  (an installer would need WiX). Unsigned: Mac users use Open / Open Anyway, Windows users
  "Run anyway". Built only on manual workflow runs, since the Rust build is slow; pushes only check
  that `desktop/` compiles and passes its tests.
- **Settings**: 1920 px (the keyframes' full size; the phone uses 960), SH degree 1 as on the phone
  (the HTML view draws colour without view dependence anyway), no checkpoints. Quality picks only
  steps and the splat cap. Speeds on the user's machines are unknown, so no minutes are promised
  up front; time left is shown once training runs.
- **The HTML view applies Clear haze** at the scan's slider level, which the phone's HTML file
  doesn't (HANDOFF asked whether it should). Splats are matched to haze scores by their exact centre.
- **Folder layout**: `index.html` links `photos/photo_NN.jpg` (relative paths load from a local
  folder), so the page stays smaller and the photos are plain files; the one-file copy embeds them.
  Data stays inline in both pages (no separate data file to lose).
- **Photos in the zip**: the phone now adds each photo with its marks drawn on (the same rendering
  as the HTML share), so the desktop page can show them.


## 2026-12-14: Refine when finished (SLAM) and same-group linking

User: most drift comes from turning in tight spaces; add ICP, a pose graph and loop closure from
pictures, with markers supplemental; markers link only within a group; everything on the phone
(post-processing where it makes sense), not at the same time as splat training; the desktop gets
the same processing.

- **No sensor calibration tool.** ARCore takes no outside calibration and re-estimates gyro bias
  itself; turning in a tight space fails on the camera side (a near wall fills the view, features
  slide out, blur), so the fix is aligning what the camera saw, not the IMU.
- **Post-processing, not live.** ARCore's tracking can't be fed corrections, so live ICP would only
  change what we draw. Every depth frame (2 a second) and keyframe is already saved with its pose,
  so the whole path is re-solved once on Done, before cleaning and fusion, which then use it.
- **Four degrees of freedom** (heading + position): gravity from the accelerometer is what ARCore
  gets right; letting tilt move would let noise tilt rooms. All links (ICP, RANSAC, graph) solve
  only heading and shift, which also makes RANSAC need two matches and no SVD.
- **Graph links**: ARCore's motion between neighbours (σ grows with the turn: 0.2 mrad + 5% of the
  turn, 3 mm + 2% of distance + 1 cm/rad), ICP to the 1–2 previous views (4 on desktop),
  nearby-view loops (≥ 4 s apart, ≤ 0.8 m, facing within 35°), picture loops (thumbnail similarity
  or nearest keyframes, ORB 300–500 features, mutual ratio-test matches, 2-point RANSAC on
  depth-lifted points, then ICP must agree within 10 cm / 5°), marker visits (1 cm + 1% of distance,
  1.7°). Loops and markers are robust (Cauchy) and dropped above χ² 25. ICP information is
  shrunk 40× (neighbouring depth pixels share errors; ARCore depth is itself made from motion).
- **Size limits** (phone): at most 600 views in the graph (keyframes get half; depth frames
  thinned), up to 40 depth frames cached (~14 MB), conjugate gradients capped at 3000 steps.
  Desktop: 1500 views, thorough settings. Scan 11 (428 views): 4.8 s on the container's JVM
  (ICP 1.3 s, pictures 1.8 s with full-size ImageIO decodes, solves ~1 s); a 600-node graph with
  300 loops solves in 0.2 s, 1500 nodes in 2 s. The phone should be a few times slower.
- **Check on scan 11** (no ground truth): with 5° of heading drift injected, the refine returned
  to the same path as without it (max 7.4 cm from ARCore's). Surfaces of views ≥ 4 s apart within
  3 cm of each other: 59% with ARCore's path, 79% after refining.
- **Splat training pauses** (`SplatJobs.hold`): the trainer thread waits in its progress callback
  and a starting run waits before preparing, so a just-finished scan is never trained from
  unrefined files and the phone doesn't run both.
- **Same-group linking**: markers are reused at every site, so linking across groups would join
  unrelated places. Ungrouped scans aren't linked (the linked-rooms test was still pending, so no
  habit breaks).
- **Desktop** refines from the phone's result (initial poses = the phone's, ARCore links from the
  raw files `frames.raw.bin`, `keyframes.raw.json`), restoring the uncleaned points first; only
  when training new splats, since the phone's splats match the phone's own path.
- Shared folder code moved to `geo/ScanRefine.kt` (pure) so phone and desktop run the same
  refine, clean and fuse.
- **Speed (user, build 106: Plan and Points took much longer to show after Done)**: ICP, picture
  reading/features and picture matching now run on all cores (parallel streams; the depth-view
  cache is shared, 64 views); same results on scan 11, 4.8 s to 3.6 s on the container's 4 cores.
  And the viewer no longer waits: while a just-finished scan is processed
  (`AppState.processing`) it reads the files as they are (each is replaced whole) and shows
  "Refining…" under the name, then reads again when processing ends. Meanwhile it is view-only
  (edits and exports say "Still refining"), since a save would overwrite the refined scan.

## 2026-12-14: Faster recording (user: moving as slowly as needed isn't practical on real jobs)

- The limit was the blur gate, not ARCore: 6 px of predicted smear at 1/30 s exposure and
  fx ≈ 1370 allows only about 7–8°/s of turning. The gate stays (user: a speed warning is needed,
  nobody can judge sharpness while scanning); the rest changes:
- **60 fps camera mode** when offered at the full CPU-image size with depth (else 30): exposure is
  capped at 1/60 s, so about twice the turn speed stays under the gate, and tracking copes better.
  Per-frame work (points, colour sampling, keyframe candidates, pin labels) runs every other frame
  at 60 fps, so the render thread's load is unchanged. ARCore offers only 30 and 60 fps (the
  phone's 240 fps is the camera's slow-motion video mode, which ARCore can't track with).
- **"Turn slower" only after a second with no sharp candidate** (and a skip within 0.7 s): the
  keyframe recorder keeps the sharpest frame of each half second, and quick moves have brief
  pauses that give one, so normal pace no longer sets it off.
- **Depth frames by motion**: every 0.5 s, or every 0.25 s after 15 cm or 10° of movement, so ICP
  between neighbours still overlaps at walking pace (cap still 2400 frames).
- The blur limit itself is unchanged (phone training at 960 px halves it; desktop trains at 1920).

## 2026-12-15: Refine with sparse depth (user's corner scan, a ~40 in aisle, 5 markers)

- The scan's depth was mostly unsure (15% of pixels at confidence ≥ 200 vs 45% on scan 11:
  plain walls 0.4–1.5 m away), so ICP mostly failed its 400-pixel overlap check: the desktop
  log showed 184 ICP links for 762 views. ICP now uses every pixel (not every other) when a
  view has under 3000 surface pixels, needing 200 overlapping (400 at the old stride). Neighbour
  ICP on the raw path: 60 accepted → 329, none rejected for fit. Desktop refine: 1089 ICP links.
- Picture loops lift a feature's depth from a neighbouring depth pixel when its own is unsure:
  0 → 6 picture loops on this scan, none dropped.
- **Markers don't confuse it** (user asked): each number is its own landmark, and their visits
  agreed: spread between visits of the same marker before → after refining: #3 2.1 → 1.7 cm,
  #9 3.0 → 1.7, #10 0.6 → 0.8, #12 5.7 → 1.6; #11 was seen once (1 s) and adds nothing.
  Only reusing a number in the same space, or a marker that moved, would mislead it, and
  disagreeing marker links are dropped.

## 2026-12-15: Log scan speed before fixing the lag

- The user saw more camera lag after about 100 frames (2 min 18 s into the corner scan). Nothing the
  app does per frame grows enough by then (about 50k points, small files), so the likely causes are
  the phone heating up (camera + depth, 60 fps since build 112) or ARCore tracking 5 markers. Rather
  than guess, `perf.csv` (ar/PerfLog.kt) now records both, plus the app's own time, so the next scan
  zip shows which. A scan resumed later overwrites the earlier log (diagnostic only).

## 2026-12-15: Indoor / Outdoor / Flat at New AR scan

- The user scanned the outside of a metal building (scan 12) and got only the ground. Depth was cut
  at 5 m everywhere (live points, fusion, cleaning, refine). In that scan, sure depth (confidence
  >= 200) of the wall sat at 5-8 m: 146k samples, 67% within 10 cm of the wall plane, 88% within
  30 cm. Unsure depth was poor at every distance (22% within 10 cm at best) and sure depth past 8 m
  was noise, so Outdoor raises the range to 8 m and keeps the confidence bar. Fusion uses 5 cm cells,
  15 cm truncation outdoors (a depth pixel covers about 6 cm at 7 m). Reprocessing scan 12 as Outdoor
  brought the wall in (fused 44k points at 5 cm vs 61k at 3 cm: about twice the surface).
- The user asked for a selector of Indoor, Outdoor and Flat under New AR scan. Flat presets the
  existing Flat surfaces option, which stays a View option too. The choice is stored per scan as
  `outdoor` / `flat` in scan.json, so Memap Desktop (same ScanRefine) follows it.

## 2026-12-15: Speed log from scan 12 (outdoor, 140 s, 60 fps)

- Camera frames fell from about 53 to 48 a second; Android's heat headroom rose steadily 0.69 -> 0.86
  (1.0 = slowing down) and status went "light" at 105 s. ARCore's update stayed 3-5 ms; the app's own
  work averaged 3-5 ms but peaked at 50-125 ms in most 5 s windows (2-10 hitches over 50 ms each).
  So: heat building, plus spikes from the app's work. The user agreed to both fixes:
- **Cool down**: when Android's 10 s heat forecast reaches 0.9 (or status moderate), recording switches
  to 30 fps at the same image size, with depth, for the rest of the scan (LiveScan.coolDown: a short
  camera pause; ARCore keeps its map). One way only, so it can't flip back and forth. Status reads
  "Tracking · 30 fps (phone warm)" and a message says so.
- **Spikes**: the point cloud's copy for drawing (several MB on long scans, a new direct buffer each
  time) now happens on a worker thread into a reused buffer; the render thread only uploads it.
  Keyframe candidates reuse the buffers of the one they replace (about 3 MB less garbage each).
  Turning depth into points stays on the render thread (small: ~3600 samples a depth frame); perf.csv
  now times depth, keyframe and cloud upload separately, to confirm on the next scan.

## 2026-12-16: Markers re-centre sooner and explain themselves; depth points off the render thread

- User: returning to an off-centre marker, it sometimes didn't re-centre even when held still.
  Scan 15: on returning to marker 11, ARCore's reading was 1.7 cm from the saved one, under the 2 cm
  needed to move it. Readings are also ignored, silently, past 10 marker widths (1 m for the small
  ones) or more than 50° off head-on, and when ARCore isn't fully tracking the image. Now: re-centre
  from 1 cm; the label shows a ✓ while the marker is being read; a seen-but-ignored marker says why
  ("move closer (within 1.0 m)" / "face it more squarely"), every 3 s at most.
- Scan 15's perf.csv: turning depth into points took 30-120 ms on the render thread (cloud upload
  now under 5 ms). It now runs on a worker; only the colours of the sampled pixels are read on the
  render thread (the camera-image pixel a depth pixel lands on doesn't depend on its distance). If
  the worker is two frames behind, a depth frame's points are skipped (it is still kept for fusion).
- Plan view looking "skewed" on the desk scan: checked, the plan is straight top-down and level
  (largest flat surface 2° off); it is turned 12° to line up the desk edge. The user's screenshot
  showed dark stripes across it, reading like the panels of a wall seen from the front. Cause:
  fused points sit on a 3 cm grid and the plan's cells are 3 cm too, so whole columns of points
  fell on cell edges and alternated between neighbours. Each point is now shared between its four
  nearest cells (bilinear), which removes the stripes; the wall, desk and chair are where a top-down
  view puts them (checked against the pins' 3D positions).

## 2026-12-16: Confidence heatmap on the points and triangles on unsure spots

- User idea: while scanning, show where the depth is unsure so they can give those spots more
  angles or close-ups. They asked for the points to carry the heatmap (no whole-screen overlay) and
  for triangles only on particularly bad areas, drawn as hollow white outlines, point up.
- Replayed the desk, corner and outdoor scans (ARCore's own poses, 20 cm cells). "Under 30% sure"
  put triangles nearly everywhere (most depth there is unsure: 391 / 1039 / 9163 at once). Rule
  kept: fewer than 10 sure samples, unsure in 25+ frames over 1+ s, and 12+ of 26 neighbouring
  cells solid (20+ sure), i.e. a gap inside the surface rather than its edge. That gave 5-8
  triangles at once on the desk, up to 16 in the corner, 13 outdoors, on the dark kneehole, window
  glass, behind shelving and a clear acrylic sign. Clears at 20 sure samples; fades for good after
  3 s seen from within 1.5 m without improving (such spots can't be helped).
- Unsure samples are placed with their own (noisy) depth; good enough for 20 cm cells.
- Preview points (user's note from another chat): the live cloud only had sure points, so a blank
  wall stayed empty instead of showing red. Each cell now keeps up to 6 unsure samples (newest
  replace oldest), drawn in its heatmap colour where it is under 45% sure and was unsure in 3+
  frames. They are only drawn, never saved, fused or counted in the points total.
- Clear on recovery (user's note): a triangle already cleared at 20 sure samples; it now also
  pops: a green outline grows and fades over 0.6 s where it was, as reward for rescanning.
- No swarms (user's note): one triangle per 20 cm cell already; on screen, a triangle within ~60 dp
  of a nearer one is left out, and at most 10 show.

## 2026-12-16: Cool down sooner (scan 16)

- The user felt the lag start sooner. perf.csv: the phone started warm (forecast 0.80, status
  "light" from the first 5 s; earlier scans started at 0.61-0.69). From 90 s the camera fell from
  ~53 to ~32 frames a second while still asking for 60, and ARCore's own update rose from 3.5 to
  ~10 ms with the app's work 3 -> ~10 ms and 12-25 hitches per 5 s: the whole phone slowing down for
  heat, at a forecast of only 0.87-0.89. The 30 fps switch came at 194 s (0.90); after it the camera
  held 28-30 fps steadily, ARCore's update fell back to ~3 ms and hitches roughly halved.
- So: switch at a forecast of 0.85, or as soon as the camera has delivered under 70% of its frames
  for two 5 s windows in a row (catches a phone already slowing down, whatever the forecast says).
- Heatmap and triangles: the app's own work before the slowdown (2-4 ms a frame) is the same as in
  scan 15, so they aren't what slowed it.

## 2026-12-16: Temperature on the scan screen, screen kept on

- The user wanted to see the phone's temperature while scanning. Android gives the battery
  temperature without any permission (the sticky battery broadcast); it's what the phone's heat
  status mostly follows, so it's shown, rounded to 1 °C, top right, orange from 40 °C.
- The screen dimmed after the system idle time while the user walked around without tapping.
  The GL view sets `keepScreenOn` while the scan screen is open; Android drops it when the view goes.

## 2026-12-16: Unsure depth in fusion; edges in refine tried and left out; pose refinement in training researched (desk scan 17)

User (desk scan on build 143, monitor switched off): the black, nearly matte monitor read poorly.
Asked for 1 (weight depth by confidence), 3 (edges in refine) and research on 4 (camera pose
refinement during splat training).

- **Why the monitor was missing**: its pixels got no depth or only unsure depth (confidence < 200),
  which fusion left out. Unsure depth near sure surfaces (where it can be checked) was mostly right
  indoors: on scan 17, 82-90% within 2 cm of the sure surface (median 0.6 cm); by distance 89% at
  0-1 m, 71% at 1-2 m, 38% at 2-3 m. Corner scan (15): 76% / 54% / 42%. Outdoor scan 12: about 22%
  at any distance.
- **Done (1)**: `Tsdf(unsureWeight)`: unsure depth within 2 m (`UNSURE_MM`) counts 0.35 of a sure
  reading, indoors only. A surface then needs about 9 agreeing unsure frames to pass the extraction
  cut (weight 3); one-off readings stay out. Replayed (refined, then fused): scan 17 15.8k -> 18.8k
  points, corner scan 34.6k -> 48.7k; the new points sit 4.5 mm (scan 17) / 4.2 mm (corner) from a
  local plane against 2.6 / 3.1 mm for the rest, none isolated, and on scan 17 they are mostly the
  monitor. Weights 0.2 and 0.5 gave the same roughness with fewer / more points; 0.35 is the middle.
  Fusion takes about twice as long (1 s -> 2 s on the JVM). Refine, cleaning and the live heatmap
  still use sure depth only.
- **Tried, not kept (3)**: edge points in ICP (sure-depth pixels with something 8% farther two
  pixels away, matched point-to-point to the nearest edge point in the other frame). Links got 2-4x
  more certain on paper, but results on scans 17, 16 and the corner scan moved both ways within
  noise: marker spreads 1.8/1.2 -> 1.8/2.0 cm, 2.7/1.1 -> 2.4/0.9 cm, corner mixed; surface agreement
  86.8 -> 86.6%, 78.0 -> 76.1%, 74.5 -> 75.1%; with 8° of injected drift the result landed as close
  or no closer to the drift-free result. One corner link jumped 34 cm (it would have been rejected
  later). These rooms have enough shape (desk, wall, objects) that surfaces can't slide, so edges add
  confidence without adding accuracy. Image edges (the keyframe photos) were not tried: bigger job,
  and the same reason suggests little gain here.
- **Researched (4)**: the trainer copy in `native/crates` (Brush at d43bd1e) computes gradients for
  the splats only; its backward pass has no camera gradients, so pose refinement means adding them
  (view-matrix gradient from the projection backward kernel), a small pose correction per keyframe
  with its own learning rate, and writing corrected poses back. gsplat (Nerfstudio) has this
  (`pose_opt`); Spectacular AI's "Gaussian Splatting on the Move" (arXiv 2403.13327) adds it with
  motion-blur and rolling-shutter handling for phone-style capture and reports consistent gains.
  Brush's author has said training can help align roughly-right cameras, but no option for it was
  found in the code we use. Not started: GPU shader work, can only be checked on CI and the desktop
  app, and after refine the poses are already about 1-2 cm apart at markers.

## 2026-12-16: Keyframes aligned by their photos' edges before splat training

User asked for edge matching that cross-references the photos with the 3D data, with "some kind of
confidence before nudging anything". The depth-edge refine test (above) stays out; colours and loop
closures are unchanged.

- **Measured first** (scan 17, refined): edges of one keyframe, lifted to 3D with its depth and
  projected into the next, land a median 1.3-1.7 px (at 960 px wide) from the nearest edge there,
  2.2-2.7 px for keyframes 4-6 apart: about 5 mm at desk distance. Splats feel that as softness.
- **What it does** (`geo/EdgeAlign.kt`, `ScanRefine.alignKeyframes`): each keyframe's edges (Sobel,
  thinned, strongest 10%, every other pixel) are lifted with its own depth where the depth is smooth
  and trusted (sure, or unsure within 2 m), projected into the 3 keyframes before and after it, and
  pulled onto their edges (distance to nearest edge, Gauss-Newton over turn and shift, robust, held
  to the refined pose within about 0.5° / 1 cm). Two rounds.
- **Confidence gate**: a keyframe moves only when the change is at most 1° and 3 cm and its edges
  land at least 5% closer on two thirds of its neighbours, each checked on its own. Otherwise it
  keeps the refined pose. Only keyframes move (for splats); points, pins and markers don't.
- **Checked on keyframe pairs it never solved with** (4-6 and 7-10 apart), for the keyframes it
  moved: scan 17 median 2.19 -> 2.03 px (114 pairs better, 35 worse), scan 16 2.73 -> 2.34 px
  (155 / 35), corner scan 3.32 -> 2.87 px (140 / 50); 7-10 apart also better. It moved 40 of 101,
  41 of 164 and 85 of 190 keyframes, a median 0.8-1.1 cm, at most 2.8 cm. About 10 s on the JVM.
- A half-pixel offset (pixel centres) in the first version made it move keyframes that were already
  right; the unit test (`EdgeAlignTest`: a knocked keyframe is pulled back, nothing moves when all
  agree) caught it, and the numbers above are after the fix.
- Runs on the phone when splat training starts (`ScanStore.prepareSplatDataset`) and on the
  desktop after refine. Untested on the phone: time (several keyframe decodes at 960 px each) and
  whether splats look sharper (needs training both ways).

## 2026-12-16: Higher-resolution keyframes: camera test first

User: desktop splats could use more than 1080p ("Postshot had a huge list of resolutions"); a 12 MP
still every 2 s is fine; 12 MP should be a toggle before opening the scanner; "let's do a small test
first".

- **Today**: the app picks ARCore's largest CPU image (1920×1080 on the Pixel 6 Pro); the phone trains
  at up to 960 px, Memap Desktop at up to 1920 px. ARCore offers no 4K stream.
- **The route**: ARCore's shared-camera mode lets the app add its own camera output; Google's guide
  lists "1x occasional high res still image (JPEG)" (12 MP as the example) for high-end phones.
  Unknown: whether depth still works in that mode (the SharedCamera reference says ARCore "cannot
  utilize the depth sensor"; the Pixel 6 Pro's depth is from motion, not a sensor), and how much a
  still disturbs tracking and frame rate. Without depth, fusion, refine, the heatmap and edge
  alignment would all stop, so this is tested before anything is built.
- **Camera test** (`ar/CameraTest.kt`, Home → "Camera test (12 MP stills)"): lists ARCore's camera
  choices and the camera's JPEG sizes, runs ARCore in shared-camera mode with the largest JPEG output
  the camera accepts (falling back to smaller ones), 15 s without stills and 15 s with a still every
  2 s, and reports frame rate, tracking, longest gap, depth images (rate, filled share) and each
  still's size and delay. The user shares the text back. To be removed once decided.
- **Answers to the user's questions**:
  - Mixed-resolution keyframes: yes. Brush's Nerfstudio loader reads size and focal length per frame
    (`frame.w`/`h`/`fl_x`), and `Transforms.nerfstudio` already writes intrinsics per frame. The
    stills would be extra frames next to the 1080p keyframes (also a different shape, 4:3).
  - Work ARCore does that the app doesn't need: light estimation is already off; plane finding is
    on only for pin hit-tests on blank walls (plane fill is off); marker (augmented image) tracking
    runs every frame even in scans without markers. Candidates to switch off, not changed yet.
  - Storage: keyframes are about 234 KB each (1080p, JPEG quality 90). A 12 MP JPEG is about 2-4 MB:
    a still every 2 s for 3 minutes is about 90 stills, 0.2-0.35 GB. WebP or HEIC would be 30-50%
    smaller but the desktop app's Java and the trainer don't read HEIC; JPEG at quality ~88 with an
    "include full-size stills" choice when sharing is the likely answer.
- **Camera test result** (user's Pixel 6 Pro, build 153): ARCore offers CPU images up to 1920×1080
  (30 or 60 fps); camera 0 (hardware level FULL) JPEG sizes up to 4080×3072. Shared-camera mode
  accepted a 4080×3072 JPEG output first try. Depth kept working (about 6 depth images a second,
  78-85% filled, with and without stills), tracking 100%, longest gap 33 ms. But ARCore adds the
  app's output to its own repeating request, so a full-size JPEG (about 2.5 MB) arrived with every
  frame, about 30 a second, not only when asked. In shared mode ARCore picked a 640×480 CPU image.
  The test's "ready after" times are meaningless (stills streamed); its 60 fps reading is doubtful
  (the shared config said 30). Open: heat over a full scan with that stream, and whether 1080p CPU
  images and the JPEG stream run together. Proposed next: a 12 MP toggle that keeps the sharpest
  still every ~2 s from the stream, judged by perf.csv on a real scan.

## 2026-12-16: 12 MP stills toggle

User, after the camera test: "If you still think its worthwhile to do, let's do it".

- **Switch under New AR scan** ("12 MP stills", remembered like the scan kind). Off: the scanner is
  unchanged. On: ARCore runs in shared-camera mode and `ar/StillCamera.kt` opens the camera with
  ARCore's outputs plus a full-size JPEG output; ARCore resumes once that capture session is up.
- **Picking**: the JPEGs stream with every frame (camera test). Each is matched to the ARCore frame
  with the same camera timestamp (`Frame.androidCameraTimestamp`, within 1 ms); JPEGs whose frame the
  render thread never saw are dropped and counted (perf.csv `stills_without_pose`). Per 2 s window the
  one with the least predicted smear (turn rate × exposure × focal length, same 6 px gate at 1920 wide
  as keyframes) is kept, if the phone moved 5 cm or 5° since the last still. Decoding 12 MP JPEGs to
  measure sharpness was too costly for 30 a second, so motion alone picks. Cap 600 stills.
- **Poses**: saved raw (stills.json, same format as keyframes.json). Refining and edge alignment move
  keyframes only; `geo/Stills.follow` moves each still by the change of the keyframe nearest in time
  (refined × raw⁻¹), when the zip is written and when Memap Desktop trains.
- **Intrinsics**: ARCore's CPU-image intrinsics scaled to the JPEG, both taken as centred crops of
  the sensor (1920×1080 is the full width of 4080×3072). Unchecked on the phone; check by projecting
  points into stills from the user's first zip.
- **CPU image**: the shared session picks the largest CPU image, as the normal scanner does (the
  camera test left ARCore's default, 640×480). If the camera refuses that with the JPEG output, it
  opens again without stills and says so.
- **No 30 fps cool-down** with stills: changing the camera mode would mean reopening the camera.
  perf.csv shows heat over a real scan.
- **Desktop**: trains on keyframes plus stills, colour-matched the same way; max resolution 4096
  (1080p keyframes are unaffected; Brush reads per-frame sizes). The phone trains on keyframes only.
- The camera test (`ar/CameraTest.kt`) is removed.
- Not done yet: a share option to leave the stills out of the zip.

## 2026-12-16: Memap Desktop: Make 3D view pressed again

User pressed Make 3D view again after training by mistake; Open view and Show folder went grey (a
new run cleared them) though the first view was still on disk. Now the last view's buttons stay
working during a new run and after a failed or cancelled one, and pressing it again for the same zip
asks first (training is long). A second view still goes in a new folder ("<name> 3D 2").

## 2026-12-16: Memap Desktop: splat limit slider

User: splats come out "pretty sparse and spikey"; wants a slider for how many splats. Their log
(scan 20, outdoor, 42 keyframes, Good on an RTX 3050) hit the 600k cap by step 3,000 of 15,000, so
the cap was what stopped growth (about 35 s per 1,000 steps). Added a "Splat limit" slider, 100k to
3 million in 100k steps; choosing a quality sets it to that quality's limit (300k / 600k / 1M).
Spikes are also from few views (42 keyframes for an outdoor scene); more splats help detail, more
keyframes or 12 MP stills help spikes. Cancel now also resets the progress bar.

## 2026-12-16: Outdoor fuses like Indoor (3 cm cells, nearby unsure depth)

Reverses "Outdoor: coarser fusion" (5 cm cells, 15 cm band, sure depth only). User: "optimize
Outdoor mode for the kinds of captures i just did" (bunker/emplacement, boulders, two trees: close
work within 1-3 m). Replayed on all four: 3 cm cells plus unsure depth within 2 m at a third weight
gave 2.5-3x the points (emplacement 39k to 127k, boulders 32k to 99k, tree 12k to 33k, tree 2 15k to
39k), crisp wall-top edges where 5 cm cells smeared them past the edge (the user's "smear" by marker
12), continuous branches, and the same share of stray points (0.2-0.7%). Check on the building
exterior (scan 12): more points at every distance, far wall (5-9 m) 369 vs 326 points with the same
roughness. Outdoor keeps its 8 m depth range; that is now its only difference in fusion.


## 2026-12-16: Fuzzy layer and sky sphere (Outdoor)

User: the missing back of the emplacement "was kinda weird given how much texture was available. it
was just farther away"; asked for those lower-confidence areas as "some kind of fuzzy surface", and
for a sky sphere. Both are built after fusion for Outdoor scans only (`geo/Far.kt`, `ScanRefine.far`):

- **Fuzzy layer**: all depth with confidence 60+ out to 8 m, fused in 8 cm cells (32 cm band), kept
  where at least 20 frames' worth agree, more than 12 cm from any sharp fused point, and not seen
  through (PointClean). Tried on the emplacement: needing only 4 frames gave 7k-18k points, mostly
  clouds of far bushes and sky edges; 20 gave about 1,200 points as a coherent wall along the back
  and a block on one side. Boulders, tree, tree 2 and the building got 140-460 each (no noise
  clouds). Colours come from the keyframes that see each point unhidden (sure depth not nearer),
  averaged. Stored as points.fuzzy.bin / colors.fuzzy.bin; colours carry alpha 0x80 so the viewer,
  the HTML page and anything else can tell them apart without a second list. `loadPoints` adds them
  after the fused points (View options "Far fill", on by default), so splat training starts from
  them too.
- **Sky sphere**: keyframe pixels (at 480 px) whose depth pixel has no reading of any confidence
  within 8 m, at most 3 degrees below level, averaged into a 1024x512 equirectangular picture; empty
  parts are filled from coarser averages (pull-push) and below level fades to a third as bright over
  20 degrees. Counting confidence below 60 as "no depth" painted the bunker's near roof grating onto
  the sky, so only confidence 0 counts. Under 2% of the sphere seen means no sky.jpg. Drawn behind
  the Points view (camera colours), the Splats view (GL) and the HTML 3D view (not the top view);
  View options "Sky". Not used in splat training yet (the trainer has no background picture or
  masks).
- Runs on the phone after fusion when the scan is finished (about 7-12 s on the desktop for these
  scans), and in Memap Desktop's refine. Older scans don't get them on the phone; Memap Desktop
  builds them for any Outdoor zip it trains.


## 2026-12-16: Photo alignment of keyframes (Memap Desktop)

User: the tree splat "shows misaligned images from certain angles. It all looks like a 3d movie
before you put on the 3d glasses"; then "What would it take to get the matching down to 2px?"

- **Measured** (SIFT matches between keyframes, distance from the line the poses predict, at 1920
  px): tree scan raw ARCore poses 4.9 px median (p90 18.8); after the phone's refine 6.0 px; after
  Memap Desktop's refine and edge alignment 6.2 px (p90 21.4). The SLAM refine and edge alignment
  improve the points, not the photos' agreement with each other, which is what ghosts in splats.
- **Fix** (`geo/PhotoAlign.kt`, `ScanRefine.photoAlign`): ORB features (2,000 per keyframe at 960
  px) matched between keyframes looking within 50 degrees of the same way (30 partners each),
  only among features near the line the current poses predict, each refined to a fraction of a
  pixel by patch tracking (dropped if it doesn't settle or look alike). Then every keyframe's
  6-DoF pose, one shared focal scale and one image-centre shift are solved (Levenberg-Marquardt,
  Huber at 1 px, priors 4 degrees and 4 cm per keyframe, 1% focal, 20 px centre) to minimise the
  Sampson epipolar error; matches over 3 px off are dropped and it is solved again. Kept only if
  the mismatch drops by 5% or more.
- **Result** (independent SIFT check, 1920 px): tree after Memap Desktop's steps 6.2 -> 0.81 px
  median, p90 21.4 -> 3.3; building (b12) 8.2 -> 0.8 px, p90 28.7 -> 2.2. A Python prototype with
  SIFT got 1.2 px; plain ORB positions without the patch tracking got 1.2 px, tracked-only 0.8 px.
  Runs in 12-50 s for 90-190 keyframes on 4 cores.
- **Focal length**: every scan (tree, emplacement, building, desk) solves to about 0.962-0.97 of
  ARCore's focal length; fixing it at ARCore's value leaves more mismatch (tree 1.07 px median, p90
  3.3 vs 2.9). Likely uncorrected barrel distortion in the CPU images, which a pinhole camera
  absorbs as a shorter focal length. Kept free (it is what the trainer's pinhole camera needs);
  modelling distortion is an open option (done 2026-12-20: "Lens distortion in photo alignment").
- **Where**: Memap Desktop's refine, after edge alignment (edge alignment kept; photo alignment
  then mostly overrides it for the photos). Moves keyframes about 0.5-1.5 degrees and 1-7 cm
  median; the points are not moved. 12 MP stills follow their nearest keyframe's change as before
  (their own intrinsics are left alone). Not on the phone yet: untested there for time and memory.
- **Phone too** (user: "add the photo alignment to the phone too", build 174): `ScanStore.prepareSplatDataset`
  runs it after edge alignment, before every training. A second run on already aligned keyframes
  finds no gain and changes nothing (checked on the tree scan), so repeat trainings don't compound
  the focal scale.

## 2026-12-17: Memap Desktop: Train more

User: "Add the Train more feature to the actual app" (after the mockup's Train more window).

- **Project folder**: every view Memap Desktop trains now keeps `project/` inside its folder: the
  refined scan (scan.json with the refined spots, points, keyframes.json, keyframe pictures, photos,
  sky) and the training inputs (`init.ply`, colour-matched `splat/frames/`, `transforms.json`), plus
  `project.json` (the splat limit and each run: kind, steps, seconds, splats). Left out: depth
  frames, the raw copies kept for refining, the trainer and the splats themselves (the view's
  `splats.ply` is the one copy). About 60 MB for scan 11 (93 keyframes). Views made with the phone's
  splats get none (nothing to resume).
- **Training more** resumes from the view's `splats.ply` at the step reached (`resume-ply`,
  `start-iter`) with the extra steps added to the total, as the phone's Train more does, so the
  learning rates pick up part way down their schedule. Growth: "Grow new splats" lets new splats be
  added until halfway through the extra steps (`growth-stop-iter`), up to a chosen limit; off, the
  splats there only sharpen. It trains into `project/splat-more/`; only a finished run replaces
  `splats.ply` and remakes the view in the same folder, so a failure keeps the view as it was (Cancel keeps the steps done: see "Cancel keeps the splats").
- **Window**: a "Train more…" button (the last view, or a view folder chosen); a dialog shows the
  runs so far and asks for +5k / 10k / 15k / 30k / 60k steps, growth and the limit. CLI:
  `--more <view folder> <steps> [--no-grow] [--max N]`. Checked here with a stand-in trainer (steps,
  settings sent, view rebuilt, project.json); the real trainer's resume is the same as the phone's.

## 2026-12-17: Memap Desktop: the new window (Rust, egui + Brush)

User: "plan and work on adding the new GUI from the mockup to the desktop app" (the mockup at
claude.ai/artifact/JKrPatD8ukFAF9oVbUiZLz; option C chosen earlier: a Rust viewer on wgpu with Brush).

- **One program for the window**: `native/memap-desktop-gui` (eframe/egui 0.36 on the workspace's
  wgpu 30, the same device as Brush). Stages follow the mockup: Start → Preparing (Scan contents) →
  Ready (Scan contents slides left, Generate splats appears) → Training (live splats, Cancel with a
  glow edge, Steps/Splats/Elapsed/Left) → Viewing (File and View menus, Train more top centre, Add
  camera, Export video, gizmo top right, island at the top, tool bar on the left, timeline, log
  folded behind a turning arrow).
- **Kotlin keeps the scan steps.** The window runs the app's Java side for them:
  `--prepare <zip> <outParent>` (unzip, refine, write the view folder with `project/stats.json`),
  `--inputs <view> [--no-stills]` (training inputs), `--export <view>` (the shared HTML). Lines out:
  `PROGRESS x`, `VIEW <folder>`, log text. Far fill and Sky switches are written into
  `project/scan.json` (`farFill`, `sky`) before those steps. Rewriting refine/fuse/export in Rust was
  not worth it: the same code runs on the phone.
- **Training runs in the window's own process** (`memap_splat::train_with`, which now hands the
  splats to the caller after each step; they're shown about three times a second). Same settings as
  the Kotlin side's Quality and Train more. Training loss is read every 25 steps
  (`Progress::loss`) and kept in `project/loss.json` for Train more's "Photo error by step" chart and
  its gain estimate (the drop over the last fifth, continued at half the rate).
- **Drawing**: Brush renders on its own thread into a packed RGBA texture that is read back and shown
  as an egui image (simple, and the same path makes video frames). Cheap enough at window size on a
  real GPU; a shared-texture path can come later if it's slow.
- **Cameras** (`project/cameras.json`, kept apart from `project.json` so the Kotlin side's Train
  more doesn't drop them): a camera is made from the view with a lens (16/24/35/50 mm, full-frame
  16:9). I sets or removes a keyframe at the timeline's time on the camera you look through (then moves
  the time 2 s on); 1 swaps between the default view and the last camera; Space plays. Paths are cubic
  Bezier through the keyframes with Catmull-Rom handles scaled by Smoothing; Speed 0.5×/1×/2×.
- **Video**: H.264 MP4 with OpenH264 built from source (`openh264` crate) and the pure-Rust
  `muxide` muxer; 720p/1080p/4K at 24/30/60 fps, about 0.2 bits per pixel per frame. Caveat: H.264 is
  patent-licensed; Cisco's free licence covers only Cisco's own OpenH264 binaries, not one built from
  source. Fine for personal use; revisit (AV1, or downloading Cisco's binary) before any wider release.
- **Launch**: the jpackage app's `main` starts `memap-desktop-gui` from next to the jar when no
  arguments are given, passing `MEMAP_JAVA` (its runtime's `bin/java`; CI now keeps it with
  `--jlink-options`) and `MEMAP_CLASSPATH`; the Swing window is the fallback (or `-Dmemap.classic=true`).
- Tools in the bar other than Orbit (Measure, Crop box, Clean brush, Repair holes, Pen plane) show as
  "coming later", as in the mockup.

## 2026-12-17: Exposure recorded, not locked; per-photo colour correction in the trainer

User: "instead of locking exposure, couldn't we record it and account for it in processing? because i
might move into dark areas to seek out more detail". Research (Gaussian in the Dark, WildGaussians,
bilateral-grid NeRF/splats, NVIDIA's PPISP in gsplat) agreed: keep auto-exposure, record it, and let
the trainer learn a small correction per photo.

- **Recorded**: each keyframe and 12 MP still keeps `exposure` = exposure time (s) × ISO / 100 from
  the frame's metadata (`KeyframeRecorder.light`), in keyframes.json / stills.json and per frame in
  transforms.json. 0 or missing = unknown (older scans), which behaves as before.
- **Colour match keeps only colour balance** when a frame's exposure is known: its gains are divided
  by their brightness (0.299 r + 0.587 g + 0.114 b), so the trainer, not the picture, evens out
  brightness and dark photos aren't brightened twice. Unknown exposure: gains as before.
- **Trainer** (vendored Brush, `brush-train/src/train.rs`): each training photo's exposure is
  divided by the scan's median; the render is multiplied by that ratio to the power 1/2.2 (renders
  are display values) before the loss, so the splats hold one brightness for the whole scene.
  After 500 steps each photo also learns three log gains (r, g, b; Adam, lr `view-color-lr` = 0.005,
  0 turns it off; pulled to 0 by 0.01·δ², at most ±1.5 ≈ ×2). Where a photo is clipped (≥ 250), a
  render brighter than white costs nothing. Only training uses the correction; views, the HTML file
  and video show the scene's own colours.
- Checked on scan 11 (1200 steps, 320 px, every 4th photo held out, held-out photos untouched)
  with every other training photo darkened to 40% light: held-out PSNR 15.3 dB without exposures,
  23.6 dB with them (the same as the undarkened scan). The learned offsets were neutral on the
  untouched, colour-matched scan (23.58 vs 23.62 dB).
- Not a full HDR pipeline (no tone curve learned, no bracketing): the phone's JPEGs are already tone
  mapped, and a per-photo gain covers the drift we measured (exposure 0.88–1.11, red/blue ±10%).

## 2026-12-17: Memap Desktop window: the "Preparing" hang, and progress you can see

User (scan 28, Windows): the window sat on "Photos aligned…" with the bar at 4%.

- **Cause**: the next log line has the scan's name ("Scan 28 · Dec 17…"). Java on Windows wrote it in
  the console code page (cp1252), the window's line reader stopped at the first line that wasn't
  UTF-8, and the "VIEW" line that ends Preparing was never seen, so the window waited forever.
- **Fix**: the window starts Java with `-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8`, reads
  lines byte-wise (anything not UTF-8 shown as �, never ending the read), and a finished Prepare
  without a view folder now says so instead of waiting.
- **Feedback**: Preparing shows a spinner, percent, elapsed time and "about m:ss left" (from the pace
  so far, after 10% and 5 s). The bar now moves through the steps (SLAM, clean, far fill, edges,
  photo alignment per matched pair and per solver step) instead of jumping to 4% at the end.
  Writing the training inputs shows a spinner and timer on the canvas, and Cancel works there.
  Cancelling a Kotlin step no longer shows an "It stopped." error.
- Photo alignment on scan 28 (3,600 pairs) is expected to take about a minute, not several.

## 2026-12-17: Memap Desktop: cleanup tools (crop box, clean brush, faint & huge filter)

User: "Definitely need some cleanup tools", and wanted the brush both ways: only the front
surface, and punching through everything under it. Cleanup also carries into Train more.

- **Where the data lives**: the window reads `splats.ply`'s positions, opacity and size once (CPU,
  `edit.rs`) and keeps a keep/delete flag per splat. The render thread draws the kept splats by
  selecting rows of Brush's tensors (`gpu.rs` `Req::Mask`), so the full set stays on the GPU and
  undo is instant. Undo/redo stores the changed rows per step (a brush stroke is one step).
- **Front brush**: splats under the brush are bucketed into small screen cells; per cell the
  nearest solid splat (opacity ≥ 0.3, else any) sets the surface, and a splat is taken if it is
  within 3% of that depth or its own size. Through takes everything under the circle. A stroke
  stamps every third of a radius between pointer events so fast strokes have no gaps.
- **Crop box**: starts at the 1st-99th percentile of the splats per axis plus 5%. Each dot moves
  its face along its axis by the pointer's movement along that axis on screen, measured from where
  the drag began. Outside splats are hidden as a preview, deleted on Crop.
- **Filter**: faint = opacity below the slider (0-50%); huge = bigger than that share of all
  splats (largest scale). Note: a very short training run (the 60-step test here) leaves every
  splat near its starting opacity (~12%), so the faint slider takes nearly all of them there.
- **Saving** rewrites only the vertex rows of the PLY (header count changed, rest copied), via a
  temp file and rename, then reloads and re-exports the HTML. The first original is kept in
  `project/splats.original.ply` (File, Restore original splats). A finished Train more deletes it,
  since the new splats already have the cleanup trained in and restoring would undo the training.
- Unsaved cleanup is saved before Train more (which resumes from `splats.ply`), Open, Save project
  and the exports.
- Checked here (Xvfb, scan 20, 60 steps): box lines up with the splats, crop 44,656 outside,
  brush Front and Through, Ctrl Z, filter preview and delete, Save (52,465 rows, file parses),
  Restore, Train more from the cleaned 136,684 splats.

## 2026-12-17: Blur-tolerant loss, depth supervision, brighter frames for photo alignment

User picked three ideas from Spirula Studio (GPLv3: ideas only, no code taken).

- **Blur tolerance** (`blur-tolerance` 1.5 px, 0 = off; `brush-train` `blur_tolerant_loss`): Spirula
  scores each 11 px SSIM window as a soft max of SSIM(render, photo) and SSIM(blurred render,
  photo). Here the loss kernel's per-tile sums (16 px tiles, `image_loss_partials`) are used
  instead of rewriting the hand-written SSIM kernel: each tile and colour takes a soft minimum
  (t = 250 on the per-pixel loss) of the L1 + SSIM loss against the render and against the render
  blurred by 1.5 px. L1 is included, unlike Spirula: a blurry photo is better explained by a
  blurred render for both. Cost: a second loss pass plus two small convolutions.
- **Depth supervision** (`depth-weight` 0.1, 0 = off): before training, `export/DepthMaps.kt`
  draws the training points (fused when used) into each keyframe at 256 px wide (each point about
  3 cm, nearest wins, pixels more than 8% + 3 cm behind a neighbour dropped as seen-through) and
  writes "MDEP" files referenced as `memap_depth` in transforms.json. The trainer renders the
  splats' depth through the normal rasterizer by giving each splat a colour equal to its own camera
  depth (computed from its position, so the gradient moves positions and opacities, not colours),
  and adds mean |rendered/coverage − scan depth| / median depth over pixels that are known and
  covered > 50%. Every 4th step, weighted ×4, because it is a second render.
- **Brighter frames for photo alignment**: `PhotoAlign.brighten` lifts a photo's median to 10%
  linear (about 89/255), never darkens, at most 2^10, for feature detection only (FAST's threshold
  is a fixed contrast). Matters now that exposure follows dark areas instead of being locked.
- Scan 11 here (CPU renderer, 1200 steps, 320 px, every 4th photo held out):

  | run | held-out PSNR | splat centres' depth error (median) | time |
  |---|---|---|---|
  | neither | 24.33 dB | 1.7 cm | 562 s |
  | blur | 24.29 dB (24.36 in an earlier version) | 1.7 cm | 684 s |
  | depth, every step | 24.28 dB | 1.5 cm | 975 s |
  | both, depth every 4th | 24.30 dB | 1.5 cm | 759 s |

  PSNR is unchanged within run-to-run noise (the held-out photos are as blurry as the rest, so
  PSNR can't show sharpness). Depth tightens geometry a little on this well-textured desk; it is
  aimed at blank walls and floaters, which scan 11 has few of (0.06% of pixels). Time cost is
  measured on a CPU renderer, where the loss pass weighs more than on a GPU; check real training
  times on the phone and the RTX 3050, and turn either off if it isn't worth it.


## 2026-12-17: Ready screen pieces (desktop window)

- The user's mockup puts the scan's points inside the Scan contents card, turning slowly, above the stats. An earlier try drew them with the GPU splat canvas above the cards; replaced, since the mockup wants a small preview and the GPU renderer is busy for training.
- The preview is drawn on the CPU as small quads in an egui mesh (at most 30,000 points, sorted back to front). `--prepare` writes `project/preview.ply` (fused points when there are any); older view folders fall back to `points(.fused).bin` / `colors(.fused).bin`.
- Depth confidence bands (none, 1-59, 60-119, 120-199, 200+) are counted in `--prepare` from every second pixel of the depth frames; "Sure depth" is the 200+ share. Colours match the phone's heatmap.
- Time estimate: this computer's measured steps per second from its last finished run; before that a guess by graphics card (software 0.5, RTX / Radeon RX / Arc 28, Apple 7, others 8 steps/s; Apple was 15 until the user's Mac mini M4 measured 7.3 on Best with 1M splats), shown as "roughly".

## 2026-12-18: 12 MP stills at 30 fps

User: with 12 MP stills on, "Camera error 4" and no image. Error 4 is the camera's fatal device error.
Since the 60 fps change (build 48c15e8) the scanner asks for 1080p at 60 fps; the camera test that
passed with the full-size JPEG ran at 30 fps (and a 640x480 CPU image). Stills scans now ask for 30
fps only. If the camera still stops with the JPEG output (device error), it reopens without it and
the scan carries on without stills, as it already did when the camera refused the output outright.
Next fallback if 30 fps at 1080p fails too: a 640x480 CPU image with stills (the combination the
camera test proved), at the cost of smaller keyframe photos; ask the user first.

Build 195 on the phone: still a device error at 30 fps, then "Unable to retrieve camera
characteristics for unknown device 0" because the camera was reopened while its service restarted.
Reopening now waits 1 s and tries up to 5 times. So 1080p CPU images plus the full-size JPEG fail
on this phone at either frame rate; the 640x480 option above is the remaining way to get stills.

User on the 640x480 option: "No that would be silly." Not built. On this phone 12 MP stills can't
run next to 1080p CPU images; the toggle stays (the scan falls back to no stills) until the user
decides whether to remove it.

## 2026-12-18: Lag that builds up during a scan

User: "is there some way to stop the lag from building up on normal MeMap?" Found in the code (no
new perf.csv yet), three costs that grow with the scan:
- `ConfidenceGrid.warnings()` walked every cell, every 3rd frame, on the render thread. Now a set
  of warned cells is kept up to date in `endFrame` (states only change there).
- `ConfidenceGrid.colors()` held the grid's lock while colouring every point for the cloud copy;
  the render thread's per-frame calls waited on it. Now it locks 16,384 points at a time.
- The cloud copy and GPU upload ran every 10 frames whatever its size. Now every
  10 x (1 + points / 150k) frames (about once a second at 300k+ points at 30 fps), and the
  unsure-depth preview builds plain arrays instead of boxed lists (less garbage collection).
Next if it still slows: read perf.csv from a long scan (work, depth, cloud ms; memory).

## 2026-12-18: One HTML file per view

User: "ideally it would be one file output that includes photos if there are any". Memap Desktop's
export now writes only `<scan name>.html` (photos embedded) and `splats.ply`; `index.html` and
`photos/` are no longer written and old copies are removed on export. Reverses the 2-file layout
above (index.html linking photos/). The Swing window's "Open 3D view" opens the newest .html.

## 2026-12-18: Timeline (desktop window)

User: "Keyframes aren't draggable and setting a keyframe moves the playhead", then "Do phases 1 and
2, and #12 from 3" of the plan. Changes the 2026-12-17 camera rule above (I set or removed a key
and moved the time 2 s on).
- I sets a keyframe at the playhead, or updates the one within 0.08 s; the playhead stays. Keys
  are removed with Delete / Backspace or the right-click menu.
- Keyframes: click selects (and moves the playhead there), Shift-click adds or removes, Ctrl-drag
  on the track selects a range; dragging moves the selection together, snapping to 0.1 s (Shift:
  free); keys stop 0.05 s short of keys that aren't moving, so the order never changes.
- Right-click a keyframe: Update to this view (when looking through its camera), Duplicate at
  playhead, Time (exact), Delete.
- Steady scale: fitted once per camera (Fit button or double-click the ruler), then kept; wheel
  zooms about the pointer, Shift-wheel or middle-drag scrolls; the ruler's steps adapt (0.1 s to
  5 min). The playhead has a handle in the ruler and snaps to keys within 8 px (Shift: free).
- Keys (Orbit tool only, since the brush uses [ ]): Left/Right step 1/30 s (Shift: 1 s),
  Home/End, [ ] previous/next keyframe, Delete, Esc clears the selection.
- Undo: Ctrl Z / Ctrl Shift Z undo timeline and cleanup changes in the order they were made (one
  history of which tool each step belongs to; timeline steps keep the camera's keys before the
  change). Ctrl shortcuts now read the modifiers held when the key went down: a quick Ctrl Z under
  test (Ctrl up within the frame) was missed, cleanup undo included.
- Not built (phase 3): ease per keyframe, ripple edit.

## 2026-12-18: Log lines glow in

User: the log lines don't animate in with the highlight like the mockup. Now as the mockup's `.g`
class: a character every 16 ms, each over 1.1 s from near-white to lime (first 12%) with a glow,
then easing to the log colour. egui has no text shadow, so the glow is the glowing characters drawn
faintly 1 px around themselves. Lines older than their animation draw as plain labels.

## 2026-12-18: Cancel keeps the splats (desktop window)

User: Cancel during Train more threw away all the training done so far; it should only stop. The
trainer already wrote `checkpoint.ply` when stopped; the window now keeps it like a finished run:
it becomes `splats.ply`, the run is recorded with the steps actually done (so the next Train more
carries on from there), and the view is remade. Applies to Generate splats and Train more. The
training thread sends one last progress message on a stop so the step count is exact. Only a cancel
before the first step leaves things as they were. The phone's Cancel (discards progress, line 129)
is unchanged.

## 2026-12-18: Sky behind the splats (desktop window)

User: the desktop window didn't show a sky for Outdoor scans. Memap Desktop already made
`project/sky.jpg` while preparing (Far.kt), but only the HTML view used it. The render thread now
loads it (`Req::Sky`) and, when there is one, draws the splats over black and fills in
colour + (1 − alpha) × sky per pixel, looking up each pixel's ray in the picture the same way as
Far.kt `skyBin` and the phone's sky shader (bilinear, on the CPU, split across cores, only where
the splats don't fully cover). Exported videos get it too (same draw). The Ready card's "Sky
background" switch and a new "Sky" check in the View menu set scan.json's `sky`, which the next HTML
export follows. Checked here with a test picture: the -Z marker lands where the camera says.
Still not used in training.

## 2026-12-18: Stretch limit (trainer setting, off for now)

User: trained surfaces always get spikes, and Train more after a cleanup grows big ones. Spikes are
splats stretched along the view direction where few photos see them: nothing in the photo loss
holds them back. Brush had no limit, so the trainer has `stretch-limit` (0 = off) and
`stretch-weight` (0.1): a loss of mean(relu(log(longest / shortest axis) − log(limit))) over the
splats, on the log scales (cheap, no extra render).

Test on scan 6 (2,000 steps, 480 px, every 8th photo held out, 300k max): limit 8 vs off.
Splats over 8× long 29.9% → 1.7%, over 20× 4.3% → 0%; held-out PSNR 19.00 → 18.93, SSIM 0.624 →
0.621 (about the same). From an outside angle the needles on the wall edges and floor are gone;
those areas look softer and puffier instead. Off by default until the user decides how to offer it.

## 2026-12-20: Lens distortion in photo alignment

User: "let's add the lens distortion fix" (after EPO, which solves a radial term per camera). Photo
alignment now also solves one shared radial distortion term, OpenCV's k1 on normalised
coordinates: matches are undistorted (fixed-point inverse of x_d = x_u (1 + k1 r²)) before the
Sampson error; prior sigma 0.1. k1 is stored as a fifth intrinsics value in keyframes.json, written
per frame into transforms.json (`"k1"`, the file was already `OPENCV`), so Brush trains through the
lens (its RadialTangential8 camera, same formula); DepthMaps projects the same way. 12 MP stills keep
their own intrinsics and no k1. A later run starts from the stored k1 (absolute, doesn't compound).

Measured (pre-build-83 zips; photo alignment run directly on the prepared keyframes, then an
independent SIFT check between keyframes 4-10 apart, each run's own lens applied):
- Front of Shop: focal x0.969 -> x1.000 with k1 0.033; its own mismatch 0.88 -> 0.75 px; SIFT median
  0.97 -> 0.85 px, p90 2.58 -> 2.50; cameras moved less (0.9 vs 1.5 degrees median).
- Scan 6: focal x0.974 -> x1.009 with k1 0.031; SIFT median 1.41 -> 1.35 px, p90 4.93 -> 4.00.
- Scan 31 (Dec 18, outdoor, with depth, full desktop prepare): focal x0.983 -> x1.002 with k1 0.030;
  SIFT median 0.68 -> 0.48 px, p90 1.16 -> 0.88.
Same k1 on all three scans, and the focal length returns to ARCore's: the "shorter focal" was the lens.
`-Dmemap.k1=off` holds k1 at 0 for comparisons.

**Bug in builds 221-224, fixed in the next build**: the top level of transforms.json took the first
frame's intrinsics including its k1, next to the fixed `"k1": 0`, so the trainer refused the file
("duplicate field `k1`") for every photo-aligned scan, on the phone and the desktop. The top level
now leaves k1 out; `TransformsTest.lensTermIsPerFrameAndTheFileParses` parses it with org.json, which
refuses duplicate keys like the trainer. My measurements had checked photo alignment, not training.

## 2026-12-20: Learned matching (ALIKED + LightGlue) in Memap Desktop's photo alignment

User asked about FastSfM (Python/PyTorch/CUDA feature matching for COLMAP) "on the desktop app".
FastSfM itself needs Python, PyTorch and an NVIDIA GPU (no Mac), so only its matcher is a
candidate: ALIKED keypoints + LightGlue matching, available as ONNX (Hugging Face
`bukuroo/ALIKED-LightGlue-ONNX`, Apache-2.0, 13 MB + 46 MB), which ONNX Runtime runs on the Mac and
Windows. Test on scan 31 (8 random keyframe pairs per gap, RANSAC-verified matches at 1280 px), vs
OpenCV ORB as a stand-in for Orb.kt: 3 apart median 117 vs 809, 10 apart 10 vs 74 (ORB under 30 on
8 of 8 pairs, LightGlue 3 of 8), 25 apart 9 vs 12. On this container's 4 CPU cores: 3.3 s per
image and 3.3 s per pair, far too slow for photo alignment's ~3,800 pairs on the CPU; would need the
Mac's / Windows GPU through ONNX Runtime, fewer partners and probably the 640 px model.

Built (user: "Build it"), desktop only:
- **Settings from tests**: the 640 px detector beat the 1280 px one (more verified matches, 0.5 s vs
  3.3 s per picture on 4 cores), and only the best 1,000 of its 2,000 keypoints go to LightGlue (0.5 s
  vs 1.9 s per pair, still about 5x ORB's matches).
- **Where** (`PhotoAlign.Learned`, `desktop/LearnedMatch.kt`): after ORB, LightGlue is asked only for
  the pairs ORB matched poorly (under 50 matches), each keyframe's closest partners first, so a time
  limit (10 minutes, `-Dmemap.learnedMinutes`) still covers every keyframe. Its matches go through
  the same epipolar gate and patch tracking as ORB's; a pair keeps whichever source gave more.
  Any error turns it off for the run (ORB carries on); `-Dmemap.learned=off` skips it.
- **Runtime**: ONNX Runtime 1.32 (Java), CoreML plus CPU on the Mac (`-Dmemap.coreml=off` for CPU
  only), CPU on Windows. Release builds download the two models (pinned revision, SHA-256 checked)
  into `lib/models` and strip the other platforms' natives from the jar (56 MB to 13 MB Mac / 7 MB
  Windows). The log line "Learned matching: N pictures (x s each), M pairs (y s each)" gives the speed.
- **Scan 31, CPU here (time limit hit after 979 of 2,743 weak pairs)**: matched pairs 1,554 ->
  1,977, 744 pairs improved; independent SIFT check median 0.48 -> 0.45 px, p90 0.88 -> 0.77.
- **Half the cores, progress by time (build 232)**: on the user's Windows PC (i7-5820K, 6 cores /
  12 threads) build 231 ran all 12 threads flat out for the full 10 minutes: 93 °C of a 95 °C limit
  and heat warnings, and the time left counted up because progress followed pairs done, not the time
  limit. Now ONNX Runtime gets half the logical cores (`-Dmemap.learnedThreads=` overrides) and
  progress takes whichever is further along: pairs done or the share of the time limit used. The real
  fix on Windows is the GPU.
- **CUDA on Windows (user: "i already have CUDA installed")**: the Windows build ships ONNX Runtime's
  CUDA package (`onnxruntime_gpu`, picked in `desktop/build.gradle.kts` when Gradle runs on Windows;
  about 150 MB more in the zip). It needs NVIDIA's CUDA 13 (cublas64_13) and cuDNN 9 libraries; the
  launcher puts the folders holding `cublas64_13.dll` (under `CUDA_PATH\bin`) and `cudnn64_9.dll`
  (under `Program Files\NVIDIA\CUDNN\v9.x\bin`, CUDA 13's first) on the PATH of the scan steps
  (cuDNN's installer doesn't). Build 236 looked only in `bin\13.x` and missed cuDNN 9.29, which on
  the user's PC keeps its DLLs a level deeper; now found by searching for the DLL, and a failure logs
  the folders found. A blank picture is run through
  the detector at start, so a CUDA problem falls back to the CPU there (logged with the reason) rather
  than mid-run. `-Dmemap.cuda=off` skips it. DirectML (any GPU, no NVIDIA libraries) has no Java
  package; a Rust/wgpu port would cover both platforms but is much more work. Checked here: with the
  CUDA package and no CUDA libraries it falls back to the CPU; the CUDA path itself is untested.
  Untested on the user's Mac (speed with CoreML unknown).
- **Scan 31 training comparison** (2,000 steps, 480 px, every 8th photo held out, CLI trainer):
  before (no lens fix, ORB only) held-out PSNR 17.76 / SSIM 0.509; after (lens fix + LightGlue)
  17.89 / 0.558. Rock edges visibly crisper in the held-out views. Short run only; a full-length
  training on the user's Mac is the real test.

## 2026-12-20: Splat training stuck at "Splats queued"

User (build 228): a scan sat at "Splats queued" for over 10 minutes, without "only while
plugged in". Cause, most likely: new training was *appended* behind a WorkManager request that was
only waiting (a retry's exponential backoff, up to hours, after a hot phone or Android stopping it,
or an earlier "while charging" request), so it waited too. Now `SplatJobs.schedule` replaces a
request that isn't running (appends only to a running worker, which reads the queue itself), and
retries back off linearly by 1 minute. Opening the app also reschedules, so the update unsticks it.

## 2026-12-20: Faster desktop builds

User: "is there anything we can do to speed up windows builds?" Build 231's Windows job: Rust cache
hit (only the workspace crates compiled), but the trainer and the window were two `cargo build`
commands of about 15 minutes each, and the second compiled every Brush crate again (different
features). Now one command builds both, with a `desktop` profile (release without link-time
optimisation, which was there to shrink the phone's library). The first build after the change
compiles everything once, because the new profile has an empty cache.

## 2026-12-21: Eraser icon, turning crop box, blown-out sky

User: "The clean brush should be an eraser instead of scissors. Crop box needs a rotation handle to
rotate about the center before clearing." And a scan (Platform, Dec 20) whose photos were exposed
for indoors: the outside came out pure white, and training made white splats instead of leaving it
to the sky sphere.
- **Eraser icon**: drawn with the painter (`view.rs` `eraser_icon`), as the other tool icons'
  font has no eraser.
- **Turning crop box** (`edit.rs` `CropBox`: centre, half-size, yaw about the vertical): a round
  handle on a stalk out from the top face's +x edge turns the box about its centre. The turn is how
  far the pointer goes round the centre on the handle's level (the pointer's ray meets that
  horizontal plane); when that plane is seen nearly edge-on, the sideways drag turns it instead.
  Only yaw: scans are levelled by gravity, so walls and floors are already upright. Face dots move
  along the turned axes with the opposite face fixed.
- **Blown-out sky** (`Far.blownSky`, used by desktop `Pipeline.matchFrameColours` for Outdoor scans
  with `sky.jpg`): a keyframe pixel is sky when all channels are ≥ 245, no sure depth reading
  (confidence ≥ 60, 0.2–8 m) is there, and its ray is at or above the horizon; the mask then grows 4
  times into neighbours with every channel ≥ 200 (the glow round edges). Those pixels are written as
  transparent (black, alpha 0) in the PNG frames, and Brush's alpha matching makes splats there
  transparent so the sky sphere shows through. ARCore returns low-confidence junk depth in a white
  sky, so only sure readings count as "something there". The view's project folder now keeps
  `keyframes/*.depth`, which this needs; views prepared before this build must be made again from
  the zip. On the Platform scan 183 of 257 pictures got a mask; a look at the masks showed the white
  sky covered and rock, walls and sea untouched.
  Training comparison here (1,500 steps, 320 px): the share of the masked sky that the trained
  splats cover (each picture's opacity, worked out on the CPU from 13 pictures) fell from 0.87
  unmasked to 0.64 masked, with the rest of the picture as covered as before (0.84 → 0.92).
  Raising Brush's alpha loss weight from 0.1 to 0.5 changed nothing (0.64), so it stays at 0.1.
  A full-length run on the user's computer is the real test.

## 2026-12-22: Tool bar tools (TOOLS_PLAN.md)

User: "Just do the whole plan til its done." Built in the plan's order.
- **Measure** (`app/measure.rs`, key M): click two points for a line with its length; drag an end
  to move it, Delete or the card's × removes one, Ctrl Z shares the timeline/cleanup history (a
  snapshot of the lines per change). Kept in `project/measures.json`; drawn over the view only (not
  in videos). Feet and inches to the nearest 1/8" by default (`5' 6 3/8"`); File › Settings
  switches to metric (cm under 1 m), kept in the window's storage.
- **Picking** (`edit::pick`): the point is on the pointer's ray at the depth where the splats along
  it, front to back, have covered half the pixel (each splat's opacity × its Gaussian there, using
  its largest scale). The plan said "nearest splat over 0.5 opacity", but no splat in a lightly
  trained view reaches that (scan 11's 60-step test view: none above 0.3) and trained surfaces are
  layers of half-clear splats, so the covered-half depth (what the render shows) is used. Gaps that
  show the background pick nothing. Not checked against a known size yet.
- Open questions in the plan, decided without asking: no snapping to markers or pins; holes are
  filled on a plane only.
- **Local training core** (`local.rs`, trainer `LocalContext`), changed from the plan: instead of a
  per-splat frozen mask in the optimizer and refine, only the region's splats are trained (the
  splats within 3 cm of the plane inside the outline, plus new seed splats), as their own splat set
  (`resume-ply` = `project/local/init.ply`). The rest of the scene is fixed context, split by the
  plane into the camera's side and the far side; each step the trainer renders both
  (non-differentiable) and layers front + (1 − front alpha)(region + (1 − region alpha)(back +
  background)). This keeps Brush's optimizer and refine untouched (no frozen bookkeeping across
  splits and prunes), and nothing outside the region can change: `merge` copies those rows back
  byte for byte. Exact only for the plane's own sorting (a splat behind the region from one view is
  always behind it), which is the case for a surface. Loss: per-view masks
  (`project/local/masks/<frame>.png`, the outline's projection plus a margin, at 1/4 size) through
  Brush's own mask path, so pixels outside don't count; views that see the plane edge-on or under 30
  mask pixels are left out. Seeds: a grid on the plane spaced at the nearby splats' median size
  (4 mm to 5 cm, at most 30,000), flat (0.1 of the spacing thick), 50% opacity, coloured from the
  nearest splat near the plane (the plan's median photo colour was left out: training fixes colour
  within a few hundred steps). Depth loss, per-view colour and blur tolerance are off for a fill.
- **Check** (Platform scan, 1,500-step view, 460k splats): a 0.5 m patch of brick wall cut out
  (1,780 splats), outlined, filled with 500 steps on 15 views (2,459 seeds, grown to 3,690). In
  photo 128, inside the patch: coverage 0.84 trained, 0.46 cut, 0.97 filled; colour error against
  the photo 0.16 trained, 0.12 filled. The fill shows the bricks and graffiti, blurrier than the
  photo, like the rest of that view. About 10 minutes on this container's CPU renderer.
- **Pen plane** (`app/fill.rs`, key P) as planned. **Repair holes** (key H): "Show holes" tints
  pixels the splats cover less than half of (`Req::Holes`, in the renderer; not limited to what the
  photos saw: the sky shows as a hole where there's no sky sphere). The fill brush's plane comes
  from picking round the stroke's edge, and the outline is the stroke's convex hull on that plane.
- A fill saves into `splats.ply` (the first original kept as with cleanup) and keeps the splats
  from before it in `splats.before-fill.ply`: Ctrl Z swaps the two. Only the latest fill can be
  undone; a fill saves any cleanup first, so the cleanup steps before it leave the history. The
  fill's training is not shown live (it would show only the region).

## 2026-12-22: Photo labels that stay apart, zoomable web page

User (with a screenshot of a truck: eight close vertical lines whose labels pile up): labels should
scale with zoom, resize and move so they don't overlap, wrap long text, work on old photos, and be
shareable as a web page others can zoom.
- **Zoom**: in the editor, past the fit, labels, lines and ticks are drawn at `k` = fit / zoom of
  their size (`MarkRenderer.draw(…, k)`), so they keep their size on screen and crowded labels
  have room. At the fit and in exported pictures and thumbnails, sizes are as before.
- **Layout** (`export/LabelLayout.kt`, pure; `LabelLayoutTest`): text marks stay where they were
  put; every other label tries spots beside its line at 5 points along it, both sides, 4 steps out,
  round a box, and a ring further out, at full size, 80% and 65%, and takes the cheapest: overlap
  with placed labels, crossing other marks' lines, leaving the photo, distance from the best spot,
  shrinking, and a leader's length and the labels it crosses. A label put away from its mark gets a
  thin leader line to a dot on the mark. Greedy, in the marks' order: no global optimum, but on the
  truck-like test (8 lines 140 px apart on a 3000 px photo, two noted lines, a text) no labels
  overlap at the fit (checked in the web page).
- **Wrapping**: notes wrap by word at 7 × the main text size (`MarkRenderer.WRAP`).
- **Old photos**: marks are stored as data and laid out when drawn, so they get all of this; the
  home screen's saved thumbnails are redrawn once (`PhotoStore.refreshThumbs`, `THUMB_STYLE` stamp
  in `files/photos/thumb-style`). Pictures already exported stay as they were.
- **Web page** (Share › Web page (zoomable); `export/PhotoHtml.kt` + `assets/photo/photo.html`): one
  self-contained HTML file with the photo (the saved JPEG, base64) and the marks as data (label text
  already formatted by the app), drawn in the browser with a JavaScript copy of the layout, same
  zoom rule. Pinch, wheel, drag, double-tap, Fit. The two layout copies must be kept in step.
  Share › Picture (JPEG) is the old share.
- **Photo names** (user: "rename the photos so when they export to html, the html has the name
  too"): `PhotoDoc.name` (in doc.json, optional). Tap the editor's title to rename; shown on the
  home screen above the date; the web page's title and file name (`<name>.html`, characters other
  than letters, digits, space and `._-` replaced) use it, else the date as before. The JPEG share
  and gallery names are unchanged.

## 2026-12-22: Points follow the aligned photos

User asked what else could make the points and splats more accurate; then "build the points fix and
compare the splats". Edge and photo alignment moved only the keyframes ("the points are not moved",
2026-12-16), but the starting splats and the depth maps for the depth loss were drawn from the
points with the moved cameras.
- **Fix** (`geo/KeyframeMove.kt`, `ScanRefine.followKeyframes`): everything recorded at time t moves
  as the keyframes before and after it moved, blended by time, in all six directions: points, depth
  frames, pins, photos, markers. Desktop then cleans, fuses and makes the far fill after alignment
  instead of before, so each still runs once. The phone does it when splats are made and fuses again.
- **Which move**: worked out from the depth frames' raw and present poses (they always move with the
  points), so scans whose photos an older build aligned are fixed the next time, and a second run
  finds nothing to do (under 4 mm).
- **Platform scan** (keyframes' own depth against the fused points): typical gap 6.0 -> 3.4 cm, within
  3 cm 28% -> 46%. The floor, fused points against the cameras they were made with, is 3.1 cm / 49%.
- **Markers as a check** (spread of repeat sightings, never used by photo alignment): Desk 2.2 / 0.6 ->
  1.0 / 0.3 cm; Scan 15 1.09 -> 0.75 cm; corner scan (5 markers) 0.86 -> 1.08 cm, slightly worse
  (the refine it is compared with is itself tied to the markers).
- **Splats** (Platform, 1,500 steps, 320 px, every 8th photo held out, no learned matching, two seeds;
  scored with brightness matched per photo, since the trainer's own held-out score, about 10 dB
  here, isn't usable on scans with this much exposure change):

  | | before (seed 1 / 2) | with the fix |
  |---|---|---|
  | floating splats (seen through in 2+ keyframes) | 9.1 / 9.1% | 4.7 / 4.8% |
  | solid splats' distance from measured depth | 7.6 / 7.9 cm | 5.1 / 5.2 cm |
  | SSIM | 0.413 / 0.411 | 0.433 / 0.438 |
  | PSNR | 17.53 / 17.58 | 17.68 / 17.88 dB |
  | splats within 20 cm of a camera | 1346 / 1254 | 195 / 215 |

  26-27 of 33 photos better on SSIM. One held-out view (kf_0008) was hazed over with the fix in both
  seeds, not before: 18 small splats within 40 cm of its lens, where no trained photo looks (removing
  them clears it). Not fixed; an option is to drop splats close to the camera path that are clear of
  every scan point.

## 2026-12-22: Haze in front of the lens

User: "clear the near-lens splats. Part of the problem with the platform scan was ... a significant
amount of lens flare. And lens hazing from the angle of the Sun." The photos around the hazed view
(kf_0008) show it: those facing the opening have a milky veil, those facing away are clear. Training
explains the veil with small splats close to the lens, which fog every other view from there.
- **Rule** (`brush-train/near_lens.rs`, setting `lens-clearance`, 0.5 m, 0 = off): at each refine, a
  splat within 0.5 m of a training camera and more than 10 cm from every starting splat is removed.
  The 18 splats that fogged kf_0008 were 16-38 cm from a camera and 10-30 cm from a starting splat;
  the whole rule takes about 140 of 459k on Platform.
- **Starting splats** are the ones the run starts from, so Train more keeps what an earlier run or a
  Repair holes fill put there, and only stops new haze.
- **Test** (same runs as above, 1,500 steps, seed 1): kf_0008 is clear again (SSIM 0.126 -> 0.286; 0.277
  before the points fix); all 33 held-out photos SSIM 0.433 -> 0.438, PSNR 17.68 -> 17.73 dB, the
  others unchanged within noise. It removed 0-20 splats per refine. Desk (close-up indoor, 1,000
  steps, on vs off): nothing met the rule, scores the same (SSIM 0.731 both). So it did no harm
  there, but close-ups of things the depth misses within 50 cm (thin, dark, glossy) are not tested.

## 2026-12-22: The window opens from a photo's position

- On the user's Best run of Platform (30,000 steps, 1M splats) long spikes filled the view and it took
  a minute to find the middle: the window opened from outside the scan, a side training never checks.
- It now opens from the photo looking across the most of the scan (the scan's middle farthest ahead of
  it), turning round a point at that distance. R goes back there. Views without `transforms.json`
  open from outside as before.
- The spikes themselves are being looked into (short test runs here have none over 0.7 m).

## 2026-12-22: Size limit (no giant splats)

- **The user's splats** (Platform, 1M splats, spikes everywhere from outside): the longest has a sigma of
  168 m in a scan 8 m long; 471 solid ones are over 1 m, median opacity 0.98, mostly 0.3 m or more off the
  points, by the opening to the sea and sky. 1,500-step runs have none: long trainings grow them.
  Brush only prunes at 100x the scan's size.
- **Rule**: no axis longer (sigma) than `size-limit` x the distance to the nearest camera, 0.1 by default,
  0 = off. Splats past it are shortened, not removed, every `refine-every` steps, also in the last 5%
  that no longer refines, and in the finished or cancelled splats. It grows with distance, so far
  scenery keeps large splats. The stretch limit alone doesn't do it: 196 stay over 1 m.
- **Test**: 600 more steps from the user's splats at 320 px, 31 held-out photos (their run had trained on
  them), gain and offset fitted per photo:

  | | PSNR | SSIM | solid splats over 1 m | longest | over 8:1 |
  |---|---|---|---|---|---|
  | off | 18.28 | 0.419 | 522 | 199 m | 51% |
  | **0.1** | 18.01 | 0.413 | 2 | 1.3 m | 51% |
  | 0.05 | 17.69 | 0.406 | 0 | 0.6 m | 50% |
  | 0.1 + stretch-limit 8 | 17.96 | 0.410 | 3 | 1.3 m | 5% |

  Cut without training, the sea and sky in the opening get gaps; after 600 steps they are mostly
  refilled (a few small dark spots left). A full run from scratch with the limit is not tested.
- **Chosen: 0.1.** The stretch limit stays off: it removes the thin needles but views from outside the
  scan look no better. Those stay messy with any of these: no photo covers that side.
- **The user's run** (RTX 3050, Best): 2,094 s for 30,000 steps, preparing 349 s, photo mismatch 9.5 -> 0.86 px,
  109 far points. Mean loss by step: 93% of the total drop by 10,000-15,000, 98% by 15,000-20,000.

## 2026-12-23: Splats from video, and photo-based camera positions

- User: pick the clearest frames of a video and train splats from them, later also close-ups and GoPro.
  Missing piece: camera positions without ARCore. "ARCore instead of photogrammetry" (2026-12-10) was
  about the phone; this would run on the desktop.
- **COLMAP** (BSD, 4.2.1, global mapper, SIFT, our keyframes at 1280 px, ARCore poses hidden): Desk 102/102
  placed, median 0.7 cm from ours, 94 s; Platform 257/257, 8.4 cm, 338 s (4 CPU cores).
- **Splats from COLMAP poses and points only** (no ARCore depth), Platform, 1,500 steps, 320 px, one
  seed, 33 held-out photos, gain and offset fitted per photo:

  | | PSNR | SSIM |
  |---|---|---|
  | our scan pipeline | 17.73 | 0.438 |
  | COLMAP, exposure kept | 18.84 | 0.529 |
  | COLMAP, no exposure (like a video) | 19.84 | 0.578 |

  Our own poses without exposure score 0.461, so most of the gain is the positions, not the exposure. On Desk
  (1,000 steps, 13 photos) there is no gain: ours 0.731, COLMAP 0.724, without exposure 0.720.
- **Built (user: "build video import please", "then the rest")**, `desktop/video/video.py`, run by `Video.kt`:
  - Picks frames: up to 15 a second are looked at, movement is followed by optical flow (75th percentile:
    circling a subject keeps the middle still), and the sharpest frame of every 8% of the picture's width is
    kept, 60 to 300 of them, at most 1920 px. COLMAP (RADIAL lens, global mapper) places them; pictures are
    straightened to a plain lens. Up comes from the cameras' sideways axes.
  - No depth maps for training from these few points: far ones would show through the gaps.
  - **Size**: a video has none, so scans are sized to 2 m from camera to subject, which suits the trainer's
    metre-based settings, and `metresPerUnit` in scan.json only converts the lengths shown. Scaling the files
    instead would have upset those settings for very small or large subjects.
  - **Shipping**: pycolmap, OpenCV and Python as `video-tools.zip` beside the jar, unpacked on first use (also
    drops the Mac's quarantine). PyAV was ruled out: its wheels carry GPL encoders. CPU only.
  - Test clips made from scan keyframes with two blurred copies each: Desk 95 of 95 and Platform 222 of 222
    picked frames were sharp ones and all were placed (0.7 cm and 24 cm from our positions). A made-up room
    through an 88 degree lens (`selftest.py`, also run by the desktop build): 57 of 60 placed, focal exact.
    No real video tried yet.
  - **Matching is ours** (NumPy, exact search), COLMAP only verifies: its own search took 71 s for 200 pairs on
    GitHub's Windows machine against 17 s for ours (6 s and 10 s here on Linux).
  - **Pairs need 50 good matches** (15 only when under 80% of pictures get placed): false pairs with under 30
    turned the whole Desk result inside out in 1 run of 4.
- **Normal scans** use the same program (`--scan`) in place of PhotoAlign: positions from the photos, sized and
  turned to fit the phone's, then depth is fused along them as before. Left to PhotoAlign when under 80% are
  placed or they typically differ from the phone's by over 0.5 m or 10 degrees. `-Dmemap.place=off` turns it off.
- **Close-up scans** (phone, "Close-up" kind): autofocus (fixed focus is soft under 0.5 m), keyframes every 4 cm,
  1 cm points, depth to 1.5 m. The desktop solves each keyframe's lens (focus changes it) and trains from the
  photos' own points, finer than ARCore's 1-2 cm depth error. Desktop side checked on Desk marked as close-up:
  102 of 102 placed, 0.4 cm from the shared-lens result. The phone side is untested.
- **FOV slider** (user request): the lens was already part of every camera keyframe, so the slider only sets it.
  Shortcuts now ignore only text boxes: any slider used to keep the keyboard until a click elsewhere.
- **Photo-based positions, splat scores** (320 px, held-out photos, gain and offset fitted per photo):

  | | steps | photos | old PSNR / SSIM | new PSNR / SSIM | better by SSIM |
  |---|---|---|---|---|---|
  | Desk | 1,000 | 13 | 20.58 / 0.731 | 21.61 / 0.784 | 13 |
  | Platform | 1,500 | 33 | 17.73 / 0.438 | 18.21 / 0.547 | 31 |
  | Boulders | 1,000 | 18 | 17.21 / 0.444 | 17.59 / 0.468 | 12 |
  | Tree 2 | 1,000 | 16 | 17.28 / 0.434 | 17.97 / 0.489 | 11 |

  User saw echoes from misaligned photos on Boulders and Tree 2; the doubled edges are visibly less.

## 2026-12-23: Needle splats (stretch limit measures length against width)

- User: straw-like splats, on Boulders for example. On their 30,000-step Platform run 22% of solid splats are
  over 5 times longer than wide; runs of 1,000 steps have under 1%, so they grow in long training.
- `stretch-limit` compared the longest axis with the shortest, which also punished the flat discs surfaces are
  made of (the "softer, puffier" look of 2026-12-18). It now compares the longest with the middle axis.
- **Test**: 600 more steps from the user's Platform splats, 33 held-out photos:

  | | PSNR | SSIM | over 5:1 |
  |---|---|---|---|
  | off | 17.76 | 0.401 | 23% |
  | 5 | 17.88 | 0.406 | 3% |
  | 3 | 17.89 | 0.405 | 1% |

- **On by default at 5** (user: "Limit on and release"), phone and desktop; replaces "stays off" of 2026-12-22.
  Not tested in a full run from scratch.

## 2026-12-24: Camera paths edited in the view (desktop window)

User: show the path and a camera stand-in in the Default view, with the points and Bezier handles on it to drag.
- `app/path.rs`, Orbit tool only (the other tools use the left button). Every camera's path and a pyramid as wide
  as its FOV, where it is at the playhead; the timeline's camera in lime with its keyframes and handles.
- Points and handles move parallel to the screen: look along an axis (the axes top right) to keep one fixed.
  Only the position moves; where a keyframe looks and its FOV are still set by looking through it and pressing I.
- A keyframe's handles are automatic (Smoothing) until one is moved; then both are stored on the keyframe
  (`handles` in cameras.json, offsets in scan units) and Smoothing leaves them alone. "Automatic curve" in the
  right-click menu forgets them. Two handles in line stay in line; Alt moves one alone.

## 2026-12-24: Speed curve (desktop window)

User, asked whether the curves editor should cover speed only or everything: "Speed curve only".
- Graph under the timeline (button "Speed curve" hides it), same time scale. It draws the camera's real
  speed along its path, with one dot per keyframe. Dragging a dot changes the speed there (0 to 3 times the
  automatic one; catches at a stop and at automatic, Shift: free). Keyframe times never change, so slowing at
  one keyframe speeds up the stretch beside it.
- Shape and timing are now separate: `Cam::at` measures the curve and moves along it by distance, so handles
  bend the path without changing speed. Turning or zooming by a radian counts as 0.1 of distance, so a camera
  that only turns has a speed too. Between keyframes speed is a parabola covering the distance in the time.
- Automatic speed at a keyframe is the slower of the average speeds on its two sides: even within a stretch, no
  sudden jump. **Cameras made before this play with slightly different timing between keyframes** (same path and
  keyframe times).
- "Hold here for 1 s" (right-click): a copy of the keyframe 1 s later, later ones move along. Between equal
  keyframes the camera stands still, eases into and out of it, and their points move together in the view.
- Saved as `speed` on the keyframe in cameras.json, only when set.

## 2026-12-24: Focus point (desktop window)

User: the camera's turning is "sometimes too fast or too slow"; drop a point to look at, keyframeable and
draggable, Shift toggling a translation widget, default behaviour until one is dropped.
- Tool "Focus point" (T, crosshair icon, `app/focus.rs`), one + per camera. `Cam::at` keeps the path's position
  and FOV and aims at `Cam::focus_at(t)`; keyframes keep their own aim, used again when the point is removed.
- One focus keyframe: fixed for the whole path. Clicking or dragging at another time adds one there, and the
  point glides between them (at rest at the first and last). To only correct it, go to its + in the timeline first.
- Focus keyframes are in cameras.json (`focus`, only when there are any) and in their own lane under the
  camera's: click, drag, right-click for time or Delete. "Hold here" moves later ones along. If the point still
  moves after the path ends, the video goes on until it stops.
- Dragging the + follows the surface under the pointer. A tap of Shift switches the X/Y/Z arrows; Shift-drag
  still pans. Through the camera it is click only, because moving the point turns that view.
- With a focus point the keyframes' own turning no longer counts in the speed curve.
- Known limit: passing right over or under the point spins the camera quickly, as pitch stops short of vertical.

## 2026-12-26: Endoscope mode (probe first)

The user's USB-C endoscope shows up as a standard UVC camera ("HD WebCam"). Its lights have no button
or dimmer, and the Android app they use (Peeky) can't turn them off. Software can't reach the light's
"pins": USB only carries the camera's protocol, so the lights can be switched only if the camera's chip
exposes a control for them. Usually that is a vendor extension-unit (XU) control, sometimes a misused
standard one (backlight compensation, gain, privacy); if the LEDs run straight from USB power, nothing
can switch them. So first a probe, on Windows because the camera already works there and PowerShell
needs no install: `tools/uvc-probe/`. It lists every standard and XU control, with buttons to try one at
a time and put it back. The XU GUIDs come from the USB descriptor, read through the hub as USBView
does, so no driver swap (Zadig) is needed. If a control works, Memap can send the same UVC request on
Android (USB host `controlTransfer`, XU SET_CUR) in an endoscope mode, for video capture and for
mapping from video (the user's idea, 2026-12-26).

Probe results (2026-12-26): the endoscope is a Sunplus chip (1BCF:2082). No standard or vendor control
switched the lights; they come on at plug-in, blink off for a second, and come back on, so the chip's
firmware probably drives them from a pin. Sunplus's vendor unit {63610682-5070-49ab-b8cc-b3855e8d221d}
is documented by fwupd's `sunplus-camera` plugin and `wonderfulyeah/sunplus-camera-rescue`: selector 2
picks an ASIC register (16-bit), 3 reads or writes it (8-bit, gone at unplug), 9-12 flash the firmware
(the brick risk), 14 points into the SPI flash and 22 reads 64 bytes there. The probe now refuses to send
9-12 and has "Read firmware" (14 + 22 only, read twice, saved to the desktop). Next: disassemble the
8051 firmware for the pin the startup code switches, then try it through selectors 2/3.

Firmware read (2026-12-26): 64 KB, code in the first 28 KB, SHA-256 4ad945dd...0b42, kept by the user
(don't commit it). Not disassembled. Instead the probe has a spoken register sweep (user: count out loud,
the camera is by the PC tower): for each ASIC register in a range (default 2000-20FF) it says a number,
flips all bits through selectors 2/3, waits, and restores. It never writes the reset registers 2030-2034
or the download state 2501. The register map isn't public, so the range is a guess, and some register
could in theory reach the flash controller. Checked here against simulated registers only.

Sweep reworked (2026-12-26, user): the first version froze at "one" (register 2000 or the voice, not known
which) and would have taken 11 minutes. Now each spoken number is a batch of 5 registers flipped in quick
succession, with a rest every 15 numbers; "Check this number slowly" then goes through that batch and the
one before it, one register at a time. It runs on its own thread with its own camera connection, starts at
2001, and asks aloud for a replug if the camera locks up, then carries on after that register. Checked
with a simulated camera, lock-up included; not on the real one.

Sweep result (2026-12-26): the user ran 2001-20FF on the real endoscope, no blink. These registers lock
the camera up when all bits are flipped (a replug recovers it): 2001, 2003, 2004, 2009, 2011, 20EE, 20EF,
20F9 (2000 probably too). The replug-and-carry-on works. Next: a read-only list of 2000-2FFF to see which
registers exist before flipping any more; keep away from 25xx (firmware download state is 2501).

Register list 2000-2FFF read (2026-12-26). Guesses from the values, nothing documented: 21xx-24xx picture
settings (tables, 640x480 sizes); 25xx the USB side (2560 holds the request being answered); 26xx unknown,
possibly the firmware flash, so not to be written; 2720 on the image sensor's window (656x484); 2800-287F
picture compression tables; 2880-28CF, 2C00-2C5F and 2F00-2F06 in use, purpose unknown; the rest all zero.
Next sweep, by the user: 2F00-2F0F, 2C00-2C5F, 2880-28DF (44 numbers). If none blinks, stop looking and
build endoscope mode with the lights always on.

Lights search closed (2026-12-26): the user saw no dimming or switching in any sweep or freeze, only at
unplug and the moment after replugging. Treat the lights as always on. Next: a test clip of the endoscope
(OBS, 1280x720) opened in Memap Desktop, to see whether its video maps, before building endoscope mode.

**The endoscope stopped working after the sweeps (2026-12-26). Don't run the register sweep on any camera.**
The user ran 2F00, 2C00-2C5F and 2880-28DF last; after that it no longer comes up as a camera on the PC (a
device blinks on and vanishes) or gives a picture on the phone, though the lights are on. Likely cause: a
flipped register damaged the stored firmware; which one isn't known, nor is the damage confirmed. "Register
writes are gone at unplug" above is true of the registers only, not of what they can set off. The 64 KB
firmware copy is intact (SHA-256 4ad945dd...0b42). Next: which USB ID it shows now, before any repair.

Correction (2026-12-26): the endoscope's firmware is NOT damaged. Read out again after the failure, it's
byte-identical (same SHA-256). After a full power-off it comes up as 1BCF:2082 with no driver problem, but
sends no video (OBS, fresh source); lights on. Cause unknown: the image sensor or its connection, or a
connection problem. Don't rewrite the firmware. Next: phone again, then the 2000-2FFF list (read only)
compared with the one from before the last sweeps.

Register list read again after the failure and compared with the earlier one (2026-12-26): 388 of 4096
bytes differ, mostly picture settings. The earlier list was in a 640x480 state, this one in a 1280x720 state
(2320, 2724), so they aren't like for like. No sign of a stuck flip: 2F00-2F0F is identical and 2C00-2C5F
differs in 4 bytes. So the chip took the 720p setup; whether the image sensor sends anything isn't known.
Next: phone, Windows Camera app, then OBS with Custom resolution (the list is greyed out in Device Default).

No picture on the phone either (2026-12-26), so the hub and Windows aren't the cause. Main suspect: the image
sensor or its cable; the sweeps can't be ruled out as the cause. No more register or firmware writes.

User's decision (2026-12-26): the endoscope stays unplugged overnight; if there's still no picture in the
morning, try writing the firmware back to it, accepting the risk. This replaces "don't rewrite the firmware"
above, for that case only. Expected gain is low (the stored 64 KB already matches the good copy). Before
writing: settle whether it can be returned, find the write steps for this exact chip, write only the good copy.

Firmware restore tool (2026-12-27, the user's call: still no picture after a night unplugged, and they aren't
returning it). `tools/uvc-probe/Restore.cs`: fwupd's sunplus-camera steps (unit 4: sel 9 on, clear 2501 if set,
sel 10 chunks, sel 11 XOR checksum, sel 12 finish, read back). fwupd's plugin is for 1BCF:2CED, so on 2082 it's
untested. It writes only the good copy (SHA-256 fixed in code), only after the user types WRITE, and offers a
retry before unplugging. The probe still blocks sel 9-12. The dump was read to 512 KB and repeats every 64 KB,
so the copy is all this read path reaches. Tested with a simulated camera only. The firmware file isn't in the repo.

**Endoscope hunt closed (2026-12-27):** the user bought a new endoscope with its own light control, working out
of the box. The old one stays dead; the restore tool was sent, no result reported. Never run the register
sweep or the restore tool on the new one (the restore tool only accepts 1BCF:2082, which the new one could
also be). Endoscope mapping goals from the user: pipes, car engines, under a stove, short dips in a pond.

## 2026-12-31: Sky mask (blue and white sky, not only blown out)

User: a cloud of pale splats over their Jeep Cherokee scan (Outdoor, bright day, few shots looking down at
the tall roof). Only 156 of 237 pictures had any blown-out sky, and the blue sky was trained into splats.
- **Depth alone doesn't find sky**: "no sure depth, above the horizon" also takes car windows, white walls and
  the car body (ARCore has no depth on glass and plain white). Checked on the Jeep keyframes.
- **`Far.skyMask`** (desktop `matchFrameColours`, replaces `blownSky` there; `-Dmemap.skymask=blown` for the
  old one): above the horizon, sky colours (blue over red, or white/grey with little colour, not dark), no sure
  depth, and no cell of the scan's points there (the picture in 60 cells across, 4+ points makes a cell solid,
  plus its neighbours); kept only when joined to such a pixel 15° or more above level, then grown into bright
  neighbours, and joined with `blownSky`. White walls at eye level and car roofs stay; the top of a white wall
  that meets the sky can go (the sky sphere shows it). Mask edges are blocky (cells), on the safe side.
- **Test, Jeep** (prepared here like the Mac: 237 of 237 placed by photos), 1,500 steps, 480 px, 150k splats:
  pictures with a mask 156 → 210, share of picture masked 0.1% → 16%. A render from above one side shows the
  blue cloud over the cabin gone with the new mask (old left, new right); light-blue
  splat area over the car 3.25 → 1.62 m². Not run at full length (the user's cloud grew by step 2,700 at
  full size); the photo PSNR isn't comparable between the two (different targets).

## 2027-01-01: Eraser reaches spikes by their size

User: short spiky splats the eraser can't get, as it has to hit a splat's centre. `edit.rs` `under_brush` now
counts a splat when its visible size (2 × its largest scale on screen, at most 4 brush radii) reaches into
the brush. Unit test: a 1 m spike 80 px off a 30 px brush is taken, a 1 cm splat at the same spot isn't. The
front-only mode still keeps to the nearest surface. Not tried in the window on a real scan.

## 2026-12-28: Endoscope videos

- **Record on the phone, then an ordinary video (user).** "Just the normal OTG connection, record to movies, and process like other videos then." *Ruled out by the user:* ARCore alongside the scope, joining to scans, and anything for repairing the old scope.
- **UVCAndroid 1.0.13** (Apache-2.0) reads the USB camera. Not Camera2's external cameras: nothing found confirms that Pixels offer USB cameras to apps that way. Only standard requests (open, size, stream), no vendor controls. The library's microphone and all-files permissions are stripped; the scope has no microphone.
- **The light may be off, on or mixed, and there is no setting (user: "flexibility is key").** For every video the trainer learns what share of each photo's light comes from the lens (`scope-light`, `scope_light.rs`): that part falls with distance squared and toward the picture's edges, the rest is steady, and the splats keep evenly lit colours. Train more and Repair holes go on from the share found (`scopeShare` in the project's scan.json). Phone scans don't use it.
- **Glare**: small burnt-out spots are left out of the photo matching, and count a tenth in training as far as the light is found to be on, so a bright window in an ordinary video is trained as before.
- **Lens clearance in videos** is at most half the distance to what is typically nearest, so a pipe wall isn't cleared away.
- **Checked on a made-up scene** (plain surfaces, a third of them shiny; 60 photos 200 px wide, 600 steps, one run each; held-out photos against the evenly lit truth, dB / SSIM, without and with the light): off 30.60 / 0.836 and 30.58 / 0.834; on 23.20 / 0.766 and 24.00 / 0.782; mixed 25.84 / 0.806 and 27.98 / 0.818. With strongly textured surfaces (an earlier build of the same day, 320 px, 1,200 steps), light on: 17.62 / 0.354 and 18.74 / 0.426. Share found: about 5% with it off, 45% with it on (really 100%), so it corrects part of the effect.
- **Matching on the same scene**: light on, 30 of 50 frames placed before and 50 of 50 with glare left out; mixed, 52 of 52 both ways, middle position error 2.8 cm before and 1.4 cm after (subject about 2 m away); light off, unchanged within noise (0.76 and 0.83 cm).
- **First two real clips (2026-12-28, 21 s and 32 s: a marker page, then into a basket of odds and ends and back)**, scope light seemingly off (1600x1200) and on (960x720), about 11 and 16 frames a second, exposure changing a lot:
  - Light on: 87 of 90 frames placed. The lens came out at 0.675 of the picture's width, the same as in the other clip (0.678); without the glare mask it was 0.818, so the shape was wrong although 89 frames were placed. The glare mask earns its place.
  - Light off: 70 of 77 placed, but the stretch inside the dark basket is joined on at a wrong scale and one frame is far away. The program doesn't notice. Incremental mapping (23 frames) and evened-out brightness (21 to 23) keep only the part outside the basket. The dash into the basket is the weak link.
  - Splats of the light-on clip (320 px, 1,500 steps, one run each, 15 held-out photos): small print on objects is readable; the marker page and shelf, seen in few frames, are missing. The light in training made no measurable difference: 14.74 dB / 0.579 without and 14.72 / 0.575 with it, each photo's light fitted afterwards for both; shown evenly lit, 14.55 and 14.19. It stays on for now: no harm in the fair comparison, a gain in the made-up scene, but not proven on real footage.
- **Not known yet**: the same slow path with the light off and on, and real metal such as an engine.

## 2027-01-01: Eraser Centre/Whole, fills stay in the painted area

User (castle scan): the Whole-reach eraser also takes fuzzy splats round the specks they want gone; and
Repair holes (and the Pen plane, same code) grows a hazy cloud away from the surface it should fill.
- **Eraser**: a Reach switch under Depth, Centre (only splats centred under the brush, for specks) or
  Whole (also splats that reach into it, for spikes; the default, as asked for spikes before).
- **Fills** (`local::prepare` → trainer `context-outline`, `context-reach`, `context-max-size`; trainer
  `Area`, `SplatTrainer::keep_in_area`): every 25 steps and at the end, a fill's splat whose centre is
  more than the reach off the plane or past the outline is made fully transparent (pruned at the next
  refine, and dropped by `local::merge`), and no splat may be longer than the size cap. Reach: the
  3 cm band or two seed spacings, whichever is more; size cap: three seed spacings (so 1.2 to 15 cm).
- Checked: unit tests (a splat 30 cm above the outline and one past the edge are out, one just past
  the edge within reach stays), the settings parse. Not yet run as a whole fill on a real scan.
