//! The splat view (canvas, gizmo, island, toolbar), the timeline, the dialogs, and the frame loop.

use super::*;

pub(super) const AXES: [(Vec3, &str, Color32); 3] = [
    (Vec3::X, "X", Color32::from_rgb(0xe5, 0x53, 0x4b)),
    (Vec3::Y, "Y", Color32::from_rgb(0x7b, 0xe0, 0x8a)),
    (Vec3::Z, "Z", Color32::from_rgb(0x58, 0xa6, 0xff)),
];

/// Tool bar: icon, tip, and the tool it picks (None: not a tool of its own). An empty icon is drawn
/// ([eraser_icon], [focus_icon]): the bundled fonts have none.
const TOOLS: [(&str, &str, Option<Mode>); 9] = [
    ("⟲", "Orbit: drag to turn, right-drag to look, wheel to zoom, WASD to fly, R for the starting view", Some(Mode::Orbit)),
    ("📏", "Measure (M): click two points for the length between them", Some(Mode::Measure)),
    ("⛶", "Crop box (C): keep what's inside", Some(Mode::Crop)),
    ("", "Clean brush (B): paint to erase splats", Some(Mode::Brush)),
    ("◑", "Faint & huge splats (F)", Some(Mode::Filter)),
    ("🔧", "Repair holes (H): paint over a hole to fill it", Some(Mode::Repair)),
    ("✏", "Pen plane (P): click round a hole, close the shape to fill it", Some(Mode::Pen)),
    ("", "Focus point (T): click a spot for the camera to keep looking at", Some(Mode::Focus)),
    ("✋", "Pan: middle-drag or Shift-drag", None),
];

/// The usual lens, in mm (about 74 degrees across).
const LENS: f32 = 24.0;

/// "FOV 74°" over a slider that sets `pose`'s field of view; double-click for the usual one.
fn fov_control(ui: &mut Ui, pose: &mut Pose, width: f32) -> egui::Response {
    let mut fov = pose.fov();
    ui.label(egui::RichText::new(format!("FOV {fov:.0}°")).size(12.0).color(TEXT));
    ui.spacing_mut().slider_width = width;
    let resp = ui.add(egui::Slider::new(&mut fov, 20.0..=130.0).show_value(false));
    if resp.double_clicked() {
        pose.lens = LENS;
    } else if resp.changed() {
        pose.set_fov(fov);
    }
    if resp.has_focus() {
        resp.surrender_focus(); // or the timeline's arrow keys would move it too
    }
    resp
}

impl App {
    /// The splat canvas with its overlays; handles the mouse and keys for moving the view.
    pub(super) fn canvas(&mut self, ui: &mut Ui, ctx: &egui::Context) {
        let rect = ui.available_rect_before_wrap();
        let resp = ui.allocate_rect(rect, Sense::click_and_drag());
        let painter = ui.painter_at(rect);
        painter.rect_filled(rect, CornerRadius::ZERO, CANVAS);
        if let Some(t) = &self.tex {
            painter.image(t.id(), rect, Rect::from_min_max(Pos2::ZERO, pos2(1.0, 1.0)), Color32::WHITE);
        }
        let waiting = if self.tool.is_some() && self.training.is_none() && self.stage == Stage::Training {
            Some(format!("Writing the training inputs…  {}", theme::clock(self.prep_started.elapsed().as_secs_f32())))
        } else {
            self.tex.is_none().then(|| "Loading the splats…".to_string())
        };
        if let Some(msg) = waiting {
            painter.text(rect.center(), Align2::CENTER_CENTER, msg, FontId::proportional(14.0), MUTED);
            ui.put(Rect::from_center_size(rect.center() - vec2(0.0, 30.0), vec2(20.0, 20.0)), egui::Spinner::new().size(20.0).color(GLOW));
        }

        // Cleanup tools take the left button when they use it (painting, a crop box dot).
        let used = self.cleanup_input(ui, &resp, rect, ctx) || self.path_input(&resp, rect, ctx);
        // Mouse: left drag turns round the orbit point, right drag looks, middle (or Shift) pans, wheel zooms.
        let before = self.view.pose;
        let scale = 0.006;
        let shift = ctx.input(|i| i.modifiers.shift);
        if used {
        } else if resp.dragged_by(egui::PointerButton::Primary) && !shift {
            let d = resp.drag_delta();
            self.view.orbit(d.x * scale, -d.y * scale);
        } else if resp.dragged_by(egui::PointerButton::Secondary) {
            let d = resp.drag_delta();
            self.view.look(d.x * scale * 0.6, -d.y * scale * 0.6);
        } else if resp.dragged_by(egui::PointerButton::Middle) || (resp.dragged_by(egui::PointerButton::Primary) && shift) {
            let d = resp.drag_delta();
            let k = self.view.dist * (self.view.pose.fov_y() / 2.0).tan() * 2.0 / rect.height();
            self.view.pan(d.x * k, d.y * k);
        }
        if resp.hovered() {
            let wheel = ctx.input(|i| i.smooth_scroll_delta.y);
            if wheel != 0.0 {
                self.view.dolly((-wheel * 0.0015).exp());
            }
        }
        // Keys: WASD/QE fly (Shift faster).
        if self.modal == Modal::None && !ctx.text_edit_focused() {
            let dt = ctx.input(|i| i.stable_dt).min(0.1);
            let speed = self.radius.max(0.5) * 0.5 * if shift { 3.0 } else { 1.0 } * dt;
            let k = |key| ctx.input(|i| i.key_down(key));
            let f = (k(Key::W) as i32 - k(Key::S) as i32) as f32;
            let r = (k(Key::D) as i32 - k(Key::A) as i32) as f32;
            let u = (k(Key::E) as i32 - k(Key::Q) as i32) as f32;
            if f != 0.0 || r != 0.0 || u != 0.0 {
                self.view.fly(f * speed, r * speed, u * speed);
                ctx.request_repaint();
            }
        }
        if matches!(self.stage, Stage::Viewing | Stage::Training) {
            self.fov_slider(ui, rect);
        }
        if self.view.pose != before {
            self.playing = false;
            // A camera with no keyframes follows the view; one with keyframes keeps them until I.
            if let Some(i) = self.through
                && self.cams[i].keys.is_empty()
            {
                self.cams[i].pose = self.view.pose;
            }
        }

        // Ask for a new picture when the view or size changed.
        let ppp = ctx.pixels_per_point();
        let px = (rect.size() * ppp).round();
        let cap = 2048.0 / px.x.max(px.y).max(1.0);
        let k = cap.min(1.0);
        let size = [(px.x * k).max(16.0) as u32, (px.y * k).max(16.0) as u32];
        let want = (self.view.pose, size);
        if (self.sent != Some(want) || self.redraw) && !self.in_flight {
            self.render.send(Req::Draw { camera: self.view.pose.camera(size[0], size[1]), size: glam::uvec2(size[0], size[1]), tag: 1 });
            self.sent = Some(want);
            self.redraw = false;
            self.in_flight = true;
        }

        self.gizmo(ui, rect, ctx);
        self.island(ui, rect, ctx);
        if self.stage == Stage::Viewing {
            self.draw_paths(ui, rect);
            self.draw_focus(ui, rect);
            self.draw_measures(ui, rect, ctx);
            self.draw_fill(ui, rect, ctx);
            self.toolbar(ui, rect);
            self.cleanup_panel(ui, rect, ctx);
            let hint = match (self.mode, self.through) {
                (Mode::Brush, _) => "Paint to delete · Alt brings back · [ ] size · right-drag to look · Ctrl Z undo".into(),
                (Mode::Pen, _) => "Click points round a hole · click the first point or Enter to close · Backspace takes one back".into(),
                (Mode::Repair, _) => "Paint over a hole · Shift-drag pans · right-drag to look".into(),
                (Mode::Measure, _) => "Click two points · drag an end to move it · Delete removes the selected line · Ctrl Z undo".into(),
                (Mode::Crop, _) => "Drag a dot to move that side · drag elsewhere to turn · Ctrl Z undo".into(),
                (Mode::Focus, None) => "Click a spot for the camera to look at · drag the + to move it at the playhead · tap Shift for arrows · Shift-drag pans".into(),
                (Mode::Focus, Some(_)) => "Click a spot for this camera to look at · 1 goes back to the default view to drag it".into(),
                (_, Some(i)) => format!("Viewing {} · I sets a keyframe at {} (or updates the one there), FOV too · 1 swaps views", self.cams[i].name, theme::clock(self.t)),
                (Mode::Orbit, None) if !self.cams.is_empty() => "Drag a point or handle to shape the path · Alt moves one handle alone · right-click a point for more · drag elsewhere to turn".into(),
                _ => "Drag to turn · right-drag to look · wheel to zoom · WASD QE to fly · Shift faster · R back to the start".into(),
            };
            let galley = painter.layout_no_wrap(hint, FontId::monospace(11.0), MUTED);
            let at = Rect::from_center_size(pos2(rect.center().x, rect.bottom() - 20.0), galley.size() + vec2(20.0, 8.0));
            painter.rect_filled(at, CornerRadius::same(10), Color32::from_rgba_unmultiplied(10, 12, 14, 190));
            painter.galley(at.min + vec2(10.0, 4.0), galley, MUTED);
        }
    }

    /// Field of view, under the axes. Part of the camera, so I keeps it in the keyframe.
    fn fov_slider(&mut self, ui: &mut Ui, rect: Rect) {
        let at = Rect::from_min_size(pos2(rect.right() - 128.0, rect.top() + 114.0), vec2(116.0, 44.0));
        ui.painter_at(rect).rect_filled(at, CornerRadius::same(10), Color32::from_rgba_unmultiplied(17, 20, 23, 200));
        let mut ui = ui.new_child(UiBuilder::new().max_rect(at.shrink2(vec2(8.0, 4.0))));
        ui.spacing_mut().item_spacing.y = 2.0;
        fov_control(&mut ui, &mut self.view.pose, 100.0).on_hover_text("Field of view: wider sees more of a small space. Double-click for the usual one. Looking through a camera, I keeps it in the keyframe.");
    }

    /// The axes in the top-right corner; click one to look along it.
    fn gizmo(&mut self, ui: &mut Ui, rect: Rect, ctx: &egui::Context) {
        let c = pos2(rect.right() - 58.0, rect.top() + 58.0);
        let r = 38.0;
        let p = ui.painter_at(rect);
        let hover = ctx.pointer_hover_pos().is_some_and(|h| h.distance(c) < r + 12.0);
        p.circle_filled(c, r + 10.0, Color32::from_rgba_unmultiplied(255, 255, 255, if hover { 14 } else { 6 }));
        let pose = self.view.pose;
        let mut ends: Vec<(f32, Pos2, Vec3, &str, Color32, bool)> = Vec::new();
        for (axis, name, color) in AXES {
            for sign in [1.0f32, -1.0] {
                let a = axis * sign;
                let s = vec2(a.dot(pose.right()), -a.dot(pose.up())) * r;
                ends.push((a.dot(pose.forward()), c + s, a, name, color, sign > 0.0));
            }
        }
        // Far ends first.
        ends.sort_by(|a, b| b.0.total_cmp(&a.0));
        let click = ui.interact(Rect::from_center_size(c, Vec2::splat(2.0 * r + 24.0)), Id::new("gizmo"), Sense::click());
        let pointer = click.interact_pointer_pos();
        let mut picked = None;
        for (_, end, a, name, color, pos) in &ends {
            if *pos {
                p.line_segment([c, *end], Stroke::new(2.0, *color));
                p.circle_filled(*end, 9.0, *color);
                p.text(*end, Align2::CENTER_CENTER, *name, FontId::proportional(11.0), BG);
            } else {
                p.circle_filled(*end, 7.0, color.linear_multiply(0.25));
                p.circle_stroke(*end, 7.0, Stroke::new(1.5, *color));
            }
            if click.clicked() && pointer.is_some_and(|q| q.distance(*end) < 10.0) {
                picked = Some((*a, *name, *pos));
            }
        }
        click.on_hover_text("Click an axis to look along it");
        if let Some((a, name, pos)) = picked {
            self.view.look_along(-a);
            self.toast(ctx, format!("Looking along {}{name}", if pos { "−" } else { "+" }), "Drag the view to leave it", AXES.iter().find(|x| x.1 == name).map_or(OK, |x| x.2));
        }
    }

    /// The pill at the top of the canvas: splat count and tool, or a toast for a moment.
    fn island(&mut self, ui: &mut Ui, rect: Rect, ctx: &egui::Context) {
        let toast = self.toast.as_ref();
        let w = ctx.animate_value_with_time(Id::new("isl-w"), if toast.is_some() { 360.0 } else { 260.0 }, 0.35);
        let h = ctx.animate_value_with_time(Id::new("isl-h"), if toast.is_some() { 56.0 } else { 34.0 }, 0.35);
        let r = Rect::from_center_size(pos2(rect.center().x, rect.top() + 12.0 + h / 2.0), vec2(w, h));
        let p = ui.painter_at(rect);
        p.rect_filled(r.expand(1.0), CornerRadius::same(28), Color32::from_rgba_unmultiplied(255, 255, 255, 20));
        p.rect_filled(r, CornerRadius::same(28), Color32::from_rgb(0x0a, 0x08, 0x09));
        if let Some(t) = toast {
            let dot = pos2(r.left() + 30.0, r.center().y);
            p.circle_filled(dot, 18.0, t.color);
            p.text(dot, Align2::CENTER_CENTER, "✔", FontId::proportional(16.0), BG);
            p.text(pos2(r.left() + 58.0, r.center().y - 9.0), Align2::LEFT_CENTER, &t.label, FontId::proportional(14.0), Color32::WHITE);
            let sub = elide(&t.sub, 42);
            p.text(pos2(r.left() + 58.0, r.center().y + 10.0), Align2::LEFT_CENTER, sub, FontId::proportional(12.0), Color32::from_white_alpha(150));
            ctx.request_repaint_after(std::time::Duration::from_millis(200));
        } else {
            let dot = pos2(r.left() + 18.0, r.center().y);
            p.circle_filled(dot, 3.5, OK);
            let text = if self.stage == Stage::Training {
                self.training.as_ref().map_or(String::new(), |t| format!("{} splats · step {}", theme::splats(t.last.splats), theme::n(t.last.iter as u64)))
            } else {
                match self.clean.as_ref().map(|c| c.edits.removed()).filter(|n| *n > 0) {
                    Some(n) if self.cleanup_dirty() => format!("{} splats · {} deleted, unsaved", theme::splats(self.splat_count - n as u32), theme::splats(n as u32)),
                    _ => format!("{} splats", theme::splats(self.splat_count)),
                }
            };
            p.text(pos2(r.left() + 30.0, r.center().y), Align2::LEFT_CENTER, text, FontId::proportional(12.0), Color32::WHITE);
            let right = match self.through {
                Some(i) => self.cams.get(i).map_or("Orbit".into(), |c| c.name.clone()),
                None => "Orbit".to_string(),
            };
            p.text(pos2(r.right() - 16.0, r.center().y), Align2::RIGHT_CENTER, right, FontId::proportional(12.0), GLOW);
        }
    }

    fn toolbar(&mut self, ui: &mut Ui, rect: Rect) {
        let x = rect.left() + 14.0;
        let mut y = rect.center().y - TOOLS.len() as f32 * 20.0;
        let bg = Rect::from_min_size(pos2(x - 4.0, y - 4.0), vec2(44.0, TOOLS.len() as f32 * 40.0 + 8.0));
        ui.painter().rect_filled(bg, CornerRadius::same(12), Color32::from_rgba_unmultiplied(17, 20, 23, 230));
        ui.painter().rect_stroke(bg, CornerRadius::same(12), Stroke::new(1.0, LINE), StrokeKind::Inside);
        for (i, (icon, tip, tool)) in TOOLS.iter().enumerate() {
            let r = Rect::from_min_size(pos2(x, y), vec2(36.0, 36.0));
            let resp = ui.interact(r, Id::new(("tool", i)), if tool.is_some() { Sense::click() } else { Sense::hover() }).on_hover_text(*tip);
            if let Some(m) = tool
                && resp.clicked()
            {
                self.set_mode(*m);
            }
            let active = *tool == Some(self.mode);
            if active {
                ui.painter().rect_filled(r, CornerRadius::same(9), GLOW.linear_multiply(0.16));
            } else if resp.hovered() {
                ui.painter().rect_filled(r, CornerRadius::same(9), Color32::from_white_alpha(10));
            }
            let color = if active { GLOW } else if tool.is_some() { TEXT } else { FAINT };
            if *tool == Some(Mode::Focus) {
                focus_icon(ui.painter(), r.center(), color);
            } else if icon.is_empty() {
                eraser_icon(ui.painter(), r.center(), color);
            } else {
                ui.painter().text(r.center(), Align2::CENTER_CENTER, *icon, FontId::proportional(17.0), color);
            }
            y += 40.0;
        }
    }

    /// Training: Steps, Splats, Elapsed, Left.
    fn training_stats(&mut self, ui: &mut Ui, ctx: &egui::Context) {
        ui.add_space(10.0);
        if let Some(t) = &self.training {
            let p = t.last;
            let done = (p.iter - t.from) as f32;
            let left = if done > 0.0 { p.elapsed.as_secs_f32() / done * (t.total - p.iter) as f32 } else { f32::NAN };
            let items = [
                ("Steps", format!("{} / {}", theme::n(p.iter as u64), theme::n(t.total as u64))),
                ("Splats", theme::n(p.splats as u64)),
                ("Elapsed", theme::clock(t.started.elapsed().as_secs_f32())),
                ("Left", if left.is_finite() { format!("about {}", theme::clock(left)) } else { "—".into() }),
            ];
            ui.columns(4, |cols| {
                for (c, (k, v)) in cols.iter_mut().zip(items) {
                    c.vertical_centered(|ui| {
                        ui.label(egui::RichText::new(k).size(11.0).color(MUTED));
                        ui.label(egui::RichText::new(v).size(15.0).monospace());
                    });
                }
            });
            ctx.request_repaint_after(std::time::Duration::from_millis(500));
        } else {
            ui.vertical_centered(|ui| {
                ui.label(egui::RichText::new(self.log.last().cloned().unwrap_or_default()).color(MUTED));
                bar(ui, self.progress, GLOW);
            });
        }
        ui.add_space(4.0);
        let (row, resp) = ui.allocate_exact_size(vec2(ui.available_width(), 20.0), Sense::click());
        let k = ctx.animate_bool_with_time(Id::new("log-open"), self.log_open, 0.15);
        let a = pos2(row.left() + 8.0, row.center().y);
        let rot = egui::emath::Rot2::from_angle(k * std::f32::consts::FRAC_PI_2);
        let tri = [vec2(-3.0, -4.0), vec2(4.0, 0.0), vec2(-3.0, 4.0)].map(|v| a + rot * v);
        ui.painter().add(egui::Shape::convex_polygon(tri.to_vec(), MUTED, Stroke::NONE));
        ui.painter().text(pos2(row.left() + 20.0, row.center().y), Align2::LEFT_CENTER, elide(&self.log.last().cloned().unwrap_or_default(), 140), FontId::monospace(11.0), FAINT);
        if resp.clicked() {
            self.log_open = !self.log_open;
        }
        if self.log_open {
            log_lines(ui, &self.log, &self.log_at, 140.0);
        }
        ui.add_space(6.0);
    }

    pub(super) fn toggle_play(&mut self) {
        let Some(c) = self.cams.get(self.tl_cam) else { return };
        if c.length() <= 0.0 {
            return;
        }
        self.playing = !self.playing;
        if self.playing {
            if self.t >= c.length() {
                self.t = 0.0;
            }
            if self.through != Some(self.tl_cam) {
                self.view_through(Some(self.tl_cam));
            }
        }
    }

    /// Looking through the timeline's camera: put the view where its path is at the current time.
    pub(super) fn follow_path(&mut self) {
        if let Some(i) = self.through
            && i == self.tl_cam
            && let Some(c) = self.cams.get(i)
        {
            self.view.pose = c.at(self.t);
        }
    }

    fn keys(&mut self, ctx: &egui::Context) {
        self.sync_clean_history();
        if self.modal != Modal::None || ctx.text_edit_focused() {
            return;
        }
        let (i, one, space, save, esc) = ctx.input(|i| {
            (i.key_pressed(Key::I), i.key_pressed(Key::Num1), i.key_pressed(Key::Space), shortcut(i, Key::S, false), i.key_pressed(Key::Escape))
        });
        // Cleanup: Ctrl Z undo, Ctrl Shift Z or Ctrl Y redo, M / C / B / F / T pick a tool (again: Orbit).
        let (undo, redo, crop, brush, filter, measure, pen, repair, focus) = ctx.input(|i| {
            let cmd = i.modifiers.command;
            (
                shortcut(i, Key::Z, false),
                shortcut(i, Key::Z, true) || shortcut(i, Key::Y, false),
                !cmd && i.key_pressed(Key::C),
                !cmd && i.key_pressed(Key::B),
                !cmd && i.key_pressed(Key::F),
                !cmd && i.key_pressed(Key::M),
                !cmd && i.key_pressed(Key::P),
                !cmd && i.key_pressed(Key::H),
                !cmd && i.key_pressed(Key::T),
            )
        });
        if undo || redo {
            self.undo_any(ctx, redo);
        }
        if ctx.input(|i| !i.modifiers.command && i.key_pressed(Key::R)) {
            let lens = self.view.pose.lens;
            self.start_view();
            self.view.pose.lens = lens;
        }
        // Timeline keys (arrows, Home/End, [ ] and Delete) when no cleanup tool is open: the brush
        // uses [ ] for its size.
        if matches!(self.mode, Mode::Orbit | Mode::Focus) && self.stage == Stage::Viewing && self.timeline_keys(ctx) {
            return; // Esc cleared the keyframe selection
        }
        if self.mode == Mode::Measure && self.measure_keys(ctx) {
            return;
        }
        if self.mode == Mode::Pen && self.pen_keys(ctx) {
            return;
        }
        for (pressed, m) in [(measure, Mode::Measure), (crop, Mode::Crop), (brush, Mode::Brush), (filter, Mode::Filter), (pen, Mode::Pen), (repair, Mode::Repair), (focus, Mode::Focus)] {
            if pressed {
                self.set_mode(m);
            }
        }
        if esc && self.mode != Mode::Orbit {
            self.set_mode(Mode::Orbit);
            return;
        }
        if save {
            self.save_project(ctx);
        }
        if esc && self.through.is_some() {
            self.view_through(None);
        }
        if space {
            self.toggle_play();
        }
        if one {
            match self.through {
                Some(_) => self.view_through(None),
                None => match self.last_cam.or(Some(self.tl_cam)).filter(|c| *c < self.cams.len()) {
                    Some(c) => self.view_through(Some(c)),
                    None => self.toast(ctx, "No camera yet", "Add camera makes one from this view", MUTED),
                },
            }
        }
        if i {
            match self.through {
                None => self.toast(ctx, "Keyframes go on a camera", "Pick one in View (or press 1), then I", MUTED),
                Some(c) => self.set_keyframe(ctx, c),
            }
        }
    }

    fn dialogs(&mut self, ctx: &egui::Context) {
        match self.modal {
            Modal::None => self.video_done(ctx),
            Modal::AddCamera => self.add_camera(ctx),
            Modal::ExportVideo => self.export_video(ctx),
            Modal::TrainMore => self.train_more(ctx),
            Modal::Settings => self.settings(ctx),
        }
    }

    fn add_camera(&mut self, ctx: &egui::Context) {
        let r = egui::Modal::new(Id::new("add-cam")).frame(theme::card()).show(ctx, |ui| {
            ui.set_width(380.0);
            ui.label(egui::RichText::new("ADD CAMERA").size(12.0).color(MUTED).extra_letter_spacing(1.6));
            ui.add_space(10.0);
            ui.label(egui::RichText::new("Made from this view. Look through it with View or 1, then press I to set keyframes.").color(MUTED));
            ui.add_space(10.0);
            ui.label("Name");
            ui.add(egui::TextEdit::singleline(&mut self.new_name).desired_width(f32::INFINITY));
            ui.add_space(8.0);
            let mut pose = Pose { lens: self.new_lens, ..self.view.pose };
            fov_control(ui, &mut pose, 340.0);
            self.new_lens = pose.lens;
            ui.add_space(14.0);
            let mut add = false;
            ui.horizontal(|ui| {
                add = primary(ui, "Add camera").clicked() || ui.input(|i| i.key_pressed(Key::Enter));
                if ui.button("Cancel").clicked() {
                    self.modal = Modal::None;
                }
            });
            add
        });
        if r.should_close() {
            self.modal = Modal::None;
        }
        if r.inner {
            let mut pose = self.view.pose;
            pose.lens = self.new_lens;
            let name = if self.new_name.trim().is_empty() { format!("Camera {}", self.cams.len() + 1) } else { self.new_name.trim().to_string() };
            self.cams.push(Cam::new(name.clone(), pose));
            let i = self.cams.len() - 1;
            self.tl_cam = i;
            self.t = 0.0;
            self.view_through(Some(i));
            self.view.pose = pose;
            self.camera_changed();
            self.modal = Modal::None;
            self.toast(ctx, "Camera added", format!("Viewing {name} · press I to set a keyframe"), OK);
        }
    }

    /// The finished (or failed) export: stays until dismissed, as exports are long and often unwatched.
    fn video_done(&mut self, ctx: &egui::Context) {
        let Some(done) = &self.video_done else { return };
        let r = egui::Modal::new(Id::new("video-done")).frame(theme::card()).show(ctx, |ui| {
            ui.set_width(420.0);
            let (title, color, text) = match done {
                Ok(p) => ("VIDEO EXPORTED", OK, p.display().to_string()),
                Err(e) => ("VIDEO EXPORT STOPPED", theme::BAD, e.clone()),
            };
            ui.label(egui::RichText::new(title).size(12.0).color(color).extra_letter_spacing(1.6));
            ui.add_space(12.0);
            if let Ok(p) = done {
                ui.label(egui::RichText::new(p.file_name().unwrap_or_default().to_string_lossy()).size(16.0));
            }
            ui.label(egui::RichText::new(text).color(MUTED));
            ui.add_space(14.0);
            ui.horizontal(|ui| {
                if let Ok(p) = done {
                    if ui.add(egui::Button::new(egui::RichText::new("Play video").color(BG).strong()).fill(GLOW)).clicked() {
                        open_folder(p);
                    }
                    if ui.button("Show in folder").clicked()
                        && let Some(dir) = p.parent()
                    {
                        open_folder(dir);
                    }
                }
                ui.button("Close").clicked()
            }).inner
        });
        // Only its button or Esc: a stray click outside shouldn't lose it.
        if r.inner || ctx.input(|i| i.key_pressed(egui::Key::Escape)) {
            self.video_done = None;
        }
    }

    fn export_video(&mut self, ctx: &egui::Context) {
        let r = egui::Modal::new(Id::new("export-video")).frame(theme::card()).show(ctx, |ui| {
            ui.set_width(420.0);
            ui.label(egui::RichText::new("EXPORT VIDEO").size(12.0).color(MUTED).extra_letter_spacing(1.6));
            ui.add_space(12.0);
            ui.label("Camera");
            let name = self.cams.get(self.tl_cam).map_or("No camera".to_string(), |c| c.name.clone());
            egui::ComboBox::from_id_salt("ex-cam").selected_text(name).width(220.0).show_ui(ui, |ui| {
                for (i, c) in self.cams.iter().enumerate() {
                    if ui.selectable_label(i == self.tl_cam, &c.name).clicked() {
                        self.tl_cam = i;
                    }
                }
            });
            ui.add_space(8.0);
            ui.label("Resolution");
            self.vid_res = seg(ui, &RESOLUTIONS.map(|r| r.0), self.vid_res);
            ui.add_space(8.0);
            ui.label("Frame rate");
            self.vid_fps = seg(ui, &["24", "30", "60"], self.vid_fps);
            ui.add_space(10.0);
            let cam = self.cams.get(self.tl_cam);
            let secs = cam.map_or(0.0, |c| c.length() / c.speed);
            let frames = (secs * RATES[self.vid_fps] as f32).ceil() as u32;
            let ok = secs > 0.0;
            ui.label(egui::RichText::new(if ok {
                format!("Length {} at {}× · {} frames", theme::clock(secs), cam.map_or(1.0, |c| c.speed), theme::n(frames as u64))
            } else {
                "This camera needs two keyframes or more.".into()
            }).color(MUTED));
            if let Some((_, p, _)) = &self.video {
                ui.add_space(8.0);
                ui.label(format!("Rendering {:.0}%", p * 100.0));
                bar(ui, *p, GLOW);
            }
            ui.add_space(14.0);
            let mut go = false;
            ui.horizontal(|ui| {
                go = ui.add_enabled(ok && self.video.is_none(), egui::Button::new(egui::RichText::new("Export video").color(BG).strong()).fill(GLOW)).clicked();
                if self.video.is_some() {
                    if ui.button("Stop export").clicked()
                        && let Some((_, _, stop)) = &self.video
                    {
                        stop.store(true, std::sync::atomic::Ordering::Relaxed);
                    }
                    if ui.button("Hide").clicked() {
                        self.modal = Modal::None;
                    }
                } else if ui.button("Cancel").clicked() {
                    self.modal = Modal::None;
                }
            });
            go
        });
        if r.should_close() {
            self.modal = Modal::None;
        }
        if r.inner
            && let Some(cam) = self.cams.get(self.tl_cam).cloned()
        {
            let base = self.folder.as_ref().map(|f| f.name()).unwrap_or_default();
            if let Some(out) = rfd::FileDialog::new().set_file_name(format!("{base} - {}.mp4", cam.name)).add_filter("MP4 video", &["mp4"]).save_file() {
                let (_, w, h) = RESOLUTIONS[self.vid_res];
                let (tx, rx) = channel();
                let c = ctx.clone();
                let stop = video::export(cam, video::Settings { width: w, height: h, fps: RATES[self.vid_fps] }, out, self.render.sender(), tx, move || c.request_repaint());
                self.video = Some((rx, 0.0, stop));
            }
        }
    }

    fn train_more(&mut self, ctx: &egui::Context) {
        if self.folder.is_none() {
            return;
        }
        let (runs, loss) = self.tm_info.clone().unwrap_or_default();
        let r = egui::Modal::new(Id::new("train-more")).frame(theme::card()).show(ctx, |ui| {
            ui.set_width(560.0);
            ui.label(egui::RichText::new("TRAIN MORE").size(12.0).color(MUTED).extra_letter_spacing(1.6));
            ui.add_space(12.0);
            ui.label(egui::RichText::new("So far").color(MUTED));
            let (steps, secs, splats, max) = runs.as_ref().map_or((0, 0.0, self.splat_count, 0), |r| (r.steps(), r.seconds(), r.splats(), r.max_splats));
            ui.columns(4, |c| {
                for (ui, (k, v)) in c.iter_mut().zip([
                    ("Steps", theme::n(steps as u64)),
                    ("Training time", theme::clock(secs)),
                    ("Splats", theme::splats(splats)),
                    ("Splat limit", if max > 0 { theme::splats(max) } else { "—".into() }),
                ]) {
                    ui.label(egui::RichText::new(k).size(11.0).color(MUTED));
                    ui.label(egui::RichText::new(v).size(15.0).monospace());
                }
            });
            if let Some(r) = &runs {
                ui.add_space(6.0);
                for (i, run) in r.runs.iter().enumerate() {
                    let name = match run.kind.as_str() {
                        "more" => "Train more".to_string(),
                        "more-sharpen" => "Train more, sharpening".to_string(),
                        k => format!("{}{}", k[..1].to_uppercase(), &k[1..]),
                    };
                    ui.label(egui::RichText::new(format!("{}  {:<24} {:>8} steps  {:>8}  {:>7}", i + 1, name, theme::n(run.steps as u64), theme::clock(run.seconds), theme::splats(run.splats))).monospace().size(11.5).color(MUTED));
                }
            }
            ui.add_space(10.0);
            ui.label(egui::RichText::new("Photo error by step").color(MUTED));
            loss_chart(ui, &loss);
            ui.add_space(10.0);
            ui.label(egui::RichText::new("How much further").color(MUTED));
            let cur = ADDS.iter().position(|a| *a == self.tm_add).unwrap_or(1);
            self.tm_add = ADDS[seg(ui, &["+5k", "+10k", "+15k", "+30k", "+60k"], cur)];
            let verdict = gain(&loss, self.tm_add);
            ui.label(egui::RichText::new(verdict.0).color(verdict.1));
            ui.add_space(8.0);
            let grow_note = if self.tm_grow { "Growing splats where the photos need detail" } else { "Sharpening the splats there are" };
            toggle(ui, &mut self.tm_grow, true, "Grow new splats", grow_note);
            if self.tm_grow {
                ui.label(egui::RichText::new("Splat limit").color(MUTED));
                let cur = LIMITS.iter().position(|l| *l == self.tm_limit).unwrap_or(1);
                self.tm_limit = LIMITS[seg(ui, &["600k", "1M", "1.5M"], cur)];
            }
            ui.add_space(14.0);
            let mut go = false;
            ui.horizontal(|ui| {
                go = primary(ui, &format!("Train {}k more", self.tm_add / 1000)).clicked();
                if ui.button("Cancel").clicked() {
                    self.modal = Modal::None;
                }
            });
            go
        });
        if r.should_close() {
            self.modal = Modal::None;
        }
        if r.inner {
            self.modal = Modal::None;
            let max = if self.tm_grow { self.tm_limit } else { runs.map_or(self.tm_limit, |r| r.max_splats.max(self.splat_count)) };
            self.start_training(ctx, Some((self.tm_add, self.tm_grow, max)));
        }
    }

    fn settings(&mut self, ctx: &egui::Context) {
        let r = egui::Modal::new(Id::new("settings")).frame(theme::card()).show(ctx, |ui| {
            ui.set_width(420.0);
            ui.label(egui::RichText::new("SETTINGS").size(12.0).color(MUTED).extra_letter_spacing(1.6));
            ui.add_space(12.0);
            ui.label("New 3D views go in");
            let shown = self.out_parent.as_ref().map_or("The scan zip's folder".to_string(), |p| p.display().to_string());
            ui.label(egui::RichText::new(shown).monospace().color(MUTED));
            ui.horizontal(|ui| {
                if ui.button("Choose folder…").clicked()
                    && let Some(p) = rfd::FileDialog::new().pick_folder()
                {
                    self.out_parent = Some(p);
                }
                if ui.button("Beside the scan zip").clicked() {
                    self.out_parent = None;
                }
            });
            ui.add_space(12.0);
            ui.label("Measurements in");
            self.ms.metric = seg(ui, &["Feet and inches", "Metric"], self.ms.metric as usize) == 1;
            ui.add_space(14.0);
            ui.button("Done").clicked()
        });
        if r.should_close() || r.inner {
            self.modal = Modal::None;
        }
    }
}

impl eframe::App for App {
    fn ui(&mut self, ui: &mut Ui, _frame: &mut eframe::Frame) {
        let ctx = ui.ctx().clone();
        self.poll(&ctx);
        // Dropped files: a scan zip, a video, a folder of photos or a 3D view folder.
        let dropped: Vec<PathBuf> = ctx.input(|i| i.raw.dropped_files.iter().map(|f| f.path().to_path_buf()).filter(|p| !p.as_os_str().is_empty()).collect());
        if let Some(p) = dropped.into_iter().next() {
            self.open(&ctx, p);
        }
        // Playback.
        if self.playing {
            let dt = ctx.input(|i| i.stable_dt).min(0.1);
            let (len, speed) = self.cams.get(self.tl_cam).map_or((0.0, 1.0), |c| (c.length(), c.speed));
            self.t += dt * speed;
            if self.t >= len {
                self.t = len;
                self.playing = false;
            }
            self.follow_path();
            ctx.request_repaint();
        }
        egui::CentralPanel::default().frame(egui::Frame::new().fill(BG)).show(ui, |ui| match self.stage {
            Stage::Start => self.ui_start(ui),
            Stage::Preparing | Stage::Ready => self.ui_setup(ui),
            Stage::Training | Stage::Viewing => {
                self.header(ui, &ctx);
                let bottom_h = match self.stage == Stage::Viewing && self.speed_shown() {
                    _ if self.log_open => 270.0,
                    true => 200.0,
                    false => 120.0,
                } + if self.stage == Stage::Viewing { self.focus_lane() } else { 0.0 };
                let rest = ui.available_rect_before_wrap();
                let canvas = Rect::from_min_max(rest.min, pos2(rest.right(), rest.bottom() - bottom_h));
                let mut c = ui.new_child(UiBuilder::new().max_rect(canvas));
                self.canvas(&mut c, &ctx);
                let below = Rect::from_min_max(pos2(rest.left() + 16.0, canvas.bottom()), rest.right_bottom() - vec2(16.0, 0.0));
                let mut b = ui.new_child(UiBuilder::new().max_rect(below));
                if self.stage == Stage::Viewing {
                    self.timeline(&mut b, &ctx);
                } else {
                    self.training_stats(&mut b, &ctx);
                }
                if let Some(e) = self.error.take().filter(|_| self.stage == Stage::Viewing) {
                    self.toast(&ctx, "Something went wrong", e, theme::BAD);
                }
            }
        });
        if self.stage == Stage::Viewing {
            self.keys(&ctx);
            self.dialogs(&ctx);
        }
    }

    fn save(&mut self, storage: &mut dyn eframe::Storage) {
        if let Some(v) = self.speed {
            storage.set_string("speed", v.to_string());
        }
        storage.set_string("units", if self.ms.metric { "metric" } else { "imperial" }.into());
        storage.set_string("out_parent", self.out_parent.as_ref().map(|p| p.display().to_string()).unwrap_or_default());
    }

    fn clear_color(&self, _v: &egui::Visuals) -> [f32; 4] {
        BG.to_normalized_gamma_f32()
    }
}

/// Ctrl (Cmd on a Mac) + `key` pressed this frame, with or without Shift. Reads the modifiers held
/// when the key went down: a quick Ctrl Z can press and release Ctrl within one frame, so the
/// frame's modifiers (as they are at its end) would miss it.
fn shortcut(i: &egui::InputState, key: Key, shift: bool) -> bool {
    i.events.iter().any(|e| matches!(e, egui::Event::Key { key: k, pressed: true, modifiers, .. } if *k == key && modifiers.command && modifiers.shift == shift))
}

pub(super) fn elide(s: &str, n: usize) -> String {
    if s.chars().count() <= n { s.to_string() } else { s.chars().take(n - 1).collect::<String>() + "…" }
}

/// The photo error so far, smoothed, with each run's start marked.
fn loss_chart(ui: &mut Ui, loss: &[(u32, f32)]) {
    let (rect, _) = ui.allocate_exact_size(vec2(ui.available_width(), 120.0), Sense::hover());
    let p = ui.painter_at(rect);
    p.rect_filled(rect, CornerRadius::same(8), BUTTON);
    let pts = smooth(loss);
    if pts.len() < 2 {
        p.text(rect.center(), Align2::CENTER_CENTER, "Not recorded for this view yet: it starts with the next training.", FontId::proportional(11.0), MUTED);
        return;
    }
    let (x0, x1) = (pts[0].0 as f32, pts[pts.len() - 1].0 as f32);
    let lo = pts.iter().map(|p| p.1).fold(f32::MAX, f32::min);
    let hi = pts.iter().map(|p| p.1).fold(f32::MIN, f32::max);
    let inner = rect.shrink2(vec2(10.0, 12.0));
    let line: Vec<Pos2> = pts
        .iter()
        .map(|(s, l)| pos2(egui::lerp(inner.x_range(), (*s as f32 - x0) / (x1 - x0).max(1.0)), egui::lerp(inner.bottom()..=inner.top(), (l - lo) / (hi - lo).max(1e-6))))
        .collect();
    p.add(egui::Shape::line(line, Stroke::new(1.6, GLOW)));
    p.text(inner.left_bottom() + vec2(0.0, 10.0), Align2::LEFT_BOTTOM, theme::n(x0 as u64), FontId::monospace(9.0), FAINT);
    p.text(inner.right_bottom() + vec2(0.0, 10.0), Align2::RIGHT_BOTTOM, theme::n(x1 as u64), FontId::monospace(9.0), FAINT);
}

/// Loss readings averaged in windows of about a fiftieth of the run.
fn smooth(loss: &[(u32, f32)]) -> Vec<(u32, f32)> {
    let w = (loss.len() / 50).max(1);
    loss.chunks(w).map(|c| (c[c.len() / 2].0, c.iter().map(|x| x.1).sum::<f32>() / c.len() as f32)).collect()
}

/// How much more training should help: the drop in photo error over the last stretch, carried on
/// for `add` steps at a decaying rate.
fn gain(loss: &[(u32, f32)], add: u32) -> (String, Color32) {
    if loss.is_empty() {
        return ("No photo error recorded for this view yet.".into(), MUTED);
    }
    if loss.len() < 40 {
        return ("Too little training so far to tell.".into(), MUTED);
    }
    let n = loss.len() / 5;
    let avg = |s: &[(u32, f32)]| s.iter().map(|x| x.1).sum::<f32>() / s.len() as f32;
    let (a, b) = (&loss[loss.len() - 2 * n..loss.len() - n], &loss[loss.len() - n..]);
    let (la, lb) = (avg(a), avg(b));
    let steps = (b[b.len() / 2].0 as f32 - a[a.len() / 2].0 as f32).max(1.0);
    let rate = ((la - lb) / steps).max(0.0);
    // The drop slows as training goes on; half the current rate on average.
    let pct = rate * add as f32 * 0.5 / lb.max(1e-6) * 100.0;
    if pct >= 3.0 {
        (format!("Worth it: about {pct:.0}% less photo error"), OK)
    } else if pct >= 1.0 {
        (format!("Small gain: about {pct:.1}% less photo error"), GLOW)
    } else {
        ("Little gain: the photo error has levelled off".into(), MUTED)
    }
}

/// A crosshair: a ring with four ticks across it and a dot.
fn focus_icon(p: &egui::Painter, c: Pos2, color: Color32) {
    let s = Stroke::new(1.5, color);
    p.circle_stroke(c, 6.0, s);
    p.circle_filled(c, 1.5, color);
    for d in [vec2(1.0, 0.0), vec2(0.0, 1.0), vec2(-1.0, 0.0), vec2(0.0, -1.0)] {
        p.line_segment([c + d * 4.0, c + d * 10.0], s);
    }
}

/// An eraser tilted up to the right, its rubber end filled, over a short erased line.
fn eraser_icon(p: &egui::Painter, c: Pos2, color: Color32) {
    let rot = egui::emath::Rot2::from_angle(-0.7);
    let at = |x: f32, y: f32| c + vec2(0.0, -1.5) + rot * vec2(x, y);
    let (l, m, r, h) = (-8.0, -1.5, 8.0, 4.0);
    let body = vec![at(m, -h), at(r, -h), at(r, h), at(m, h)];
    let tip = vec![at(l, -h), at(m, -h), at(m, h), at(l, h)];
    p.add(egui::Shape::convex_polygon(tip, color, Stroke::NONE));
    p.add(egui::Shape::closed_line(body, Stroke::new(1.4, color)));
    p.line_segment([c + vec2(-8.0, 8.0), c + vec2(1.0, 8.0)], Stroke::new(1.4, color));
}
