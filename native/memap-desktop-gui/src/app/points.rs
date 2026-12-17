//! The Ready screen's point preview: the scan's points, slowly turning, drawn on the CPU inside the
//! Scan contents card (as in the desktop mockup), and the depth confidence chart.

use egui::{Align2, Color32, CornerRadius, FontId, Pos2, Rect, Sense, Stroke, StrokeKind, Ui, epaint::Mesh, pos2, vec2};
use glam::Vec3;
use std::io::{BufRead, BufReader, Read};
use std::path::Path;

use crate::theme::{FAINT, LINE, MUTED};

/// At most this many points are drawn (every n-th kept).
const MAX_SHOWN: usize = 30_000;

pub struct Preview {
    /// Points less the middle, scaled so the bulk fits in a radius of 1.
    pts: Vec<Vec3>,
    cols: Vec<Color32>,
    /// How many points the scan has (before thinning for drawing).
    pub total: usize,
}

impl Preview {
    /// The view's points: `preview.ply` (written by Prepare), else the fused or captured points.
    pub fn load(project: &Path, fused: bool) -> Option<Self> {
        let (pts, cols) = read_ply(&project.join("preview.ply"))
            .or_else(|| if fused { read_bins(project, "points.fused.bin", "colors.fused.bin") } else { None })
            .or_else(|| read_bins(project, "points.bin", "colors.bin"))?;
        if pts.is_empty() {
            return None;
        }
        let total = pts.len();
        let step = total.div_ceil(MAX_SHOWN).max(1);
        let pts: Vec<Vec3> = pts.into_iter().step_by(step).collect();
        let cols: Vec<Color32> = cols.into_iter().step_by(step).collect();
        // Middle and size from the bulk, so a few far points don't shrink the picture.
        let median = |f: fn(&Vec3) -> f32| {
            let mut v: Vec<f32> = pts.iter().map(f).collect();
            v.sort_by(f32::total_cmp);
            v[v.len() / 2]
        };
        let mid = Vec3::new(median(|p| p.x), median(|p| p.y), median(|p| p.z));
        let mut d: Vec<f32> = pts.iter().map(|p| (*p - mid).length()).collect();
        d.sort_by(f32::total_cmp);
        let r = d[(d.len() as f32 * 0.9) as usize].max(0.05);
        Some(Self { pts: pts.iter().map(|p| (*p - mid) / r).collect(), cols, total })
    }

    /// Draws the points turning about the vertical at `angle` (radians), seen a little from above.
    pub fn draw(&self, ui: &Ui, rect: Rect, angle: f32) {
        let p = ui.painter_at(rect);
        let (s, c) = angle.sin_cos();
        let (tilt_s, tilt_c) = 0.35f32.sin_cos();
        let scale = rect.height().min(rect.width()) * 0.42;
        let center = rect.center();
        // Far points first, so near ones draw over them.
        let mut order: Vec<(f32, usize)> = Vec::with_capacity(self.pts.len());
        let mut at: Vec<Pos2> = Vec::with_capacity(self.pts.len());
        for (i, q) in self.pts.iter().enumerate() {
            let x = c * q.x + s * q.z;
            let z = -s * q.x + c * q.z;
            let y = tilt_c * q.y - tilt_s * z;
            let depth = tilt_s * q.y + tilt_c * z;
            at.push(pos2(center.x + x * scale, center.y - y * scale));
            order.push((depth, i));
        }
        order.sort_by(|a, b| a.0.total_cmp(&b.0));
        let mut mesh = Mesh::default();
        let h = 0.9;
        for (_, i) in order {
            let q = at[i];
            if !rect.contains(q) {
                continue;
            }
            mesh.add_colored_rect(Rect::from_center_size(q, vec2(h * 2.0, h * 2.0)), self.cols[i]);
        }
        p.add(mesh);
    }
}

/// x y z (f32) then red green blue (u8) per vertex, as Prepare writes `preview.ply`.
fn read_ply(path: &Path) -> Option<(Vec<Vec3>, Vec<Color32>)> {
    let mut r = BufReader::new(std::fs::File::open(path).ok()?);
    let mut props = Vec::new();
    let mut count = 0usize;
    let mut line = String::new();
    loop {
        line.clear();
        if r.read_line(&mut line).ok()? == 0 {
            return None;
        }
        let t = line.trim();
        if let Some(n) = t.strip_prefix("element vertex ") {
            count = n.trim().parse().ok()?;
        } else if let Some(p) = t.strip_prefix("property ") {
            props.push(p.to_string());
        } else if t == "end_header" {
            break;
        }
    }
    let want = ["float x", "float y", "float z", "uchar red", "uchar green", "uchar blue"];
    if props.len() != want.len() || props.iter().zip(want).any(|(a, b)| a != b) {
        return None;
    }
    let mut buf = vec![0u8; count * 15];
    r.read_exact(&mut buf).ok()?;
    let f = |b: &[u8]| f32::from_le_bytes([b[0], b[1], b[2], b[3]]);
    let pts = buf.chunks_exact(15).map(|v| Vec3::new(f(&v[0..4]), f(&v[4..8]), f(&v[8..12]))).collect();
    let cols = buf.chunks_exact(15).map(|v| Color32::from_rgb(v[12], v[13], v[14])).collect();
    Some((pts, cols))
}

/// The app's own files: a big-endian count, then x y z floats; colours as ARGB ints (0 = none).
fn read_bins(dir: &Path, points: &str, colors: &str) -> Option<(Vec<Vec3>, Vec<Color32>)> {
    let p = std::fs::read(dir.join(points)).ok()?;
    let n = u32::from_be_bytes(p.get(0..4)?.try_into().ok()?) as usize;
    let fl = |i: usize| f32::from_be_bytes([p[4 + i * 4], p[5 + i * 4], p[6 + i * 4], p[7 + i * 4]]);
    if p.len() < 4 + n * 12 {
        return None;
    }
    let pts: Vec<Vec3> = (0..n).map(|i| Vec3::new(fl(i * 3), fl(i * 3 + 1), fl(i * 3 + 2))).collect();
    let grey = Color32::from_rgb(0x9a, 0xa0, 0xa6);
    let cols = std::fs::read(dir.join(colors))
        .ok()
        .filter(|c| c.len() >= 4 + n * 4 && u32::from_be_bytes([c[0], c[1], c[2], c[3]]) as usize == n)
        .map(|c| {
            (0..n)
                .map(|i| {
                    let b = &c[4 + i * 4..8 + i * 4];
                    if b == [0, 0, 0, 0] { grey } else { Color32::from_rgb(b[1], b[2], b[3]) }
                })
                .collect()
        })
        .unwrap_or_else(|| vec![grey; n]);
    Some((pts, cols))
}

/// Bands of the depth confidence chart, coloured like the phone's heatmap.
pub const BANDS: [(&str, Color32); 5] = [
    ("none", Color32::from_rgb(0x00, 0xe5, 0xff)),
    ("1-59", Color32::from_rgb(0xff, 0x3b, 0x28)),
    ("60-119", Color32::from_rgb(0xff, 0x9a, 0x28)),
    ("120-199", Color32::from_rgb(0xff, 0xe0, 0x28)),
    ("200+", Color32::from_rgb(0x00, 0xe6, 0x28)),
];

/// Text on the left, a bar per band with its share above and its name below.
pub fn chart(ui: &mut Ui, shares: &[f64]) {
    let (rect, _) = ui.allocate_exact_size(vec2(ui.available_width(), 96.0), Sense::hover());
    let p = ui.painter_at(rect);
    let text_w = (rect.width() * 0.34).min(230.0);
    p.text(pos2(rect.left(), rect.bottom() - 58.0), Align2::LEFT_CENTER, "Depth confidence (share of readings)", FontId::proportional(11.5), MUTED);
    p.text(pos2(rect.left(), rect.bottom() - 38.0), Align2::LEFT_CENTER, "Share of depth readings by confidence,", FontId::proportional(11.0), FAINT);
    p.text(pos2(rect.left(), rect.bottom() - 22.0), Align2::LEFT_CENTER, "coloured like the scan screen's heatmap", FontId::proportional(11.0), FAINT);
    let col_w = 62.0;
    let bar_w = 22.0;
    let max_h = 52.0;
    let base = rect.bottom() - 18.0;
    let top_share = shares.iter().cloned().fold(0.0, f64::max).max(0.01);
    for (i, ((name, color), share)) in BANDS.iter().zip(shares).enumerate() {
        let cx = rect.left() + text_w + 20.0 + col_w * (i as f32 + 0.5);
        let h = ((share / top_share) as f32 * max_h).max(3.0);
        let bar = Rect::from_min_max(pos2(cx - bar_w / 2.0, base - h), pos2(cx + bar_w / 2.0, base));
        p.rect_filled(bar, CornerRadius::same(2), *color);
        p.text(pos2(cx, base - max_h - 12.0), Align2::CENTER_CENTER, format!("{:.0}%", share * 100.0), FontId::monospace(11.0), MUTED);
        p.text(pos2(cx, base + 10.0), Align2::CENTER_CENTER, *name, FontId::monospace(10.0), FAINT);
    }
}

/// The preview's box: a dark rounded frame (draw the points after it, then [caption]).
pub fn frame(ui: &Ui, rect: Rect) {
    let p = ui.painter_at(rect.expand(1.0));
    p.rect_filled(rect, CornerRadius::same(10), crate::theme::CANVAS);
    p.rect_stroke(rect, CornerRadius::same(10), Stroke::new(1.0, LINE), StrokeKind::Inside);
}

/// The caption at the box's bottom left, e.g. "Fused points, 33,061 · preview".
pub fn caption(ui: &Ui, rect: Rect, text: &str) {
    ui.painter_at(rect).text(pos2(rect.left() + 12.0, rect.bottom() - 14.0), Align2::LEFT_CENTER, text, FontId::proportional(11.0), MUTED);
}
