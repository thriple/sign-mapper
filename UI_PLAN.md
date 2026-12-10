# UI refinement plan (proposed 2026-12-10, waiting for the user's picks)

Written from a read-through of the screens' code (no phone screenshots yet). The aim is fewer
controls on top of the content, one place for each kind of choice, and the same look everywhere.
Nothing here changes what the app can do. Each item is small enough to ship on its own; the user
picks which and in what order.

## What's there now (the rough edges)

- **Scan viewer, top bar:** Back, the scan name, Linked, Plan, 3D and Share all share one row; on a
  phone the name gets squeezed to a few letters. Under it is a second row for splat status
  (Make splats / Resume / Cancel / Redo and a progress bar).
- **Scan viewer, over the picture:** up to four chips float on the view: Trimmed (top left),
  Splats and Camera/Height colours (top right), Add pin (bottom). They cover the scene and read as
  four unrelated switches.
- **Splats** is a chip, though it really is a third way of looking (Plan, Points, Splats).
- **Live scan:** one dense status line (`Tracking · 48210 pts · 37 frames · 2 pins · 1 photos ·
  markers 3,5`) in small coloured text, plus the "Turn slower" banner.
- **Home, Scans tab:** rows are text only (name, date, splat status in cyan); the long-press hint
  sits under the list.
- **Colours and text:** hard-coded white, grey, cyan, amber and green per screen, with no shared
  theme, so accents and greys differ slightly between screens.

## Proposed changes

1. **Viewer: one view switch.** A segmented control `Plan | Points | Splats` replaces the Plan and
   3D chips and the Splats chip. Splats is greyed out until trained; tapping it then offers Make
   splats. While training, the Splats segment shows a small progress ring instead of the extra
   status row.
2. **Viewer: a View menu for the options.** One "tune" icon opens a small sheet with Trimmed,
   Camera/Height colours, Linked scans, and (for splats) the training details and Redo. The view
   itself only keeps **Add pin** at the bottom.
3. **Viewer: top bar with room for the name.** Back, the name (tap to rename), Share. Nothing else.
4. **Live scan: a compact status pill.** Tracking state as a coloured dot plus "37 frames"; the
   point, pin, photo and marker counts move to a tap-to-expand detail. "Turn slower" keeps its
   banner (it's the one that needs attention).
5. **Home: scan thumbnails.** Each scan row shows a small picture (the first keyframe, or the plan
   for older scans) and a status chip ("Splats 62%", "Splats ready") instead of the cyan text line.
6. **One theme.** A Material 3 dark colour scheme with one accent colour and set greys, used by
   every screen instead of per-screen colours. Same chip and button styles throughout.
7. **Loading and empty states.** A spinner with text for splat loading and exports, and empty
   states that say what to do next ("No scans yet: tap New AR scan, one room per scan").
8. **Splat training feedback.** The notification and status show time left ("about 6 min left")
   from the measured speed, not just a percentage.

## Order I'd suggest

1–3 together (the viewer is the busiest screen and the one splats just made busier), then 6
(the theme makes the rest consistent), then 4, 5, 7 and 8 as small follow-ups.

## Checking

Compose previews can't run here (no Android SDK), so each change is checked by building on CI and
the user's look on the phone. Layout code stays simple so a wrong spacing is a one-line fix.
