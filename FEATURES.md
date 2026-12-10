# Features

Status: **built** = code written; **verified** = tested on the phone; **planned** = not started.
Phase 1 compiles and its unit tests pass in CI; nothing has been verified on a phone yet (see HANDOFF.md).

## Phase 1: Mode 1, photo measurement (built)

### Photos
- [x] Take a photo with the phone's camera app (full resolution); the original is also saved to `Pictures/SignMapper/Originals`.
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
- [x] **Save** writes a marked-up copy to `Pictures/SignMapper`; saving again after edits makes a new copy.
- [x] **Share** sends a marked-up copy to any app.

## Phase 2: Mode 2, AR mapping (planned)
- [ ] ARCore session: tracking, plane detection (floor, walls, ceiling), depth for other surfaces.
- [ ] Scans: one per room or exterior side, grouped into jobs; automatic names, renamed later.
- [ ] Drop pins live by tapping a surface; add a note or measurement by voice.
- [ ] **Shutter button**: grab a ~1080p photo from the AR feed, mark it up in the mode 1 editor, auto-pin it where it was taken, resume scanning.
- [ ] Save the scan (point cloud, pins, photo poses) and reopen it later to add, move or edit pins.
- [ ] Top-down plan view with pins.
- [ ] 3D view you can rotate: points, pins, photo markers.
- [ ] Tap a photo pin to open the photo.
- [ ] Only tape-measured numbers are shown; no AR-estimated distances.

## Phase 3: Markers (planned)
- [ ] Printable black-and-white markers (put on doorways).
- [ ] Marker tracking to reduce drift and re-align a scan.
- [ ] Use shared markers to connect neighbouring scans.

## Other
- [x] App icon from the user's "M" artwork (text removed, cropped for the round mask).

## Ideas, not agreed
- Label size control per photo.
- Joining scans into one combined map.
