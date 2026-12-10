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
| Tests | `app/src/test/java/com/signmapper/app/measure/MeasureTest.kt` | Parser and formatter unit tests; run in CI before every build. |

## Data on the phone

| Where | What |
|---|---|
| `files/photos/<id>/photo.jpg` | The imported photo, upright, at most 4096 px. |
| `files/photos/<id>/doc.json` | `{id, created, width, height, marks: [{id, shape, x1, y1, x2, y2, color, inches?, inches2?, note}]}` (`inches2`: a box's second dimension); coordinates in photo pixels. |
| `files/photos/<id>/thumb.jpg` | 480 px thumbnail with marks. |
| `cache/captures/` | Temporary camera output before import. |
| `cache/shared/` | Temporary file for Share. |
| `Pictures/SignMapper/` | Exported marked-up copies. |
| `Pictures/SignMapper/Originals/` | Unmarked camera originals. |
| Shared preferences `editor` | Last-used colour. |

## Build and config

| File | Purpose |
|---|---|
| `.github/workflows/build.yml` | On every push: run unit tests, build the debug APK, publish it to Releases as `build-<run number>`. |
| `app/build.gradle.kts` | App config: package `com.signmapper.app`, minSdk 29, versionCode = GitHub run number, signing with `debug.keystore`. |
| `gradle/libs.versions.toml` | Dependency versions. |
| `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradle/wrapper/` | Gradle setup (CI installs Gradle 9.3.1; no wrapper jar needed). |
| `debug.keystore` | Throwaway signing key, committed on purpose (see DECISIONS.md). |
| `app/src/main/AndroidManifest.xml` | One activity (handles rotation itself, no restart), FileProvider `${applicationId}.files`. No permissions. |
| `app/src/main/res/xml/file_paths.xml` | Folders the FileProvider may share. |
| `app/src/main/res/drawable-nodpi/ic_launcher_art.png`, `drawable/ic_launcher_background.xml`, `mipmap-anydpi-v26/ic_launcher.xml` | App icon (adaptive: artwork over a navy background). |

## Planned (mode 2, not created yet)
Suggested home: `…/ar/` (ARCore session, pins, capture), `…/map/` (plan and 3D views), with scan and job data stored next to photos as JSON (`files/jobs/<id>/…`), linking to photo ids.
