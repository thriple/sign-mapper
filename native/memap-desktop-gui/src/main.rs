//! Memap Desktop's window: open a scan zip, prepare it (the Kotlin side), choose and train splats
//! with a live view, then look around, set up cameras along paths and export video.

#![cfg_attr(windows, windows_subsystem = "windows")]

mod app;
mod cams;
mod edit;
mod gpu;
mod local;
mod ply;
mod project;
mod theme;
mod tool;
mod train;
mod video;

fn main() -> eframe::Result<()> {
    env_logger::Builder::from_env(env_logger::Env::default().default_filter_or("warn")).init();
    let open = std::env::args_os().nth(1).map(std::path::PathBuf::from);
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_title("Memap Desktop")
            .with_inner_size([1280.0, 820.0])
            .with_min_inner_size([900.0, 600.0])
            .with_drag_and_drop(true),
        ..Default::default()
    };
    eframe::run_native("Memap Desktop", options, Box::new(move |cc| Ok(Box::new(app::App::new(cc, open)))))
}
