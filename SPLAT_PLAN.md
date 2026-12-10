# Plan: Gaussian splats for scans

_Approved by the user 2026-12-10. Status per step is at the bottom._

## Goal

Recognisable 3D views of scanned rooms: photographic detail that points, discs or a mesh from the
phone's coarse depth can't give. Gaussian splats get that detail by training against the camera
frames. Typical use is 2–3 rooms per job, processed later, one at a time.

## Steps (as agreed)

1. **Record keyframes during scans.** About two sharp camera frames a second, each with the camera
   pose and intrinsics (ARCore already knows both). Include them in the raw export so splat training
   can be tried on real data before anything ships.
2. **Queue scans for splat training, later and one at a time** (e.g. while charging). Start from the
   scan's coloured points (already a rough, untrained splat), train in chunks that save as they go, so
   a scan gets sharper the longer it sits in the queue. Cap the blob count (e.g. ~300k) so results stay
   smooth to view on phones and small to share.
3. **Splat viewer** in the app and in the shared HTML file (sorted back-to-front, re-sorted in the
   background only when the view moves enough).

Interim, optional: a "stipple" 3D view (each point as ~24 tiny dots on its local surface), prototyped
on the user's scans 4 and 5; it looks finer than squares or discs but can't add photo detail.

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

**Plan for step 2: Brush running the PocketGS recipe**: our keyframes and points as they are, a disc-shaped start, 500 steps with growth off, capped splats. Stock Brush settings stay available for comparison on the same scan.

## Status
- Step 1: built (build 18+). On build 19 it worked (37 MB zip) but lagged the camera view. Build 20: candidates on every 6th frame, sparse sharpness grid (every 12th pixel), raw plane copies on the render thread and NV21/JPEG conversion in the background. Next: the user scans a room and exports the raw zip; check the frames are sharp and the poses line up (project points into frames), then try Brush on it.
- Scan 7 (build 19, 96 keyframes in 183 s, 1920×1080): projecting the coloured points into the keyframes with `transforms.json` lines up (drill, couch, monitor, bag land on themselves), so poses and intrinsics are right. Sharpness ranged 318–4217 (median 1432); the blurriest kept frames show motion smear. Next build adds a motion gate: the turn rate from ARCore's pose (gyro-fused) × exposure time × focal length predicts smear in pixels, and candidates over 6 px are skipped before scoring.
- Scan 8 (build 21, 61 keyframes in 161 s): no lag, sharpness 745–4193 (median 1350), so the motion gate removed the blurry tail; points project onto the frames. Frames are sparse (median 2.5 s apart).
- Step 2: not started. **The user chose on-phone training only** (no desktop/laptop step): bundle Brush (cargo-ndk) in the app, with Cross3DGS as the fallback.
- Step 3: not started.
