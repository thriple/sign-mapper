//! Camera paths in the default view (Orbit tool): each camera's path and a stand-in where it is at
//! the playhead. The timeline's camera also shows its keyframes and their Bezier handles, to drag.

use super::*;
use crate::edit::Projector;

const HIT_PX: f32 = 11.0;
/// Straight pieces drawn between two keyframes.
const PIECES: usize = 24;

#[derive(Default)]
pub(super) struct PathEdit {
    drag: Option<Drag>,
    hover: Option<Grab>,
    /// The right-click menu is open for a keyframe here (not on the timeline).
    menu: bool,
}

#[derive(Clone, Copy, PartialEq, Debug)]
enum Grab {
    /// A keyframe of the timeline's camera.
    Key(usize),
    /// Its handle before (0) or after (1) it.
    Handle(usize, usize),
    /// A camera's stand-in.
    Body(usize),
}

struct Drag {
    what: Grab,
    /// Where the pointer went down, and the dragged thing's place and distance ahead then.
    from: Pos2,
    at: Vec3,
    depth: f32,
    /// The keyframe's handles then.
    handles: [Option<Vec3>; 2],
    /// Keyframes that move together: the one grabbed and those holding the camera at the same place.
    together: Vec<usize>,
}

impl App {
    fn paths_shown(&self) -> bool {
        self.stage == Stage::Viewing && self.through.is_none() && matches!(self.mode, Mode::Orbit | Mode::Focus)
    }

    /// Handle offset as shown: a zero one (Smoothing at 0) is put a third of the way along, to be grabbed.
    fn shown_handle(&self, i: usize, side: usize) -> Option<Vec3> {
        let cam = self.cams.get(self.tl_cam)?;
        let h = cam.handle(i, side)?;
        if h.length() > 1e-4 {
            return Some(h);
        }
        let next = if side == 0 { i - 1 } else { i + 1 };
        let along = cam.keys[next].pose.position() - cam.keys[i].pose.position();
        (along.length() > 1e-4).then_some(along / 3.0)
    }

    /// Everything that can be grabbed, and where it is.
    fn grabs(&self) -> Vec<(Grab, Vec3)> {
        let mut out = Vec::new();
        if let Some(cam) = self.cams.get(self.tl_cam) {
            for (i, k) in cam.keys.iter().enumerate() {
                let p = k.pose.position();
                out.push((Grab::Key(i), p));
                for side in 0..2 {
                    if let Some(h) = self.shown_handle(i, side) {
                        out.push((Grab::Handle(i, side), p + h));
                    }
                }
            }
        }
        for (i, cam) in self.cams.iter().enumerate() {
            out.push((Grab::Body(i), cam.at(self.t).position()));
        }
        out
    }

    /// The canvas's mouse over the paths; true while something of theirs is dragged (no turning then).
    pub(super) fn path_input(&mut self, resp: &egui::Response, rect: Rect, ctx: &egui::Context) -> bool {
        if !self.paths_shown() || self.mode != Mode::Orbit || self.cams.is_empty() {
            if self.path.drag.take().is_some() {
                self.camera_changed();
            }
            self.path = Default::default();
            return false;
        }
        let view = Projector::new(&self.view.pose, glam::Vec2::new(rect.width(), rect.height()));
        // The nearest one; on a tie keyframes come before handles, and handles before stand-ins.
        let grabs = self.grabs();
        let near = |q: Pos2| {
            let hits = grabs.iter().filter_map(|&(g, p)| {
                let (s, depth) = view.project(p)?;
                let d = pos2(rect.left() + s.x, rect.top() + s.y).distance(q);
                let last = match g {
                    Grab::Key(_) => 0.0,
                    Grab::Handle(..) => 3.0,
                    Grab::Body(_) => 6.0,
                };
                (d <= HIT_PX).then_some((d + last, g, p, depth))
            });
            hits.min_by(|a, b| a.0.total_cmp(&b.0))
        };
        let c = self.tl_cam;

        if resp.drag_started_by(egui::PointerButton::Primary)
            && let Some(q) = ctx.input(|i| i.pointer.press_origin())
            && let Some((_, what, at, depth)) = near(q)
        {
            let handles = match what {
                Grab::Key(i) | Grab::Handle(i, _) => {
                    self.tl.sel = vec![i];
                    [self.cams[c].handle(i, 0), self.cams[c].handle(i, 1)]
                }
                Grab::Body(_) => [None; 2],
            };
            // A stand-in follows its path; only a camera without keyframes can be put elsewhere.
            if !matches!(what, Grab::Body(i) if !self.cams[i].keys.is_empty()) {
                if let Grab::Body(i) = what {
                    self.tl_cam = i;
                }
                self.playing = false;
                let mut together = Vec::new();
                if let Grab::Key(i) = what {
                    let keys = &self.cams[c].keys;
                    let same = |k: &usize| keys[*k].pose.pos == keys[i].pose.pos;
                    together.extend((0..=i).rev().take_while(same));
                    together.extend((i + 1..keys.len()).take_while(same));
                }
                self.tl_record();
                self.path.drag = Some(Drag { what, from: q, at, depth, handles, together });
            }
        }
        if let Some(d) = &self.path.drag {
            if let Some(q) = resp.interact_pointer_pos() {
                let to = d.at + view.slide(glam::Vec2::new(q.x - d.from.x, q.y - d.from.y), d.depth);
                let alone = ctx.input(|i| i.modifiers.alt);
                let cam = &mut self.cams[self.tl_cam];
                match d.what {
                    Grab::Key(_) => {
                        for &k in &d.together {
                            cam.keys[k].pose.pos = to.into();
                        }
                    }
                    Grab::Handle(i, side) => {
                        let off = to - cam.keys[i].pose.position();
                        cam.set_handle(i, side, off, d.handles, alone);
                    }
                    Grab::Body(_) => cam.pose.pos = to.into(),
                }
            }
            if resp.drag_stopped() {
                self.path.drag = None;
                self.camera_changed();
            }
            return true;
        }

        self.path.hover = resp.hover_pos().and_then(near).map(|h| h.1);
        if self.path.hover.is_some() {
            ctx.set_cursor_icon(egui::CursorIcon::PointingHand);
        }
        if resp.clicked()
            && let Some(q) = resp.interact_pointer_pos()
        {
            match near(q).map(|h| h.1) {
                Some(Grab::Key(i) | Grab::Handle(i, _)) => {
                    self.tl.sel = vec![i];
                    self.t = self.cams[c].keys[i].t;
                    self.playing = false;
                }
                Some(Grab::Body(i)) => self.tl_cam = i,
                None => self.tl.sel.clear(),
            }
        }
        if resp.secondary_clicked() {
            let key = resp.interact_pointer_pos().and_then(near).and_then(|h| match h.1 {
                Grab::Key(i) | Grab::Handle(i, _) => Some(i),
                Grab::Body(_) => None,
            });
            self.path.menu = key.is_some();
            if let Some(i) = key {
                self.tl.sel = vec![i];
                self.tl.menu_key = key;
                self.tl.menu_recorded = false;
            }
        }
        if self.path.menu {
            resp.context_menu(|ui| self.key_menu(ui, ctx));
        }
        false
    }

    /// The paths, stand-ins, keyframes and handles over the view.
    pub(super) fn draw_paths(&self, ui: &Ui, rect: Rect) {
        if !self.paths_shown() {
            return;
        }
        let view = Projector::new(&self.view.pose, glam::Vec2::new(rect.width(), rect.height()));
        let on = |v: glam::Vec2| pos2(rect.left() + v.x, rect.top() + v.y);
        let p = ui.painter_at(rect);
        let line = |a: Vec3, b: Vec3, width: f32, color: Color32| {
            if let Some((a, b)) = view.segment(a, b) {
                p.line_segment([on(a), on(b)], Stroke::new(width + 2.0, Color32::from_black_alpha(120)));
                p.line_segment([on(a), on(b)], Stroke::new(width, color));
            }
        };
        let held = self.path.drag.as_ref().map(|d| d.what).or(self.path.hover);
        // The timeline's camera last, over the others.
        let mut order: Vec<usize> = (0..self.cams.len()).filter(|&i| i != self.tl_cam).collect();
        order.extend((self.tl_cam < self.cams.len()).then_some(self.tl_cam));
        for c in order {
            let cam = &self.cams[c];
            let current = c == self.tl_cam;
            let color = if current { GLOW } else { MUTED };
            for i in 0..cam.keys.len().saturating_sub(1) {
                let at = |n: usize| cam.curve(i, n as f32 / PIECES as f32).position();
                for n in 0..PIECES {
                    line(at(n), at(n + 1), if current { 2.0 } else { 1.5 }, color);
                }
            }
            // The stand-in: a pyramid opening the way it looks, as wide as its FOV, with a tick on top.
            // Left out where the view is right at the camera, which it would only frame.
            let pose = cam.at(self.t);
            let (eye, size) = (pose.position(), self.radius * 0.1);
            if eye.distance(self.view.pose.position()) > size {
                let h = size * (pose.fov_y() / 2.0).tan();
                let (r, u) = (pose.right() * (h * 16.0 / 9.0), pose.up() * h);
                let mid = eye + pose.forward() * size;
                let corners = [mid - r + u, mid + r + u, mid + r - u, mid - r - u];
                let width = if held == Some(Grab::Body(c)) { 2.5 } else { 1.5 };
                for i in 0..4 {
                    line(eye, corners[i], width, color);
                    line(corners[i], corners[(i + 1) % 4], width, color);
                }
                let (a, b, top) = (mid - r * 0.4 + u * 1.15, mid + r * 0.4 + u * 1.15, mid + u * 1.7);
                line(a, b, width, color);
                line(b, top, width, color);
                line(top, a, width, color);
                if let Some((s, _)) = view.project(top) {
                    p.text(on(s) - vec2(0.0, 6.0), Align2::CENTER_BOTTOM, &cam.name, FontId::proportional(12.0), color);
                }
            }
            if !current {
                continue;
            }
            for (i, k) in cam.keys.iter().enumerate() {
                let key = k.pose.position();
                let selected = self.tl.sel.contains(&i);
                for side in 0..2 {
                    let Some(h) = self.shown_handle(i, side) else { continue };
                    let tint = if selected { TEXT } else { TEXT.linear_multiply(0.55) };
                    line(key, key + h, 1.0, tint);
                    if let Some((s, _)) = view.project(key + h) {
                        let r = if held == Some(Grab::Handle(i, side)) { 5.5 } else { 4.0 };
                        p.circle(on(s), r, tint, Stroke::new(1.0, Color32::BLACK));
                    }
                }
                if let Some((s, _)) = view.project(key) {
                    let d = if selected || held == Some(Grab::Key(i)) { 7.5 } else { 6.0 };
                    let at = on(s);
                    let shape = vec![at + vec2(0.0, -d), at + vec2(d, 0.0), at + vec2(0.0, d), at + vec2(-d, 0.0)];
                    let (fill, edge) = if selected { (TEXT, Stroke::new(2.0, OK)) } else { (OK, Stroke::new(1.0, Color32::BLACK)) };
                    p.add(egui::Shape::convex_polygon(shape, fill, edge));
                }
            }
        }
    }
}
