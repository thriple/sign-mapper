//! Colours and widget style from the mockup (dark, one glow colour).

use egui::{Color32, CornerRadius, Stroke, Visuals};

pub const BG: Color32 = Color32::from_rgb(0x0b, 0x0d, 0x0f);
pub const CANVAS: Color32 = Color32::from_rgb(0x0a, 0x0c, 0x0e);
pub const CARD: Color32 = Color32::from_rgb(0x11, 0x14, 0x17);
pub const LINE: Color32 = Color32::from_rgb(0x20, 0x27, 0x2d);
pub const TEXT: Color32 = Color32::from_rgb(0xd3, 0xd8, 0xdc);
pub const MUTED: Color32 = Color32::from_rgb(0x7d, 0x87, 0x90);
pub const FAINT: Color32 = Color32::from_rgb(0x5d, 0x66, 0x6e);
pub const GLOW: Color32 = Color32::from_rgb(0xdc, 0xfb, 0x3b);
pub const OK: Color32 = Color32::from_rgb(0x7b, 0xe0, 0x8a);
pub const BAD: Color32 = Color32::from_rgb(0xf0, 0x7a, 0x6a);
pub const BUTTON: Color32 = Color32::from_rgb(0x0d, 0x10, 0x13);

pub fn apply(ctx: &egui::Context) {
    let mut v = Visuals::dark();
    v.panel_fill = BG;
    v.window_fill = CARD;
    v.window_stroke = Stroke::new(1.0, LINE);
    v.window_corner_radius = CornerRadius::same(14);
    v.menu_corner_radius = CornerRadius::same(10);
    v.extreme_bg_color = BUTTON;
    v.faint_bg_color = CARD;
    v.override_text_color = Some(TEXT);
    v.selection.bg_fill = GLOW.linear_multiply(0.35);
    v.selection.stroke = Stroke::new(1.0, GLOW);
    v.hyperlink_color = GLOW;
    for w in [&mut v.widgets.inactive, &mut v.widgets.hovered, &mut v.widgets.active, &mut v.widgets.open] {
        w.corner_radius = CornerRadius::same(8);
    }
    v.widgets.inactive.weak_bg_fill = BUTTON;
    // Slider rails and scroll bars.
    v.widgets.inactive.bg_fill = Color32::from_rgb(0x26, 0x2e, 0x34);
    v.widgets.inactive.bg_stroke = Stroke::new(1.0, LINE);
    v.widgets.hovered.weak_bg_fill = Color32::from_rgb(0x16, 0x1b, 0x1f);
    v.widgets.hovered.bg_stroke = Stroke::new(1.0, Color32::from_rgb(0x2e, 0x37, 0x3e));
    v.widgets.active.weak_bg_fill = Color32::from_rgb(0x1a, 0x20, 0x25);
    v.widgets.noninteractive.bg_stroke = Stroke::new(1.0, LINE);
    ctx.set_visuals(v);
    ctx.all_styles_mut(|s| {
        s.spacing.button_padding = egui::vec2(10.0, 5.0);
        s.spacing.item_spacing = egui::vec2(8.0, 6.0);
    });
}

/// A card: the mockup's rounded panel.
pub fn card() -> egui::Frame {
    egui::Frame::new().fill(CARD).stroke(Stroke::new(1.0, LINE)).corner_radius(CornerRadius::same(14)).inner_margin(18)
}

/// Thousands with commas.
pub fn n(v: u64) -> String {
    let s = v.to_string();
    let mut out = String::new();
    for (i, c) in s.chars().enumerate() {
        if i > 0 && (s.len() - i).is_multiple_of(3) {
            out.push(',');
        }
        out.push(c);
    }
    out
}

/// Splat counts the way the mockup shows them: 812k, 1.24M.
pub fn splats(v: u32) -> String {
    if v >= 1_000_000 {
        format!("{:.2}M", v as f32 / 1e6)
    } else {
        format!("{}k", (v as f32 / 1000.0).round() as u32)
    }
}

/// 1:05:03 / 4:07 / 0:12.
pub fn clock(secs: f32) -> String {
    let s = secs.max(0.0).round() as u32;
    if s >= 3600 {
        format!("{}:{:02}:{:02}", s / 3600, s / 60 % 60, s % 60)
    } else {
        format!("{}:{:02}", s / 60, s % 60)
    }
}
