//! The timeline under the splat view: camera picker, play, speed and smoothing, and the track: a
//! ruler with the playhead, keyframes to select (click, Shift-click, Ctrl-drag a box), drag
//! (snapping to 0.1 s; Shift: free) and right-click; wheel zoom, Shift-wheel or middle-drag scroll,
//! Fit; arrow / Home / End / [ ] keys; and the undo history shared with the cleanup tools.

use super::*;
use crate::cams::{FocusKey, Key as CamKey};
use super::view::elide;

/// Keys within this many seconds of the playhead count as "at" it (I updates instead of adding).
pub(super) const AT_KEY: f32 = 0.08;
const SNAP_S: f32 = 0.1;
const SNAP_PX: f32 = 8.0;
const RULER_H: f32 = 18.0;
const KEY_HIT_PX: f32 = 8.0;

#[derive(Default)]
pub(super) struct Tl {
    /// Selected keyframes of the timeline's camera (indices, in any order).
    pub sel: Vec<usize>,
    /// Selected focus keyframe (never along with `sel`).
    pub focus_sel: Option<usize>,
    /// The focus keyframe the right-click menu is for.
    focus_menu: Option<usize>,
    drag: Option<Drag>,
    /// The speed curve is folded away.
    curve_off: bool,
    /// A dot of the speed curve being dragged: its keyframe, and the graph's top speed meanwhile.
    speed_drag: Option<(usize, f32)>,
    /// Visible range: `span` seconds from `start`. Fitted when a camera is first shown, then kept.
    start: f32,
    span: f32,
    fitted: Option<usize>,
    /// The keyframe the right-click menu is for.
    pub menu_key: Option<usize>,
    pub menu_recorded: bool,
    /// The right-click menu is open on the speed curve.
    curve_menu: Option<usize>,
    undo: Vec<KeysSnap>,
    redo: Vec<KeysSnap>,
    /// Which tool each undo step belongs to, oldest first (timeline and cleanup share Ctrl Z).
    hist: Vec<Who>,
    future: Vec<Who>,
    clean_steps: usize,
    /// Measure's lines before each change, and after each undone one.
    measure_undo: Vec<Vec<crate::project::Line>>,
    measure_redo: Vec<Vec<crate::project::Line>>,
}

enum Drag {
    /// Moving the selected keys: every key's time when it began, the one under the pointer, and
    /// the pointer's time then.
    Keys { orig: Vec<f32>, grab: usize, from_t: f32 },
    /// Moving a focus keyframe: its index, and how far its time was from the pointer's.
    Focus { i: usize, off: f32, moved: bool },
    Playhead,
    Pan { from_x: f32, from_start: f32 },
    Box { from: Pos2 },
}

#[derive(Clone, Copy)]
enum Who {
    Clean,
    Timeline,
    Measure,
    Fill,
}

/// A camera's keyframes before a change.
struct KeysSnap {
    cam: usize,
    keys: Vec<CamKey>,
    /// Where it is without keyframes.
    pose: Pose,
    focus: Vec<FocusKey>,
}

/// Ruler steps (seconds); the smallest at least 60 px apart is used.
const STEPS: [f32; 11] = [0.1, 0.25, 0.5, 1.0, 2.0, 5.0, 10.0, 30.0, 60.0, 120.0, 300.0];

impl App {
    /// The speed curve is under the track (it takes two keyframes to have a speed).
    pub(super) fn speed_shown(&self) -> bool {
        !self.tl.curve_off && self.cams.get(self.tl_cam).is_some_and(|c| c.keys.len() >= 2)
    }

    /// Timeline: camera, play, time, smoothing and speed, the track with keyframes, and the folded log.
    pub(super) fn timeline(&mut self, ui: &mut Ui, ctx: &egui::Context) {
        ui.add_space(8.0);
        let mut fit = false;
        ui.horizontal(|ui| {
            ui.label(egui::RichText::new("TIMELINE").size(12.0).color(MUTED).extra_letter_spacing(1.6));
            ui.add_space(8.0);
            let name = self.cams.get(self.tl_cam).map_or("No camera".to_string(), |c| c.name.clone());
            let mut pick = None;
            egui::ComboBox::from_id_salt("tl-cam").selected_text(name).width(150.0).show_ui(ui, |ui| {
                for (i, c) in self.cams.iter().enumerate() {
                    if ui.selectable_label(i == self.tl_cam, &c.name).clicked() {
                        pick = Some(i);
                    }
                }
                if ui.selectable_label(false, egui::RichText::new("Add camera…").color(OK)).clicked() {
                    pick = Some(usize::MAX);
                }
            });
            match pick {
                Some(usize::MAX) => {
                    self.new_name = format!("Camera {}", self.cams.len() + 1);
                    self.new_lens = self.view.pose.lens;
                    self.modal = Modal::AddCamera;
                }
                Some(i) => {
                    self.tl_cam = i;
                    if self.through.is_some() {
                        self.view_through(Some(i));
                    }
                }
                None => {}
            }
            let len = self.cams.get(self.tl_cam).map_or(0.0, Cam::length);
            let play = if self.playing { "⏸" } else { "▶" };
            if ui.add_enabled(len > 0.0, egui::Button::new(play).min_size(vec2(32.0, 26.0))).on_hover_text(if self.playing { "Pause (Space)" } else { "Play (Space)" }).clicked() {
                self.toggle_play();
            }
            ui.label(egui::RichText::new(format!("{} / {}", theme::clock(self.t), theme::clock(len))).monospace().color(MUTED));
            fit = ui.button("Fit").on_hover_text("Show the whole path (or double-click the ruler)").clicked();
            if ui.selectable_label(!self.tl.curve_off, "Speed curve").on_hover_text("Show or hide how fast the camera moves along its path").clicked() {
                self.tl.curve_off = !self.tl.curve_off;
            }
            if !self.tl.sel.is_empty() {
                let n = self.tl.sel.len();
                ui.label(egui::RichText::new(format!("{n} keyframe{} selected · Delete removes", if n == 1 { "" } else { "s" })).size(11.0).color(FAINT));
            }
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if let Some(c) = self.cams.get_mut(self.tl_cam) {
                    let current = SPEEDS.iter().position(|s| (*s - c.speed).abs() < 1e-3).unwrap_or(1);
                    let picked = seg(ui, &["2×", "1×", "0.5×"], 2 - current);
                    let speed = SPEEDS[2 - picked];
                    let mut changed = speed != c.speed;
                    c.speed = speed;
                    ui.label(egui::RichText::new("Speed").color(MUTED));
                    ui.add_space(10.0);
                    changed |= ui.add(egui::Slider::new(&mut c.smoothing, 0.0..=1.0).show_value(false)).on_hover_text("Path smoothing (keyframes whose handles you moved keep their own curve)").changed();
                    ui.label(egui::RichText::new("Smoothing").color(MUTED));
                    if changed {
                        self.camera_changed();
                    }
                }
            });
        });
        self.track(ui, ctx, fit);
        if self.speed_shown() {
            ui.add_space(4.0);
            self.speed_graph(ui, ctx);
        }
        // Folded log.
        ui.add_space(4.0);
        let (row, resp) = ui.allocate_exact_size(vec2(ui.available_width(), 20.0), Sense::click());
        let k = ctx.animate_bool_with_time(Id::new("log-open"), self.log_open, 0.15);
        let a = pos2(row.left() + 8.0, row.center().y);
        let rot = egui::emath::Rot2::from_angle(k * std::f32::consts::FRAC_PI_2);
        let tri = [vec2(-3.0, -4.0), vec2(4.0, 0.0), vec2(-3.0, 4.0)].map(|v| a + rot * v);
        ui.painter().add(egui::Shape::convex_polygon(tri.to_vec(), MUTED, Stroke::NONE));
        let last = self.log.last().cloned().unwrap_or_default();
        ui.painter().text(pos2(row.left() + 20.0, row.center().y), Align2::LEFT_CENTER, elide(&last, 140), FontId::monospace(11.0), FAINT);
        if resp.on_hover_text(if self.log_open { "Hide the log" } else { "Show the log" }).clicked() {
            self.log_open = !self.log_open;
        }
        if self.log_open {
            log_lines(ui, &self.log, &self.log_at, 140.0);
        }
        ui.add_space(6.0);
    }

    /// The track: ruler, path, keyframes and playhead, and everything the mouse does there.
    fn track(&mut self, ui: &mut Ui, ctx: &egui::Context, fit: bool) {
        let (rect, resp) = ui.allocate_exact_size(vec2(ui.available_width(), 56.0 + self.focus_lane()), Sense::click_and_drag());
        let c = self.tl_cam;
        let len = self.cams.get(c).map_or(0.0, Cam::length);
        let nkeys = self.cams.get(c).map_or(0, |cam| cam.keys.len());
        self.tl.sel.retain(|&i| i < nkeys);
        let focus: Vec<f32> = self.cams.get(c).map(|cam| cam.focus.iter().map(|k| k.t).collect()).unwrap_or_default();
        if !self.tl.sel.is_empty() || self.tl.focus_sel.is_some_and(|i| i >= focus.len()) {
            self.tl.focus_sel = None;
        }
        if self.tl.fitted != Some(c) || fit || self.tl.span <= 0.0 {
            if self.tl.fitted != Some(c) {
                self.tl.sel.clear();
            }
            self.tl.fitted = Some(c);
            self.tl.start = 0.0;
            self.tl.span = (len.max(self.t) * 1.1).max(10.0).ceil();
        }
        // While playing, page along so the playhead stays in view.
        if self.playing && self.t > self.tl.start + self.tl.span {
            self.tl.start = (self.t - self.tl.span * 0.1).max(0.0);
        }
        let (left, width) = (rect.left() + 12.0, (rect.width() - 24.0).max(1.0));
        let (start, span) = (self.tl.start, self.tl.span);
        let x_of = |t: f32| left + width * (t - start) / span;
        let t_of = |x: f32| start + (x - left) / width * span;
        let key_y = rect.top() + RULER_H + (56.0 - RULER_H) / 2.0;
        // Focus keyframes have a lane of their own under the camera's, once there is one.
        let focus_top = rect.top() + 54.0;
        let focus_y = focus_top + 8.0;
        let (shift, command) = ctx.input(|i| (i.modifiers.shift, i.modifiers.command));
        let times = self.cams.get(c).map(Cam::times).unwrap_or_default();
        let key_at = |p: Pos2| -> Option<usize> {
            if p.y < rect.top() + RULER_H || p.y >= focus_top {
                return None;
            }
            times.iter().enumerate().map(|(i, t)| (i, (x_of(*t) - p.x).abs())).filter(|(_, d)| *d <= KEY_HIT_PX).min_by(|a, b| a.1.total_cmp(&b.1)).map(|(i, _)| i)
        };
        let focus_at = |p: Pos2| -> Option<usize> {
            if p.y < focus_top {
                return None;
            }
            (0..focus.len()).map(|i| (i, (x_of(focus[i]) - p.x).abs())).filter(|(_, d)| *d <= KEY_HIT_PX).min_by(|a, b| a.1.total_cmp(&b.1)).map(|(i, _)| i)
        };
        // The playhead snaps to keyframes a few pixels away (Shift: free).
        let snap_playhead = |t: f32| -> f32 {
            if shift {
                return t;
            }
            times.iter().chain(&focus).copied().filter(|k| (x_of(*k) - x_of(t)).abs() <= SNAP_PX).min_by(|a, b| (a - t).abs().total_cmp(&(b - t).abs())).unwrap_or(t)
        };
        let t_max = (start + span).max(len);

        // ----- mouse -----
        let origin = ctx.input(|i| i.pointer.press_origin());
        if resp.double_clicked() && origin.is_some_and(|p| p.y < rect.top() + RULER_H) {
            self.tl.start = 0.0;
            self.tl.span = (len.max(self.t) * 1.1).max(10.0).ceil();
        } else if resp.clicked()
            && let Some(p) = resp.interact_pointer_pos()
        {
            self.tl.focus_sel = focus_at(p);
            match key_at(p) {
                _ if self.tl.focus_sel.is_some() => {
                    self.tl.sel.clear();
                    self.t = focus[self.tl.focus_sel.unwrap_or(0)];
                    self.playing = false;
                    self.follow_path();
                }
                Some(k) if shift => {
                    if let Some(at) = self.tl.sel.iter().position(|&i| i == k) {
                        self.tl.sel.remove(at);
                    } else {
                        self.tl.sel.push(k);
                    }
                }
                Some(k) => {
                    self.tl.sel = vec![k];
                    self.t = times[k];
                    self.playing = false;
                    self.follow_path();
                }
                None => {
                    if !shift {
                        self.tl.sel.clear();
                    }
                    self.t = snap_playhead(t_of(p.x)).clamp(0.0, t_max);
                    self.playing = false;
                    self.follow_path();
                }
            }
        }
        if resp.secondary_clicked()
            && let Some(p) = resp.interact_pointer_pos()
        {
            self.tl.menu_key = key_at(p);
            self.tl.focus_menu = focus_at(p);
            self.tl.menu_recorded = false;
            if self.tl.focus_menu.is_some() {
                self.tl.sel.clear();
                self.tl.focus_sel = self.tl.focus_menu;
            }
            if let Some(k) = self.tl.menu_key {
                self.tl.sel = vec![k];
            }
        }
        if resp.drag_started_by(egui::PointerButton::Middle) {
            self.tl.drag = Some(Drag::Pan { from_x: origin.map_or(0.0, |p| p.x), from_start: start });
        } else if resp.drag_started_by(egui::PointerButton::Primary)
            && let Some(p) = origin
        {
            let on_focus = focus_at(p);
            self.tl.focus_sel = on_focus;
            self.tl.drag = match key_at(p) {
                _ if let Some(i) = on_focus => {
                    self.tl.sel.clear();
                    self.tl_record();
                    Some(Drag::Focus { i, off: focus[i] - t_of(p.x), moved: false })
                }
                Some(k) => {
                    if !self.tl.sel.contains(&k) {
                        if shift {
                            self.tl.sel.push(k);
                        } else {
                            self.tl.sel = vec![k];
                        }
                    }
                    self.tl_record();
                    Some(Drag::Keys { orig: times.clone(), grab: k, from_t: t_of(p.x) })
                }
                None if command && p.y >= rect.top() + RULER_H => {
                    Some(Drag::Box { from: p })
                }
                None => {
                    if !shift {
                        self.tl.sel.clear();
                    }
                    Some(Drag::Playhead)
                }
            };
        }
        let pointer = resp.interact_pointer_pos();
        let mut tip = None;
        match (&self.tl.drag, pointer) {
            (Some(Drag::Keys { orig, grab, from_t }), Some(p)) => {
                let (orig, grab, from_t) = (orig.clone(), *grab, *from_t);
                let mut target = orig[grab] + t_of(p.x) - from_t;
                if !shift {
                    target = (target / SNAP_S).round() * SNAP_S;
                }
                let sel = self.tl.sel.clone();
                if let Some(cam) = self.cams.get_mut(c) {
                    cam.move_keys(&orig, &sel, target - orig[grab]);
                    self.t = cam.keys[grab].t;
                    tip = Some((pos2(x_of(self.t), key_y - 16.0), format!("{:.2} s", self.t)));
                }
                self.playing = false;
                self.follow_path();
            }
            (Some(Drag::Focus { i, off, .. }), Some(p)) => {
                let (i, off) = (*i, *off);
                let mut t = t_of(p.x) + off;
                if !shift {
                    t = (t / SNAP_S).round() * SNAP_S;
                }
                if let Some(cam) = self.cams.get_mut(c) {
                    cam.set_focus_time(i, t);
                    self.t = cam.focus[i].t;
                    self.tl.drag = Some(Drag::Focus { i, off, moved: self.t != focus[i] || matches!(self.tl.drag, Some(Drag::Focus { moved: true, .. })) });
                    tip = Some((pos2(x_of(self.t), focus_y - 16.0), format!("{:.2} s", self.t)));
                }
                self.playing = false;
                self.follow_path();
            }
            (Some(Drag::Playhead), Some(p)) => {
                self.t = snap_playhead(t_of(p.x)).clamp(0.0, t_max);
                self.playing = false;
                self.follow_path();
            }
            (Some(Drag::Pan { from_x, from_start }), Some(p)) => {
                self.tl.start = (from_start - (p.x - from_x) / width * span).max(0.0);
            }
            (Some(Drag::Box { from }), Some(p)) => {
                if let Some(cam) = self.cams.get(c) {
                    self.tl.sel = cam.keys_between(t_of(from.x), t_of(p.x));
                }
            }
            _ => {}
        }
        if resp.drag_stopped() {
            let drag = self.tl.drag.take();
            if let Some(Drag::Focus { moved, .. }) = drag {
                if moved { self.camera_changed() } else { self.tl_forget() }
            }
            if let Some(Drag::Keys { orig, .. }) = drag {
                if self.cams.get(c).is_some_and(|cam| cam.times() == orig) {
                    self.tl_forget(); // didn't actually move
                } else {
                    self.camera_changed();
                }
            }
        }
        // Wheel: zoom about the pointer; Shift-wheel (or a sideways wheel) scrolls.
        if let Some(h) = resp.hover_pos() {
            let d = ctx.input(|i| i.smooth_scroll_delta);
            let side = if shift { d.y + d.x } else { d.x };
            if side != 0.0 {
                self.tl.start = (self.tl.start - side / width * span).max(0.0);
            } else if d.y != 0.0 {
                let anchor = t_of(h.x);
                self.tl.span = (span * (-d.y * 0.002).exp()).clamp(1.0, 3600.0);
                self.tl.start = (anchor - (h.x - left) / width * self.tl.span).max(0.0);
            }
        }
        // Right-click menu on a keyframe.
        if self.tl.focus_menu.is_some() {
            resp.context_menu(|ui| self.focus_menu(ui));
        } else if self.tl.menu_key.is_some() {
            resp.context_menu(|ui| self.key_menu(ui, ctx));
        }

        // ----- drawing (with the range as it is now) -----
        let (start, span) = (self.tl.start, self.tl.span);
        let x_of = |t: f32| left + width * (t - start) / span;
        let p = ui.painter_at(rect);
        p.rect_filled(rect, CornerRadius::same(8), BUTTON);
        let ruler = Rect::from_min_max(rect.min, pos2(rect.right(), rect.top() + RULER_H));
        p.rect_filled(ruler, CornerRadius { nw: 8, ne: 8, sw: 0, se: 0 }, Color32::from_rgb(0x12, 0x16, 0x19));
        let step = STEPS.iter().copied().find(|s| width * s / span >= 60.0).unwrap_or(600.0);
        let mut t = (start / step).floor() * step;
        while t <= start + span + step {
            let x = x_of(t);
            if x >= rect.left() && x <= rect.right() {
                p.vline(x, rect.y_range(), Stroke::new(1.0, Color32::from_rgb(0x1c, 0x22, 0x27)));
                let label = if step < 1.0 { format!("{t:.2}").trim_end_matches('0').trim_end_matches('.').to_string() + " s" } else { theme::clock(t) };
                p.text(pos2(x + 4.0, rect.top() + 3.0), Align2::LEFT_TOP, label, FontId::monospace(9.0), Color32::from_rgb(0x4b, 0x54, 0x5b));
            }
            t += step;
        }
        match self.cams.get(c) {
            None => {
                p.text(pos2(rect.center().x, key_y), Align2::CENTER_CENTER, "Add a camera, then press I to set keyframes", FontId::proportional(11.0), MUTED);
            }
            Some(cam) if cam.keys.is_empty() => {
                p.text(pos2(rect.center().x, key_y), Align2::CENTER_CENTER, format!("View {} (View menu or 1), then press I", cam.name), FontId::proportional(11.0), MUTED);
            }
            Some(cam) => {
                // The path's extent, then the keys.
                let (a, b) = (x_of(cam.keys[0].t), x_of(cam.path_end()));
                p.line_segment([pos2(a, key_y), pos2(b, key_y)], Stroke::new(2.0, Color32::from_rgb(0x2a, 0x33, 0x38)));
                let hover = resp.hover_pos().and_then(key_at);
                for (i, k) in cam.keys.iter().enumerate() {
                    let at = pos2(x_of(k.t), key_y);
                    if at.x < rect.left() - 8.0 || at.x > rect.right() + 8.0 {
                        continue;
                    }
                    let selected = self.tl.sel.contains(&i);
                    let d = if hover == Some(i) || selected { 7.5 } else { 6.0 };
                    let shape = vec![at + vec2(0.0, -d), at + vec2(d, 0.0), at + vec2(0.0, d), at + vec2(-d, 0.0)];
                    let (fill, stroke) = if selected { (TEXT, Stroke::new(2.0, OK)) } else { (OK, Stroke::NONE) };
                    p.add(egui::Shape::convex_polygon(shape, fill, stroke));
                }
            }
        }
        if let Some(cam) = self.cams.get(c).filter(|cam| !cam.focus.is_empty()) {
            p.hline(rect.x_range(), focus_top, Stroke::new(1.0, Color32::from_rgb(0x1c, 0x22, 0x27)));
            if x_of(0.0) >= left - 1.0 {
                // Clear of the marks: at the right end.
                p.text(pos2(rect.right() - 6.0, focus_y), Align2::RIGHT_CENTER, "focus", FontId::proportional(10.0), FAINT);
            }
            if cam.focus.len() >= 2 {
                p.line_segment([pos2(x_of(cam.focus[0].t), focus_y), pos2(x_of(cam.focus[cam.focus.len() - 1].t), focus_y)], Stroke::new(2.0, Color32::from_rgb(0x2a, 0x33, 0x38)));
            }
            let hover = resp.hover_pos().and_then(focus_at);
            for (i, k) in cam.focus.iter().enumerate() {
                let selected = self.tl.focus_sel == Some(i);
                super::focus::plus(&p, pos2(x_of(k.t), focus_y), if selected || hover == Some(i) { 7.0 } else { 5.5 }, 2.0, if selected { TEXT } else { super::focus::COLOR });
            }
        }
        if let (Some(Drag::Box { from }), Some(q)) = (&self.tl.drag, pointer) {
            let r = Rect::from_two_pos(pos2(from.x, rect.top() + RULER_H + 2.0), pos2(q.x, rect.bottom() - 2.0));
            p.rect_filled(r, CornerRadius::same(3), Color32::from_rgba_unmultiplied(0xd9, 0xff, 0x3d, 24));
            p.rect_stroke(r, CornerRadius::same(3), Stroke::new(1.0, GLOW), StrokeKind::Inside);
        }
        // Playhead, with a handle in the ruler.
        let x = x_of(self.t);
        if x >= rect.left() && x <= rect.right() {
            p.vline(x, rect.y_range(), Stroke::new(2.0, GLOW));
            let h = rect.top() + 2.0;
            p.add(egui::Shape::convex_polygon(vec![pos2(x - 6.0, h), pos2(x + 6.0, h), pos2(x + 6.0, h + 8.0), pos2(x, h + 14.0), pos2(x - 6.0, h + 8.0)], GLOW, Stroke::NONE));
        }
        if let Some((at, text)) = tip {
            let g = p.layout_no_wrap(text, FontId::monospace(10.0), TEXT);
            let r = Rect::from_center_size(at, g.size() + vec2(10.0, 4.0));
            p.rect_filled(r, CornerRadius::same(4), Color32::from_rgba_unmultiplied(10, 12, 14, 230));
            p.galley(r.min + vec2(5.0, 2.0), g, TEXT);
        }
        let hint = if self.cams.get(c).is_some_and(|cam| !cam.keys.is_empty()) {
            "Click or drag a keyframe · Shift-click adds to the selection · Ctrl-drag selects a range · right-click for more · wheel zooms, Shift-wheel scrolls"
        } else {
            ""
        };
        if !hint.is_empty() {
            resp.on_hover_text(hint);
        }
    }

    /// The speed curve under the track, on the same time scale: a dot on each keyframe to drag up
    /// (faster) or down (slower, to a stop at the bottom).
    fn speed_graph(&mut self, ui: &mut Ui, ctx: &egui::Context) {
        const DOT_PX: f32 = 10.0;
        let c = self.tl_cam;
        let (rect, resp) = ui.allocate_exact_size(vec2(ui.available_width(), 72.0), Sense::click_and_drag());
        let cam = &self.cams[c];
        let curve = cam.speeds(24);
        let mean = (0..cam.keys.len() - 1).map(|i| cam.pace(i) * (cam.keys[i + 1].t - cam.keys[i].t)).sum::<f32>() / cam.path_end().max(1e-6);
        let top = match self.tl.speed_drag {
            Some((_, top)) => top,
            None => curve.iter().map(|p| p.1).fold(mean * 1.2, f32::max) * 1.25,
        }
        .max(1e-6);
        let (left, width) = (rect.left() + 12.0, (rect.width() - 24.0).max(1.0));
        let (start, span) = (self.tl.start, self.tl.span);
        let (low, high) = (rect.bottom() - 8.0, rect.top() + 6.0);
        let at = |t: f32, v: f32| pos2(left + width * (t - start) / span, low - (low - high) * v / top);
        let dots: Vec<Pos2> = cam.keys.iter().enumerate().map(|(k, key)| at(key.t, cam.key_speed(k))).collect();
        let near = |q: Pos2| (0..dots.len()).filter(|&k| dots[k].distance(q) <= DOT_PX).min_by(|&a, &b| dots[a].distance(q).total_cmp(&dots[b].distance(q)));

        // ----- mouse -----
        if resp.drag_started_by(egui::PointerButton::Primary)
            && let Some(k) = ctx.input(|i| i.pointer.press_origin()).and_then(near)
        {
            self.tl.sel = vec![k];
            self.playing = false;
            self.tl_record();
            self.tl.speed_drag = Some((k, top));
        }
        let mut tip = None;
        if let Some((k, _)) = self.tl.speed_drag {
            if let Some(q) = resp.interact_pointer_pos()
                && let Some(cam) = self.cams.get_mut(c)
                && k < cam.keys.len()
            {
                let plain = cam.plain_speed(k);
                let px = (low - high) * plain / top; // the automatic speed's height
                let mut speed = if px > 0.5 { ((low - q.y) / px).clamp(0.0, crate::cams::MAX_SPEED) } else { 1.0 };
                // Catches at a stop and at the automatic speed (Shift: free).
                if !ctx.input(|i| i.modifiers.shift) {
                    for stop in [0.0, 1.0] {
                        if (speed - stop).abs() * px < 5.0 {
                            speed = stop;
                        }
                    }
                }
                cam.keys[k].speed = (speed != 1.0).then_some(speed);
                tip = Some(match speed {
                    _ if px <= 0.5 => "Stands still here".to_string(),
                    0.0 => "Stops here".into(),
                    1.0 => "Automatic".into(),
                    s => format!("{:.0}% of average", s * plain / mean.max(1e-6) * 100.0),
                });
                self.follow_path();
            }
            if resp.drag_stopped() {
                self.tl.speed_drag = None;
                self.camera_changed();
            }
        } else if resp.clicked()
            && let Some(q) = resp.interact_pointer_pos()
        {
            self.playing = false;
            match near(q) {
                Some(k) => {
                    self.tl.sel = vec![k];
                    self.t = self.cams[c].keys[k].t;
                }
                None => self.t = (start + (q.x - left) / width * span).max(0.0),
            }
            self.follow_path();
        }
        if resp.secondary_clicked() {
            self.tl.curve_menu = resp.interact_pointer_pos().and_then(near);
            if let Some(k) = self.tl.curve_menu {
                self.tl.sel = vec![k];
                self.tl.menu_key = Some(k);
                self.tl.menu_recorded = false;
            }
        }
        if self.tl.curve_menu.is_some() {
            resp.context_menu(|ui| self.key_menu(ui, ctx));
        }

        // ----- drawing -----
        let Some(cam) = self.cams.get(c) else { return };
        let p = ui.painter_at(rect);
        p.rect_filled(rect, CornerRadius::same(8), BUTTON);
        let rule = Stroke::new(1.0, Color32::from_rgb(0x1c, 0x22, 0x27));
        p.hline(rect.x_range(), low, rule);
        p.hline(rect.x_range(), at(0.0, mean).y, rule);
        let line: Vec<Pos2> = cam.speeds(24).into_iter().map(|(t, v)| at(t, v)).collect();
        p.add(egui::Shape::line(line, Stroke::new(2.0, GLOW)));
        let small = |y: f32, text: &str| p.text(pos2(rect.right() - 6.0, y), Align2::RIGHT_BOTTOM, text, FontId::proportional(10.0), FAINT);
        small(at(0.0, mean).y, "average speed");
        small(low, "stopped");
        let hover = resp.hover_pos().and_then(near);
        for (k, key) in cam.keys.iter().enumerate() {
            let q = at(key.t, cam.key_speed(k));
            let selected = self.tl.sel.contains(&k);
            let (fill, edge) = if selected { (TEXT, Stroke::new(2.0, OK)) } else { (OK, Stroke::new(1.0, Color32::BLACK)) };
            p.circle(q, if selected || hover == Some(k) { 6.0 } else { 4.5 }, fill, edge);
            if let (Some(text), true) = (&tip, selected) {
                let g = p.layout_no_wrap(text.clone(), FontId::proportional(11.0), TEXT);
                let size = g.size() + vec2(10.0, 4.0);
                let x = if q.x + 12.0 + size.x > rect.right() { q.x - 12.0 - size.x } else { q.x + 12.0 };
                let r = Rect::from_min_size(pos2(x, (q.y - size.y / 2.0).clamp(rect.top() + 2.0, rect.bottom() - size.y - 2.0)), size);
                p.rect_filled(r, CornerRadius::same(4), Color32::from_rgba_unmultiplied(10, 12, 14, 230));
                p.galley(r.min + vec2(5.0, 2.0), g, TEXT);
            }
        }
        let x = at(self.t, 0.0).x;
        if x >= rect.left() && x <= rect.right() {
            p.vline(x, rect.y_range(), Stroke::new(1.5, GLOW.linear_multiply(0.6)));
        }
        if self.tl.speed_drag.is_none() {
            resp.on_hover_text("Drag a dot down to slow the camera there (all the way: it stops), up to speed it up · the times of the keyframes stay · right-click for more");
        }
    }

    /// Right-click menu for one keyframe.
    pub(super) fn key_menu(&mut self, ui: &mut Ui, ctx: &egui::Context) {
        let c = self.tl_cam;
        let Some(k) = self.tl.menu_key.filter(|&k| self.cams.get(c).is_some_and(|cam| k < cam.keys.len())) else {
            ui.close();
            return;
        };
        let looking = self.through == Some(c);
        if ui.add_enabled(looking, egui::Button::new("Update to this view")).on_disabled_hover_text("Look through this camera first (1)").clicked() {
            self.tl_record();
            self.cams[c].keys[k].pose = self.view.pose;
            self.camera_changed();
            self.toast(ctx, "Keyframe updated", format!("{} · {}", self.cams[c].name, theme::clock(self.cams[c].keys[k].t)), OK);
            ui.close();
        }
        if ui.button("Duplicate at playhead").clicked() {
            self.tl_record();
            match self.cams[c].duplicate_at(k, self.t, AT_KEY) {
                Some(i) => {
                    self.tl.sel = vec![i];
                    self.camera_changed();
                }
                None => {
                    self.tl_forget();
                    self.toast(ctx, "A keyframe is already at the playhead", "Move the playhead first", MUTED);
                }
            }
            ui.close();
        }
        ui.horizontal(|ui| {
            ui.label("Time");
            let mut t = self.cams[c].keys[k].t;
            if ui.add(egui::DragValue::new(&mut t).speed(0.05).range(0.0..=3600.0).max_decimals(2).suffix(" s")).changed() {
                if !self.tl.menu_recorded {
                    self.tl_record();
                    self.tl.menu_recorded = true;
                }
                self.cams[c].set_time(k, t);
                self.camera_changed();
            }
        });
        if ui.button("Hold here for 1 s").on_hover_text("The camera stands still; later keyframes move along. Drag the copy to change how long.").clicked() {
            self.tl_record();
            self.cams[c].hold(k, 1.0);
            self.tl.sel = vec![k + 1];
            self.camera_changed();
            self.follow_path();
            ui.close();
        }
        if self.cams[c].keys[k].speed.is_some() && ui.button("Automatic speed").on_hover_text("Forget the speed set on the speed curve").clicked() {
            self.tl_record();
            self.cams[c].keys[k].speed = None;
            self.camera_changed();
            self.follow_path();
            ui.close();
        }
        if self.cams[c].keys[k].handles != [None; 2] && ui.button("Automatic curve").on_hover_text("Forget the handles set by hand").clicked() {
            self.tl_record();
            self.cams[c].keys[k].handles = [None; 2];
            self.camera_changed();
            self.follow_path();
            ui.close();
        }
        ui.separator();
        if ui.button(egui::RichText::new("Delete").color(theme::BAD)).clicked() {
            self.tl_record();
            self.cams[c].remove_keys(&[k]);
            self.tl.sel.clear();
            self.camera_changed();
            ui.close();
        }
    }

    /// Right-click menu for one focus keyframe.
    fn focus_menu(&mut self, ui: &mut Ui) {
        let c = self.tl_cam;
        let Some(i) = self.tl.focus_menu.filter(|&i| self.cams.get(c).is_some_and(|cam| i < cam.focus.len())) else {
            ui.close();
            return;
        };
        ui.horizontal(|ui| {
            ui.label("Time");
            let mut t = self.cams[c].focus[i].t;
            if ui.add(egui::DragValue::new(&mut t).speed(0.05).range(0.0..=3600.0).max_decimals(2).suffix(" s")).changed() {
                if !self.tl.menu_recorded {
                    self.tl_record();
                    self.tl.menu_recorded = true;
                }
                self.cams[c].set_focus_time(i, t);
                self.camera_changed();
                self.follow_path();
            }
        });
        ui.separator();
        if ui.button(egui::RichText::new("Delete").color(theme::BAD)).clicked() {
            self.remove_focus(Some(i));
            ui.close();
        }
    }

    // ----- keyboard -----

    /// Timeline keys, with no dialog open. Returns true when Esc was used (clearing the selection).
    pub(super) fn timeline_keys(&mut self, ctx: &egui::Context) -> bool {
        let c = self.tl_cam;
        let Some(cam) = self.cams.get(c) else { return false };
        let (left, right, home, end, prev, next, del, esc, shift) = ctx.input(|i| {
            (
                i.key_pressed(Key::ArrowLeft),
                i.key_pressed(Key::ArrowRight),
                i.key_pressed(Key::Home),
                i.key_pressed(Key::End),
                i.key_pressed(Key::OpenBracket),
                i.key_pressed(Key::CloseBracket),
                i.key_pressed(Key::Delete) || i.key_pressed(Key::Backspace),
                i.key_pressed(Key::Escape),
                i.modifiers.shift,
            )
        });
        let len = cam.length();
        let mut times = cam.times();
        times.extend(cam.focus.iter().map(|k| k.t));
        times.sort_by(f32::total_cmp);
        let mut moved = None;
        if left || right {
            let step = if shift { 1.0 } else { 1.0 / 30.0 };
            moved = Some((self.t + if right { step } else { -step }).max(0.0));
        }
        if home {
            moved = Some(0.0);
        }
        if end {
            moved = Some(len);
        }
        if prev && let Some(t) = times.iter().rev().find(|t| **t < self.t - 1e-3) {
            moved = Some(*t);
        }
        if next && let Some(t) = times.iter().find(|t| **t > self.t + 1e-3) {
            moved = Some(*t);
        }
        if let Some(t) = moved {
            self.t = t;
            self.playing = false;
            self.follow_path();
            // Keep it in view.
            if t < self.tl.start || t > self.tl.start + self.tl.span {
                self.tl.start = (t - self.tl.span * 0.5).max(0.0);
            }
        }
        if del && !self.tl.sel.is_empty() {
            let n = self.tl.sel.len();
            let sel = std::mem::take(&mut self.tl.sel);
            self.tl_record();
            self.cams[c].remove_keys(&sel);
            self.camera_changed();
            self.toast(ctx, if n == 1 { "Keyframe removed".to_string() } else { format!("{n} keyframes removed") }, "Ctrl Z brings back", OK);
        }
        if del && self.tl.sel.is_empty() && let Some(i) = self.tl.focus_sel {
            self.remove_focus(Some(i));
            self.toast(ctx, "Focus keyframe removed", "Ctrl Z brings back", OK);
        }
        if esc && (!self.tl.sel.is_empty() || self.tl.focus_sel.is_some()) {
            self.tl.sel.clear();
            self.tl.focus_sel = None;
            return true;
        }
        false
    }

    /// I: sets a keyframe at the playhead on the camera being looked through, or updates the one there.
    /// The playhead stays put.
    pub(super) fn set_keyframe(&mut self, ctx: &egui::Context, c: usize) {
        let pose = self.view.pose;
        let t = self.t;
        self.tl_record();
        let (i, updated) = self.cams[c].set_key(t, pose, AT_KEY);
        self.tl.sel = vec![i];
        let name = self.cams[c].name.clone();
        self.camera_changed();
        self.toast(ctx, if updated { "Keyframe updated" } else { "Keyframe set" }, format!("{name} · {}", theme::clock(self.cams[c].keys[i].t)), OK);
    }

    // ----- undo (shared with cleanup) -----

    /// Before a timeline change: keeps the camera's keyframes for Ctrl Z.
    pub(super) fn tl_record(&mut self) {
        let c = self.tl_cam;
        let Some(cam) = self.cams.get(c) else { return };
        self.tl.undo.push(KeysSnap { cam: c, keys: cam.keys.clone(), pose: cam.pose, focus: cam.focus.clone() });
        self.tl.redo.clear();
        self.tl.hist.push(Who::Timeline);
        self.tl.future.clear();
    }

    /// Before a Measure change: keeps the lines for Ctrl Z.
    pub(super) fn measure_record(&mut self, before: Vec<crate::project::Line>) {
        self.tl.measure_undo.push(before);
        self.tl.measure_redo.clear();
        self.tl.hist.push(Who::Measure);
        self.tl.future.clear();
    }

    /// After a fill: Ctrl Z swaps the splats back. Only the latest fill can be undone (its
    /// splats from before are the ones kept), so older fill steps are dropped, and so are cleanup
    /// steps, which the fill saved into the splats.
    pub(super) fn fill_record(&mut self) {
        self.tl.hist.retain(|w| !matches!(w, Who::Fill | Who::Clean));
        self.tl.future.retain(|w| !matches!(w, Who::Fill | Who::Clean));
        self.tl.hist.push(Who::Fill);
        self.tl.future.clear();
    }

    /// Drops the last [`tl_record`](Self::tl_record) (nothing changed after all).
    pub(super) fn tl_forget(&mut self) {
        self.tl.undo.pop();
        if let Some(at) = self.tl.hist.iter().rposition(|w| matches!(w, Who::Timeline)) {
            self.tl.hist.remove(at);
        }
    }

    /// Notes cleanup steps made since the last frame, so Ctrl Z undoes in the order things were done.
    pub(super) fn sync_clean_history(&mut self) {
        let steps = self.clean.as_ref().map_or(0, |c| c.edits.steps());
        if steps > self.tl.clean_steps {
            for _ in self.tl.clean_steps..steps {
                self.tl.hist.push(Who::Clean);
            }
            self.tl.future.clear();
            self.tl.redo.clear();
        }
        self.tl.clean_steps = steps;
    }

    /// Ctrl Z / Ctrl Shift Z: undoes or redoes the latest step, timeline or cleanup.
    pub(super) fn undo_any(&mut self, ctx: &egui::Context, redo: bool) {
        let who = if redo { self.tl.future.pop() } else { self.tl.hist.pop() };
        match who {
            Some(Who::Timeline) => {
                let snap = if redo { self.tl.redo.pop() } else { self.tl.undo.pop() };
                if let Some(s) = snap
                    && let Some(cam) = self.cams.get_mut(s.cam)
                {
                    let now = std::mem::replace(&mut cam.keys, s.keys);
                    let back = KeysSnap { cam: s.cam, keys: now, pose: std::mem::replace(&mut cam.pose, s.pose), focus: std::mem::replace(&mut cam.focus, s.focus) };
                    if redo { self.tl.undo.push(back) } else { self.tl.redo.push(back) }
                    self.tl.sel.clear();
                    self.tl.focus_sel = None;
                    self.camera_changed();
                    self.follow_path();
                    self.toast(ctx, if redo { "Timeline change redone" } else { "Timeline change undone" }, "", OK);
                }
                if redo { self.tl.hist.push(Who::Timeline) } else { self.tl.future.push(Who::Timeline) }
            }
            Some(Who::Clean) => {
                self.undo(ctx, redo);
                if redo { self.tl.hist.push(Who::Clean) } else { self.tl.future.push(Who::Clean) }
                self.tl.clean_steps = self.clean.as_ref().map_or(0, |c| c.edits.steps());
            }
            Some(Who::Fill) => {
                if self.swap_fill(ctx, redo) {
                    if redo { self.tl.hist.push(Who::Fill) } else { self.tl.future.push(Who::Fill) }
                }
            }
            Some(Who::Measure) => {
                let snap = if redo { self.tl.measure_redo.pop() } else { self.tl.measure_undo.pop() };
                if let Some(lines) = snap {
                    let back = self.swap_lines(lines);
                    if redo { self.tl.measure_undo.push(back) } else { self.tl.measure_redo.push(back) }
                    self.toast(ctx, if redo { "Measurement redone" } else { "Measurement undone" }, "", OK);
                }
                if redo { self.tl.hist.push(Who::Measure) } else { self.tl.future.push(Who::Measure) }
            }
            None => self.toast(ctx, if redo { "Nothing to redo" } else { "Nothing to undo" }, "", MUTED),
        }
    }
}
