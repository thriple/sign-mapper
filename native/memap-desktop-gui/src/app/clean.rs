//! Cleanup tools: crop box, clean brush (front or through), faint & huge filter, undo/redo, and
//! saving the cleaned splats (the first original is kept as `project/splats.original.ply`).

use super::*;
use crate::edit::{self, Cloud, CropBox, Edits, Projector};
use std::sync::Arc;

/// The tool picked in the tool bar.
#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum Mode {
    Orbit,
    Measure,
    Crop,
    Brush,
    Filter,
    Repair,
    Pen,
    Focus,
}

/// Cleanup of the splats being viewed.
pub(super) struct Clean {
    pub(super) cloud: Arc<Cloud>,
    pub(super) edits: Edits,
    /// The crop box.
    bx: CropBox,
    /// Filter: splats fainter than this are hidden…
    min_opacity: f32,
    /// …and those bigger than all but this share of the splats.
    size_q: f32,
}

/// The crop box's dots, coloured by axis like the gizmo (x red, y green, z blue).
const AXIS_COLORS: [Color32; 3] = [Color32::from_rgb(0xe5, 0x53, 0x4b), Color32::from_rgb(0x7b, 0xe0, 0x8a), Color32::from_rgb(0x58, 0xa6, 0xff)];

/// What the dots on the crop box move: (axis, which face: 0 low, 1 high). The handle after these
/// ([TURN]) turns the box about its centre.
const HANDLES: [(usize, usize); 6] = [(0, 0), (0, 1), (1, 0), (1, 1), (2, 0), (2, 1)];
const TURN: usize = HANDLES.len();

/// Where the turn handle sits: a stalk out from the middle of the top face's high-x edge.
fn turn_handle(b: &CropBox) -> (Vec3, Vec3) {
    let edge = b.c + b.axis(1) * b.e.y + b.axis(0) * b.e.x;
    let stalk = (b.e.x.max(b.e.z) * 0.3).max(0.1);
    (edge, edge + b.axis(0) * stalk)
}

/// The angle about the vertical through `c` at which the pointer's ray meets the horizontal
/// plane through `at`, or None when that plane is seen edge-on.
fn turn_angle(view: &Projector, s: glam::Vec2, c: Vec3, at: Vec3) -> Option<f32> {
    let (o, d) = view.ray(s);
    if d.y.abs() < 0.05 {
        return None;
    }
    let t = (at.y - o.y) / d.y;
    if t <= 0.0 {
        return None;
    }
    let p = o + d * t - c;
    // Same sense as Quat::from_rotation_y: +x turns towards -z.
    Some((-p.z).atan2(p.x))
}

impl App {
    /// Reads the splats' positions for cleanup, off the window's thread.
    pub(super) fn load_cleanup(&mut self, path: PathBuf) {
        self.clean = None;
        let (tx, rx) = channel();
        std::thread::spawn(move || {
            let _ = tx.send(edit::read_cloud(&path).map_err(|e| format!("{e:#}")));
        });
        self.clean_rx = Some(rx);
    }

    pub(super) fn poll_cleanup(&mut self) {
        let Some(rx) = &self.clean_rx else { return };
        let Ok(r) = rx.try_recv() else { return };
        self.clean_rx = None;
        match r {
            Ok(cloud) if cloud.pos.len() == self.splat_count as usize => {
                let (lo, hi) = edit::bounds(&cloud);
                self.clean = Some(Clean { edits: Edits::new(cloud.pos.len()), cloud: Arc::new(cloud), bx: CropBox::new(lo, hi), min_opacity: 0.0, size_q: 1.0 });
                self.show_mask();
            }
            Ok(_) => self.say("Cleanup: the splats file doesn't match what's shown"),
            Err(e) => self.say(format!("Cleanup unavailable: {e}")),
        }
    }

    /// Splats to show: the kept ones, less what the crop box or filter would take away (preview).
    fn shown(&self) -> Option<Vec<bool>> {
        let c = self.clean.as_ref()?;
        let mut keep = c.edits.keep.clone();
        let preview = match self.mode {
            Mode::Crop => edit::outside_box(&c.cloud, &keep, &c.bx),
            Mode::Filter => self.filter_hits(c),
            _ => Vec::new(),
        };
        for i in preview {
            keep[i as usize] = false;
        }
        Some(keep)
    }

    fn filter_hits(&self, c: &Clean) -> Vec<u32> {
        let max_size = if c.size_q >= 1.0 { f32::MAX } else { edit::size_at(&c.cloud, c.size_q) };
        edit::faint_or_huge(&c.cloud, &c.edits.keep, c.min_opacity, max_size)
    }

    pub(super) fn show_mask(&mut self) {
        let mask = self.shown().filter(|m| m.contains(&false)).map(Arc::new);
        self.render.send(Req::Mask(mask));
        self.redraw = true;
    }

    pub(super) fn set_mode(&mut self, mode: Mode) {
        if let Some(c) = &mut self.clean {
            c.edits.end_stroke();
        }
        self.brush_last = None;
        self.forget_pick();
        self.mode = if self.mode == mode { Mode::Orbit } else { mode };
        // Show holes only while repairing.
        self.render.send(Req::Holes(self.mode == Mode::Repair && self.fill.show_holes));
        self.redraw = true;
        self.show_mask();
    }

    pub(super) fn undo(&mut self, ctx: &egui::Context, redo: bool) {
        let Some(c) = &mut self.clean else { return };
        let done = if redo { c.edits.redo() } else { c.edits.undo() };
        if done {
            self.show_mask();
        } else {
            self.toast(ctx, if redo { "Nothing to redo" } else { "Nothing to undo" }, "", MUTED);
        }
    }

    /// Whether cleanup has changes not yet saved.
    pub(super) fn cleanup_dirty(&self) -> bool {
        self.clean.as_ref().is_some_and(|c| c.edits.dirty && c.edits.removed() > 0)
    }

    /// Writes the kept splats to the view's splats.ply (keeping the first original), reloads
    /// them, and remakes the HTML view when `export`. Returns whether it saved.
    pub(super) fn save_cleanup(&mut self, ctx: &egui::Context, export: bool) -> bool {
        if !self.cleanup_dirty() {
            return false;
        }
        let (Some(f), Some(c)) = (&self.folder, &self.clean) else { return false };
        let path = f.splats();
        let original = f.project().join(ORIGINAL);
        let tmp = path.with_extension("ply.tmp");
        let result = (|| -> anyhow::Result<usize> {
            if !original.exists() {
                std::fs::copy(&path, &original)?;
            }
            let n = edit::write_kept(&path, &tmp, &c.edits.keep)?;
            std::fs::rename(&tmp, &path)?;
            Ok(n)
        })();
        let view = f.view.clone();
        match result {
            Ok(n) => {
                let removed = c.edits.removed();
                self.say(format!("Cleanup saved: {} splats removed, {} kept", theme::n(removed as u64), theme::n(n as u64)));
                self.toast(ctx, "Cleanup saved", format!("{} splats removed · original kept in project", theme::splats(removed as u32)), OK);
                self.clean = None;
                self.render.send(Req::Load(path));
                if export && self.tool.is_none() {
                    self.run_tool(ctx, vec!["--export".into(), view.display().to_string()], Step::Export);
                }
                true
            }
            Err(e) => {
                let _ = std::fs::remove_file(&tmp);
                self.toast(ctx, "Couldn't save the cleanup", format!("{e:#}"), theme::BAD);
                false
            }
        }
    }

    /// Puts back the splats as they were before the first saved cleanup.
    pub(super) fn restore_original(&mut self, ctx: &egui::Context) {
        let Some(f) = &self.folder else { return };
        let original = f.project().join(ORIGINAL);
        let (path, view) = (f.splats(), f.view.clone());
        match std::fs::copy(&original, &path) {
            Ok(_) => {
                self.clean = None;
                self.render.send(Req::Load(path));
                self.toast(ctx, "Original splats back", "Cleanup undone", OK);
                if self.tool.is_none() {
                    self.run_tool(ctx, vec!["--export".into(), view.display().to_string()], Step::Export);
                }
            }
            Err(e) => self.toast(ctx, "Couldn't restore", e.to_string(), theme::BAD),
        }
    }

    pub(super) fn has_original(&self) -> bool {
        self.folder.as_ref().is_some_and(|f| f.project().join(ORIGINAL).is_file())
    }

    /// The canvas's left button for the cleanup tools; true when it was used (no orbiting then).
    pub(super) fn cleanup_input(&mut self, ui: &mut Ui, resp: &egui::Response, rect: Rect, ctx: &egui::Context) -> bool {
        if self.stage != Stage::Viewing || self.clean.is_none() {
            return false;
        }
        let view = Projector::new(&self.view.pose, glam::Vec2::new(rect.width(), rect.height()));
        let to_canvas = |p: Pos2| glam::Vec2::new(p.x - rect.left(), p.y - rect.top());
        let from_canvas = |v: glam::Vec2| pos2(rect.left() + v.x, rect.top() + v.y);
        let shift = ctx.input(|i| i.modifiers.shift);
        match self.mode {
            Mode::Measure => self.measure_input(resp, rect, ctx, &view),
            Mode::Pen => self.pen_input(resp, rect, ctx, &view),
            Mode::Focus => self.focus_input(resp, rect, ctx, &view),
            Mode::Repair => self.repair_input(ui, resp, rect, ctx, &view),
            Mode::Brush => {
                // Brush size: [ and ].
                if !ctx.text_edit_focused() {
                    let (smaller, bigger) = ctx.input(|i| (i.key_pressed(Key::OpenBracket), i.key_pressed(Key::CloseBracket)));
                    if smaller {
                        self.brush_r = (self.brush_r / 1.25).max(4.0);
                    }
                    if bigger {
                        self.brush_r = (self.brush_r * 1.25).min(300.0);
                    }
                }
                let restore = ctx.input(|i| i.modifiers.alt);
                if let Some(at) = resp.hover_pos() {
                    let color = if restore { OK } else if self.brush_through { theme::BAD } else { GLOW };
                    ui.painter().circle_stroke(at, self.brush_r, Stroke::new(1.5, color));
                    if self.brush_through {
                        ui.painter().circle_stroke(at, self.brush_r - 4.0, Stroke::new(1.0, color.linear_multiply(0.5)));
                    }
                }
                let painting = resp.dragged_by(egui::PointerButton::Primary) && !shift || resp.clicked_by(egui::PointerButton::Primary) && !shift;
                if painting && let Some(at) = resp.interact_pointer_pos() {
                    let (through, r, whole) = (self.brush_through, self.brush_r, self.brush_whole);
                    // Stamps every third of a radius from the last point, so a fast stroke has no gaps.
                    let from = self.brush_last.or_else(|| ctx.input(|i| i.pointer.press_origin())).unwrap_or(at);
                    let steps = (from.distance(at) / (r / 3.0)).ceil().max(1.0) as usize;
                    let c = self.clean.as_mut().unwrap();
                    let mut changed = false;
                    for k in 1..=steps {
                        let p = from.lerp(at, k as f32 / steps as f32);
                        let hits = edit::under_brush(&c.cloud, &c.edits.keep, &view, to_canvas(p), r, through || restore, !restore, whole);
                        changed |= c.edits.change(hits, !restore, true);
                    }
                    self.brush_last = Some(at);
                    if changed {
                        self.show_mask();
                    }
                }
                if resp.drag_stopped() || resp.clicked() {
                    self.clean.as_mut().unwrap().edits.end_stroke();
                    self.brush_last = None;
                }
                painting || resp.dragged_by(egui::PointerButton::Primary) && !shift
            }
            Mode::Crop => {
                let bx = self.clean.as_ref().unwrap().bx;
                let p = ui.painter_at(rect);
                for a in 0..8usize {
                    for bit in [1usize, 2, 4] {
                        let b = a | bit;
                        if b != a
                            && let Some((pa, pb)) = view.segment(bx.corner(a), bx.corner(b))
                        {
                            p.line_segment([from_canvas(pa), from_canvas(pb)], Stroke::new(1.5, GLOW.linear_multiply(0.8)));
                        }
                    }
                }
                let (stalk_from, turn_at) = turn_handle(&bx);
                let spot = |h: usize| if h == TURN { turn_at } else { bx.face(HANDLES[h].0, HANDLES[h].1) };
                // Dots on the faces plus the turn handle; the one under the pointer (or being dragged)
                // is bigger. Where the button went down picks it (a drag starts a few pixels later).
                let pressed = ctx.input(|i| i.pointer.press_origin());
                let pointer = if resp.drag_started() { pressed } else { resp.hover_pos().or(resp.interact_pointer_pos()) };
                let mut near: Option<usize> = None;
                for h in 0..=TURN {
                    if let Some((s, _)) = view.project(spot(h))
                        && pointer.is_some_and(|q| q.distance(from_canvas(s)) < 14.0)
                    {
                        near = Some(h);
                    }
                }
                if resp.drag_started_by(egui::PointerButton::Primary)
                    && let (Some(h), Some(at)) = (near, pressed)
                {
                    self.crop_drag = Some((h, bx, at));
                }
                let on = |h: usize| self.crop_drag.map(|d| d.0) == Some(h) || self.crop_drag.is_none() && near == Some(h);
                if let Some((a, b)) = view.segment(stalk_from, turn_at) {
                    p.line_segment([from_canvas(a), from_canvas(b)], Stroke::new(1.5, GLOW.linear_multiply(0.8)));
                }
                if let Some((s, _)) = view.project(turn_at) {
                    let r = if on(TURN) { 9.0 } else { 7.0 };
                    let at = from_canvas(s);
                    p.circle_filled(at, r, BG);
                    p.circle_stroke(at, r, Stroke::new(2.0, GLOW));
                    p.circle_filled(at, 2.5, GLOW);
                }
                for (h, &hd) in HANDLES.iter().enumerate() {
                    if let Some((s, _)) = view.project(spot(h)) {
                        let r = if on(h) { 8.0 } else { 6.0 };
                        p.circle_filled(from_canvas(s), r, AXIS_COLORS[hd.0]);
                        p.circle_stroke(from_canvas(s), r, Stroke::new(1.5, Color32::WHITE));
                    }
                }
                let Some((h, from, origin)) = self.crop_drag else { return false };
                if resp.dragged_by(egui::PointerButton::Primary) {
                    let now = resp.interact_pointer_pos().unwrap_or(origin);
                    let c = self.clean.as_mut().unwrap();
                    if h == TURN {
                        // Turn by how far the pointer went round the centre on the handle's level;
                        // when that level is seen edge-on, by the sideways drag instead.
                        let (_, at) = turn_handle(&from);
                        c.bx.yaw = match (turn_angle(&view, to_canvas(origin), from.c, at), turn_angle(&view, to_canvas(now), from.c, at)) {
                            (Some(a0), Some(a1)) => from.yaw + (a1 - a0),
                            _ => from.yaw + (now.x - origin.x) * 0.01,
                        };
                    } else {
                        // Move the face along its axis by the drag's share of that axis on screen.
                        let (axis, side) = HANDLES[h];
                        let f = from.face(axis, side);
                        let dir = from.axis(axis);
                        if let (Some((a, _)), Some((b, _))) = (view.project(f), view.project(f + dir * 0.01)) {
                            let px = (b - a) / 0.01;
                            let d = glam::Vec2::new(now.x - origin.x, now.y - origin.y);
                            let start = if side == 0 { -from.e[axis] } else { from.e[axis] };
                            c.bx.move_face(&from, axis, side, start + d.dot(px) / px.length_squared().max(1e-6));
                        }
                    }
                }
                if resp.drag_stopped() {
                    self.crop_drag = None;
                    self.show_mask();
                }
                true
            }
            _ => false,
        }
    }

    /// The tool's card beside the tool bar.
    pub(super) fn cleanup_panel(&mut self, ui: &mut Ui, rect: Rect, ctx: &egui::Context) {
        if self.mode == Mode::Orbit || self.stage != Stage::Viewing {
            return;
        }
        let at = pos2(rect.left() + 70.0, rect.top() + 60.0);
        egui::Area::new(Id::new("cleanup-panel")).fixed_pos(at).order(egui::Order::Foreground).show(ctx, |ui| {
            egui::Frame::new()
                .fill(Color32::from_rgba_unmultiplied(17, 20, 23, 240))
                .stroke(Stroke::new(1.0, LINE))
                .corner_radius(CornerRadius::same(12))
                .inner_margin(egui::Margin::same(14))
                .show(ui, |ui| {
                    ui.set_width(250.0);
                    let Some(c) = self.clean.as_ref() else {
                        ui.horizontal(|ui| {
                            ui.add(egui::Spinner::new().size(12.0).color(GLOW));
                            ui.label(egui::RichText::new("Reading the splats…").color(MUTED));
                        });
                        return;
                    };
                    if self.mode == Mode::Measure {
                        ui.label(egui::RichText::new("MEASURE").size(11.0).color(MUTED).extra_letter_spacing(1.4));
                        ui.add_space(6.0);
                        self.measure_card(ui);
                        return;
                    }
                    if self.mode == Mode::Focus {
                        ui.label(egui::RichText::new("FOCUS POINT").size(11.0).color(MUTED).extra_letter_spacing(1.4));
                        ui.add_space(6.0);
                        self.focus_card(ui, ctx);
                        return;
                    }
                    if matches!(self.mode, Mode::Pen | Mode::Repair) {
                        let title = if self.mode == Mode::Pen { "PEN PLANE" } else { "REPAIR HOLES" };
                        ui.label(egui::RichText::new(title).size(11.0).color(MUTED).extra_letter_spacing(1.4));
                        ui.add_space(6.0);
                        self.fill_card(ui, ctx);
                        return;
                    }
                    let title = match self.mode {
                        Mode::Crop => "CROP BOX",
                        Mode::Brush => "CLEAN BRUSH",
                        _ => "FAINT & HUGE SPLATS",
                    };
                    ui.label(egui::RichText::new(title).size(11.0).color(MUTED).extra_letter_spacing(1.4));
                    ui.add_space(6.0);
                    match self.mode {
                        Mode::Crop => {
                            let outside = edit::outside_box(&c.cloud, &c.edits.keep, &c.bx).len();
                            ui.label(egui::RichText::new("Drag the dots to fit the box round what to keep; the round handle turns it.").color(TEXT));
                            ui.label(egui::RichText::new(format!("{} splats outside", theme::n(outside as u64))).color(MUTED).size(12.0));
                            ui.add_space(6.0);
                            ui.horizontal(|ui| {
                                if ui.add_enabled(outside > 0, egui::Button::new(egui::RichText::new("Crop").color(BG)).fill(GLOW)).clicked() {
                                    let c = self.clean.as_mut().unwrap();
                                    let hits = edit::outside_box(&c.cloud, &c.edits.keep, &c.bx);
                                    c.edits.change(hits, true, false);
                                    self.show_mask();
                                }
                                if ui.button("Reset box").clicked() {
                                    let c = self.clean.as_mut().unwrap();
                                    let (lo, hi) = edit::bounds(&c.cloud);
                                    c.bx = CropBox::new(lo, hi);
                                    self.show_mask();
                                }
                            });
                        }
                        Mode::Brush => {
                            ui.horizontal(|ui| {
                                ui.label(egui::RichText::new("Size").color(TEXT));
                                ui.add(egui::Slider::new(&mut self.brush_r, 4.0..=300.0).show_value(false).logarithmic(true));
                            });
                            ui.horizontal(|ui| {
                                ui.label(egui::RichText::new("Depth").color(TEXT));
                                self.brush_through = seg(ui, &["Front", "Through"], self.brush_through as usize) == 1;
                            });
                            ui.horizontal(|ui| {
                                ui.label(egui::RichText::new("Reach").color(TEXT));
                                self.brush_whole = seg(ui, &["Centre", "Whole"], self.brush_whole as usize) == 1;
                            });
                            let note = if self.brush_through { "Deletes every splat under the brush, all the way through." } else { "Deletes only the nearest surface under the brush." };
                            let reach = if self.brush_whole { "Whole: also spikes that reach into the brush." } else { "Centre: only splats centred under the brush, for specks." };
                            ui.label(egui::RichText::new(reach).color(MUTED).size(12.0));
                            ui.label(egui::RichText::new(note).color(MUTED).size(12.0));
                            ui.label(egui::RichText::new("Alt + paint brings splats back · [ ] size").color(MUTED).size(12.0));
                        }
                        _ => {
                            // The preview updates when a slider is let go (or changed without dragging).
                            let c = self.clean.as_mut().unwrap();
                            ui.label(egui::RichText::new("Hide faint").color(TEXT));
                            let a = ui.add(egui::Slider::new(&mut c.min_opacity, 0.0..=0.5).custom_formatter(|v, _| if v <= 0.0 { "off".into() } else { format!("below {:.0}%", v * 100.0) }));
                            ui.label(egui::RichText::new("Hide huge").color(TEXT));
                            let b = ui.add(egui::Slider::new(&mut c.size_q, 0.9..=1.0).custom_formatter(|v, _| if v >= 1.0 { "off".into() } else { format!("biggest {:.1}%", (1.0 - v) * 100.0) }));
                            let update = [a, b].iter().any(|r| r.drag_stopped() || r.changed() && !r.dragged());
                            let c = self.clean.as_ref().unwrap();
                            let hits = self.filter_hits(c).len();
                            ui.label(egui::RichText::new(format!("{} splats hidden", theme::n(hits as u64))).color(MUTED).size(12.0));
                            if update {
                                self.show_mask();
                            }
                            ui.add_space(6.0);
                            if ui.add_enabled(hits > 0, egui::Button::new(egui::RichText::new("Delete them").color(BG)).fill(GLOW)).clicked() {
                                let c = self.clean.as_mut().unwrap();
                                let max_size = if c.size_q >= 1.0 { f32::MAX } else { edit::size_at(&c.cloud, c.size_q) };
                                let hits = edit::faint_or_huge(&c.cloud, &c.edits.keep, c.min_opacity, max_size);
                                c.edits.change(hits, true, false);
                                self.show_mask();
                            }
                        }
                    }
                    ui.separator();
                    let removed = self.clean.as_ref().map_or(0, |c| c.edits.removed());
                    ui.label(egui::RichText::new(format!("{} splats deleted", theme::n(removed as u64))).color(TEXT).size(12.0));
                    ui.horizontal(|ui| {
                        if ui.add(egui::Button::new("Undo").shortcut_text("Ctrl Z")).clicked() {
                            self.undo(ctx, false);
                        }
                        if ui.button("Redo").clicked() {
                            self.undo(ctx, true);
                        }
                        if ui.add_enabled(self.cleanup_dirty(), egui::Button::new("Save")).clicked() {
                            self.save_cleanup(ctx, true);
                        }
                    });
                });
        });
        let _ = ui;
    }
}

/// Where the first original splats go when a cleanup is saved.
pub(super) const ORIGINAL: &str = "splats.original.ply";
