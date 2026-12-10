# Memap

An Android app (built for the Pixel 6 Pro) for recording field measurements on photos, with a planned AR mode for mapping where things are in a room or around a building. Everything runs on the phone, offline: no computer or data connection needed in the field.

## The two modes

**Mode 1: Measure (built, not yet tested on a phone)**
Replaces the old workflow of marking up photos in Google Photos.
1. Take a photo, or pick one from the gallery.
2. Draw a line (with end ticks) or a box over the spot being measured.
3. Tap **Speak** and say the number as the person with the tape reads it: "forty two and three eighths" is written as **42.375"**, with **(3' 6.375")** in smaller text under it. You can also type it ("42 3/8").
4. Add text notes anywhere ("20 inches from bumper" becomes "20 in from bumper"), choose colours for the lighting, and edit everything later.
5. Save a marked-up copy to the gallery or share it. The original is kept unchanged.

**Mode 2: AR map (planned)**
Uses ARCore (no lidar needed) to track the phone while you walk through a room or around a building. You drop pins on walls, floor, ceiling, shelves or windows, live or later. A shutter button grabs a photo from the AR feed, opens it in the mode 1 editor and pins it to where it was taken. Results: a top-down plan with pins, a 3D view, and photos attached to their spots. Printed markers on doorways help reduce drift and connect scans. One scan per room or exterior side; scans are named automatically and renamed later.

## Placing markers (for linking scans)

Print `markers/Memap-markers.pdf` at 100%, one marker per page. No measuring: the app finds each marker's position while scanning.

- **The same marker must be seen by both scans you want linked.** A sheet is visible from one side only, so put it where you can see it from the doorway (for example the hall wall facing a room's door). End one scan by pointing at it from the doorway; start the next scan by pointing at it again.
- **Any height, any angle, even sideways**; chest height is easiest to aim at. Keep it flat: not folded around a corner, no wrinkles or glare.
- **Get within about arm's length** until "Marker N found" appears.
- **Use each number once per site**, and don't move a marker until every scan that uses it is done.
- Outside: a marker on the wall beside the entry door links the exterior scan with the interior one when you start or end one at the door.

## Install on the phone

Each push builds the app on GitHub Actions and publishes it to this repo's **Releases** page. On the phone, open `https://github.com/thriple/sign-mapper/releases/latest` in Chrome, tap the `.apk` under Assets, allow installing from this source, and install. Later builds install over earlier ones and keep your data.

## Docs

| File | What it holds |
|---|---|
| [HANDOFF.md](HANDOFF.md) | Where the project stands now and what to do next. Start here. |
| [FEATURES.md](FEATURES.md) | Feature list with status, by phase. |
| [DECISIONS.md](DECISIONS.md) | Design decisions and the reasons for them. |
| [INDEX.md](INDEX.md) | Where every system and file lives in the code. |
