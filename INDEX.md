# Index: where things live

All app code is under `app/src/main/java/com/signmapper/app/` (shortened to `…/` below).

## Systems

| System | Files | Notes |
|---|---|---|
| App shell, navigation | `…/MainActivity.kt` | `App()` switches between the home screen and the editor; launches the camera (`TakePicture`) and photo picker; `AppState` holds the background write queue (`AppState.io`, one write at a time) and `thumbsVersion`. |
| Home screen | `…/ui/HomeScreen.kt` | Take photo / From gallery buttons, grid of saved photos, long-press delete. |
| Editor (mode 1) | `…/ui/EditorScreen.kt` | Tools (Move, Line, Box, Text), gestures (draw, drag handles, pinch-zoom), colour row, `MarkPanel` (Speak, typed value, note, delete), voice intent, save/share. Hit-testing is `hitMark()` at the bottom. |
| Spoken numbers | `…/measure/Measure.kt` | `parseInches()` (speech/typed text to inches), `parseDims()` (box "24 by 12"), `convertNote()` (rewrites numbers in notes), `formatInches()` / `formatFeetInches()`. Tokenizer, then a small recursive parser (`Parser`). Pure Kotlin, no Android. |
| Drawing marks | `…/render/MarkRenderer.kt` | Draws lines, boxes, labels, handles on an `android.graphics.Canvas` in image pixels. `labelBounds()` is shared with hit-testing. Sizes use `unit()` = long edge / 1000. |
| Storage and export | `…/data/PhotoStore.kt` | `Mark`, `PhotoDoc` models and their JSON; import (decode, upright, cap 4096 px); thumbnails; `renderMarked()`; `saveToGallery()`; `copyFileToGallery()`. |
| Live AR scan (mode 2) | `…/ar/LiveScan.kt`, `…/ar/ArRenderer.kt`, `…/ar/ScanScreen.kt` | `LiveScan`: the ARCore session (created, configured incl. the marker image database, resumed, paused, closed), the scan's pins, photos and marker sightings, and `PointAccumulator` (4 cm voxel de-dup, averaged colour per point). `ArRenderer`: GLSurfaceView renderer on the render thread: camera background, point cloud, pins, tracking status, point collection (feature + raw depth), crosshair hit-test, shutter frame grab (`yuvToNv21`, `toBitmap`), marker tracking (`trackMarkers`), point colours (`ColorSampler`). `ScanScreen`: Compose UI over the GL view: crosshair, pin labels, photo camera badges, Pin / Shutter / Done, `PinPanel`, battery temperature top right, keeps the screen on. |
| Scan viewer (mode 2) | `…/map/ScanViewerScreen.kt` | `Plan | Points | Splats` switch and a View options sheet (`OptionRow`; Trim, colours, Linked, `SplatBar`); plan view (pre-built `PlanRaster`) and 3D view (`Orbit` software projection), pin and photo taps, add pin in 3D, rename, markers, **Linked** toggle (other scans moved into place via `Align.link`), camera-colour 3D (`drawColored`), plan straightening (`geo/PlanAngle.kt`). |
| Pin panel | `…/ui/PinPanel.kt` | Note (voice/typed), optional measurement, colour, delete; shared by the live screen and the viewer. `pinLabel()`. |
| Scan storage | `…/data/ScanStore.kt` | `Scan`, `Pin`, `PhotoPin`, `MarkerSighting` models and JSON; `points.bin`, `colors.bin`; `exportZip` (zip + `points.ply`). |
| App theme | `…/ui/Theme.kt` | `MemapTheme` (Material 3 dark scheme) and `Ui` colours (Accent, Good, Warn, Bad, Muted, Soft, Panel, Raised, Selected); used by every screen. |
| Scan thumbnails | `ScanStore.thumbnail` (`…/data/ScanStore.kt`), `…/geo/Upright.kt` (pure; `UprightTest.kt`) | Middle keyframe at 1/8 size, turned upright from its pose, cached as `thumb.jpg`; shown by `ScanRow` on Home. |
| Scan groups | `…/data/ScanStore.kt` (`ScanGroup`, `groups`, `setGroup`, `updateGroup`), `…/ui/HomeScreen.kt` (`ScansTab`, `ScanRow`, `GroupDialog`) | Select scans (long-press), group with a name and colour, list sorted under group headers. |
| 3D view for sharing | `…/export/HtmlExport.kt` (pure Kotlin), `app/src/main/assets/viewer/viewer.html` (WebGL viewer template), `writeHtmlViewer` in `…/map/ScanViewerScreen.kt` | One self-contained HTML file; test: `app/src/test/…/export/HtmlExportTest.kt`. |
| Splat plan | `SPLAT_PLAN.md` | Phase 4 plan, research and status. |
| UI plan | `UI_PLAN.md` | Proposed UI refinements (viewer view switch and View menu, scan status pill, thumbnails, one theme); waiting for the user's picks. |
| Starting splats | `…/splat/SplatInit.kt` (pure Kotlin; tests `app/src/test/…/splat/SplatInitTest.kt`) | Per point: K nearest neighbours (hash grid), PCA normal, width = 0.5 × mean neighbour distance, thickness 0.2 × width, opacity 0.1, camera colour as SH DC; with fewer than `minSplats` (app: 50k) points, each surface splat is split into a k × k grid (k ≤ 6) of smaller ones; written as a standard 3DGS PLY (`toPly`). |
| Splat harness (desktop) | `tools/splat-harness/` (`build.gradle.kts`, `MakeInit.kt`, `ColorFrames.kt`) | Runs the app's pure-Kotlin tests on the JVM (Android-only files in `splat/` are excluded), writes `init.ply` for an unzipped scan export, `run --args="colors <scan> <out>"` writes colour-matched keyframes, and `run --args="crop <scan> <splats.ply> <out.ply>"` crops splats like the viewer (`MARGIN=1` env for the looser crop); pairs with `memap-splat-train` for local training runs. |
| Splat training queue | `…/splat/SplatJobs.kt` (queue file, statuses, training settings `settings(steps)`, time → steps `stepsFor` from the measured speed), `…/splat/SplatWorker.kt` (WorkManager job: one scan at a time, foreground notification, checkpoints, heat pause, resume), `…/splat/SplatUi.kt` (`SplatBar` in the viewer, `MakeSplatsDialog`, list label) | Training reads the scan folder as a dataset (`ScanStore.prepareSplatDataset` writes `transforms.json` + `init.ply` there) and writes `splat/`. |
| Splat trainer (native) | `native/memap-splat/src/lib.rs` (training loop, settings as JSON, checkpoints), `native/memap-splat/src/jni_api.rs` (JNI), `native/memap-splat/src/bin/memap-splat-train.rs` (desktop runner for tests), `native/crates/` (vendored Brush, cuts listed in `native/NOTICE.md`), `…/splat/SplatNative.kt` (Kotlin side) | Rust, built for arm64 by CI with cargo-ndk into `app/src/main/jniLibs/` (not committed). Settings: Brush's own names in kebab-case (e.g. `total-train-iters`) plus Memap's (`export-every`, `eval-every`, `eval-save-images`, `resume-ply`, `start-iter`, `seed`); unknown names are an error. |
| Splat view | `…/splat/SplatCloud.kt` (pure Kotlin: `moved`/`join` for linked scans; `SplatCloud.parse` reads a 3DGS PLY into GPU-ready texels, in two passes so nothing is held twice; `SplatSorter` back-to-front counting sort; `filter` crops, with `geo/Trim.region`; tests `SplatCloudTest.kt`), `…/splat/SplatView.kt` (`SplatGlView`, OpenGL ES 3 renderer, `OrbitCamera`), `app/src/main/assets/splat/splat.vert` + `splat.frag` (shaders, also valid WebGL2) | Shown by the **Splats** chip in `ScanViewerScreen` (3D), under the Canvas overlays. |
| Clear haze | `…/splat/Haze.kt` (pure Kotlin: per-splat score = keyframes that saw through it to the measured surface; `threshold(level)` for the slider; tests `HazeTest.kt`), `ScanStore.hazeScores` (cache `splat/haze.bin`, keyed by the splats file's time), `HazeSlider` and the `splatShown` filter in `ScanViewerScreen`; `Scan.haze` holds the slider level | Desktop test and numbers: DECISIONS.md "Splat haze cleanup". |
| Splats in the HTML file | `…/splat/SplatPack.kt` (17-byte packing, tested in `SplatCloudTest.kt`), `…/export/HtmlExport.kt` (adds packed splats and splices in the `assets/splat/` shaders), `assets/viewer/viewer.html` (WebGL2 splat mode, Splats/Points button) | `tools/splat-harness`: `run --args="html <scan> <splats.ply> <out.html>"` writes the page for browser checks. |
| Keyframe colour matching | `…/splat/ColorMatch.kt` (pure Kotlin, tests `ColorMatchTest.kt`), applied in `ScanStore.prepareSplatDataset` (`matchFrameColours`) | Per-frame RGB gains against the points' colours; corrected copies in `splat/frames/`. |
| Keyframes | `…/ar/KeyframeRecorder.kt` (picks frames: motion gate, sharpness, spacing; render thread), `LiveScan.addKeyframe` (JPEG in background), `ScanStore.addKeyframe` / `keyframes`, `…/export/Transforms.kt` (Nerfstudio `transforms.json`, tested in `TransformsTest.kt`) | Camera frames + poses for splat training. |
| Scan speed log | `…/ar/PerfLog.kt` (one line every 5 s: ARCore update and app work times, stalls, heat, memory, markers tracked), saved as `perf.csv` by `LiveScan.savePoints` and in the zip | Finding what slows long scans. |
| Depth confidence while scanning | `…/geo/ConfidenceGrid.kt` (pure; `ConfidenceGridTest.kt`: 20 cm cells of sure/unsure depth, heatmap colours, warning triangles), fed by `ArRenderer.depthToPoints`, coloured cloud (`CLOUD_VS/FS`, colour VBO), triangles via `publishPinScreens` → `LiveScan.warnScreen` → Canvas in `ScanScreen` | Points red→green by how sure the depth around them is; hollow white triangles on gaps that stay unsure. |
| Depth fusion (TSDF) | `…/geo/Tsdf.kt` (pure; `TsdfTest.kt`; `unsureWeight`, `UNSURE_MM`; `DepthImage.depthAt`), `ArRenderer.collectDepth` → `LiveScan.addDepthFrame`, `ScanStore.saveDepthFrame` / `depthFrames` / `fuseDepth`, `loadPoints(raw)`, `Scan.useFused` | Fused surface points; per-scan switch in View options. |
| Keyframe edge alignment | `…/geo/EdgeAlign.kt` (pure; `EdgeAlignTest.kt`), `ScanRefine.alignKeyframes`, called from `ScanStore.prepareSplatDataset` and desktop `Pipeline.refine`; `grayPicture(f, width)` | Nudges keyframe poses so photo edges agree, for splats. |
| 12 MP stills | Toggle under New AR scan (`ui/HomeScreen.kt`, prefs "scan"/"stills") → `ScanStore.create(stills)`, `Scan.stills`; `…/ar/StillCamera.kt` (shared-camera ARCore, opens Camera2 with a full-size JPEG output, picks one still per 2 s), fed by `ArRenderer.offerStill`; `LiveScan` (`stillCamera`, shared `Session`, no 30 fps cool-down); `ScanStore.addStill` (stills/st_NNNN.jpg, stills.json, raw poses) and `exportZip`; `…/geo/Stills.kt` (pure; `StillsTest.kt`: `follow` refined keyframes, `scaleIntrinsics`); desktop `Pipeline.train` | Full-size stills for Memap Desktop splats; perf.csv columns `stills`, `stills_without_pose`. |
| Point cleaning | `…/geo/PointClean.kt` (pure; `DepthImage` file format, `PointClean.keep`; `PointCleanTest.kt`), `PointAccumulator` (hits, averaging, `beginFrame`), `KeyframeRecorder.grabDepth`, `ScanStore.cleanPoints` / `saveHits` / `saveKeyframeDepth` | Sightings, averaged positions, see-through clearing on finishing a scan. |
| Flat Surface mode | `…/geo/FlatFaces.kt` (pure; `FlatFacesTest.kt`), `Scan.flat`, `prepareFlat` in `ScanViewerScreen`, `ScanStore.prepareSplatDataset` | Walls, floor and ceiling only, points snapped onto them; viewer and splat training seed. |
| Scan kind (Indoor / Outdoor / Flat) | Choice under New AR scan in `ui/HomeScreen.kt` (`ScansTab`, prefs "scan"/"kind"), `ScanStore.create(outdoor, flat)`, `Scan.outdoor`; range `DepthImage.maxMm` (`INDOOR_MM` 5 m, `OUTDOOR_MM` 8 m) set by `ScanRefine.maxDepthMm` and `ArRenderer.collectDepth`; `ScanRefine.fuse` fuses both kinds alike (3 cm, unsure within 2 m) | Outdoor reaches building walls; Flat presets Flat surfaces. |
| Point trimming | `…/geo/Trim.kt` | Pure Kotlin: keeps points in connected dense groups (drops strays, window/reflection clusters). Tests: `app/src/test/…/geo/TrimTest.kt`. |
| Blank-surface fill | `…/geo/PlaneFill.kt` (pure; `PlaneFillTest.kt`: `FlatPlane`, ray hit inside the outline), `ArRenderer.flatPlanes` and the plane branch of `collectDepth` | Points on ARCore planes where the depth image has nothing sure. |
| Refine (SLAM) | `…/geo/Slam.kt` (orchestration: views, ARCore/ICP/loop/marker links, corrections by time), `…/geo/PoseGraph.kt` (4-DoF graph, Gauss-Newton + conjugate gradients, Cauchy weights, pruning), `…/geo/Icp.kt` (`Rel4`, `Level` heading/tilt helpers, `DepthView`, point-to-plane ICP over heading + shift), `…/geo/Orb.kt` (`Gray`, FAST + oriented BRIEF, matching, thumbnails), `…/geo/ScanRefine.kt` (folder steps shared with Memap Desktop: `refine`, `clean`, `fuse`, scan file IO); tests `SlamTest.kt` | Run by `ScanStore.refine` from `LiveScan.finish` (then `cleanPoints`, `fuseDepth`); `SplatJobs.hold`/`release` pause training meanwhile; `AppState.processing` lets the viewer show the scan (view-only) until it's done. Keyframe pictures are read at ~480 px (`ScanStore.grayPicture`). |
| Drift correction (markers only, scans without depth frames) | `…/geo/Drift.kt` (pure; `DriftTest.kt`; `Drift.visits` also used by Slam), `ScanStore.fixDrift`, logging in `LiveScan` (`tick`, `now`, `markerSeen`, `PointAccumulator` times) | Markers seen on two visits correct points, keyframes, pins, photos when the scan is finished; `times.bin`, `points.raw.bin`, `keyframes.raw.json`. |
| Marker alignment | `…/geo/Align.kt` (only scans in the viewed scan's group are passed in, `ScanViewerScreen`) | `YawTransform` (turn about Y + shift), `Align.between()` (one shared marker), `Align.link()` (chains of scans). Pure Kotlin; tests in `app/src/test/java/com/signmapper/app/geo/AlignTest.kt`. |
| Memap Desktop | `desktop/` (own Gradle build; compiles the app's `geo/`, `export/`, `measure/` and the pure `splat/` files in place, plus `assets/viewer` and `assets/splat` as resources): `ScanZip.kt` (unzip safely, read `scan.json`, points, keyframes, photos), `Pipeline.kt` (`Quality` and trainer settings; `refine` (thorough SLAM, clean, fuse, pins/photos/markers moved) before training; prepare, colour-match with ImageIO, run `memap-splat-train`, Clear haze, crop, pack, write the folder), `Main.kt` (Swing window, splat limit slider passed to `Pipeline.run(maxSplats)`; `--cli <zip> <out> [quick\|good\|best] [--no-train]` for tests; `findTrainer`: next to the jar, or `-Dmemap.trainer=`), `ScanZipTest.kt` | Local: `gradle -p desktop test installDist`. The trainer is `native/memap-splat/src/bin/memap-splat-train.rs`. Plan angle shared with the viewer via `…/geo/PlanAngle.kt`. |
| Tests | `app/src/test/java/com/signmapper/app/measure/MeasureTest.kt`, `…/geo/AlignTest.kt` | Parser, formatter and alignment unit tests; run in CI before every build. |

## Markers (Phase 3 prep)

| File | What |
|---|---|
| `tools/make_markers.py` | Generates the markers, big 1–8 and small 9–16 (seeded, reproducible). Run from the repo root. |
| `markers/Memap-markers.pdf` | Print file: 8 markers, one per US Letter page, print at 100%. |
| `markers/Memap-markers-small.pdf` | Print file: small markers 9–16 (4 in), two per US Letter page, print at 100%. |
| `app/src/main/assets/markers/marker_NN.png` | The same patterns, bundled for the app's future marker tracking (printed width 0.1905 m). |

## Data on the phone

| Where | What |
|---|---|
| `files/photos/<id>/photo.jpg` | The imported photo, upright, at most 4096 px. |
| `files/photos/<id>/doc.json` | `{id, created, width, height, marks: [{id, shape, x1, y1, x2, y2, color, inches?, inches2?, note}]}` (`inches2`: a box's second dimension); coordinates in photo pixels. |
| `files/photos/<id>/thumb.jpg` | 480 px thumbnail with marks. |
| `cache/captures/` | Temporary camera output before import. |
| `cache/shared/` | Temporary file for Share. |
| `Pictures/Memap/` | Exported marked-up copies. |
| `Pictures/Memap/Originals/` | Unmarked camera originals. |
| `files/scans/<id>/scan.json` | `{id, name, created, pins: [{id, x, y, z, color, inches?, note, t}], photos: [{photoId, pose[7], intrinsics[6], rotation, t}], markers: [{number, pose[7], t}], sightings, clockStartNs, driftCm, loops, markerLinks, …}` (`loops` -1 = not refined; `driftCm` = largest correction); world coordinates in metres, Y up (ARCore). |
| `files/scans/<id>/points.bin` | Point count (int) then x, y, z floats (big-endian, `DataOutputStream`). |
| `files/scans/<id>/depth/d_NNNNN.depth`, `depth/frames.bin`, `points.fused.bin`, `colors.fused.bin` | Every depth frame (`DepthImage`) with pose + time (8 floats each; drift-corrected, raw copy `frames.raw.bin`); the fused points and their colours. |
| `files/scans/<id>/hits.bin`, `keyframes/kf_NNNN.depth`, `*.full.bin` | Frames that measured each point (bytes); raw depth + confidence per keyframe (`DepthImage`); the uncleaned points, colours, times and hits. |
| `files/scans/<id>/keyframes/kf_NNNN.jpg`, `keyframes.json` | Keyframes (sensor orientation, JPEG 90) and their pose, intrinsics, size, time, sharpness. |
| `files/scan_groups.json` | Scan groups: id, name, colour. |
| `files/scans/<id>/transforms.json`, `init.ply`, `splat/frames/` | Splat training inputs (written when training starts: `transforms.json` points at the colour-matched keyframe copies in `splat/frames/`; `init.ply` and `splat/frames/` are deleted when it finishes). |
| `files/scans/<id>/splat/` | `status.json` (state, step, splats, time, checkpoint step, crashes in a row), `checkpoint.ply` while training, `crash.txt` (last trainer panic message, if any), `splats.ply` when done (standard 3DGS PLY, SH degree 1). |
| `files/splat_queue.json` | Scan ids waiting for splat training, in order. |
| Shared preferences `splats` | `charging`: train only while charging. |
| `files/scans/<id>/colors.bin` | Count (int) then one ARGB int per point, 0 = no colour. Missing in scans made before colours. |
| Shared preferences `editor` | Last-used colour (`color`) and pin colour (`pinColor`). |

## Build and config

| File | Purpose |
|---|---|
| `.github/workflows/build.yml` | On every push: build the splat trainer (Rust, cargo-ndk, cached), run unit tests, build the debug APK (kept as a run artifact). A manual run with `release` ticked also publishes it to Releases as `build-<run number>`; manual runs also build Memap Desktop on macOS (arm64) and Windows (`desktop` job on macos-latest and windows-latest: cargo-built trainer + jpackage) and attach it to that release. Pushes check that `desktop/` builds and passes its tests. On failure, the error lines become an annotation: read them with `gh api repos/thriple/sign-mapper/check-runs/<id>/annotations`. |
| `app/build.gradle.kts` | App config: package `com.signmapper.app`, minSdk 29, versionCode = GitHub run number, signing with `debug.keystore`. |
| `gradle/libs.versions.toml` | Dependency versions. |
| `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradle/wrapper/` | Gradle setup (CI installs Gradle 9.3.1; no wrapper jar needed). |
| `debug.keystore` | Throwaway signing key, committed on purpose (see DECISIONS.md). |
| `app/src/main/AndroidManifest.xml` | One activity (handles rotation itself, no restart), FileProvider `${applicationId}.files`, CAMERA permission, ARCore marked optional. |
| `app/src/main/res/xml/file_paths.xml` | Folders the FileProvider may share. |
| `app/src/main/res/drawable-nodpi/ic_launcher_art.png`, `drawable/ic_launcher_background.xml`, `mipmap-anydpi-v26/ic_launcher.xml` | App icon (adaptive: artwork over a navy background). |

