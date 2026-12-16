# Memap

An Android app (built for the Pixel 6 Pro) for recording field measurements on photos, and an AR mode for mapping where things are in a room or around a building, with photo-real 3D views (Gaussian splats) trained on the phone. Everything runs on the phone, offline: no computer or data connection needed in the field.

## The two modes

**Mode 1: Measure (in daily use)**
Replaces the old workflow of marking up photos in Google Photos.
1. Take a photo, or pick one from the gallery.
2. Draw a line (with end ticks) or a box over the spot being measured.
3. Tap **Speak** and say the number as the person with the tape reads it: "forty two and three eighths" is written as **42.375"**, with **(3' 6.375")** in smaller text under it. You can also type it ("42 3/8").
4. Add text notes anywhere ("20 inches from bumper" becomes "20 in from bumper"), choose colours for the lighting, and edit everything later.
5. Save a marked-up copy to the gallery or share it. The original is kept unchanged.

**Mode 2: AR map (in use)**
Uses ARCore (no lidar needed) to track the phone while you walk through a room or around a building. You drop pins on walls, floor, ceiling, shelves or windows, live or later. A shutter button grabs a photo from the AR feed, opens it in the mode 1 editor and pins it to where it was taken. Results: a top-down plan with pins, a 3D view, and photos attached to their spots. Printed markers on doorways help reduce drift and connect scans. One scan per room or exterior side; scans are named automatically and renamed later.

## Splats (photo-real 3D)

A scan also keeps sharp camera frames. **Make splats** (in the scan viewer, or select scans in the list) trains a photo-real 3D view from them on the phone, in the background, one scan at a time. Choose about how long to train (2½ minutes up to an hour); longer sharpens what the camera saw. "Only while charging" waits for the charger. Training survives interruptions and picks up where it left off.

When it's ready, the viewer's 3D view gets a **Splats** chip, with pins, photos and markers on top. **Trimmed** also crops stray splats, and **Linked** shows neighbouring rooms' splats in place. **Share 3D view** puts the splats in the HTML file too, for any modern browser.

When you press Done, the phone refines the scan before you see it: it re-solves where the camera was from ARCore's motion, how the depth frames line up (ICP), places you saw again (recognised from the keyframe pictures or from being close by) and markers you saw again. Walls seen twice then land on top of each other instead of side by side. This takes a few seconds to about a minute for long scans; splat training pauses meanwhile. Markers are still worth placing at doorways: they help, but scans no longer need them to be corrected.

For good splats: move at an easy pace and slow down when the app says "Turn slower" (it only does when every frame for a second came out smeared; the status line says "60 fps" when the phone records at 60 frames a second, which allows about twice the turning speed), and look at things from several places, not only from the middle of the room. Views from where you never stood stay soft. While scanning, points turn from red to green as the phone gets surer of the depth there; a hollow white triangle marks a gap it stays unsure about: aim at it from closer or from another angle until it goes (it gives up on its own after a few seconds up close, for glass, black or shiny things).

## Memap Desktop (Windows and Mac)

A small computer app that makes the same shareable 3D view as the phone, but trains new, sharper splats on the computer's graphics card (an Apple-silicon Mac or a PC with an NVIDIA/AMD card).

1. On the phone: open the scan, Share, **Save raw scan data to Downloads**, and copy the zip to the computer.
2. Open Memap Desktop, drop the zip on the window (or Choose…), pick Quick, Good or Best, and press **Make 3D view**.
3. It writes a folder next to the zip: `index.html` (open it in a browser; photos sit in `photos/`), a single-file `.html` copy that's easy to send, and `splats.ply`.

Downloads are on each release page: `memap-desktop-N-mac.dmg` and `memap-desktop-N-windows.zip`. They aren't signed:
- **Mac**: drag Memap Desktop to Applications; the first time, right-click it and choose Open. If macOS still refuses, open System Settings → Privacy & Security and press **Open Anyway**.
- **Windows**: unzip anywhere and run `Memap Desktop.exe` in the folder; if SmartScreen warns, choose **More info → Run anyway**.

Before training it refines the scan again with more effort than the phone (more views kept, more places tried as loop closures), then cleans and fuses the points as the phone does. Clear haze, Flat surfaces and the scan kind (Indoor or Outdoor) follow the scan's settings from the phone; Trimmed is always on. Photos appear in the view for zips saved from build 95 on.

## Placing markers (for linking scans)

Print `markers/Memap-markers.pdf` at 100%, one marker per page (markers 1–8, 7.5 in). For a bag-friendly set, print `markers/Memap-markers-small.pdf` (markers 9–16, 4 in, two per page); they work the same but need you about half a metre away. Big and small can be mixed. No measuring: the app finds each marker's position while scanning.

- **The same marker must be seen by both scans you want linked.** A sheet is visible from one side only, so put it where you can see it from the doorway (for example the hall wall facing a room's door). End one scan by pointing at it from the doorway; start the next scan by pointing at it again.
- **Any height, any angle, even sideways**; chest height is easiest to aim at. Keep it flat: not folded around a corner, no wrinkles or glare.
- **Get within about arm's length** until "Marker N found" appears, facing the marker rather than at a steep angle: views from more than about 10 marker widths away or more than 50° off head-on are ignored.
- **Two markers at a doorway, a metre or more apart, link rooms more exactly** than one: the turn between rooms then comes from where the markers are, not from one marker's printed direction.
- If the app says a marker "looks printed at 94%", reprint it at 100% ("Actual size").
- **Use each number once per site**, and don't move a marker until every scan that uses it is done.
- **Put a site's scans in one group** (long-press scans on the Home screen, then Group, e.g. "House 1"). Markers link only scans in the same group, so the same numbers can be reused at the next site. Ungrouped scans aren't linked.
- Outside: a marker on the wall beside the entry door links the exterior scan with the interior one when you start or end one at the door.

## Install on the phone

Each push builds the app on GitHub Actions; releases are published to this repo's **Releases** page by a manual run of the workflow. On the phone, open `https://github.com/thriple/sign-mapper/releases/latest` in Chrome, tap the `.apk` under Assets, allow installing from this source, and install. Later builds install over earlier ones and keep your data.

## Docs

| File | What it holds |
|---|---|
| [HANDOFF.md](HANDOFF.md) | Where the project stands now and what to do next. Start here. |
| [FEATURES.md](FEATURES.md) | Feature list with status, by phase. |
| [DECISIONS.md](DECISIONS.md) | Design decisions and the reasons for them. |
| [INDEX.md](INDEX.md) | Where every system and file lives in the code. |
| [SPLAT_PLAN.md](SPLAT_PLAN.md) | The splat plan, research and measurements. |
| [UI_PLAN.md](UI_PLAN.md) | Proposed UI refinements. |
