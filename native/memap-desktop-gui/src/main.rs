fn main() -> eframe::Result<()> {
    eframe::run_native("Memap Desktop", eframe::NativeOptions::default(), Box::new(|_| Ok(Box::new(App))))
}
struct App;
impl eframe::App for App {
    fn ui(&mut self, ui: &mut egui::Ui, _f: &mut eframe::Frame) {
        egui::CentralPanel::default().show(ui, |ui| ui.label("hello"));
    }
}
