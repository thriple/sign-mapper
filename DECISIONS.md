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
- **The camera original is also copied to `Pictures/SignMapper/Originals`**, so photos aren't only inside the app (uninstalling the app deletes its storage).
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
