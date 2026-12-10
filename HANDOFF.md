# Handoff

_Last updated: 2026-12-10_

## Where we are

- **Phase 1 (mode 1) is installed and in use on the user's Pixel**: "working mostly well". The user's first feedback has been addressed: box "24 by 12" (voice and typed), keep the mark visible above the keyboard, and the new app icon.
- **Phase 2 (AR mapping) is next**: the user asked to start it.
- Work is on branch `claude/practical-wright-kh3c6r`; the workflow builds every branch.

## Next steps

1. After each push, check the build: `gh api "repos/thriple/sign-mapper/commits/<branch>/check-runs" --jq '.check_runs[] | {status, conclusion}'` and `gh api repos/thriple/sign-mapper/releases --jq '.[0].tag_name'`. Run logs can't be read from the container; ask the user for the red `e:` lines if a build fails.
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
