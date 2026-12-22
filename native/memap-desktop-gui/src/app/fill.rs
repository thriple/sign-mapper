//! Pen plane and Repair holes: mark where a surface should be, then Fill trains new splats there
//! with the rest of the scene fixed (`crate::local`). The fill replaces the view's `splats.ply`
//! (the splats from before it are kept for Ctrl Z, the first original as with cleanup).

use super::*;
use crate::edit::Projector;
use crate::local::{self, Region};

/// Where the splats from before the last fill are kept, for Ctrl Z.
const BEFORE: &str = "splats.before-fill.ply";

pub(super) struct Fill {
    /// Pen plane: the points placed so far.
    pen: Vec<Vec3>,
    /// The area to fill, once the pen's outline is closed or a hole is painted.
    pub region: Option<Region>,
    /// Repair holes: the stroke being painted (canvas points), and its brush size.
    stroke: Vec<Pos2>,
    pub brush_r: f32,
    pub show_holes: bool,
    pub steps: u32,
    prep: Option<Receiver<Result<local::Job, String>>>,
    run: Option<Run>,
}

struct Run {
    job: train::Training,
    rx: Receiver<train::Msg>,
    last: memap_splat::Progress,
    started: Instant,
    seeds: usize,
}

impl Default for Fill {
    fn default() -> Self {
        Self { pen: Vec::new(), region: None, stroke: Vec::new(), brush_r: 30.0, show_holes: false, steps: 1000, prep: None, run: None }
    }
}

impl Fill {
    pub fn busy(&self) -> bool {
        self.prep.is_some() || self.run.is_some()
    }
    pub fn clear(&mut self) {
        self.pen.clear();
        self.region = None;
        self.stroke.clear();
    }
}

/// The 2D convex hull (counter-clockwise), for a painted stroke's outline.
fn hull(mut p: Vec<Pos2>) -> Vec<Pos2> {
    p.sort_by(|a, b| a.x.total_cmp(&b.x).then(a.y.total_cmp(&b.y)));
    p.dedup();
    if p.len() < 3 {
        return p;
    }
    let cross = |o: Pos2, a: Pos2, b: Pos2| (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x);
    let mut h: Vec<Pos2> = Vec::new();
    for pass in 0..2 {
        let start = h.len();
        let pts: Box<dyn Iterator<Item = &Pos2>> = if pass == 0 { Box::new(p.iter()) } else { Box::new(p.iter().rev()) };
        for &q in pts {
            while h.len() >= start + 2 && cross(h[h.len() - 2], h[h.len() - 1], q) <= 0.0 {
                h.pop();
            }
            h.push(q);
        }
        h.pop();
    }
    h
}

/// Where the ray through `s` meets the plane `n · p = d`, if in front.
fn on_plane(view: &Projector, s: glam::Vec2, n: Vec3, d: f32) -> Option<Vec3> {
    let (o, dir) = view.ray(s);
    let k = n.dot(dir);
    if k.abs() < 1e-4 {
        return None;
    }
    let t = (d - n.dot(o)) / k;
    (t > 0.0).then(|| o + dir * t)
}

impl App {
    /// The canvas's left button in Pen plane: click points; the first point again closes.
    pub(super) fn pen_input(&mut self, resp: &egui::Response, rect: Rect, ctx: &egui::Context, view: &Projector) -> bool {
        let to_canvas = |p: Pos2| glam::Vec2::new(p.x - rect.left(), p.y - rect.top());
        let from_canvas = |v: glam::Vec2| pos2(rect.left() + v.x, rect.top() + v.y);
        if self.fill.busy() || self.fill.region.is_some() {
            return false;
        }
        let pointer = resp.hover_pos().or(resp.interact_pointer_pos());
        let hit = pointer.and_then(|q| self.measure_pick(view, q, to_canvas(q)));
        if resp.clicked_by(egui::PointerButton::Primary)
            && let Some(q) = pointer
        {
            let pen = &self.fill.pen;
            let near_first = pen.len() >= 3 && view.project(pen[0]).is_some_and(|(s, _)| from_canvas(s).distance(q) < 10.0);
            if near_first {
                self.close_pen();
                return false;
            }
            // Over empty space: on the plane of the points so far, else as far away as the last one.
            let p = hit.or_else(|| {
                if pen.len() >= 3 {
                    let (n, d) = local::fit_plane(pen);
                    on_plane(view, to_canvas(q), n, d)
                } else {
                    pen.last().map(|last| {
                        let (o, dir) = view.ray(to_canvas(q));
                        o + dir * o.distance(*last)
                    })
                }
            });
            if let Some(p) = p {
                self.fill.pen.push(p);
            }
        }
        let _ = ctx;
        false
    }

    fn close_pen(&mut self) {
        if self.fill.pen.len() >= 3 {
            self.fill.region = Some(Region::from_points(&self.fill.pen));
        }
    }

    /// Pen plane's keys: Enter closes, Backspace takes the last point back, Escape starts again.
    pub(super) fn pen_keys(&mut self, ctx: &egui::Context) -> bool {
        let (enter, back, esc) = ctx.input(|i| (i.key_pressed(Key::Enter), i.key_pressed(Key::Backspace), i.key_pressed(Key::Escape)));
        if self.fill.busy() {
            return false;
        }
        if enter && self.fill.region.is_none() && self.fill.pen.len() >= 3 {
            self.close_pen();
            return true;
        }
        if back && self.fill.region.is_none() && self.fill.pen.pop().is_some() {
            return true;
        }
        if esc && (!self.fill.pen.is_empty() || self.fill.region.is_some()) {
            self.fill.clear();
            return true;
        }
        false
    }

    /// The canvas's left button in Repair holes: paint over a hole; letting go makes the outline.
    pub(super) fn repair_input(&mut self, ui: &mut Ui, resp: &egui::Response, rect: Rect, ctx: &egui::Context, view: &Projector) -> bool {
        let to_canvas = |p: Pos2| glam::Vec2::new(p.x - rect.left(), p.y - rect.top());
        if self.fill.busy() {
            return false;
        }
        let shift = ctx.input(|i| i.modifiers.shift);
        let r = self.fill.brush_r;
        if let Some(at) = resp.hover_pos() {
            ui.painter().circle_stroke(at, r, Stroke::new(1.5, GLOW));
        }
        let painting = resp.dragged_by(egui::PointerButton::Primary) && !shift;
        if painting && let Some(at) = resp.interact_pointer_pos() {
            if self.fill.stroke.is_empty() {
                self.fill.region = None;
            }
            // Stamps every third of a radius so fast strokes have no gaps.
            let last = self.fill.stroke.last().copied();
            match last {
                Some(l) if l.distance(at) > r / 3.0 => {
                    let n = (l.distance(at) / (r / 3.0)).ceil() as usize;
                    for k in 1..=n {
                        self.fill.stroke.push(l.lerp(at, k as f32 / n as f32));
                    }
                }
                Some(_) => {}
                None => self.fill.stroke.push(at),
            }
        }
        for s in &self.fill.stroke {
            ui.painter().circle_filled(*s, r, GLOW.linear_multiply(0.18));
        }
        if resp.drag_stopped() && !self.fill.stroke.is_empty() {
            let stroke = std::mem::take(&mut self.fill.stroke);
            // The stroke's outline, and the surfaces round its edge for the plane.
            let mut ring = Vec::new();
            for s in &stroke {
                for k in 0..12 {
                    let a = k as f32 / 12.0 * std::f32::consts::TAU;
                    ring.push(*s + vec2(a.cos(), a.sin()) * r);
                }
            }
            let outline = hull(ring.clone());
            let step = (ring.len() / 160).max(1);
            let found: Vec<Vec3> = ring.iter().step_by(step).filter_map(|q| {
                let c = self.clean.as_ref()?;
                crate::edit::pick(&c.cloud, &c.edits.keep, view, to_canvas(*q))
            }).collect();
            if found.len() < 3 {
                self.toast(ctx, "No surface round that", "Paint a little past the hole's edges", theme::BAD);
            } else {
                let (n, d) = local::fit_plane(&found);
                let pts: Vec<Vec3> = outline.iter().filter_map(|q| on_plane(view, to_canvas(*q), n, d)).collect();
                if pts.len() >= 3 {
                    self.fill.region = Some(Region::from_points(&pts));
                } else {
                    self.toast(ctx, "Couldn't place that on a surface", "Try again from straighter on", theme::BAD);
                }
            }
        }
        painting
    }

    /// The pen's points and lines, and the area to fill, over the view.
    pub(super) fn draw_fill(&mut self, ui: &mut Ui, rect: Rect, ctx: &egui::Context) {
        if !matches!(self.mode, Mode::Pen | Mode::Repair) {
            return;
        }
        let view = Projector::new(&self.view.pose, glam::Vec2::new(rect.width(), rect.height()));
        let from_canvas = |v: glam::Vec2| pos2(rect.left() + v.x, rect.top() + v.y);
        let p = ui.painter_at(rect);
        let line = |a: Vec3, b: Vec3, color: Color32| {
            if let Some((sa, sb)) = view.segment(a, b) {
                p.line_segment([from_canvas(sa), from_canvas(sb)], Stroke::new(4.0, Color32::from_black_alpha(140)));
                p.line_segment([from_canvas(sa), from_canvas(sb)], Stroke::new(2.0, color));
            }
        };
        if let Some(r) = &self.fill.region {
            let pts: Vec<Pos2> = r.pts.iter().filter_map(|q| view.project(*q).map(|(s, _)| from_canvas(s))).collect();
            if pts.len() == r.pts.len() {
                p.add(egui::Shape::convex_polygon(pts, GLOW.linear_multiply(0.22), Stroke::NONE));
            }
            for i in 0..r.pts.len() {
                line(r.pts[i], r.pts[(i + 1) % r.pts.len()], GLOW);
            }
            return;
        }
        if self.mode != Mode::Pen {
            return;
        }
        let pen = &self.fill.pen;
        for w in pen.windows(2) {
            line(w[0], w[1], GLOW);
        }
        let hover = ctx.pointer_hover_pos().filter(|q| rect.contains(*q));
        let hit = hover.and_then(|q| match self.ms_cache() {
            Some((cq, _, hit)) if cq == q => hit,
            _ => None,
        });
        if let (Some(last), Some(h)) = (pen.last(), hit) {
            line(*last, h, GLOW.linear_multiply(0.5));
        }
        for (i, q) in pen.iter().enumerate() {
            if let Some((s, _)) = view.project(*q) {
                let first = i == 0 && pen.len() >= 3;
                let close = first && hover.is_some_and(|h| h.distance(from_canvas(s)) < 10.0);
                p.circle_filled(from_canvas(s), if close { 7.0 } else { 4.5 }, if first { Color32::WHITE } else { GLOW });
                p.circle_stroke(from_canvas(s), if close { 7.0 } else { 4.5 }, Stroke::new(1.0, Color32::BLACK));
            }
        }
        if let Some(h) = hit
            && let Some((s, _)) = view.project(h)
        {
            p.circle_stroke(from_canvas(s), 6.0, Stroke::new(2.0, GLOW));
        }
    }

    /// Pen plane's and Repair holes' card.
    pub(super) fn fill_card(&mut self, ui: &mut Ui, ctx: &egui::Context) {
        if let Some(run) = &self.fill.run {
            let p = run.last;
            let frac = p.iter as f32 / p.total.max(1) as f32;
            ui.label(egui::RichText::new(format!("Filling: {} new splats", theme::n(run.seeds as u64))).color(TEXT));
            bar(ui, frac, GLOW);
            let el = run.started.elapsed().as_secs_f32();
            let left = if p.iter > 0 { el / p.iter as f32 * (p.total - p.iter) as f32 } else { f32::NAN };
            let left = if left.is_finite() { format!(" · about {} left", theme::clock(left)) } else { String::new() };
            ui.label(egui::RichText::new(format!("Step {} of {}{left}", theme::n(p.iter as u64), theme::n(p.total as u64))).color(MUTED).size(12.0));
            if ui.button("Cancel").clicked() {
                run.job.cancel();
            }
            ctx.request_repaint_after(std::time::Duration::from_millis(500));
            return;
        }
        if self.fill.prep.is_some() {
            ui.horizontal(|ui| {
                ui.add(egui::Spinner::new().size(12.0).color(GLOW));
                ui.label(egui::RichText::new("Finding the photos that see it…").color(MUTED));
            });
            return;
        }
        let pen = self.mode == Mode::Pen;
        if pen {
            ui.label(egui::RichText::new("Click points round the hole, on the surfaces next to it. Click the first point (or Enter) to close the shape.").color(TEXT));
            ui.label(egui::RichText::new("Backspace takes a point back · Escape starts again").color(MUTED).size(12.0));
        } else {
            ui.label(egui::RichText::new("Paint over a hole, a little past its edges: the painted area is filled on the plane of the surfaces round it.").color(TEXT));
            ui.horizontal(|ui| {
                ui.label(egui::RichText::new("Size").color(TEXT));
                ui.add(egui::Slider::new(&mut self.fill.brush_r, 6.0..=200.0).show_value(false).logarithmic(true));
            });
            if ui.checkbox(&mut self.fill.show_holes, "Show holes").changed() {
                self.render.send(Req::Holes(self.fill.show_holes));
                self.redraw = true;
            }
        }
        ui.add_space(6.0);
        match &self.fill.region {
            Some(r) => {
                let area = r.area();
                let area = if self.ms.metric { format!("{area:.2} m²") } else { format!("{:.1} sq ft", area * 10.7639) };
                ui.label(egui::RichText::new(format!("Area about {area}")).color(MUTED).size(12.0));
                ui.horizontal(|ui| {
                    ui.label(egui::RichText::new("Steps").color(TEXT));
                    ui.add(egui::Slider::new(&mut self.fill.steps, 300..=3000).step_by(100.0));
                });
                ui.horizontal(|ui| {
                    if ui.add(egui::Button::new(egui::RichText::new("Fill").color(BG)).fill(GLOW)).clicked() {
                        self.start_fill(ctx);
                    }
                    if ui.button("Clear").clicked() {
                        self.fill.clear();
                    }
                });
            }
            None if pen => {
                ui.label(egui::RichText::new(format!("{} points", self.fill.pen.len())).color(MUTED).size(12.0));
            }
            None => {}
        }
    }

    /// Fill: the training inputs off the window's thread, then the training.
    fn start_fill(&mut self, ctx: &egui::Context) {
        if self.training.is_some() || self.fill.busy() {
            return;
        }
        let Some(region) = self.fill.region.clone() else { return };
        self.save_cleanup(ctx, false);
        let Some(f) = &self.folder else { return };
        let (project, splats, steps) = (f.project(), f.splats(), self.fill.steps);
        let steps = std::env::var("MEMAP_GUI_STEPS").ok().and_then(|s| s.parse().ok()).unwrap_or(steps);
        let (tx, rx) = channel();
        let c = ctx.clone();
        std::thread::spawn(move || {
            let _ = tx.send(local::prepare(&project, &splats, &region, steps).map_err(|e| format!("{e:#}")));
            c.request_repaint();
        });
        self.fill.prep = Some(rx);
    }

    pub(super) fn poll_fill(&mut self, ctx: &egui::Context) {
        if let Some(rx) = &self.fill.prep
            && let Ok(r) = rx.try_recv()
        {
            self.fill.prep = None;
            match r {
                Ok(job) => {
                    self.say(format!("Filling: {} photos see it, {} new splats, {} there already", job.views, theme::n(job.seeds as u64), theme::n(job.trained as u64)));
                    let (tx, rx) = channel();
                    let c = ctx.clone();
                    let steps = serde_json::from_str::<serde_json::Value>(&job.settings).ok().and_then(|v| v["total-train-iters"].as_u64()).unwrap_or(0) as u32;
                    let t = train::Training::start(job.dataset, job.out, job.settings, false, self.render.sender(), tx, move || c.request_repaint());
                    self.fill.run = Some(Run { job: t, rx, last: memap_splat::Progress { total: steps, ..Default::default() }, started: Instant::now(), seeds: job.seeds });
                }
                Err(e) => self.toast(ctx, "Couldn't fill that", e, theme::BAD),
            }
        }
        let mut done = None;
        if let Some(run) = &mut self.fill.run {
            while let Ok(m) = run.rx.try_recv() {
                match m {
                    train::Msg::Progress(p) => run.last = p,
                    train::Msg::Done(r) => done = Some(r),
                }
            }
        }
        if let Some(r) = done {
            let seeds = self.fill.run.take().map_or(0, |r| r.seeds);
            match r {
                Ok(true) => self.fill_done(ctx, seeds),
                Ok(false) => self.toast(ctx, "Fill cancelled", "Nothing changed", MUTED),
                Err(e) => self.toast(ctx, "The fill failed", e, theme::BAD),
            }
        }
    }

    /// Puts the trained area into the view's splats (keeping what was there for Ctrl Z).
    fn fill_done(&mut self, ctx: &egui::Context, seeds: usize) {
        let Some(f) = &self.folder else { return };
        let (project, path, view) = (f.project(), f.splats(), f.view.clone());
        let result = (|| -> anyhow::Result<usize> {
            let original = project.join(clean::ORIGINAL);
            if !original.exists() {
                std::fs::copy(&path, &original)?;
            }
            std::fs::copy(&path, project.join(BEFORE))?;
            local::merge(&project, &path)
        })();
        match result {
            Ok(n) => {
                self.toast(ctx, "Filled", format!("{} new splats trained in · {} in all", theme::n(seeds as u64), theme::splats(n as u32)), OK);
                self.say(format!("Fill saved: {} splats", theme::n(n as u64)));
                self.fill.clear();
                self.fill_record();
                self.reload_view(ctx, path, view);
            }
            Err(e) => self.toast(ctx, "Couldn't save the fill", format!("{e:#}"), theme::BAD),
        }
    }

    fn reload_view(&mut self, ctx: &egui::Context, path: PathBuf, view: PathBuf) {
        self.clean = None;
        self.render.send(Req::Load(path));
        if self.tool.is_none() {
            self.run_tool(ctx, vec!["--export".into(), view.display().to_string()], Step::Export);
        }
    }

    /// Ctrl Z / Ctrl Shift Z of a fill: swaps the splats with the ones kept from before it.
    pub(super) fn swap_fill(&mut self, ctx: &egui::Context, redo: bool) -> bool {
        let Some(f) = &self.folder else { return false };
        let (project, path, view) = (f.project(), f.splats(), f.view.clone());
        let before = project.join(BEFORE);
        let tmp = project.join("splats.swap.ply");
        let ok = std::fs::rename(&path, &tmp).and_then(|_| std::fs::rename(&before, &path)).and_then(|_| std::fs::rename(&tmp, &before));
        match ok {
            Ok(()) => {
                self.toast(ctx, if redo { "Fill redone" } else { "Fill undone" }, "", OK);
                self.reload_view(ctx, path, view);
                true
            }
            Err(e) => {
                self.toast(ctx, "Couldn't undo the fill", e.to_string(), theme::BAD);
                false
            }
        }
    }
}
