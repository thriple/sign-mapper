# Plan: Gaussian splats for scans

_Approved by the user 2026-12-10. Status per step is at the bottom._

## Goal

Recognisable 3D views of scanned rooms: photographic detail that points, discs or a mesh from the
phone's coarse depth can't give. Gaussian splats get that detail by training against the camera
frames. Typical use is 2–3 rooms per job, processed later, one at a time.

## The plan to the release (agreed 2026-12-10)

One plan, worked through over several sessions, ending in **one release**. No stopgaps: every
stage builds part of the final feature. Work in progress is pushed to the branch; pushes build and
test but no longer publish a release (see DECISIONS.md). Keyframe recording (stage 0) is done.

**What "done" means:** on any scan with keyframes, tap **Make splats**. The scan is queued and
trained on the phone (one at a time, with progress, surviving interruptions). The viewer then gets a
**Splats** view next to Points, with pins, photos and markers on top, and the shared HTML file and
the raw export carry the splats too.

### Stage 1: Brush as a native library (container)
- Vendor the Brush crates the trainer needs into `native/brush/` at commit d43bd1e: first commit an
  untouched copy, then our cuts as separate commits (so upstream changes can be compared). Keep
  Brush's LICENSE and add a NOTICE listing what we changed.
- Cut: the app UI, CLI, web build, rerun logging, the COLMAP reader, LPIPS (29 MB of weights) and
  the benchmark crate.
- Our own crate `native/memap-splat` (Rust, JNI): `train(dataset dir, settings, progress callback,
  cancel flag)`, saving a checkpoint PLY every N steps and the final PLY. Every setting the recipe
  needs is exposed (steps, growth on/off and window, splat cap, image size, SH degree, learning rates).
- Verify here: build for Linux, install Mesa's software Vulkan (lavapipe) and train on scan 8 at
  reduced size. Slow, but it proves the whole path: dataset in, splats out, cancel and resume.

### Stage 2: Starting splats and the recipe, tuned on real scans (container)
- `splat/SplatInit.kt` (pure Kotlin, unit-tested): for each point, K nearest neighbours → PCA
  normal; size across the surface = mean neighbour distance, thin along the normal; colour from the
  camera colour. Written as a standard splat PLY (`init.ply`) that Brush reads directly.
- **Not frisbees:** each splat is a soft Gaussian (fades out from its centre, no hard edge) and
  starts mostly transparent (opacity ~0.1, as standard 3DGS does), so it starts as a faint smudge,
  not a coloured disc. Training then sets each splat's colour, opacity, size and shape from the
  photos; the flat start only gives them the surface's direction. The frisbee test was opaque,
  hard-edged, untrained discs.
- Our seed is coarser than PocketGS's (4 cm cells from ARCore's visual depth, ~116k points), so the
  recipe likely needs limited growth: splats split where photos show finer detail, for part of the
  run, up to a cap. Decided by measurement, not guessed.
- Measuring harness (scratch, kept in `tools/`): hold out every 8th keyframe, train on the rest,
  compare renders of the held-out views with the real photos (PSNR, SSIM) and look at them.
  Tune: steps, growth, cap, opacity start, disc thickness, image size, SH degree (colour only vs.
  view-dependent shine), against stock Brush settings on the same scan.
- **Decision point A:** if the ARCore-seeded result is held back by the seed (blur or holes where
  the photos are sharp), add a PocketGS-style dense prior from the keyframes (plane-sweep stereo
  with census cost) as stage 2b. **Decision point B:** if held-out views show misalignment, add pose
  refinement. Both are skipped unless the measurements call for them.

### Stage 3: Training on the phone (CI + app)
- CI: Rust toolchain + cargo-ndk, build `libmemap_splat.so` for arm64-v8a in release mode, cached;
  the APK packs it.
- `splat/SplatQueue`: WorkManager job in a foreground service with a notification ("Scan 8 · splats
  62%"), one scan at a time. Option "only while charging". Pauses if the phone runs hot (thermal
  status) and resumes from the last checkpoint after interruption or app kill.
- Scan files: `init.ply`, `splat/checkpoint.ply`, `splats.ply` (final, standard 3DGS PLY), and
  `splats.bin` (compact form for the viewers).
- UI: **Make splats** on the scan (viewer menu and long-press selection), status on the scan row
  (queued / training % / done / failed), cancel, re-run.
- **Checkpoint (not a release):** a test APK from the Actions run page to check that Brush trains on
  the Pixel 6 Pro's Mali GPU, the riskiest unknown, which the container can't test. If it fails:
  try Brush's workarounds first, then VkSplat (public Vulkan trainer) behind the same JNI interface.

### Stage 4: Splat view in the app
- OpenGL ES 3 renderer (GLSurfaceView inside the viewer): one instanced quad per splat, the
  standard 3DGS projection of each Gaussian to a 2D ellipse, back-to-front blending.
- Sorting by depth on a background thread, re-sorted only when the view has moved enough; the last
  order keeps drawing meanwhile.
- **Splats** joins Points in the 3D view; the same controls (one finger rotates, two fingers pan and pinch-zoom); pins, photo badges and markers
  drawn on top with the same camera; tap to open/edit as now. Linked scans show their splats moved
  into place. Scans without splats offer Make splats.

### Stage 5: Splats in the shared HTML file and the export
- `viewer.html` gains a WebGL2 splat renderer with a worker sort (same approach as the app), data
  embedded in a compact form (~16–24 bytes per splat), points as the fallback where WebGL2 is
  missing. Pins, badges, markers, Top view as now.
- The raw export zip adds `splats.ply`, which opens in standard splat tools (SuperSplat etc.).
- Verify in headless Chromium here with scan 8's splats (desktop and phone sizes, no errors).

### Stage 6: Finish and release
- Phone-sized checks here; size and speed limits set (splat cap for viewing, HTML size).
- Docs updated (FEATURES, INDEX, DECISIONS, HANDOFF, README).
- Publish **one release** (manual workflow run with "release"), then the user tests.

**Sessions:** roughly one per stage (1 and 2 may share one); stage 2b or a GPU fallback would add
one or two. HANDOFF.md tracks the current stage.

### Earlier step list (superseded by the stages above)
1. Record keyframes (done, now stage 0). 2. Queue training, seeded from the coloured points, capped
(now stages 1–3). 3. Splat viewer in the app and HTML (now stages 4–5). The interim "stipple" view
is dropped: no stopgaps.

## What the user decided along the way
- Splats over mesh or discs: "the flexibility of splats is really what we need"; discs are too chunky.
- Processing doesn't need to be immediate or concurrent; a queue run later is fine.
- A scene means ~100k–1M blobs; viewing cost is handled by the GPU; training is the heavy part.

## Research (2026-12-10) and what it means for us

**Training on a phone is now practical.**
- [PocketGS](https://arxiv.org/abs/2601.17354): about 4 min per scene on an iPhone 15, under 3 GB of memory. It starts from ARKit/ARCore poses, the same as ours, refines them, and seeds Gaussians from a dense point cloud.
- [Cross3DGS](https://arxiv.org/pdf/2611.22240): a Vulkan trainer reported to run full-quality training (30k steps, 1M Gaussians) on Android phones. It says VkSplat and Brush fail on some mobile GPUs.
- [Brush](https://github.com/ArthurBrussee/brush): open source (Apache 2.0), Rust + wgpu. It builds for Android with cargo-ndk, and a demo shows training on a Pixel 7. It reads **Nerfstudio-format** (`transforms.json` + images) and COLMAP datasets.
- *Meaning:* bundling Brush is the fastest path to on-phone training. Whether it runs on the Pixel 6 Pro's Mali GPU is unverified, and Cross3DGS is the fallback. Either way, the scan export should be a standard dataset, so the same data trains with Brush on a laptop, on the phone, or with any other trainer.

**Dataset format.**
- [Nerfstudio data conventions](https://docs.nerf.studio/quickstart/data_conventions.html): `transforms.json` with intrinsics (`fl_x`, `fl_y`, `cx`, `cy`, `w`, `h`, `camera_model`) and per frame a `file_path` and a 4×4 camera-to-world `transform_matrix` in the OpenGL convention (+X right, +Y up, looking down −Z).
- ARCore's `Camera.getPose()` uses exactly that convention for the sensor-oriented CPU image. We already use it with the image intrinsics to colour points, and the user confirmed the colours line up. So the poses go in as they are, and images are stored in sensor orientation (not rotated) so the intrinsics match without conversion.
- The coloured points go along as `points.ply`, to seed the Gaussians.

**Which frames to keep.**
- Blurry frames hurt splats. SLAM-based splat papers drop the blurriest candidates in a small neighbourhood ([Gaussian Splatting on the Move](https://arxiv.org/pdf/2403.13327)), reject frames over a blur threshold, and require enough baseline (movement) between keyframes ([Gaussian Splatting SLAM](https://arxiv.org/pdf/2312.06741)). No standard threshold exists, so we tune it on the user's scans.
- *Our rule:* look at every 3rd camera frame (the frames we already read for colours). In each half-second window, keep the sharpest one, where sharpness is the mean squared Laplacian of the brightness at reduced resolution. Save it only if it is at least half as sharp as the median of recent windows, and the phone has moved at least 10 cm or turned at least 10° since the last keyframe. Cap at 400 keyframes per scan.

**Viewing splats.**
- Web viewers (antimatter15 `splat`, GaussianSplats3D) sort splats on the CPU in a background worker and keep drawing with the last order. Mobile struggles with very large splat counts ([three.js thread](https://discourse.threejs.org/t/3d-gaussian-splatting-in-three-js/57858)), hence the cap.
- SuperSplat moved to a WebGPU GPU sort with a per-device splat budget ([PlayCanvas blog](https://blog.playcanvas.com/new-in-supersplat-webgpu-and-streaming-bring-huge-performance-wins)). SPZ is the compact file format.
- *Meaning:* step 3 uses a WebGL viewer with a worker sort and a capped count first, and WebGPU later if needed.

## Step 1 design: keyframes

- **Capture:** ARCore CPU image (the largest config, ~1920×1080), sensor orientation, JPEG quality 90. About 0.3–0.6 MB each, so 400 frames is roughly 120–240 MB per scan at most.
- **Pose:** `camera.pose` (tx, ty, tz, qx, qy, qz, qw). **Intrinsics:** `camera.imageIntrinsics`, scaled to the image size.
- **Storage:** `files/scans/<id>/keyframes/kf_0000.jpg` …, listed in `keyframes.json` (file, pose, intrinsics, size, timestamp, sharpness).
- **Export:** the raw zip adds `keyframes/` and a Nerfstudio `transforms.json`, which `export/Transforms.kt` builds and unit-tests. Together with `points.ply`, the zip can be opened directly by Brush and Nerfstudio.
- Depth images per keyframe are **not** saved yet. The coloured points already carry the depth information for seeding; add them later if depth supervision turns out to help.

## Engine (2026-12-10 recheck)
- PocketGS is the most efficient method found (500 iterations, ~4 min on a phone, starting from AR poses and a point cloud like ours), but no code is published.
- Cross3DGS: reported faster than Brush on mobile, but no public code was found. VkSplat (Vulkan compute trainer) has public code; Android support unknown.
- Brush: open source and builds for Android today, but slower (WebGPU layer) and untested on Mali.
- Proposed: Brush first, run PocketGS-style (seed from our points, few steps, capped splats, reduced image size); VkSplat as the fallback. **The user chose Brush** (stripped down; see DECISIONS.md).

## PocketGS, read in full (2026-12-10) and what carries over
Paper: arXiv 2601.17354v3. iPhone 15, Swift + Metal, ~50 frames per scene, ARKit poses. No code.
- **Frame selection**: displacement gate, sharpness from luma differences on a sparse grid, sharpest of an 8-frame (0.25 s) window. *Ours already matches this.*
- **Pose refinement (global BA)**: ORB features, LM with Schur complement on the GPU, 3 rounds of re-triangulate and filter. Ablation: smallest gain (PSNR 23.67 → 23.45, SSIM 0.791 → 0.752). *Skip for now*: a large build, and our point-to-frame projections already line up.
- **Dense prior (MVS)**: plane sweep, census cost, SGM, one reference frame. Ablation: the biggest gain, but measured against ARKit's sparse feature points (PSNR 21.07 → 23.67). *We already have a dense prior* from ARCore depth (scan 8: 116k points; PocketGS ends with ~170k Gaussians). Revisit (keyframe depth images, finer cells) only if training shows holes.
- **Disc-shaped start**: normal from PCA of K nearest neighbours, scale = mean neighbour distance, thin along the normal. Ablation: PSNR 22.49 → 23.67 and 25% less time. *Cheap for us*: compute in Kotlin and write a full splat PLY (Brush reads position, scale, rotation, opacity, colour).
- **Training**: 500 iterations, no densification. Brush's defaults are 30,000 steps with growth until 15,000; we set ours through the C interface (a small patch adds the growth settings).
- **Renderer**: Metal fragment shaders using Apple's tile memory. *Doesn't carry over*; Brush's compute-shader rasterizer is its counterpart on any GPU.
- Results: 255 s end to end on MobileScan (prior building included), peak memory 2.2 GB training / 1.5 GB prior.

**Recipe:** Brush with PocketGS's ideas: our keyframes and points, a soft disc-shaped start, a short run (~500 steps) with growth only if measurements need it, capped splats. Stock Brush settings stay available for comparison. Details in the stages above.

## Status
- **Stage 1 done (2026-12-10):** Brush vendored and cut down (`native/`), `memap-splat` crate with JNI, CI builds it for arm64. Checked here with Mesa's software Vulkan (lavapipe) on scan 8 at 480 px: 100 steps in 53 s, held-out PSNR 14.5 → 15.0 (starting from plain points, no tuning yet), `splats.ply` 27 MB at SH degree 3; resume from a checkpoint continues the run (PSNR 15.15 at 120). Cancel is only reachable through JNI, tested in stage 3.
- **Stage 2 findings so far (scan 8, 480 px, every 8th keyframe held out, software Vulkan):**
  | Run (500 steps) | Held-out PSNR / SSIM | Splats |
  |---|---|---|
  | Brush defaults (round start from `points.ply`, growth on) | 17.31 / 0.544 | 159k |
  | Soft disc start (`SplatInit`), growth on | 17.37 / 0.545 | 159k |
  | Soft disc start, growth off | 17.21 / 0.544 | 117k |
  - Longer training doesn't help held-out views: 17.31 (500) → 17.56 (1000) → 17.27 (1500), with splats growing to 350k: it starts fitting the training frames only.
  - Frames it trained on score 20.71 / 0.676 at 500 steps (poster faces readable): the main gap is **viewpoint coverage**. Held-out frames are 20–36° turned from the nearest training frame; scan 8 has angle gaps because the blur gate skips every frame during quick turns.
  - Exposure varies ±0.2 stops between frames (median gain 0.88–1.11): small, not the main limit; per-frame gain correction kept as a later option.
  - **Decision point A (dense stereo prior): not needed** on this evidence: the start (disc, round, with or without growth) makes no difference; coverage does. **Decision point B (pose refinement): open**; trained frames show some smearing. Re-check on a scan with better coverage.
  - Recipe for now: soft disc start (no worse, and matches the user's no-frisbees request), ~500 steps, growth on with a cap. Final numbers after a better-covered scan.
  - **Capture change for stage 3:** a "Turn slower" hint in the live scan while turning skips frames for blur, so turns get covered. The user's next scan (test APK) is the tuning data.
- **Stage 3 built (2026-12-10), untested on the phone:** queue + worker + UI as planned. Phone settings (`SplatJobs.SETTINGS`): 500 steps, images up to 960 px, cap 300k splats, SH degree 1 (10.7 MB for scan 8 vs 27 MB at degree 3), checkpoint every 50 steps. The worker writes a foreground notification (media processing type on Android 15+, data sync below); if Android refuses a foreground start from the background (e.g. a charging-only run), training still runs and resumes from its checkpoint if stopped. Checked here: the phone's settings parse, and training on a folder laid out like the phone's scan folder writes `splat/splats.ply` and removes the checkpoint.
- **Stage 3 tested on the phone (build 34):** the user's Make splats run finished in 2 min 29 s on the Pixel 6 Pro, so Brush trains on its Mali GPU through Vulkan; no fallback needed.
- **Capture and input fixes (2026-12-10, user's questions):** live scans use fixed focus; keyframes are colour-matched before training (`ColorMatch`, see DECISIONS.md). Scan 8: exposure spread 0.88–1.11 → 0.97–1.01, red/blue drift fixed in all 14 frames that were over 5%, held-out PSNR 17.37 → 17.41 (500 steps, 480 px), no visible change on this scan.
- **Stage 4 built (2026-12-10):** Splats chip in the 3D view (`SplatGlView`). Checked here: loader and sort unit tests; the shaders in WebGL2 (headless Chromium, SwiftShader) render scan 8's splats from a keyframe pose to match Brush's own render of that frame (24 dB apart, mostly a few-pixel shift from the photo's off-centre lens point). Not done from the stage 4 list: linked scans' splats (needs each splat's rotation and SH turned with the link); `splats.bin` dropped, the PLY is read directly. Untested on the phone: frame rate with 300k splats, and the GL view under the Compose overlays.
- **Released with stages 1–4 as build 36** at the user's request (DECISIONS.md); stage 5 (HTML) and linked splats come in a later release.
- **After build 36 (user feedback):** training time choice (2½–60 min, steps from measured phone speed) and splat cropping (trimmed points as the seed; Trimmed chip crops splats to cubes holding kept points). See DECISIONS.md for the numbers.
- **Long-run crash (build 39):** the user's long training run crashed the app. Hardened in the next build (panic catch, crash-loop guard, `crash.txt`, leaner viewer loading); the cause is still to be found from the status line or `crash.txt`. If it's GPU memory, lower `max-splats` for long runs.
- **Stage 5 built (2026-12-10):** splats in the shared HTML file (`SplatPack`, `HtmlExport`, `viewer.html`); details in DECISIONS.md. The raw export zip already carried `splats.ply` (stage 3). Linked scans' splats done too (app and page). The page throttles its sort instead of using a worker (DECISIONS.md).
- Local test recipe: `apt-get install -y mesa-vulkan-drivers`, `cargo build --release -p memap-splat` in `native/` (first build ~13 min), then `native/target/release/memap-splat-train <unzipped scan export> <out dir> <settings.json>`.
- Step 1: built (build 18+). On build 19 it worked (37 MB zip) but lagged the camera view. Build 20: candidates on every 6th frame, sparse sharpness grid (every 12th pixel), raw plane copies on the render thread and NV21/JPEG conversion in the background. Next: the user scans a room and exports the raw zip; check the frames are sharp and the poses line up (project points into frames), then try Brush on it.
- Scan 7 (build 19, 96 keyframes in 183 s, 1920×1080): projecting the coloured points into the keyframes with `transforms.json` lines up (drill, couch, monitor, bag land on themselves), so poses and intrinsics are right. Sharpness ranged 318–4217 (median 1432); the blurriest kept frames show motion smear. Next build adds a motion gate: the turn rate from ARCore's pose (gyro-fused) × exposure time × focal length predicts smear in pixels, and candidates over 6 px are skipped before scoring.
- Scan 8 (build 21, 61 keyframes in 161 s): no lag, sharpness 745–4193 (median 1350), so the motion gate removed the blurry tail; points project onto the frames. Frames are sparse (median 2.5 s apart).
- Step 2: not started. **The user chose on-phone training only** (no desktop/laptop step): bundle Brush (cargo-ndk) in the app, with Cross3DGS as the fallback.
- Step 3: not started.
