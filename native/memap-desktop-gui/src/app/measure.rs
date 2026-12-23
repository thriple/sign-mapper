//! Measure: click two points on the splats for a line with its length. Lines are kept in
//! `project/measures.json`, drawn over the view (not in exported videos), and share Ctrl Z with the
//! timeline and cleanup.

use super::*;
use crate::edit::{self, Projector};
use crate::project::{Line, Size};

/// The Measure tool's state.
#[derive(Default)]
pub(super) struct Measures {
    pub lines: Vec<Line>,
    /// The first end of a line being placed.
    start: Option<Vec3>,
    sel: Option<usize>,
    /// An end being dragged: line, end (0 a, 1 b), and the lines before the drag.
    drag: Option<(usize, usize, Vec<Line>)>,
    /// The last pick: pointer, view, and what was under it.
    cache: Option<(Pos2, Pose, Option<Vec3>)>,
    /// Where each line's label was drawn last frame, for clicking to select.
    labels: Vec<(Rect, usize)>,
    /// Metres instead of feet and inches (File > Settings).
    pub metric: bool,
    /// Videos have no size until one real length is given.
    size: Size,
    /// What's typed as the selected line's real length.
    typed: String,
}

impl Measures {
    pub fn new(metric: bool) -> Self {
        Self { metric, ..Default::default() }
    }
    pub fn reset(&mut self, lines: Vec<Line>, size: Size) {
        *self = Self { lines, size, metric: self.metric, ..Default::default() };
    }
}

/// The label for a length `d` in the view's units.
fn label(d: f32, size: Size, metric: bool) -> String {
    match size {
        Size::Scan => length(d, metric),
        Size::Video(Some(m)) => length(d * m, metric),
        Size::Video(None) => format!("{d:.2} units"),
    }
}

/// Metres from a typed length: 5' 6 3/8", 2 ft 3 in, 14.5 in, 30 cm, 1.2 m, 45 mm. A plain number is
/// inches, or centimetres when `metric`.
fn parse_length(text: &str, metric: bool) -> Option<f32> {
    let t = text.to_lowercase().replace("''", "\"").replace(['’', '′'], "'").replace(['”', '″', '“'], "\"");
    // Split where digits meet letters or marks, so "5'6" and "30cm" need no spaces.
    let mut words: Vec<String> = Vec::new();
    let mut kind = 0;
    for c in t.chars() {
        let k = if c.is_ascii_digit() || c == '.' || c == '/' { 1 } else if c.is_whitespace() || c == '-' { 0 } else { 2 };
        if k != 0 && k == kind {
            words.last_mut()?.push(c);
        } else if k != 0 {
            words.push(c.to_string());
        }
        kind = k;
    }
    let (mut total, mut run) = (0.0, None::<f32>);
    let mut feet = false;
    for w in &words {
        let number = match w.split_once('/') {
            Some((a, b)) => a.parse::<f32>().ok().zip(b.parse::<f32>().ok()).map(|(a, b)| a / b),
            None => w.parse::<f32>().ok(),
        };
        if let Some(n) = number {
            run = Some(run.unwrap_or(0.0) + n);
            continue;
        }
        let unit = match w.as_str() {
            "'" | "ft" | "foot" | "feet" => 0.3048,
            "\"" | "in" | "inch" | "inches" => 0.0254,
            "mm" => 0.001,
            "cm" => 0.01,
            "m" | "metre" | "metres" | "meter" | "meters" => 1.0,
            _ => return None,
        };
        feet |= unit == 0.3048;
        total += run.take()? * unit;
    }
    // A number left over: inches after feet (5' 6), else the setting's small unit.
    total += run.unwrap_or(0.0) * if feet || !metric { 0.0254 } else { 0.01 };
    (total.is_finite() && total > 0.0).then_some(total)
}

fn end(l: &Line, e: usize) -> Vec3 {
    Vec3::from(if e == 0 { l.a } else { l.b })
}

/// A length for a label: feet and inches to the nearest eighth (5' 6 3/8"), or metric (1.68 m, 42.5 cm).
pub fn length(m: f32, metric: bool) -> String {
    if metric {
        return if m < 1.0 { format!("{:.1} cm", m * 100.0) } else { format!("{:.2} m", m) };
    }
    let eighths = (m / 0.0254 * 8.0).round() as i64;
    let (feet, rest) = (eighths / 96, eighths % 96);
    let (inches, frac) = (rest / 8, rest % 8);
    let frac = match frac {
        0 => String::new(),
        2 => "1/4".into(),
        4 => "1/2".into(),
        6 => "3/4".into(),
        n => format!("{n}/8"),
    };
    let inch = match (inches, frac.is_empty()) {
        (i, true) => format!("{i}\""),
        (0, false) => format!("{frac}\""),
        (i, false) => format!("{i} {frac}\""),
    };
    match (feet, rest) {
        (0, _) => inch,
        (f, 0) => format!("{f}'"),
        (f, _) => format!("{f}' {inch}"),
    }
}

impl App {
    fn save_measures(&mut self) {
        if let Some(f) = &self.folder
            && let Err(e) = f.save_measures(&self.ms.lines)
        {
            self.say(format!("Couldn't save the measurements: {e}"));
        }
    }

    /// Changes the lines (with a Ctrl Z step) and saves them.
    fn set_lines(&mut self, lines: Vec<Line>) {
        let before = std::mem::replace(&mut self.ms.lines, lines);
        self.measure_record(before);
        self.save_measures();
    }

    /// Ctrl Z of a measure step: puts `lines` back, returning what was there.
    pub(super) fn swap_lines(&mut self, lines: Vec<Line>) -> Vec<Line> {
        self.ms.sel = None;
        self.ms.start = None;
        let now = std::mem::replace(&mut self.ms.lines, lines);
        self.save_measures();
        now
    }

    /// What's under the pointer (cached while neither the pointer nor the view moves).
    pub(super) fn measure_pick(&mut self, view: &Projector, q: Pos2, s: glam::Vec2) -> Option<Vec3> {
        let pose = self.view.pose;
        if let Some((p, v, hit)) = self.ms.cache
            && p == q
            && v == pose
        {
            return hit;
        }
        let c = self.clean.as_ref()?;
        let hit = edit::pick(&c.cloud, &c.edits.keep, view, s);
        self.ms.cache = Some((q, pose, hit));
        hit
    }

    pub(super) fn ms_cache(&self) -> Option<(Pos2, Pose, Option<Vec3>)> {
        self.ms.cache
    }

    pub(super) fn forget_pick(&mut self) {
        self.ms.cache = None;
    }

    /// The canvas's left button in Measure; true while an end is dragged (no orbiting then).
    pub(super) fn measure_input(&mut self, resp: &egui::Response, rect: Rect, ctx: &egui::Context, view: &Projector) -> bool {
        let to_canvas = |p: Pos2| glam::Vec2::new(p.x - rect.left(), p.y - rect.top());
        let from_canvas = |v: glam::Vec2| pos2(rect.left() + v.x, rect.top() + v.y);
        let pressed = ctx.input(|i| i.pointer.press_origin());
        let pointer = resp.hover_pos().or(resp.interact_pointer_pos());
        // The line end nearest the button press (within 10 px).
        let end_near = |q: Pos2, lines: &[Line]| {
            let mut best = None;
            let mut d = 10.0;
            for (i, l) in lines.iter().enumerate() {
                for e in 0..2 {
                    if let Some((s, _)) = view.project(end(l, e))
                        && from_canvas(s).distance(q) < d
                    {
                        d = from_canvas(s).distance(q);
                        best = Some((i, e));
                    }
                }
            }
            best
        };
        if resp.drag_started_by(egui::PointerButton::Primary)
            && let Some(q) = pressed
            && let Some((i, e)) = end_near(q, &self.ms.lines)
        {
            self.ms.drag = Some((i, e, self.ms.lines.clone()));
            self.ms.sel = Some(i);
        }
        if let Some((i, e, _)) = &self.ms.drag {
            let (i, e) = (*i, *e);
            if let Some(q) = resp.interact_pointer_pos()
                && let Some(p) = self.measure_pick(view, q, to_canvas(q))
            {
                let l = &mut self.ms.lines[i];
                if e == 0 { l.a = p.into() } else { l.b = p.into() }
            }
            if resp.drag_stopped() {
                let (_, _, before) = self.ms.drag.take().unwrap();
                if before != self.ms.lines {
                    self.measure_record(before);
                    self.save_measures();
                }
            }
            return true;
        }
        let hit = pointer.and_then(|q| self.measure_pick(view, q, to_canvas(q)));
        if resp.clicked_by(egui::PointerButton::Primary)
            && let Some(q) = pointer
        {
            if self.ms.start.is_none()
                && let Some(&(_, i)) = self.ms.labels.iter().find(|(r, _)| r.contains(q))
            {
                self.ms.sel = Some(i);
            } else if let Some(p) = hit {
                match self.ms.start.take() {
                    None => self.ms.start = Some(p),
                    Some(a) if a.distance(p) > 1e-4 => {
                        let mut lines = self.ms.lines.clone();
                        lines.push(Line { a: a.into(), b: p.into() });
                        self.ms.sel = Some(lines.len() - 1);
                        self.set_lines(lines);
                    }
                    Some(a) => self.ms.start = Some(a),
                }
            } else {
                self.ms.sel = None;
            }
        }
        false
    }

    /// Measure's keys: Delete or Backspace removes the selected line, Escape drops a line being
    /// placed. True when a key was used.
    pub(super) fn measure_keys(&mut self, ctx: &egui::Context) -> bool {
        let (del, esc) = ctx.input(|i| (i.key_pressed(Key::Delete) || i.key_pressed(Key::Backspace), i.key_pressed(Key::Escape)));
        if esc && self.ms.start.is_some() {
            self.ms.start = None;
            return true;
        }
        if del && let Some(i) = self.ms.sel.take() {
            let mut lines = self.ms.lines.clone();
            if i < lines.len() {
                lines.remove(i);
                self.set_lines(lines);
            }
            return true;
        }
        false
    }

    /// The lines over the view, and in Measure the line being placed and the point under the pointer.
    pub(super) fn draw_measures(&mut self, ui: &mut Ui, rect: Rect, ctx: &egui::Context) {
        let view = Projector::new(&self.view.pose, glam::Vec2::new(rect.width(), rect.height()));
        let from_canvas = |v: glam::Vec2| pos2(rect.left() + v.x, rect.top() + v.y);
        let p = ui.painter_at(rect);
        let measuring = self.mode == Mode::Measure;
        let (metric, size) = (self.ms.metric, self.ms.size);
        let draw = |a: Vec3, b: Vec3, color: Color32| -> Option<Rect> {
            let (sa, sb) = view.segment(a, b)?;
            let (sa, sb) = (from_canvas(sa), from_canvas(sb));
            p.line_segment([sa, sb], Stroke::new(4.0, Color32::from_black_alpha(140)));
            p.line_segment([sa, sb], Stroke::new(2.0, color));
            for e in [a, b] {
                if let Some((s, _)) = view.project(e) {
                    p.circle_filled(from_canvas(s), 4.5, color);
                    p.circle_stroke(from_canvas(s), 4.5, Stroke::new(1.0, Color32::BLACK));
                }
            }
            let galley = p.layout_no_wrap(label(a.distance(b), size, metric), FontId::proportional(13.0), color);
            let at = Rect::from_center_size(sa.lerp(sb, 0.5), galley.size() + vec2(14.0, 6.0));
            p.rect_filled(at, CornerRadius::same(8), Color32::from_rgba_unmultiplied(10, 12, 14, 220));
            p.galley(at.min + vec2(7.0, 3.0), galley, color);
            Some(at)
        };
        let mut labels = Vec::new();
        for (i, l) in self.ms.lines.iter().enumerate() {
            let color = if measuring && self.ms.sel == Some(i) { GLOW } else { Color32::WHITE };
            if let Some(r) = draw(end(l, 0), end(l, 1), color) {
                labels.push((r, i));
            }
        }
        self.ms.labels = labels;
        if !measuring || self.ms.drag.is_some() {
            return;
        }
        let hit = ctx.pointer_hover_pos().filter(|q| rect.contains(*q)).and_then(|q| match self.ms.cache {
            Some((cq, _, hit)) if cq == q => hit,
            _ => None,
        });
        if let Some(a) = self.ms.start {
            match hit {
                Some(b) => {
                    draw(a, b, GLOW);
                }
                None => {
                    if let Some((s, _)) = view.project(a) {
                        p.circle_filled(from_canvas(s), 4.5, GLOW);
                    }
                }
            }
        } else if let Some(h) = hit
            && let Some((s, _)) = view.project(h)
        {
            p.circle_stroke(from_canvas(s), 6.0, Stroke::new(2.0, GLOW));
            p.circle_filled(from_canvas(s), 2.0, GLOW);
        }
    }

    /// A video's real size, from one line whose length the user knows.
    fn size_box(&mut self, ui: &mut Ui, known: bool) {
        ui.separator();
        ui.label(egui::RichText::new(if known { "Change the size" } else { "Set the real size" }).color(TEXT));
        let Some(l) = self.ms.sel.and_then(|i| self.ms.lines.get(i)).copied() else {
            ui.label(egui::RichText::new("A video doesn't show how big things are. Measure something you know, click its line, and type its real length here.").color(MUTED).size(12.0));
            return;
        };
        ui.horizontal(|ui| {
            let hint = if self.ms.metric { "30 cm" } else { "1' 2 1/2\"" };
            let field = ui.add(egui::TextEdit::singleline(&mut self.ms.typed).hint_text(hint).desired_width(110.0));
            let enter = field.lost_focus() && ui.input(|i| i.key_pressed(Key::Enter));
            let real = parse_length(&self.ms.typed, self.ms.metric);
            if (ui.add_enabled(real.is_some(), egui::Button::new("Set size")).clicked() || enter)
                && let Some(real) = real
            {
                let m = real / end(&l, 0).distance(end(&l, 1));
                if let Some(Err(e)) = self.folder.as_ref().map(|f| f.save_size(m)) {
                    self.say(format!("Couldn't save the size: {e}"));
                }
                self.ms.size = Size::Video(Some(m));
                self.ms.typed.clear();
            }
        });
        ui.label(egui::RichText::new("The selected line's real length. Everything else follows.").color(MUTED).size(12.0));
    }

    /// Measure's card beside the tool bar.
    pub(super) fn measure_card(&mut self, ui: &mut Ui) {
        ui.label(egui::RichText::new("Click two points on a surface to measure between them. Drag an end to move it.").color(TEXT));
        ui.add_space(6.0);
        let mut remove = None;
        for (i, l) in self.ms.lines.iter().enumerate() {
            ui.horizontal(|ui| {
                let text = egui::RichText::new(label(end(l, 0).distance(end(l, 1)), self.ms.size, self.ms.metric)).monospace();
                if ui.selectable_label(self.ms.sel == Some(i), text).clicked() {
                    self.ms.sel = Some(i);
                }
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui.small_button("×").on_hover_text("Remove (Delete)").clicked() {
                        remove = Some(i);
                    }
                });
            });
        }
        if let Some(i) = remove {
            let mut lines = self.ms.lines.clone();
            lines.remove(i);
            self.ms.sel = None;
            self.set_lines(lines);
        }
        if self.ms.lines.is_empty() {
            ui.label(egui::RichText::new("No measurements yet").color(MUTED).size(12.0));
        } else if ui.button("Clear all").clicked() {
            self.ms.sel = None;
            self.set_lines(Vec::new());
        }
        if let Size::Video(m) = self.ms.size {
            self.size_box(ui, m.is_some());
        }
        ui.add_space(4.0);
        let units = if self.ms.metric { "metric" } else { "feet and inches" };
        ui.label(egui::RichText::new(format!("In {units} · File › Settings to change")).color(MUTED).size(12.0));
    }
}

#[cfg(test)]
mod tests {
    use super::{label, length, parse_length};
    use crate::project::Size;

    #[test]
    fn typed_lengths() {
        let near = |t: &str, metric, want: f32| {
            let got = parse_length(t, metric).unwrap_or_else(|| panic!("{t}"));
            assert!((got - want).abs() < 1e-5, "{t}: {got}");
        };
        near("5' 6 3/8\"", false, 1.685925);
        near("5'6", true, 1.6764);
        near("2 ft 3 in", false, 0.6858);
        near("14.5", false, 0.3683);
        near("14.5", true, 0.145);
        near("30cm", false, 0.3);
        near("1.2 m", false, 1.2);
        near("3/4\"", false, 0.01905);
        for bad in ["", "cm", "abc", "0", "5 miles", "1/0"] {
            assert_eq!(parse_length(bad, false), None, "{bad}");
        }
    }

    #[test]
    fn video_lengths_need_a_size() {
        assert_eq!(label(0.5, Size::Video(None), false), "0.50 units");
        assert_eq!(label(0.5, Size::Video(Some(0.6096)), false), "1'");
        assert_eq!(label(0.3048, Size::Scan, false), "1'");
    }

    #[test]
    fn lengths_read_like_a_tape() {
        assert_eq!(length(1.6855, false), "5' 6 3/8\"");
        assert_eq!(length(0.3048, false), "1'");
        assert_eq!(length(0.0127, false), "1/2\"");
        assert_eq!(length(0.1524, false), "6\"");
        assert_eq!(length(2.0, false), "6' 6 3/4\"");
        assert_eq!(length(1.684, true), "1.68 m");
        assert_eq!(length(0.425, true), "42.5 cm");
    }
}
