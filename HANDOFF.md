# Handoff

_Last updated: 2026-12-10_

## Where we are

- **Phase 1 (mode 1, photo measurement) is written but has never been compiled or run.** The development container can't download the Android SDK, so the first compile happens on GitHub Actions.
- The spoken-number parser (`Measure.kt`) **is tested**: all 8 test groups in `MeasureTest.kt` pass locally on the JVM.
- **The first push was refused** by GitHub (the Claude GitHub App doesn't cover `thriple/sign-mapper` yet). The commits are on branch `claude/practical-wright-kh3c6r` in the session's local clone. Once access is fixed: push that branch; the workflow runs on any branch.

## Next steps

1. Get the push through, then watch the first build. Expect compile errors on a first build; fix from the red `e:` lines in the Actions log. Check results: `gh api repos/thriple/sign-mapper/releases --jq '.[0].tag_name'` (the Actions API is blocked from the container).
2. User installs from `https://github.com/thriple/sign-mapper/releases/latest` and tests mode 1 on the Pixel 6 Pro. Things to check:
   - voice entry offline (airplane mode) and how Google formats spoken fractions;
   - drawing precision with a finger, label sizes on real photos, colours in sunlight;
   - save/share output; reopening and editing.
3. Phase 2 (AR mapping). See FEATURES.md and the mode 2 section of DECISIONS.md. Notes for whoever starts it:
   - Add ARCore (`com.google.ar:core`) and `<meta-data android:name="com.google.ar.core" android:value="required" />`.
   - ARCore needs the **CAMERA permission**. Once the app declares it, the mode 1 camera intent (`TakePicture`) **also requires it to be granted**, or it throws a `SecurityException`. Request it before either camera use.
   - Rendering: ARCore needs an OpenGL/Vulkan surface; consider the ARCore samples' GLSurfaceView approach or SceneView. Keep it inside a Compose `AndroidView`.
   - The shutter: `frame.acquireCameraImage()` (YUV, about 1080p if the CPU image config is chosen) together with `frame.camera.pose` and intrinsics; save it as a `PhotoDoc` and keep the pose in the scan's JSON.
   - Depth: `Config.DepthMode.AUTOMATIC` (supported on Pixel 6 Pro); hit-test against depth for non-plane surfaces.
   - Session recording/playback (`RecordingConfig`) can support "pin later on saved frames".
4. Phase 3: markers (ARCore Augmented Images), printable sheet.

## Open questions for the user
- None blocking. Possible extras listed under "Ideas, not agreed" in FEATURES.md.

## Working conventions
- Follow the user's preferences: simple, minimal changes, state assumptions, verify.
- Update this file, FEATURES.md and DECISIONS.md when something changes. Add new files to INDEX.md.
