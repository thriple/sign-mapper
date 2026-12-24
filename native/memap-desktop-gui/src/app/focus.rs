//! Focus point tool: click a spot and the timeline's camera keeps looking at it along its path. The
//! point has keyframes of its own: moving it at another time makes it travel there. Tapping Shift
//! shows arrows to move it along one axis.

use super::*;
use super::timeline::AT_KEY;
use crate::edit::Projector;

pub(super) const COLOR: Color32 = Color32::from_rgb(0xff, 0xb4, 0x54);
/// Arrow length and how near the pointer grabs, in pixels.
const ARROW_PX: f32 = 76.0;
const HIT_PX: f32 = 11.0;

#[derive(Default)]
pub(super) struct FocusEdit {
    /// The arrows are shown (Shift taps switch them).
    arrows: bool,
    /// Shift went down and nothing else has been pressed since.
    tap: bool,
    drag: Option<Drag>,
    hover: Option<Grab>,
    /// Where a click would put the point.
    ghost: Option<Vec3>,
}

#[derive(Clone, Copy, PartialEq)]
enum Grab {
    Point,
    Axis(usize),
}

struct Drag {
    what: Grab,
    /// Its focus keyframe, the point's place and distance ahead when the drag began, and the pointer's then.
    key: usize,
    at: Vec3,
    depth: f32,
    from: Pos2,
}

/// The + of a focus point.
pub(super) fn plus(p: &egui::Painter, at: Pos2, r: f32, width: f32, color: Color32) {
    for (extra, w, c) in [(1.0, width + 2.0, Color32::from_black_alpha(170)), (0.0, width, color)] {
        p.line_segment([at - vec2(r + extra, 0.0), at + vec2(r + extra, 0.0)], Stroke::new(w, c));
        p.line_segment([at - vec2(0.0, r + extra), at + vec2(0.0, r + extra)], Stroke::new(w, c));
    }
}

/// The axis arrows at `at` that can be used from here (not those pointing at the viewer): axis, tip on screen.
fn arrows(view: &Projector, at: Vec3) -> Vec<(usize, glam::Vec2)> {
    let Some((mid, depth)) = view.project(at) else { return Vec::new() };
    let len = view.slide(glam::Vec2::new(ARROW_PX, 0.0), depth).length();
    let tips = super::view::AXES.iter().enumerate().filter_map(|(a, axis)| Some((a, view.project(at + axis.0 * len)?.0)));
    tips.filter(|(_, tip)| tip.distance(mid) > 18.0).collect()
}

impl App {
    /// Extra height of the timeline's track for the focus keyframes.
    pub(super) fn focus_lane(&self) -> f32 {
        if self.cams.get(self.tl_cam).is_some_and(|c| !c.focus.is_empty()) { 16.0 } else { 0.0 }
    }

    fn focus_now(&self) -> Option<Vec3> {
        self.cams.get(self.tl_cam)?.focus_at(self.t)
    }

    /// Removes focus keyframe `i`, or the whole focus point.
    pub(super) fn remove_focus(&mut self, i: Option<usize>) {
        self.tl_record();
        let cam = &mut self.cams[self.tl_cam];
        match i {
            Some(i) => drop(cam.focus.remove(i)),
            None => cam.focus.clear(),
        }
        self.tl.focus_sel = None;
        self.camera_changed();
        self.follow_path();
    }

    /// Shift pressed and let go with nothing else in between (Shift-drag still pans).
    fn shift_tapped(&mut self, ctx: &egui::Context) -> bool {
        let mut tapped = false;
        ctx.input(|i| {
            for e in &i.events {
                match e {
                    egui::Event::Key { key: Key::ShiftLeft | Key::ShiftRight, pressed, repeat, .. } => {
                        if *pressed {
                            self.focus.tap |= !repeat;
                        } else {
                            tapped |= std::mem::take(&mut self.focus.tap);
                        }
                    }
                    egui::Event::Key { .. } | egui::Event::PointerButton { .. } | egui::Event::MouseWheel { .. } => self.focus.tap = false,
                    _ => {}
                }
            }
        });
        tapped && self.modal == Modal::None && !ctx.text_edit_focused()
    }

    /// The canvas's left button with the tool; true while the point is dragged (no turning then).
    pub(super) fn focus_input(&mut self, resp: &egui::Response, rect: Rect, ctx: &egui::Context, view: &Projector) -> bool {
        let to_canvas = |p: Pos2| glam::Vec2::new(p.x - rect.left(), p.y - rect.top());
        if self.shift_tapped(ctx) {
            self.focus.arrows = !self.focus.arrows;
        }
        let shift = ctx.input(|i| i.modifiers.shift);
        let point = self.focus_now();
        // Looking through the camera, moving the point turns the view with it: there it's click only.
        let with_arrows = self.focus.arrows;
        let near = |q: Pos2| -> Option<Grab> {
            let at = point?;
            let q = to_canvas(q);
            let (mid, _) = view.project(at)?;
            if mid.distance(q) <= HIT_PX {
                return Some(Grab::Point);
            }
            let hits = arrows(view, at).into_iter().map(|(a, tip)| {
                let line = tip - mid;
                let u = ((q - mid).dot(line) / line.length_squared()).clamp(0.0, 1.1);
                (a, (mid + line * u).distance(q))
            });
            let best = hits.filter(|h| with_arrows && h.1 <= HIT_PX).min_by(|a, b| a.1.total_cmp(&b.1));
            best.map(|h| Grab::Axis(h.0))
        };

        if resp.drag_started_by(egui::PointerButton::Primary)
            && self.through.is_none()
            && let Some(from) = ctx.input(|i| i.pointer.press_origin())
            && let (Some(what), Some(at)) = (near(from), point)
            && let Some((_, depth)) = view.project(at)
        {
            self.playing = false;
            self.tl_record();
            let key = self.cams[self.tl_cam].focus_key(self.t, AT_KEY, at);
            self.tl.sel.clear();
            self.tl.focus_sel = Some(key);
            self.focus.drag = Some(Drag { what, key, at, depth, from });
            self.focus.ghost = None;
        }
        if let Some(d) = &self.focus.drag {
            let (what, key, at, depth, from) = (d.what, d.key, d.at, d.depth, d.from);
            if let Some(q) = resp.interact_pointer_pos() {
                let to = match what {
                    // Along the surface under the pointer; past its edge, level with where it was.
                    Grab::Point => self.measure_pick(view, q, to_canvas(q)).unwrap_or_else(|| at + view.slide(to_canvas(q) - to_canvas(from), depth)),
                    Grab::Axis(a) => {
                        let axis = super::view::AXES[a].0;
                        match (view.along(at, axis, to_canvas(from)), view.along(at, axis, to_canvas(q))) {
                            (Some(s0), Some(s1)) => at + axis * (s1 - s0),
                            _ => at,
                        }
                    }
                };
                if let Some(k) = self.cams[self.tl_cam].focus.get_mut(key) {
                    k.pos = to.into();
                }
            }
            if resp.drag_stopped() {
                self.focus.drag = None;
                self.camera_changed();
            }
            return true;
        }

        let on = |q: &Pos2| self.through.is_none() && near(*q).is_some();
        self.focus.hover = resp.hover_pos().filter(on).and_then(near);
        let pointer = resp.hover_pos().filter(|q| !shift && near(*q).is_none() && !ctx.input(|i| i.pointer.any_down()));
        self.focus.ghost = pointer.and_then(|q| self.measure_pick(view, q, to_canvas(q)));
        if resp.hovered() {
            ctx.set_cursor_icon(if self.focus.hover.is_some() { egui::CursorIcon::Grab } else { egui::CursorIcon::Crosshair });
        }
        if resp.clicked()
            && !shift
            && let Some(q) = resp.interact_pointer_pos()
            && near(q).is_none()
        {
            if self.cams.is_empty() {
                self.toast(ctx, "No camera yet", "Add camera first; the point is for a camera", MUTED);
            } else if let Some(to) = self.measure_pick(view, q, to_canvas(q)) {
                self.playing = false;
                self.tl_record();
                let cam = &mut self.cams[self.tl_cam];
                let key = cam.focus_key(self.t, AT_KEY, to);
                cam.focus[key].pos = to.into();
                let (name, n) = (cam.name.clone(), cam.focus.len());
                self.tl.sel.clear();
                self.tl.focus_sel = Some(key);
                self.camera_changed();
                self.follow_path();
                if n == 1 {
                    self.toast(ctx, format!("{name} looks here now"), "All along its path", OK);
                } else {
                    self.toast(ctx, "Focus keyframe set", format!("{name} · {}", theme::clock(self.t)), OK);
                }
            } else {
                self.toast(ctx, "Nothing there to focus on", "Click on the splats", MUTED);
            }
        }
        false
    }

    /// The point over the view, with the way it travels, and the arrows.
    pub(super) fn draw_focus(&self, ui: &Ui, rect: Rect) {
        let tool = self.mode == Mode::Focus;
        if !tool && !(self.mode == Mode::Orbit && self.through.is_none()) {
            return;
        }
        let view = Projector::new(&self.view.pose, glam::Vec2::new(rect.width(), rect.height()));
        let on = |v: glam::Vec2| pos2(rect.left() + v.x, rect.top() + v.y);
        let p = ui.painter_at(rect);
        if tool
            && let Some((s, _)) = self.focus.ghost.and_then(|g| view.project(g))
        {
            plus(&p, on(s), 7.0, 1.5, COLOR.linear_multiply(0.5));
        }
        let Some(cam) = self.cams.get(self.tl_cam) else { return };
        let Some(at) = cam.focus_at(self.t) else { return };
        let line = |a: Vec3, b: Vec3, width: f32, color: Color32| {
            if let Some((a, b)) = view.segment(a, b) {
                p.line_segment([on(a), on(b)], Stroke::new(width, color));
            }
        };
        if self.through.is_none() {
            line(cam.at(self.t).position(), at, 1.0, COLOR.linear_multiply(0.4));
            for w in cam.focus.windows(2) {
                let spot = |n: usize| cam.focus_at(w[0].t + (w[1].t - w[0].t) * n as f32 / 16.0).unwrap_or(at);
                for n in 0..16 {
                    line(spot(n), spot(n + 1), 1.5, COLOR.linear_multiply(0.7));
                }
            }
            if cam.focus.len() >= 2 {
                for k in &cam.focus {
                    if let Some((s, _)) = view.project(k.pos.into()) {
                        p.circle(on(s), 3.0, COLOR, Stroke::new(1.0, Color32::BLACK));
                    }
                }
            }
        }
        let Some((mid, _)) = view.project(at) else { return };
        let held = self.focus.drag.as_ref().map(|d| d.what).or(self.focus.hover).filter(|_| tool);
        if tool && self.focus.arrows && self.through.is_none() {
            for (a, tip) in arrows(&view, at) {
                let (_, name, color) = super::view::AXES[a];
                let width = if held == Some(Grab::Axis(a)) { 4.0 } else { 2.5 };
                let dir = (tip - mid).normalize();
                let side = glam::Vec2::new(-dir.y, dir.x);
                p.line_segment([on(mid), on(tip)], Stroke::new(width + 2.0, Color32::from_black_alpha(140)));
                p.line_segment([on(mid), on(tip)], Stroke::new(width, color));
                p.add(egui::Shape::convex_polygon(vec![on(tip + dir * 11.0), on(tip + side * 6.0), on(tip - side * 6.0)], color, Stroke::new(1.0, Color32::BLACK)));
                p.text(on(tip + dir * 20.0), Align2::CENTER_CENTER, name, FontId::proportional(12.0), color);
            }
        }
        plus(&p, on(mid), if held == Some(Grab::Point) { 14.0 } else { 11.0 }, 2.5, COLOR);
    }

    /// The tool's card.
    pub(super) fn focus_card(&mut self, ui: &mut Ui, ctx: &egui::Context) {
        let note = |ui: &mut Ui, text: String| ui.label(egui::RichText::new(text).color(MUTED).size(12.0));
        let Some(cam) = self.cams.get(self.tl_cam) else {
            ui.label("Add a camera first: the point is for a camera to look at.");
            return;
        };
        let n = cam.focus.len();
        let has_key = cam.focus.iter().any(|k| (k.t - self.t).abs() <= AT_KEY);
        if n == 0 {
            ui.label(format!("Click a spot. {} will keep looking at it along its path.", cam.name));
            return;
        }
        ui.label(format!("{} looks at the +", cam.name));
        note(ui, if has_key { format!("Moving it changes its keyframe at {}.", theme::clock(self.t)) } else { format!("Moving it here adds a keyframe at {}, and it travels there.", theme::clock(self.t)) });
        if n == 1 && !has_key {
            note(ui, "To just correct it, click its + in the timeline first.".into());
        }
        ui.add_space(6.0);
        ui.checkbox(&mut self.focus.arrows, "Arrows (tap Shift)");
        ui.add_space(4.0);
        if ui.button("Remove focus point").on_hover_text("The camera looks where its keyframes look again").clicked() {
            self.remove_focus(None);
            self.toast(ctx, "Focus point removed", "Ctrl Z brings back", OK);
        }
    }
}
