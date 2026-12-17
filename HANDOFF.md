# Handoff

_Last updated: 2026-12-14_

## Where we are

- **The app is called Memap** (package ID unchanged). Latest build: **174** (the phone also aligns the keyframes' photos before training; 171: Memap Desktop aligns the keyframes' photos with each other before training; 170: Outdoor far fill (fuzzy layer) and sky sphere; 167: Outdoor fuses like Indoor: 3 cm cells, nearby unsure depth; Memap Desktop splat limit slider, Cancel resets, asks before making a view again (160); 12 MP stills toggle under New AR scan, camera test removed in 157; camera test for 12 MP stills in 153; keyframes aligned by photo edges for splats; unsure depth fills dark surfaces in fusion; temperature on the scan screen, screen stays on; cools down to 30 fps sooner; confidence heatmap on points, unsure-spot triangles; plan view without stripes; marker feedback and 1 cm re-centre, depth points off the render thread; 30 fps when the phone is warm, smoother long scans; Indoor / Outdoor / Flat at New AR scan, outdoor depth to 8 m; perf.csv speed and heat log in the scan zip; refine copes with sparse depth in tight spaces; 60 fps recording, smarter Turn slower, depth by motion; refine on all cores, viewer opens while refining; refine when finished (SLAM), same-group marker linking; Memap Desktop for Mac and Windows attached; photos in the scan zip from 95; marker error correction in 93, small markers in 90, Start button in 87; Flat Surface mode in 81, cleaner points and depth fusion in 83; Clear haze slider in 75; faster New Scan and unused Turso libraries dropped in 70; plane fill turned off in 67; UI refinements in 52, denser splat start in 54, drift correction and blank-surface fill in 61; splats since 36, training time and cropping since 39, training crash protection since 42, HTML splats and linked splats since 47). The home screen shows the build number.
- **Mode 1 (photo markup)**: in daily use on the user's Pixel 6 Pro.
- **Mode 2 (AR mapping)**: in use and tested on build 12. Tested and working: coloured points, plan and 3D viewer, trim, photo badges, markers, groups, HTML share, zip export, Save to Downloads. Still untested: two rooms lined up with "Linked".
- **Phase 4 (Gaussian splats)**: one plan to one release, in `SPLAT_PLAN.md`. Step 1 (keyframe recording) is built and checked on real data (scan 7). Build 21's motion-blur gate is tested on scan 8: no lag, frame counter climbs, no blurry frames. Sparse scans (close-ups) now start from at least 50k split splats (scan 18 test, DECISIONS.md); ask the user to redo the fountain and compare.
- Work is on branch `claude/intelligent-wright-4596xi` (earlier: `claude/practical-wright-kh3c6r`); the workflow builds every branch.

## Start here next session

**Photo alignment** (build 171 desktop, 174 phone, DECISIONS.md 2026-12-16 "Photo alignment of keyframes"): `geo/PhotoAlign.kt` solves every keyframe's pose plus a shared focal scale and image centre so matched features agree between photos (the tree splat's ghosting). Measured with independent SIFT matches: tree 4.9 -> 0.8 px median, building 8.2 -> 0.8 px. Next: the user retrains the tree (and others) on the desktop and compares with the ghosted splat. Untested on the phone: how much longer "preparing" takes (20-50 s on a 4-core desktop CPU) and memory on large scans. Open: lens distortion (the focal scale of about 0.963 on every scan may be uncorrected barrel distortion).

**Far fill and sky sphere** (build 170, DECISIONS.md 2026-12-16 "Fuzzy layer and sky sphere"): Outdoor scans get points.fuzzy.bin / colors.fuzzy.bin (coarse far fill, alpha 0x80 colours) and sky.jpg after fusion; `geo/Far.kt`. Checked on the emplacement, boulders, trees and building zips locally (renders from keyframe viewpoints match the photos) and the HTML page in headless Chromium. Untested on the phone: how long finishing takes, the Points view frame rate with the sky, the Splats view sky shader. Ask the user to scan outdoors and judge the back of the scene and the sky.

**12 MP stills toggle** (build 157, DECISIONS.md 2026-12-16 "12 MP stills toggle"): switch under New AR scan; `ar/StillCamera.kt` runs shared-camera ARCore with a full-size JPEG output and keeps one still every ~2 s; `geo/Stills.kt` makes them follow the refined keyframes; Memap Desktop trains on them. Next: the user runs a 2–3 minute scan with it on and sends the zip. Check: the status line (did the camera accept 1080p CPU images with the JPEG output?), perf.csv (fps, heat, `stills`, `stills_without_pose`), keyframe size in keyframes.json, and still intrinsics by projecting the points into a few stills. Then a desktop training run with and without stills.

**Keyframe edge alignment** (build 150+, DECISIONS.md 2026-12-16): before splat training, keyframes are nudged so photo edges agree with neighbours, gated by confidence. Checked on held-out keyframe pairs of scans 15-17 (median 2.2-3.3 -> 2.0-2.9 px). Untested on the phone: how long "preparing" takes, and whether splats are sharper (train a scan with this build and compare with an older splat).

**Unsure depth in fusion** (build 147+, DECISIONS.md 2026-12-16, desk scan 17): indoors, fusion uses unsure depth within 2 m at weight 0.35 (dark monitor fills in). Edges in refine were tried and left out (no gain on scans 15-17); pose refinement in splat training researched, not started (needs camera gradients in the trainer). Ask: does the monitor/desk look fuller, any new false surfaces?

**Confidence heatmap + triangles** (build 137+, DECISIONS.md 2026-12-16): geo/ConfidenceGrid.kt. Thresholds from replays (scratchpad tool replay.py, not in the repo). Untested on the phone: check triangle count and that points colour sensibly.

**Markers and hitches** (build 129+, DECISIONS.md 2026-12-16): markers re-centre from 1 cm, ✓ while read, hints when ignored; depth points on a worker thread. Plan "skew" on desk scans was stripes from 3 cm points on 3 cm cells; plan now spreads each point over 4 cells (build 132+).

**Scan kind** (build 122+, DECISIONS.md 2026-12-15): Indoor / Outdoor / Flat under New AR scan; Outdoor trusts depth to 8 m. Tested by reprocessing the user's scan 12 (building exterior), not yet on the phone.

**Speed log result** (scan 12): heat headroom 0.69 -> 0.86 over 140 s; app work spikes 50-125 ms most windows. Fixed in build 125+ (cloud copy off the render thread, keyframe buffers reused, 30 fps once warm; DECISIONS.md). Untested on the phone: check perf.csv's new depth/keyframe/cloud columns in the user's next zip.

**Camera lag after ~100 frames** (user, Dec 15): not found in the app's code; build 119+ writes `perf.csv` (5 s lines: update/work ms, stalls, thermal, memory, markers) into the scan zip. Next: read it from the user's next zip; if thermal climbs, drop to 30 fps when hot; if ARCore's update time climbs with markers, that's ARCore.

**Sparse depth** (build 115+, DECISIONS.md 2026-12-15): the user's corner scan (Dec 15, ~40 in aisle, markers 3, 9–12) had little sure depth, so ICP now uses every pixel on sparse views and picture loops look around for depth. The zip was in this session's uploads; markers there agree (spread ≤ 1.7 cm after refining).

**Faster recording** (build 112+, DECISIONS.md "Faster recording"): 60 fps camera mode where offered with depth (status line says "Tracking · 60 fps"), "Turn slower" only after a second without a sharp frame, depth frames every quarter second when moving. Untested on the phone. Ask: does the status line show 60 fps on the Pixel 6 Pro, how often does "Turn slower" appear at a normal pace, any lag or heat, are splats still sharp.

**Refine when finished (SLAM)** (build 106+, DECISIONS.md "Refine when finished"): on Done the phone re-solves the camera path (ARCore motion + ICP + loop closures from keyframe pictures and nearby views + markers) before cleaning and fusion; splat training pauses meanwhile. Memap Desktop runs it again with thorough settings before training. Markers now link scans only within the same group. Checked here on scan 11 only (no loop in it; 5° injected drift recovered; 4.8 s on the JVM). Untested on the phone. User (build 106): Plan and Points took much longer to show after Done; build 109 runs the refine on all cores and opens the viewer straight away ("Refining…", view-only until done). Ask: how long until "Refining…" goes away, what View options says ("links to places seen again", "moved up to"), whether walls seen twice in a tight space now line up, and for a raw zip of a scan that loops a room or turns in a small space (it keeps `depth/frames.raw.bin` and `keyframes.raw.json`, so before/after can be compared here). Not built: live correction while scanning, and the "turn slower" check from the gyro (the app already warns on blurred frames).

**Memap Desktop new window** (2026-12-17, DECISIONS.md "Memap Desktop: the new window"): the mockup is now the real app (`native/memap-desktop-gui`, started by the jpackage app). Checked here end to end on scan 11 with a software GPU: prepare from the zip, Generate splats with the live view, viewing, cameras and keyframes, playback, Train more, MP4 export. Not tried on Mac/Windows yet. Ask: does it open (Mac may show a second Dock icon for the window), how smooth is the view on the M4 / RTX 3050, does Export video play everywhere. Not built: the tool bar's edit tools.

**Memap Desktop Train more** (2026-12-17, DECISIONS.md "Memap Desktop: Train more"): views trained on the desktop keep a `project/` folder; "Train more…" resumes the splats for more steps (with or without new splats) and remakes the view in place. Checked with a stand-in trainer only. Ask: does a Train more run on the RTX 3050 / M4 start from the old splats (no reset to blobs) and look sharper.

**Memap Desktop** (`desktop/`, 2026-12-14, DECISIONS.md): Mac and Windows app that turns a phone scan zip into the shared 3D view, training new splats on the computer's GPU. Built and tested here on scan 11 (with the phone's splats and a stand-in trainer; no GPU in the container); CI builds the Mac (macos-latest; macos-14 is refused for this repo) and Windows packages, but the real trainer has not run on a GPU yet. Ask the user: does it open on the Mac Mini M4 and the RTX 3050 PC, how long Quick/Good/Best take, do the splats look sharper than the phone's, and do photos show (needs a zip saved from build 95+). If the Mac build is refused as "damaged", the fix is `xattr -dr com.apple.quarantine "/Applications/Memap Desktop.app"`.

**Phase 4 plan: `SPLAT_PLAN.md`.** Stages 1–4 are released (training on the phone works: 2 min 29 s on build 34; the in-app Splats view, colour-matched keyframes and fixed focus are new in this release and untested on the phone). Ask the user: does the Splats chip show the room, how smooth is it, do pins/photos line up on top; get the export zip of a new scan made on this release (it includes `splats.ply`). Build 39 crashed on a long training run (user, no details yet); build 40+ catches trainer panics, stops crash loops and records `splat/crash.txt` (DECISIONS.md). Ask for the status line text after a failed long run and the splat count it reached. Build 39 added a training-time choice (2½–60 min) and splat cropping (DECISIONS.md); ask whether a long run looks sharper on the phone and how far the time estimate is off. Stage 5 (splats in the shared HTML file) is released in build 47, not yet tried on the phone. Linked scans' splats are built too (untested with real linked rooms; the user's linked-rooms test is still pending). Next: stage 6 checks and tuning on a new scan.

- Pushes no longer publish releases; a manual workflow run with "release" does: `gh api -X POST repos/thriple/sign-mapper/actions/workflows/build.yml/dispatches -f ref=<branch> -F 'inputs[release]=true'`. The user prefers normal releases over test APKs from the Actions page.
- Shader check here: `assets/splat/` shaders run in headless Chromium (WebGL2 via SwiftShader); the scratch test page loaded a `splats.ply` and a `transforms.json` and rendered from a keyframe pose.
- Scan 8 (build 21) is the test scan: keyframes OK (61 in 161 s, sharpness 745–4193, points project onto frames). The user's zip was in this session's uploads; ask for it again if a new session needs it.
- Brush for reading: `git clone --depth 1 https://github.com/ArthurBrussee/brush` (commit d43bd1e). Its C interface is `apps/brush-c/src/lib.rs`; config in `crates/brush-train/src/config.rs`; init PLY with scale/rotation/opacity is read by `crates/brush-serde/src/import.rs`.
- arxiv.org is allowed in the Default environment (PocketGS paper read in full; notes in SPLAT_PLAN).
- 3D view pans with two fingers (one finger rotates); built on CI, not yet tried on the phone.
- Linked-rooms test is still pending from the user.

- **Blank-surface fill from ARCore planes**: turned off 2026-12-11 (false surfaces, user's Front of Shop scan). Next idea: monocular depth on keyframes for the splat start (research in chat, DECISIONS.md). Old note: ask whether plain walls and ceilings now show up in points and splats, and whether anything wrong appears (points through doorways or windows, a second layer behind furniture).
- **Drift correction with markers** (build 61, untested): test by seeing a marker for 2–3 s at the start of a scan, walking a loop, and looking at it again before Done; the View options sheet then says how much was corrected. Ask for the raw zip (it now has `times.bin` and the uncorrected `points.raw.bin`) to compare before/after walls.
- **Clear haze slider** (2026-12-11, untested on the phone): View options, under the splat controls; off by default. Ask which level looks best on real scans, whether it ever hides real surfaces, and how long the first opening takes (scoring runs once per scan). If a level is clearly best, consider making it the default or applying it to the HTML export and points.
- **UI refinement plan** in `UI_PLAN.md`: all 8 items built (2026-12-10, user said "continue with the UI plan"); untested on the phone. Ask: does the Plan | Points | Splats switch and the options sheet feel right, are the Home thumbnails upright, is "min left" close.

- **Marker error correction** (build 93+, DECISIONS.md 2026-12-14): untested on the phone. Ask: are markers still found as easily (the view gate could be too strict), any print-size warnings, do linked rooms line up better with two markers per doorway.
- **Small markers 9–16** (4 in, `markers/Memap-markers-small.pdf`, build 90+, DECISIONS.md 2026-12-14). Untested: ask whether they're found reliably and how close the user has to get.
- **Start button** before recording (build 87+, DECISIONS.md 2026-12-14). Untested on the phone.

### User feedback 2026-12-13 (build 75)
- No more training crashes since build 40's hardening (no `crash.txt` to look at yet).
- Clear haze: no problems even at level 5 (the strongest); the user wants it stronger. Level 5 already hides splats seen through by any one frame; a stronger setting would need a smaller margin (desktop test: one frame at 8 cm changed little) or another rule. Ask which they mean, and whether level 5 should be the default.
- Drift correction: seems to work.
- UI plan items (switch, options sheet, thumbnails, "min left"): all good.
- Shared HTML with splats: works, sent to an Android phone and an iPhone.
- Still open: linked rooms, redoing the fountain scan.
- **Flat Surface mode released for testing** (View options → Flat surfaces, DECISIONS.md 2026-12-13). Ask: are the right walls found on a simple room, does Redo with it on give cleaner walls, what's wrong on cluttered rooms.
- **Cleaner points** (build 83+, DECISIONS.md 2026-12-13): averaging, sightings, see-through clearing on finishing a scan. Untested on the phone. Ask for a raw zip of a new scan: it has `points.full.bin` (before) and `points.bin` (after), `hits.bin` and the keyframe depth files, so the effect can be checked here. Depth fusion (TSDF) built too (build 83+, switch in View options, DECISIONS.md 2026-12-13). Scan 11 (desk): user says points and splats are a lot cleaner; fused points 4× flatter, 80% coverage (DECISIONS.md 2026-12-14). Still to ask: how long the first opening after Done takes; a simple room for Flat Surface mode.

## History and older checklists

1. After each push, check the build: `gh api "repos/thriple/sign-mapper/commits/<branch>/check-runs" --jq '.check_runs[] | {status, conclusion}'` and `gh api repos/thriple/sign-mapper/releases --jq '.[0].tag_name'`. Run logs can't be read from the container; ask the user for the red `e:` lines if a build fails.
2. User installs from `https://github.com/thriple/sign-mapper/releases/latest` and tests mode 1 on the Pixel 6 Pro. Things to check:
   - voice entry offline (airplane mode) and how Google formats spoken fractions;
   - drawing precision with a finger, label sizes on real photos, colours in sunlight;
   - save/share output; reopening and editing.
3. User tests mode 2 on the phone. Things to check:
   - ARCore starts (permission, "Google Play Services for AR" present); tracking status and point count rise while walking.
   - Pin lands where the crosshair points; labels track the pins; voice entry on pins.
   - Shutter photo is upright and sharp enough; editor opens; Back returns to a tracking scan.
   - Plan view shows walls recognisably; 3D view orientation; photo markers face the right way (the pose maths in `facing()` and the depth back-projection in `ArRenderer.collectDepth()` are unverified).
   - Performance with many points (cap 400k; drawing in 3D samples 60k).
4. Phase 3 (marker tracking) is written: markers are recognised in live scans, saved, drawn in the viewer, and scans sharing a marker can be shown together ("Linked"). **Untested on the phone.** Check: markers are found at about arm's length; "Linked" puts neighbouring rooms in the right place and facing; whether ARCore rejected any pattern (a rejected one is never "found").

5. Build 10+ (user feedback after first AR test): editor top bar no longer covered by a zoomed photo; camera badges for photos; camera-coloured points in 3D (`ColorSampler` in `ArRenderer.kt`, `colors.bin`); plan auto-straightened (`wallAngle`) with two-finger twist; plan zoom ignores stray far points. **Untested on the phone**: check colours line up with the real objects (if they look shifted or mirrored, the image-intrinsics projection in `ColorSampler` is the place to look), the plan straightening on a real room, and 3D frame rate in colour mode.

6. Build 11+: **Trim** toggle in the viewer (`geo/Trim.kt`), sharper smoothed plan, **Export** zip (Share icon in the viewer). The user plans to send exported scans from build 9 (no colours yet; the PLY is grey). Use them to tune `Trim.keep` (cell 0.25 m, minCount 4, minShare 0.15) and check plan straightening.

7. Build 12+: user's office scans (build 9, no colours) analysed: feature points reached 100 m away (trim removes them), and walls blurred by depth streaks. Plan now shades by stacked count; capture rejects flying depth pixels (untested on the phone); straightening uses the smallest turn. Scratch analysis scripts were not kept in the repo.

8. Build 13+: **scan groups** (long-press to select, Group / Ungroup / Delete, coloured headers) and **Share 3D view** (one HTML file, `export/HtmlExport.kt` + `assets/viewer/viewer.html`). The viewer was checked in headless Chromium with the user's office scan (3D, colours/height, top view, phone size, no errors). Not yet tested: on the phone, and opening the HTML on an iPhone/Mac (Quick Look likely won't run it; Safari should). Local tests now also cover `export/` (add it to the scratch JVM project's source folders).

9. User tested build 12: fewer streaks, colours line up, straightened trimmed plan, photo badges, markers recognised: all good. Linked rooms not yet seen. Build 14: Back from the viewer returns to the Scans tab (home tab state lives in `App()`), and the viewer keeps Plan/3D, Linked, Trim and colour choices after opening a photo (`rememberSaveableStateHolder`). Next big step under discussion: keyframe recording, then a TSDF mesh (and later on-device splats).

10. **Phase 4, Gaussian splats, approved**: see `SPLAT_PLAN.md` (plan, research, status). Step 1 (keyframes) built in build 18. The user's scan 6 export had no keyframes, most likely made on an older build (no way to tell then); the home screen now shows the build number (build 19+). Build 19 recorded keyframes (37 MB zip) but lagged; build 20 lightens the render-thread work and adds "Save to Downloads" (Download/Memap) for exports. Scan 7's keyframe zip (build 19) checked: poses and intrinsics line up with the points; some kept frames are motion-blurred, so build 21+ skips frames whose predicted smear (turn rate × exposure × focal length) is over 6 px. Next: a scan on the new build, then try Brush (SPLAT_PLAN step 2).

## Open questions for the user
- None blocking. Possible extras listed under "Ideas, not agreed" in FEATURES.md.

## Working conventions
- Follow the user's preferences: simple, minimal changes, state assumptions, verify.
- Update this file, FEATURES.md and DECISIONS.md when something changes. Add new files to INDEX.md.
