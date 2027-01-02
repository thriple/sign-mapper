# Features

Status: **built** = code written; **verified** = tested on the phone; **planned** = not started.
Phase 1 compiles and its unit tests pass in CI; nothing has been verified on a phone yet (see HANDOFF.md).

## Phase 1: Mode 1, photo measurement (built)

### Photos
- [x] Take a photo with the phone's camera app (full resolution); the original is also saved to `Pictures/Memap/Originals`.
- [x] Pick a photo from the gallery (Android photo picker, no permissions).
- [x] "Next photo" button in the editor goes straight to the camera for the next angle or closeup.
- [x] Photo list on the home screen with marked-up thumbnails; tap to reopen and edit, long-press to delete.

### Marking
- [x] Tools: **Move**, **Line** (with end ticks), **Box**, **Text**.
- [x] Drag to draw; drag handles to adjust line ends and box corners; drag a mark to move it.
- [x] Pinch to zoom, two-finger pan; one-finger pan with the Move tool.
- [x] When the value panel or keyboard opens, the photo pans so the selected mark and its label stay visible.
- [x] 8 high-contrast colour presets; each mark keeps its own colour; the last colour is remembered.
- [x] Labels and lines get a black or white outline (whichever contrasts) so they read on busy backgrounds.
- [x] Label sizes scale with the photo, so they look the same on any resolution.
- [ ] Labels stay apart (built 2026-12-22, untested on the phone): zoomed in, labels and lines keep their size on screen; crowded labels move, shrink a little and get a leader line to their mark; notes wrap. Old photos too (thumbnails redrawn once).
- [ ] Share as a zoomable web page (built 2026-12-22, untested on the phone): Share › Web page; anyone can pinch-zoom it and the labels stay apart.
- [ ] Photo names (built 2026-12-22, untested on the phone): tap the editor's title to name a photo; shown on the home screen and used as the web page's title and file name.

### Numbers
- [x] **Speak** button: Google voice typing (works offline on Pixel), up to 5 alternatives, first one with a number wins.
- [x] Spoken fractions become decimals: "forty two and three eighths" becomes 42.375.
- [x] Mixed units: "six foot four and a half", `5'6"`, "6 ft 4 1/2" all become inches (76.5").
- [x] Labels: inches with up to 3 decimals (`76.5"`) plus smaller feet-inches (`(6' 4.5")`) from 12" up.
- [x] Typed values use the same parser ("42 3/8", "5 16ths").
- [x] Boxes take two values, spoken or typed: "24 by 12 inches", "24 x 12", "2 by 3 feet" are labelled `24" x 12"` with `(2' x 1')` underneath.
- [x] Optional note under each measurement, typed or dictated.
- [x] Text notes anywhere; dictated notes convert spoken numbers ("twenty and a half inches from bumper" becomes "20.5 in from bumper"; feet become inches with feet in brackets).

### Saving
- [x] Marks are saved as you go and can be edited later.
- [x] **Save** writes a marked-up copy to `Pictures/Memap`; saving again after edits makes a new copy.
- [x] **Share** sends a marked-up copy to any app.

## Phase 2: Mode 2, AR mapping (first version built, not yet tested on the phone)
- [x] Home screen tabs: **Photos** and **Scans**; **New AR scan** button; long-press a scan to delete it.
- [x] ARCore session: tracking, horizontal and vertical planes, depth from motion (no lidar). Status line: tracking state, points, pins, photos.
- [x] Point cloud collected while walking: feature points plus confident raw-depth samples, one point per 4 cm cube, up to 400k.
- [x] Scans get automatic names ("Scan 3 · Dec 10, 2:14 PM"); tap the name in the viewer to rename.
- [x] Live pins: aim the **crosshair** and tap **Pin**; the pin panel opens for a voice/typed note, an optional measurement and a colour. Pin labels float over the camera view; tap one to edit.
- [x] **Shutter button**: grabs the AR camera frame (largest CPU image, ~1080p), saves it as a photo with its camera pose, opens it in the mode 1 editor; Back returns to the scan.
- [x] Saved scan (pins, photo poses, points) reopens in the viewer.
- [x] **Plan** view (top-down): walls and objects from the points (floor and ceiling left out), pins with labels, photo markers with the direction they faced. Pinch to zoom, drag to pan.
- [x] **3D** view: points in **camera colours** (sampled from the live feed every 3rd frame and averaged over repeated sightings; drawn as depth-sorted squares sized to their 4 cm cells) or by height (toggle). Scans made before colours show by height only. One finger rotates, two fingers pan (drag) and zoom (pinch).
- [x] Plan view **straightens itself** to the main walls, and turns with a two-finger twist. Its starting zoom ignores the farthest 2% of points (windows, reflections).
- [x] **Trim** (on by default, toggle "Trimmed / All points"): drops lone stray points and clusters not touching the main space (things seen through windows, reflections). View only; saved points are untouched.
- [x] Plan picture up to 2048 cells across (min 3 cm), drawn smoothed, **shaded by how many points stack in each cell** (walls strong, stray streaks faint or hidden).
- [x] Depth "flying pixels" (smeared samples on near/far edges, seen as streaks) are skipped while scanning.
- [x] **Share 3D view**: one HTML file (no app, no internet) that opens in any browser: the trimmed points (camera or height colours), pins with labels, markers, and photo badges that open the marked photo; a **Top view** button gives a true-scale straight-down view turned like the app's plan. Exports linked scans too when Linked is on.
- [x] Each export can be **shared** (Android share menu) or **saved to Download/Memap** (visible in the Files app).
- [x] **Export raw data** (same Share menu): a zip with `scan.json`, `points.bin`, `colors.bin` and `points.ply` (coloured point cloud for any 3D tool).
- [x] Photos show as **camera badges**: in the live AR view (tap to open the photo) and in the viewer.
- [x] Tap a pin to edit it; tap a photo marker to open the photo.
- [x] Add pins later: in 3D, **Add pin**, then tap a point.
- [x] Only tape-measured numbers are shown; no AR-estimated distances.
- [x] **Scan groups**: long-press scans to select them, then Group: name the group (or pick an existing one) and choose a colour. The list shows each group under a coloured header (tap it to rename or recolour) with a colour strip on its scans; Ungroup and Delete work on the selection.
- [ ] Move a pin after placing it (delete and re-add for now).

## Phase 3: Markers (planned)
- [x] Printable black-and-white markers: `markers/Memap-markers.pdf`, 8 markers, one per US Letter page (pattern 7.5 in wide). Made by `tools/make_markers.py`; the app's copies are in `app/src/main/assets/markers/`.
- [x] **Small markers** 9–16 (4 in, two per page, `markers/Memap-markers-small.pdf`, build 90+): same use as 1–8, found from about half a metre; the app knows each marker's size from its number (`markerWidth`).
- [x] **Marker error correction** (build 93+): only good views count (within 10 marker widths, within 50° of head-on); sightings logged twice a second and each visit averaged over its last 1.5 s; a warning when a marker looks printed at the wrong size; linked scans fit from every shared marker (turn from their positions, a disagreeing marker dropped).
- [x] Marker recognition during a live scan (ARCore Augmented Images, 7.5 in patterns): "Marker N found", orange label in the camera view, marker numbers in the status line; latest position saved with the scan.
- [x] Markers shown in the viewer (orange numbered squares, plan and 3D).
- [x] **Linked scans**: scans in the same group that share a marker (directly or through other scans; build 106+: same group only, ungrouped scans aren't linked) can be shown together in the viewer, moved into place (turn about the vertical + shift). Their pins and photos show too; photos open on tap; their pins are edited from their own scan.
- [ ] ~~**Blank surfaces filled from ARCore's planes**~~ (built 61, tuned 64, **turned off 2026-12-11**: false surfaces outdoors): where the depth image has nothing sure (plain walls, ceilings, floors), a pixel that looks onto one of ARCore's detected planes adds a point where it lands, coloured from the camera. Skipped where any depth disagrees with the plane by more than 15 cm, where the plane is seen nearly edge-on (under about 25°), and within 5 cm of a plane's outline (tuned after scan 6, where the desk plane landed on a chair).
- [x] **Refine when finished (SLAM)** (build 106+, untested on the phone): pressing Done re-solves the camera path in a pose graph over heading and position (ARCore's gravity kept): ARCore's motion between neighbouring views (trusted less when the phone turned fast), ICP between depth frames, loop closures from keyframe pictures (ORB features matched, lifted to 3D with depth, confirmed by ICP) and from views close to an earlier one (ICP), and marker visits (supplemental). Loop and marker links that disagree with the rest are dropped. Points, keyframes, depth frames, pins, photos and markers follow, before cleaning and fusion. View options shows "Refined when finished: N links to places seen again, M marker visits; moved up to X cm". Splat training pauses while it runs. From build 109 the heavy parts use every core, and the viewer opens straight away with the unrefined scan ("Refining…" under the name, view-only) and switches when it's done. Scans without depth frames (before build 83) get the marker-only correction below.
- [x] **Drift correction with markers** (2026-12-10; from build 106 only for scans without depth frames): every marker sighting is logged with its time, and every point, pin, photo and keyframe with when it was recorded. When a scan comes back to a marker it saw earlier, finishing the scan moves everything back into line (the fix grows from nothing at the start to the full measured amount at the return). The View options sheet shows "Drift corrected at markers: up to N cm". Uncorrected points and keyframes are kept (`points.raw.bin`, `keyframes.raw.json`) and go in the raw zip.

## Phase 4: Gaussian splats (in progress, see SPLAT_PLAN.md; released as one build when done)
- [x] Record keyframes (camera frame + pose + intrinsics) during scans: the sharpest frame per half second, kept if sharp enough and the phone moved 10 cm or turned 10°, skipping frames that turning would smear (gyro-fused pose × exposure), up to 400 per scan; "N frames" in the status line. The raw export includes them plus a Nerfstudio `transforms.json` (opens in Brush / Nerfstudio).
- [x] Brush trainer as a native library, stripped down (stage 1).
- [x] Soft, surface-aligned starting splats from the coloured points; recipe tuned on held-out keyframes (stage 2).
- [x] **Denser start for close-ups**: scans with few points (fewer than 50k) start from each point's patch split into up to 6 × 6 smaller splats, at least 50k in all. Scan 18 (a fountain, 1,118 points) went from a blur to visible tile grout and fountain detail in the same 500 steps.
- [x] **Make splats** (stage 3; trained scan 8-sized scans in about 2½ minutes on the Pixel 6 Pro, build 34): in the viewer (scans with keyframes) or for selected scans in the list. Trains in the background, one scan at a time, with a progress notification; status on the scan row and in the viewer (queued, %, paused, ready with time, failed); Cancel, Resume, Redo; "Only while charging"; pauses when the phone gets hot; resumes from the last checkpoint (every 50 steps) after interruptions. Splats are included in the raw export zip (`splats.ply`).
- [x] **"Turn slower"** hint in the live scan when turning has smeared every keyframe candidate for a second (build 112+; before, on any skipped frame).
- [x] **60 fps recording** (build 112+, untested): the full-size camera mode at 60 fps when the phone offers one with depth (status line "Tracking · 60 fps"); exposure is then at most 1/60 s, so about twice the turning speed stays sharp. Falls back to 30 fps.
- [x] **Depth frames follow motion** (build 112+): every half second, or every quarter second once the phone has moved 15 cm or turned 10°, so quick moves still overlap for the refine.
- [x] **Splats** view (was a chip; now the third segment of Plan | Points | Splats) once a scan's splats are trained (stage 4): OpenGL ES 3 splat renderer under the usual pins, photo badges and markers, same gestures (one finger turns, two fingers pan and zoom). With **Linked** on, linked scans that have splats show them moved into place, in the app and in the shared HTML file.
- [x] Keyframes are colour-matched before training: per-frame red/green/blue gains measured against the scan's averaged point colours even out the camera's exposure and white-balance drift.
- [x] **Training time** choice in Make splats: about 2½, 5, 10, 20, 40 or 60 minutes per scan, turned into training steps (500–30,000) at the speed of this phone's last finished run.
- [x] **Cropping splats**: training starts from the trimmed points only, and with **Trimmed** on the 3D view hides splats outside the trimmed space (a splat stays if its 25 cm cube holds kept points).
- [x] Live scans use fixed focus (no focus hunting; the same lens geometry for every keyframe).
- [x] **Start button** (build 87+): New AR Scan opens the camera and waits; a large Start in the middle begins recording (points, frames, depth, markers, pins, photos). Closing before Start leaves no empty scan behind.
- [x] **Depth fusion (TSDF)** (new scans): every depth frame (about 2 a second) is kept while scanning and, when the scan is finished, blended into 3 cm cells; the surface where they cross zero becomes the scan's points (`geo/Tsdf.kt`), coloured from the nearest captured point. View options → **Depth fusion (TSDF)** switches between fused and captured points for the views, splats made or redone, and the export. On by default when built. From build 147 indoor fusion also uses unsure depth within 2 m at a third of the weight, so dark or plain surfaces (a switched-off monitor) fill in where many frames agree.
- [x] **Keyframes aligned by edges** (build 150+, untested on the phone): before splat training, each keyframe is nudged (at most 1° and 3 cm) so the edges in its photo line up with its neighbours' (lifted with depth), only where that clearly helps on most neighbours (`geo/EdgeAlign.kt`). Sharper splats expected; points don't move. Memap Desktop does it too after refining.
- [ ] **Exposure recorded, evened out in training** (built 2026-12-17, untested on the phone): auto-exposure stays on; each keyframe and still records exposure time × ISO, the colour match then only fixes colour balance, and the trainer scales each photo by its exposure and learns a small brightness and white-balance correction per photo. Darker corners can be scanned without the splats going blotchy.
- [ ] **12 MP stills for desktop splats** (build 157, untested on the phone): a "12 MP stills" switch under New AR scan. Scans with it run at 30 fps (60 fps plus stills stopped the camera); if the camera still can't cope it carries on without stills. ARCore shares the camera; a full-size still (4080×3072 on the Pixel 6 Pro) is kept about every 2 s, the one taken while turning least, if the phone moved 5 cm or 5°. Stills follow the refined keyframes, go in the zip (~75 MB a minute) and its transforms.json, and Memap Desktop trains on them next to the keyframes (up to 4096 px). The phone still trains on 1080p keyframes.
- [x] **Cleaner points** (build 83+, new scans only): each point's position is the average of every depth sample in its 4 cm cube; when a scan is finished, points measured in only one frame (unless a keyframe's depth confirms them) and points the keyframes' depth saw through are removed (`geo/PointClean.kt`). View options says how many. The full set stays as `*.full.bin` and is in the export zip.
- [x] **Flat surfaces** (View options, per scan; first try, 2026-12-13): only walls, floor and ceiling, with points snapped flat onto them (`geo/FlatFaces.kt`). Changes the plan and Points views at once; splats made or redone afterwards train from the flat points. Openings stay open; cluttered rooms may give false or missing walls.
- [x] **Marker feedback while scanning** (built 2026-12-16, untested on the phone): ✓ on a marker's label while it's read; "move closer" / "face it more squarely" when a view is ignored; re-centres from 1 cm.
- [x] **Confidence heatmap and unsure-spot triangles while scanning** (built 2026-12-16, untested on the phone): points coloured by how much of the depth in their 20 cm cell was sure (red under 10%, yellow ~25%, green from 45%; cyan with no depth yet); mostly-unsure areas also show a few preview-only points from the unsure depth, so blank walls show red instead of nothing; hollow white point-up triangles on gaps inside the surface that stay unsure (10 nearest in view, none within ~60 dp of a nearer one). A triangle clears when enough sure depth arrives (a green outline grows and fades as it goes), and fades after 3 s of looking at it from within 1.5 m without improvement (glass, black, shiny).
- [x] **Scan kind** (built 2026-12-15, untested on the phone): Indoor / Outdoor / Flat under New AR scan, remembered. Outdoor trusts depth out to 8 m (indoor 5 m) and, since build 167, fuses like Indoor (3 cm cells, nearby unsure depth); Flat turns on Flat surfaces from the start (still changeable in View options). Memap Desktop follows the scan's kind.
- [ ] **Blur-tolerant splat training** (built 2026-12-17, untested on real hardware): per 16 px tile, the trainer compares the photo with the render and with a slightly blurred render (1.5 px) and mostly counts the better match, so blurry keyframes stop pulling surfaces soft (`blur-tolerance`, 0 = off).
- [ ] **Depth supervision** (built 2026-12-17, untested on real hardware): before training, a small depth map of the scan's own points is written per keyframe (`depths/`), and every 4th step the trainer compares the splats' depth with it (`depth-weight` 0.1, 0 = off). Aimed at floaters and fuzz on blank surfaces.
- [ ] **Dark photos brightened for photo alignment** (built 2026-12-17): only the copy used to find matching features; training sees the photos as they are.
- [ ] **Close-up scans** (2026-12-23, untested on the phone): a fourth scan kind for small things from 20 cm to 1.5 m: autofocus, keyframes every 4 cm, 1 cm points; best trained in Memap Desktop.
- [x] **Photos aligned with each other** (Memap Desktop build 171, phone build 174, untested on the phone): before training, features are matched between keyframes and every keyframe's pose, plus the focal length and image centre, is adjusted so the photos agree (`geo/PhotoAlign.kt`). Removes the double-image ("3D film without the glasses") look; the mismatch between photos drops from 5-8 px to under 1 px on the tree and building scans.
- [ ] **Points follow the photos** (built 2026-12-22, untested on the phone): after photo alignment the points, pins, photos and markers move with the cameras and the surfaces are rebuilt, so splats start on, and are checked against, points that match the photos. On the phone this happens when splats are made; older scans get it the next time.
- [ ] **Haze in front of the lens cleared** (build 279, untested on the phone): sun flare in the photos made training hang small hazy splats close to the cameras; they are removed during training unless the scan measured something there.
- [ ] **No giant spikes** (built 2026-12-22, build 284; a full run from scratch is untested): training keeps every splat under a tenth of its distance to the nearest camera; long runs grew some over 100 m.
- [ ] **Learned matching** (2026-12-20, untested on the user's computers): Memap Desktop's photo alignment adds ALIKED + LightGlue matches where ORB found few, so more photo pairs line up. GPU on Windows with CUDA 13 + cuDNN 9, else half the CPU's cores (the Mac too: CoreML was slower and failed).
- [x] **Lens distortion** (2026-12-20): photo alignment also solves the lens's radial distortion, and training uses it (sharper photo agreement toward the corners).
- [x] **Far fill and sky** (Outdoor, build 170, untested on the phone): a coarse "fuzzy" layer from farther, less sure depth where the sharp points have nothing (drawn bigger, used for splats; View options "Far fill") and a sky sphere picture behind the 3D views and the shared HTML (View options "Sky"). Memap Desktop makes both too, and its window draws the sky behind the splats (View menu "Sky"; 2026-12-18). Blown-out white sky in the photos is left transparent in training so the sky sphere shows instead of white splats (desktop, 2026-12-21).
- [x] **Clear haze** slider (View options, splat section): Off, then 1–5. Hides splats floating in space the camera saw through to a measured surface (`splat/Haze.kt`; scored once per scan in a few seconds, kept in `splat/haze.bin`). Remembered per scan. Viewer only: the shared HTML file still has every splat.
- [x] **Splats in the shared HTML file** (stage 5): "Share 3D view" includes the trained splats (cropped like the view when Trimmed is on), shown with the app's own shaders in any WebGL2 browser; a Splats/Points button switches, the top view uses points, and browsers without WebGL2 get points. Scan 8: 144k splats packed into 2.4 MB, page 4.5 MB.

## Memap Desktop (Windows, Mac; built 2026-12-14, untested on the user's computers)
- [x] Small window (`desktop/`): drop or choose a scan zip, pick Quick / Good / Best (5,000 / 15,000 / 30,000 steps, up to 300k / 600k / 1M splats, full-size 1920 px keyframes), Make 3D view, progress and time left, Cancel, Open view, Show folder. Open view / Show folder keep pointing at the last view while another run goes; pressing Make 3D view again for the same zip asks first (build 160+). Splat limit slider (100k to 3 million, set by the quality, adjustable; build 163+); the progress bar resets after Cancel.
- [x] Before training, refines the scan again with thorough settings (up to 1500 views, more loop candidates, ICP to 4 neighbours), from the phone's uncleaned points, then cleans and fuses them (build 106+; zips from build 83 on, which have depth frames). Pins, photos and markers move with it. With the phone's splats (no trainer), nothing is refined so they still match.
- [x] Same steps as the phone: depth-fusion points when the scan uses them, trimmed, Flat surfaces if on, starting splats, colour-matched keyframes, then training with the bundled trainer on the GPU (Metal on Mac, Vulkan/DX12 on Windows).
- [x] Output folder `<scan name> 3D`: one `.html` named after the scan with everything inside (photos too), the file to share, and `splats.ply`. Splats are cropped like Trimmed and cleared at the scan's Clear haze level (the phone's HTML file doesn't apply Clear haze).
- [x] Without the trainer or enough keyframes, it uses the splats trained on the phone if the zip has them, else points only.
- [x] Phone: the raw scan zip now includes the photos with their marks drawn on (`photos/<id>.jpg`, up to 1600 px).
- [ ] **Train more** (built 2026-12-17, untested on the user's computers): views trained here keep a `project/` folder; "Train more…" continues a view's splats by +5k to +60k steps, with or without new splats (up to a chosen limit), and remakes the view in place. Cancel stops training and keeps the splats trained so far (also for Generate splats; 2026-12-18).
- [ ] **New window** (built 2026-12-17, untested on the user's computers): the mockup's one-workflow window in Rust (egui + Brush): scan contents, Generate splats (quality, splat limit, Far fill / Sky / 12 MP stills switches), live training view, then a full-window splat viewer (orbit, look, pan, wheel, WASD/QE fly, axis gizmo), File menu (open, save project, export HTML / PLY, settings), Train more window with the photo-error chart, cameras with keyframes on a Bezier timeline (I sets or updates at the playhead; drag, select, Delete, right-click menu, zoom, Ctrl Z; 1, Space), and Export video (MP4, 720p–4K, 24–60 fps). Preparing shows a spinner, elapsed time and time left. Ready shows the scan's points turning, the scan kind and depth range, a depth confidence chart and Sure depth %, and a time estimate with the graphics card's name. The Swing window stays as the fallback. Opens from a photo's position; R goes back there (build 284).
- [ ] **Pen plane** (built 2026-12-22, untested on the user's computers): in the window's tool bar (P). Click points round a hole on the surfaces next to it, close the shape (first point or Enter), Fill: new splats are trained in that area only, the rest of the scene stays as it was. Ctrl Z undoes the last fill.
- [ ] **Repair holes** (built 2026-12-22, untested on the user's computers): tool bar (H). "Show holes" tints where the splats don't cover; paint over a hole, a little past its edges, and Fill trains new splats on the plane of the surfaces round it.
- [ ] **Measure** (built 2026-12-22, untested on the user's computers): in the new window's tool bar (M). Click two points on the splats for the length between them (feet and inches by default, metric in File › Settings), drag an end to move it, Delete removes, Ctrl Z; kept with the view.
- [ ] **Cleanup tools** (built 2026-12-17, untested on the user's computers): in the new window's tool bar. Crop box (C): drag the six dots to fit the box, the round handle turns it about its centre (2026-12-21), Crop deletes what's outside. Clean brush (B, eraser icon): paint to delete, Front (only the nearest surface) or Through (everything under the brush), Alt + paint brings splats back, [ ] size. Faint & huge (F): sliders preview, "Delete them". Ctrl Z / Ctrl Shift Z undo and redo, Save (also on Ctrl S, export, Train more) writes `splats.ply` and remakes the HTML; the first original is kept as `project/splats.original.ply` (File, Restore original splats) until Train more trains the cleanup in.
- [ ] **Sky mask** (2026-12-31, build 333, untested by the user): Outdoor scans' blue and white sky is left out of training so it isn't painted as a cloud of splats; the sky sphere shows there.
- [ ] **Open video** (2026-12-23, no real video tried yet): Open video… or drop a video or a folder of photos; the sharpest frames are picked, their cameras found, then splats as from a scan. Measure sets the real size from one known length.
- [ ] **Camera positions from the photos** (2026-12-23, untested on the user's computers): scans are placed by COLMAP where it works, sized by ARCore, for sharper splats.
- [ ] **FOV slider** (2026-12-23): under the axes, 20 to 130 degrees; I keeps it in the keyframe, double-click resets it.
- [x] A finished video export says so until closed, with Play video and Show in folder (2026-12-23).
- [ ] **Needle limit** (2026-12-23, phone and desktop, not tried in a full run): training keeps splats from growing over 5 times longer than wide.
- [ ] **Camera paths in the view** (2026-12-24, untested on the user's computers): in the Default view, each camera's path and a stand-in at the playhead; drag keyframes and their curve handles.
- [ ] **Focus point** (2026-12-24, untested on the user's computers): a + the camera keeps looking at along its path, with its own keyframes; drag it or use the Shift arrows.
- [ ] **Speed curve** (2026-12-24, untested on the user's computers): graph under the timeline, drag a keyframe's dot to slow, stop or speed up; Hold here for 1 s.
- [x] Short preparing card in the middle of the window (2026-12-23).
- [x] Release builds attach `memap-desktop-N-mac.dmg` (Apple silicon) and `memap-desktop-N-windows.zip`.

## Other
- [x] Build number shown next to "Memap" on the home screen (the GitHub build that made the APK).
- [x] App icon from the user's "M" artwork (text removed, cropped for the round mask).
- [x] Editor: a zoomed photo stays below the top bar (Back, Save, Share stay visible).

## UI refinements (UI_PLAN.md, built 2026-12-10, untested on the phone)

- [x] Viewer: Plan | Points | Splats switch; View options sheet (Trim, colours, Linked, splat training); top bar with room for the name.
- [x] Live scan: compact tracking dot and frame count; tap for the other counts.
- [x] Home: scan thumbnails and splat status chips; empty-list hint.
- [x] One colour theme (`ui/Theme.kt`).
- [x] Splat training shows time left (viewer and notification); spinners while splats load and while an AR scan starts.

- Scan speed log (built 2026-12-15): every 5 s of recording, `perf.csv` in the scan zip records frame times (ARCore's and the app's), hitches, memory, Android's heat status and markers being tracked. For the lag the user saw after about 100 frames. Since build 125: drops to 30 fps when the phone gets warm (since build 140: at a forecast of 0.85, or when the camera falls under 70% of its frames for 10 s), and times depth, keyframe and cloud work separately.
- Scan screen temperature and screen on (built 2026-12-16): the battery temperature (°C, every 5 s, orange from 40 °C) in small text at the top right while scanning; the screen stays on during a scan.

## Ideas, not agreed
- Label size control per photo.
- Joining scans into one combined map (the user prefers groups; the Linked view already shows marker-linked scans together).
- Apple Quick Look format (USDZ) for iPhones; see DECISIONS.md.
- [ ] **Vertical and custom video sizes** (planned for 2027-01-03, HANDOFF.md): Landscape / Vertical switch, typed width and height, and a 1440 × 3120 phone preset in Export video.
- [ ] **Endoscope video on the phone** (2026-12-28, untested on the phone): Endoscope video (USB-C) in the Scans tab shows the scope's picture and records it to Movies/Memap; unplugging keeps the clip so far.
- [ ] **Scope light and glare in videos** (2026-12-28, tried on two real clips: glare masking helps, the light in training made no difference yet): Memap Desktop copes with the scope's light off, on or mixed with a lamp, without a setting.
- Endoscope mapping, further steps (depth maps, pipes): `ENDOSCOPE_PLAN.md`, waiting for test clips.
