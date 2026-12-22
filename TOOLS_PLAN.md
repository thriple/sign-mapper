# Memap Desktop: the tool bar's unfinished tools

Plan (2026-12-21) for the tool bar buttons that show "coming later" in the window
(`native/memap-desktop-gui/src/app/view.rs`, `TOOLS`): Measure, Pen plane, Repair holes.
Status (2026-12-22): all built; what changed from this plan is in DECISIONS.md "2026-12-22: Tool bar tools".
Build order: Measure, the local-training core, Pen plane, Repair holes. The Pan button stays a hint
(its tip says middle-drag or Shift-drag; user: "We already have panning with Shift+drag").

## 1. Measure 📏

- **Use**: click a point on the splats, click a second: a line with its length. More lines can be
  added; drag an end to move it, Delete removes the selected line, Ctrl Z undoes (the cleanup
  tools' history). Key: M.
- **Picking**: the nearest solid surface under the cursor, from the clean brush's Front picking
  (`edit.rs`: splats whose footprint covers the pixel, nearest with opacity over about 0.5), so
  faint fog in front of a wall isn't picked. A small dot previews where a click would land; no
  surface under the cursor, no point.
- **Units**: imperial by default (user): feet and inches to the nearest 1/8" (`5' 6 3/8"`), like the
  phone's `measure/` formatting. Settings (File > Settings) gets "Units: Imperial / Metric" (metric:
  `1.68 m`, under 1 m in cm), kept in eframe storage.
- **Saved** in `project/measures.json` (end points in scan metres); drawn over the view as lines
  with a label at the middle, hidden in video export. Later, if wanted: in the shared HTML like pins.
- **Accuracy**: scans are in metres from ARCore; expect a couple of cm on clear surfaces, more on
  fuzzy ones. Check on scan 11 against a known size (desk, door).

## 2. Local training core (shared by Pen plane and Repair holes)

The user marks where a surface should be; the window seeds splats there and trains only that area.

- **Region**: a closed polygon on a fitted plane (least squares through its points), with a small
  thickness (a few cm) either side.
- **Seed**: a grid of flat splats filling the polygon, facing along the plane, spaced like the
  nearby splats' median size, opacity about 0.5, coloured from the training photos that see the
  spot (median of the projected pixel over the views whose camera faces it), else the edge splats'
  colours.
- **Training**: a short run (about 500 to 1,500 steps, a few minutes on the RTX 3050) on the views
  that see the region, with the loss masked to the region's projection plus a margin, so other parts
  of those photos don't pull on it. Only splats inside the region (new ones and those within the
  margin) change: the others are put back after each step, or their gradients zeroed. Densify and
  prune only inside the region.
- **Trainer work** (`native/crates/brush-train`): a per-splat "frozen" mask honoured by the
  optimizer step and by `refine` (no split, clone or prune of frozen splats), and a per-view loss
  mask in `SceneBatch`. Exposed through `memap_splat::train_with` as a region option; the window
  runs it like Train more (live view, Cancel), then saves `splats.ply` with the original kept, as
  the cleanup tools do.
- **Undo**: the run's result is one history entry (keep the splats from before it).
- **Check**: on scan 11, delete a patch of wall with the brush, mark it, train: PSNR on held-out views
  of that area back near the original, and no change elsewhere (splats outside unchanged).

## 3. Pen plane ✏ (user's description)

"Draw connected points around a hole (minimum 3 points); when the shape is closed the app runs a
localized training based on anything that could possibly be in that shape. The user thinks a surface
should be there and wants splats to fill it."

- Click points on the surfaces around the hole (Measure's picking); a click over empty space lands on
  the plane of the points so far (from the third point on), else at the depth of the nearest picked
  point. Lines join the points as they're placed; the shape closes by clicking the first point or
  Enter, with at least 3 points; Backspace removes the last point, Escape cancels.
- Closing shows the filled shape and a "Fill" button (with the step count), which runs the core.
  Key: P.

## 4. Repair holes 🔧

Same core, a different way to mark the region, plus a view of where holes are.

- **Show holes**: a toggle that tints what the photos saw but the splats don't cover (rendered alpha
  under about 0.5 in a training view, carried onto the splat view), like the phone's unsure-spot
  heatmap.
- **Fill brush**: paint over a hole; the stroke's surface points (and the hole's edge) give the
  plane and the polygon (the stroke's outline on that plane), then "Fill" runs the core.

## Open questions for the user

- Measure: snap to the scan's markers and pins when near one?
- Holes: should Fill also try to fill without a plane (curved surfaces)? First version: plane only.
