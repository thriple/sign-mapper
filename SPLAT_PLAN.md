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

## Status
- Step 1: in progress.
- Step 2: not started. Where training runs (phone vs laptop first) is still open; see "Research" below.
- Step 3: not started.
