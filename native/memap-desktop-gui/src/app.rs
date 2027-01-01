//! The window, one workflow: Start → Preparing → Ready (choose splats) → Training (live) → Viewing
//! (look around, cameras and paths, Train more, Export video).

use crate::cams::{Cam, Pose, View};
use crate::gpu::{Renderer, Reply, Req};
use crate::project::{Folder, Run, Runs};
use crate::theme::{self, BG, BUTTON, CANVAS, FAINT, GLOW, LINE, MUTED, OK, TEXT};
use crate::{tool, train, video};
use clean::Mode;
use egui::{Align2, Color32, CornerRadius, FontId, Id, Key, Pos2, Rect, Sense, Stroke, StrokeKind, Ui, UiBuilder, Vec2, pos2, vec2};
use glam::Vec3;
use std::path::{Path, PathBuf};
use std::sync::mpsc::{Receiver, channel};
use std::time::Instant;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Stage {
    Start,
    Preparing,
    Ready,
    Training,
    Viewing,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Modal {
    None,
    AddCamera,
    ExportVideo,
    TrainMore,
    Settings,
}

/// What a running Kotlin step is for.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Step {
    Prepare,
    Inputs,
    Export,
}

struct Toast {
    label: String,
    sub: String,
    color: Color32,
    until: f64,
}

/// Training settings: the same as the Kotlin side's (Pipeline.Quality and Pipeline.more).
const QUALITIES: [(&str, u32, u32); 3] = [("Quick", 5_000, 300_000), ("Good", 15_000, 600_000), ("Best", 30_000, 1_000_000)];
const ADDS: [u32; 5] = [5_000, 10_000, 15_000, 30_000, 60_000];
const LIMITS: [u32; 3] = [600_000, 1_000_000, 1_500_000];
const SPEEDS: [f32; 3] = [0.5, 1.0, 2.0];
const RESOLUTIONS: [(&str, u32, u32); 3] = [("720p", 1280, 720), ("1080p", 1920, 1080), ("4K", 3840, 2160)];
const RATES: [u32; 3] = [24, 30, 60];

struct Training {
    job: train::Training,
    rx: Receiver<train::Msg>,
    kind: String,
    label: String,
    more: bool,
    total: u32,
    from: u32,
    max: u32,
    out: PathBuf,
    last: memap_splat::Progress,
    loss: Vec<(u32, f32)>,
    started: Instant,
}

pub struct App {
    stage: Stage,
    render: Renderer,
    folder: Option<Folder>,
    stats: serde_json::Value,
    log: Vec<String>,
    /// When each log line was added (same length as `log`), for its glow-in.
    log_at: Vec<Instant>,
    progress: f32,
    /// When Preparing started, for its elapsed time and estimate.
    prep_started: Instant,
    /// Preparing's (seconds elapsed, progress) over the last minute, for the estimate's speed.
    prep_seen: Vec<(f32, f32)>,
    /// Preparing's steps: each one's name and where it ends on the progress, for the segmented bar.
    steps: Vec<(String, f32)>,
    tool: Option<(tool::Job, Receiver<tool::Msg>, Step)>,
    error: Option<String>,
    shown_ready: Option<f64>,

    // Generate splats
    quality: usize,
    limit: u32,
    far_fill: bool,
    sky: bool,
    stills: bool,

    training: Option<Training>,
    cancelled: bool,
    /// Cancel was pressed on a Kotlin step (Preparing, training inputs): its stop isn't an error.
    tool_cancelled: bool,

    // Viewing
    view: View,
    tex: Option<egui::TextureHandle>,
    in_flight: bool,
    sent: Option<(Pose, [u32; 2])>,
    redraw: bool,
    splat_count: u32,
    center: Vec3,
    radius: f32,
    reset_view: bool,
    /// The scan's points in the Scan contents card (Ready).
    points: Option<points::Preview>,
    /// Training speed on this computer (steps per second), from the last finished run.
    speed: Option<f32>,

    cams: Vec<Cam>,
    /// Viewing through this camera (None: the default view).
    through: Option<usize>,
    /// The camera 1 swaps back to.
    last_cam: Option<usize>,
    /// The default view, kept while looking through a camera.
    free: Option<View>,
    /// The Timeline's (and Export video's) camera.
    tl_cam: usize,
    /// Timeline selection, zoom, drags and the shared undo order (app/timeline.rs).
    tl: timeline::Tl,
    /// Editing the path in the default view (app/path.rs).
    path: path::PathEdit,
    /// The Focus point tool (app/focus.rs).
    focus: focus::FocusEdit,
    t: f32,
    playing: bool,
    log_open: bool,
    modal: Modal,
    toast: Option<Toast>,

    // Dialogs
    new_name: String,
    new_lens: f32,
    tm_add: u32,
    tm_grow: bool,
    tm_limit: u32,
    vid_res: usize,
    vid_fps: usize,
    /// How the last video export ended, shown until dismissed.
    video_done: Option<Result<PathBuf, String>>,
    video: Option<(Receiver<video::Msg>, f32, std::sync::Arc<std::sync::atomic::AtomicBool>)>,
    /// Train more's numbers, read when it opens.
    tm_info: Option<(Option<Runs>, Vec<(u32, f32)>)>,
    out_parent: Option<PathBuf>,
    // Cleanup (app/clean.rs).
    clean: Option<clean::Clean>,
    clean_rx: Option<Receiver<Result<crate::edit::Cloud, String>>>,
    mode: clean::Mode,
    brush_r: f32,
    brush_through: bool,
    /// The clean brush takes splats that reach into it (spikes), not only those centred in it.
    brush_whole: bool,
    /// Where the brush last painted in this stroke, to fill the gap to the next point.
    brush_last: Option<Pos2>,
    /// The crop box handle being dragged: which (the last is the turn handle), the box when the drag
    /// began, and where it began.
    crop_drag: Option<(usize, crate::edit::CropBox, Pos2)>,
    // Measure (app/measure.rs).
    ms: measure::Measures,
    // Pen plane and Repair holes (app/fill.rs).
    fill: fill::Fill,
}

impl App {
    pub fn new(cc: &eframe::CreationContext<'_>, open: Option<PathBuf>) -> Self {
        theme::apply(&cc.egui_ctx);
        let ctx = cc.egui_ctx.clone();
        let out_parent = cc.storage.and_then(|s| s.get_string("out_parent")).filter(|s| !s.is_empty()).map(PathBuf::from);
        let mut app = Self {
            stage: Stage::Start,
            render: Renderer::start(move || ctx.request_repaint()),
            folder: None,
            stats: serde_json::Value::Null,
            log: Vec::new(),
            log_at: Vec::new(),
            progress: 0.0,
            prep_started: Instant::now(),
            prep_seen: Vec::new(),
            steps: Vec::new(),
            tool: None,
            error: None,
            shown_ready: None,
            quality: 1,
            limit: QUALITIES[1].2,
            far_fill: true,
            sky: true,
            stills: true,
            training: None,
            cancelled: false,
            tool_cancelled: false,
            view: View::around(Vec3::ZERO, 2.0),
            tex: None,
            in_flight: false,
            sent: None,
            redraw: true,
            splat_count: 0,
            center: Vec3::ZERO,
            radius: 2.0,
            reset_view: true,
            points: None,
            speed: cc.storage.and_then(|s| s.get_string("speed")).and_then(|v| v.parse().ok()),
            cams: Vec::new(),
            through: None,
            last_cam: None,
            free: None,
            tl_cam: 0,
            tl: Default::default(),
            path: Default::default(),
            focus: Default::default(),
            t: 0.0,
            playing: false,
            log_open: false,
            modal: Modal::None,
            toast: None,
            new_name: String::new(),
            new_lens: 24.0,
            tm_add: 10_000,
            tm_grow: true,
            tm_limit: LIMITS[1],
            vid_res: 1,
            vid_fps: 1,
            video: None,
            video_done: None,
            tm_info: None,
            out_parent,
            clean: None,
            clean_rx: None,
            mode: clean::Mode::Orbit,
            brush_r: 40.0,
            brush_through: false,
            brush_whole: true,
            crop_drag: None,
            brush_last: None,
            fill: Default::default(),
            ms: measure::Measures::new(cc.storage.and_then(|s| s.get_string("units")).is_some_and(|u| u == "metric")),
        };
        if let Some(p) = open {
            app.open(&cc.egui_ctx, p);
        }
        app
    }

    fn say(&mut self, line: impl Into<String>) {
        self.log.push(line.into());
        self.log_at.push(Instant::now());
        if self.log.len() > 2000 {
            self.log.drain(..500);
            self.log_at.drain(..500);
        }
    }

    fn toast(&mut self, ctx: &egui::Context, label: impl Into<String>, sub: impl Into<String>, color: Color32) {
        self.toast = Some(Toast { label: label.into(), sub: sub.into(), color, until: ctx.input(|i| i.time) + 2.6 });
    }

    fn run_tool(&mut self, ctx: &egui::Context, args: Vec<String>, step: Step) {
        let (tx, rx) = channel();
        let c = ctx.clone();
        let job = tool::run(args, tx, move || c.request_repaint());
        self.tool = Some((job, rx, step));
    }

    /// Opens a scan zip, a video or a folder of photos (prepares it), or a 3D view folder.
    fn open(&mut self, ctx: &egui::Context, path: PathBuf) {
        if self.tool.is_some() || self.training.is_some() {
            return;
        }
        // Unsaved cleanup goes into the view before another is opened (the original is kept).
        self.save_cleanup(ctx, false);
        self.clean = None;
        self.clean_rx = None;
        self.mode = clean::Mode::Orbit;
        self.error = None;
        let photos = path.is_dir() && !path.join("project").is_dir() && has_photos(&path);
        if path.is_dir() && !photos {
            let folder = Folder { view: path };
            if !folder.project().join("scan.json").is_file() {
                self.error = Some("That folder isn't a Memap 3D view made by Memap Desktop (it has no project folder), and it has no photos in it.".into());
                return;
            }
            self.load_folder(ctx, folder);
        } else {
            self.log.clear();
            self.log_at.clear();
            self.progress = 0.0;
            self.prep_started = Instant::now();
            self.prep_seen.clear();
            self.steps.clear();
            self.stage = Stage::Preparing;
            self.shown_ready = None;
            self.points = None;
            let parent = self.out_parent.clone().or_else(|| path.parent().map(Path::to_path_buf)).unwrap_or_default();
            let how = if photos || is_video(&path) { "--video" } else { "--prepare" };
            self.run_tool(ctx, vec![how.into(), path.display().to_string(), parent.display().to_string()], Step::Prepare);
        }
    }

    fn load_folder(&mut self, ctx: &egui::Context, folder: Folder) {
        self.stats = folder.stats();
        self.cams = folder.cameras();
        self.ms.reset(folder.measures(), folder.size());
        self.fill.clear();
        self.through = None;
        self.last_cam = None;
        self.tl_cam = 0;
        self.t = 0.0;
        let outdoor = self.stats["outdoor"].as_bool().unwrap_or(false);
        self.far_fill = outdoor;
        self.sky = outdoor;
        self.stills = true;
        if let Some(r) = folder.runs() {
            self.tm_limit = r.max_splats.max(LIMITS[0]);
        }
        self.render.send(Req::Sky(folder.sky()));
        if folder.has_splats() {
            self.sky = folder.sky_on();
            self.reset_view = true;
            self.render.send(Req::Load(folder.splats()));
            self.stage = Stage::Viewing;
            self.toast(ctx, "Opened", folder.name(), OK);
        } else {
            self.stage = Stage::Ready;
            self.shown_ready = None;
            // The scan's points in the Scan contents card, until splats are made.
            let fused = self.stats["fusedPoints"].as_f64().unwrap_or(0.0) > 0.0;
            self.points = points::Preview::load(&folder.project(), fused);
        }
        self.folder = Some(folder);
    }

    /// Generate splats: training inputs first (the Kotlin side), then training.
    fn generate(&mut self, ctx: &egui::Context) {
        let Some(f) = &self.folder else { return };
        let _ = f.set_scan_flag("farFill", self.far_fill);
        let _ = f.set_scan_flag("sky", self.sky);
        self.render.send(Req::Sky(f.sky()));
        let mut args = vec!["--inputs".into(), f.view.display().to_string()];
        if !self.stills {
            args.push("--no-stills".into());
        }
        self.say("Writing the training inputs");
        self.points = None;
        self.prep_started = Instant::now();
        self.stage = Stage::Training;
        self.tex = None;
        self.splat_count = 0;
        self.run_tool(ctx, args, Step::Inputs);
    }

    fn start_training(&mut self, ctx: &egui::Context, more: Option<(u32, bool, u32)>) {
        if self.fill.busy() {
            self.toast(ctx, "A fill is running", "Wait for it or cancel it first", MUTED);
            return;
        }
        // Train more starts from the view's splats: with the cleanup in them.
        self.save_cleanup(ctx, false);
        self.clean = None;
        self.clean_rx = None;
        self.mode = clean::Mode::Orbit;
        let Some(f) = &self.folder else { return };
        let project = f.project();
        let out = project.join("splat-run");
        let _ = std::fs::remove_dir_all(&out);
        let (settings, kind, label, total, from, max) = match more {
            None => {
                let (name, steps, _) = QUALITIES[self.quality];
                // For trying the window out on a slow GPU.
                let steps = std::env::var("MEMAP_GUI_STEPS").ok().and_then(|s| s.parse().ok()).unwrap_or(steps);
                let mut s = serde_json::json!({"total-train-iters": steps, "max-resolution": 4096, "max-splats": self.limit, "sh-degree": 1, "export-every": 0});
                crate::project::add_scope_light(&project, &mut s, false);
                // The starting points, shown until the first trained splats arrive.
                if let Some(init) = init_ply(&project) {
                    self.reset_view = true;
                    self.render.send(Req::Load(init));
                }
                (s, name.to_lowercase(), format!("{} · {} steps", name.to_uppercase(), short(steps)), steps, 0, self.limit)
            }
            Some((add, grow, max)) => {
                let add = std::env::var("MEMAP_GUI_STEPS").ok().and_then(|s| s.parse().ok()).unwrap_or(add);
                let done = f.runs().map_or(0, |r| r.steps());
                let total = done + add;
                let mut s = serde_json::json!({"total-train-iters": total, "max-resolution": 4096, "max-splats": max, "sh-degree": 1, "export-every": 0,
                    "resume-ply": f.splats().display().to_string(), "start-iter": done, "growth-stop-iter": if grow { done + add / 2 } else { done }});
                crate::project::add_scope_light(&project, &mut s, true);
                let kind = if grow { "more" } else { "more-sharpen" };
                (s, kind.to_string(), format!("+{} STEPS", short(add)), total, done, max)
            }
        };
        let (tx, rx) = channel();
        let c = ctx.clone();
        let job = train::Training::start(project.clone(), out.clone(), settings.to_string(), true, self.render.sender(), tx, move || c.request_repaint());
        self.say(format!("Training {} steps, up to {} splats", theme::n((total - from) as u64), theme::splats(max)));
        self.training = Some(Training {
            job,
            rx,
            kind,
            label,
            more: more.is_some(),
            total,
            from,
            max,
            out,
            last: memap_splat::Progress { iter: from, total, ..Default::default() },
            loss: Vec::new(),
            started: Instant::now(),
        });
        self.cancelled = false;
        self.stage = Stage::Training;
    }

    fn training_done(&mut self, ctx: &egui::Context, result: Result<bool, String>) {
        let Some(t) = self.training.take() else { return };
        let Some(f) = self.folder.take() else { return };
        self.training_result(ctx, t, &f, result);
        self.folder = Some(f);
    }

    fn training_result(&mut self, ctx: &egui::Context, t: Training, f: &Folder, result: Result<bool, String>) {
        // Cancelled: the trainer saved where it got to; keep that unless no step was done.
        let stopped_at = t.last.iter.max(t.from);
        let kept = matches!(result, Ok(false)) && stopped_at > t.from && t.out.join(memap_splat::CHECKPOINT_NAME).is_file();
        match result {
            Ok(finished) if finished || kept => {
                let trained = t.out.join(if finished { memap_splat::FINAL_NAME } else { memap_splat::CHECKPOINT_NAME });
                let done = if finished { t.total - t.from } else { stopped_at - t.from };
                let moved = std::fs::rename(&trained, f.splats()).or_else(|_| std::fs::copy(&trained, f.splats()).map(|_| ()));
                if let Err(e) = moved {
                    self.error = Some(format!("Couldn't keep the splats: {e}"));
                    self.stage = if t.more { Stage::Viewing } else { Stage::Ready };
                    return;
                }
                f.save_scope_share(&t.out);
                let _ = std::fs::remove_dir_all(&t.out);
                // New splats: the cleanup is trained into them, so the old original no longer applies.
                let _ = std::fs::remove_file(f.project().join(clean::ORIGINAL));
                let mut runs = f.runs().filter(|_| t.more).unwrap_or(Runs { version: 1, max_splats: t.max, runs: Vec::new() });
                runs.max_splats = t.max;
                runs.runs.push(Run { kind: t.kind.clone(), steps: done, seconds: t.last.elapsed.as_secs_f32(), splats: t.last.splats });
                // This computer's speed, for the next estimate under Quality.
                let secs = t.last.elapsed.as_secs_f32();
                if secs > 10.0 && done > 0 {
                    self.speed = Some(done as f32 / secs);
                }
                let _ = f.save_runs(&runs);
                let mut loss = if t.more { f.loss() } else { Vec::new() };
                loss.extend(t.loss.iter().copied());
                let _ = f.save_loss(&loss);
                if finished {
                    self.say(format!("Trained in {}: {} splats", theme::clock(t.last.elapsed.as_secs_f32()), theme::n(t.last.splats as u64)));
                } else {
                    self.say(format!("Training stopped at step {} of {}: kept {} splats", theme::n(stopped_at as u64), theme::n(t.total as u64), theme::n(t.last.splats as u64)));
                }
                self.splat_count = t.last.splats;
                self.tm_limit = t.max;
                self.stage = Stage::Viewing;
                // Show the splats from the file (what cleanup edits), not the trainer's copy.
                self.render.send(Req::Load(f.splats()));
                let title = if finished { "Splats ready" } else { "Training stopped · splats kept" };
                self.toast(ctx, title, format!("{} splats · making the 3D view", theme::splats(t.last.splats)), OK);
                let view = f.view.display().to_string();
                self.run_tool(ctx, vec!["--export".into(), view], Step::Export);
            }
            Ok(_) => {
                self.say("Training cancelled before the first step.");
                let _ = std::fs::remove_dir_all(&t.out);
                if t.more {
                    self.render.send(Req::Load(f.splats()));
                    self.stage = Stage::Viewing;
                    self.toast(ctx, "Training cancelled", "The splats are as they were", MUTED);
                } else {
                    self.stage = Stage::Ready;
                    self.tex = None;
                }
            }
            Err(e) => {
                self.say(format!("Training stopped: {e}"));
                self.error = Some(e);
                let _ = std::fs::remove_dir_all(&t.out);
                if t.more {
                    self.render.send(Req::Load(f.splats()));
                    self.stage = Stage::Viewing;
                } else {
                    self.stage = Stage::Ready;
                }
            }
        }
    }

    /// Back to the starting view: from one of the scan's photos, or from outside without any.
    fn start_view(&mut self) {
        let photos = self.folder.as_ref().and_then(|f| crate::project::read_json::<serde_json::Value>(&f.project().join("transforms.json")));
        self.view = photos.and_then(|t| View::from_photo(&t, self.center)).unwrap_or_else(|| View::around(self.center, self.radius));
        self.through = None;
        self.redraw = true;
    }

    fn poll(&mut self, ctx: &egui::Context) {
        self.poll_cleanup();
        self.poll_fill(ctx);
        // Pictures and loads from the renderer.
        while let Ok(r) = self.render.rx.try_recv() {
            match r {
                Reply::Loaded { splats, center, radius } => {
                    self.splat_count = splats;
                    // Splats being viewed (not a training start): ready them for cleanup.
                    if self.stage == Stage::Viewing
                        && let Some(f) = self.folder.as_ref().filter(|f| f.has_splats())
                    {
                        let path = f.splats();
                        self.load_cleanup(path);
                    }
                    self.center = center;
                    self.radius = radius;
                    if self.reset_view {
                        self.start_view();
                        self.reset_view = false;
                    }
                    self.redraw = true;
                }
                Reply::Picture { rgba, size } => {
                    self.in_flight = false;
                    let img = egui::ColorImage::from_rgba_unmultiplied([size.x as usize, size.y as usize], &rgba);
                    match &mut self.tex {
                        Some(t) => t.set(img, egui::TextureOptions::LINEAR),
                        None => self.tex = Some(ctx.load_texture("splats", img, egui::TextureOptions::LINEAR)),
                    }
                }
                Reply::Failed(e) => {
                    self.say(format!("Couldn't show the splats: {e}"));
                }
            }
        }
        // The Kotlin side.
        let mut finished = None;
        if let Some((_, rx, step)) = &self.tool {
            let step = *step;
            let msgs: Vec<_> = rx.try_iter().collect();
            for m in msgs {
                match m {
                    tool::Msg::Log(l) => self.say(l),
                    tool::Msg::Progress(p) => self.progress = p,
                    tool::Msg::Steps(v) => self.steps = v,
                    tool::Msg::View(v) => self.folder = Some(Folder { view: v }),
                    tool::Msg::Done(r) => finished = Some((step, r)),
                }
            }
        }
        if let Some((step, r)) = finished {
            self.tool = None;
            let cancelled = std::mem::take(&mut self.tool_cancelled);
            match (step, r) {
                (Step::Prepare, Ok(())) => {
                    if let Some(f) = self.folder.take().filter(|f| f.project().is_dir()) {
                        self.load_folder(ctx, f);
                    } else {
                        let e = "Preparing finished, but its view folder wasn't found.".to_string();
                        self.say(format!("Stopped: {e}"));
                        self.error = Some(e);
                        self.stage = Stage::Start;
                    }
                }
                (Step::Inputs, Ok(())) => self.start_training(ctx, None),
                (Step::Export, Ok(())) => {
                    self.toast(ctx, "3D view saved", "One .html file to share (photos inside), and splats.ply, in the view's folder", OK);
                }
                (step, Err(e)) => {
                    if cancelled {
                        self.say("Cancelled.");
                    } else {
                        self.say(format!("Stopped: {e}"));
                        self.error = Some(e);
                    }
                    self.stage = match step {
                        Step::Prepare => Stage::Start,
                        Step::Inputs => Stage::Ready,
                        Step::Export => self.stage,
                    };
                }
            }
        }
        // Training.
        let mut done = None;
        if let Some(t) = &mut self.training {
            for m in t.rx.try_iter() {
                match m {
                    train::Msg::Progress(p) => {
                        if let Some(l) = p.loss {
                            t.loss.push((p.iter, l));
                        }
                        t.last = p;
                        self.splat_count = p.splats;
                        self.redraw = true;
                    }
                    train::Msg::Done(r) => done = Some(r),
                }
            }
        }
        if let Some(r) = done {
            self.training_done(ctx, r);
        }
        // Video.
        let mut vdone = None;
        if let Some((rx, p, _)) = &mut self.video {
            for m in rx.try_iter() {
                match m {
                    video::Msg::Progress(v) => *p = v,
                    video::Msg::Done(r) => vdone = Some(r),
                }
            }
        }
        if let Some(r) = vdone {
            self.video = None;
            match &r {
                Ok(path) => self.say(format!("Video exported: {}", path.display())),
                Err(e) => self.say(format!("Video export stopped: {e}")),
            }
            if self.modal == Modal::ExportVideo {
                self.modal = Modal::None;
            }
            self.video_done = Some(r);
        }
        if self.toast.as_ref().is_some_and(|t| ctx.input(|i| i.time) > t.until) {
            self.toast = None;
        }
    }

    fn save_project(&mut self, ctx: &egui::Context) {
        if self.save_cleanup(ctx, true) {
            if let Some(f) = &self.folder {
                let _ = f.save_cameras(&self.cams);
            }
            return;
        }
        if let Some(f) = &self.folder {
            match f.save_cameras(&self.cams) {
                Ok(()) => self.toast(ctx, "Project saved", f.view.display().to_string(), OK),
                Err(e) => self.toast(ctx, "Couldn't save", e.to_string(), theme::BAD),
            }
        }
    }

    fn camera_changed(&mut self) {
        if let Some(f) = &self.folder {
            let _ = f.save_cameras(&self.cams);
        }
    }

    // ----- Drawing -----

    fn ui_start(&mut self, ui: &mut Ui) {
        let ctx = ui.ctx().clone();
        ui.vertical_centered(|ui| {
            ui.add_space((ui.available_height() / 2.0 - 140.0).max(20.0));
            theme::card().show(ui, |ui| {
                ui.set_width(460.0);
                ui.vertical_centered(|ui| {
                    ui.label(egui::RichText::new("MEMAP DESKTOP").size(12.0).color(MUTED).extra_letter_spacing(1.6));
                    ui.add_space(14.0);
                    ui.label(egui::RichText::new("Drop a scan zip or a video here").size(20.0));
                    ui.add_space(4.0);
                    ui.label(egui::RichText::new("From the phone's Export scan, or any camera. A folder of photos works too.").color(MUTED));
                    ui.add_space(18.0);
                    ui.horizontal(|ui| {
                        ui.add_space(48.0);
                        if primary(ui, "Open scan zip…").clicked()
                            && let Some(p) = rfd::FileDialog::new().add_filter("Scan zip", &["zip"]).pick_file()
                        {
                            self.open(&ctx, p);
                        }
                        if ui.button("Open 3D view…").clicked()
                            && let Some(p) = rfd::FileDialog::new().pick_folder()
                        {
                            self.open(&ctx, p);
                        }
                        if ui.button("Open video…").clicked()
                            && let Some(p) = pick_video()
                        {
                            self.open(&ctx, p);
                        }
                    });
                });
            });
            if let Some(e) = &self.error {
                ui.add_space(12.0);
                ui.label(egui::RichText::new(e).color(theme::BAD));
            }
        });
    }

    /// Preparing and Ready: Scan contents (centred while preparing, then sliding left) and Generate splats.
    fn ui_setup(&mut self, ui: &mut Ui) {
        let ctx = ui.ctx().clone();
        let ready = self.stage == Stage::Ready;
        let k = ctx.animate_bool_with_time(Id::new("setup-slide"), ready, 0.55);
        let k = ease(k);
        let full = ui.available_rect_before_wrap();
        let w = full.width().min(1040.0);
        let card_w = (w - 24.0) / 2.0;
        let x0 = full.center().x - w / 2.0;
        let left_x = egui::lerp(full.center().x - card_w / 2.0..=x0, k);
        let top = full.top() + 28.0;
        let h = (full.height() - 56.0).max(300.0);

        // While preparing there is only the progress and the log: a short card in the middle.
        let short = h.min(400.0);
        let left_h = egui::lerp(short..=h, k);
        let left_y = egui::lerp(full.center().y - short / 2.0..=top, k);
        let left = Rect::from_min_size(pos2(left_x, left_y), vec2(card_w, left_h));
        let mut child = ui.new_child(UiBuilder::new().max_rect(left));
        theme::card().show(&mut child, |ui| {
            ui.set_min_size(left.size() - vec2(36.0, 36.0));
            self.scan_contents(ui);
        });

        if k > 0.01 {
            let right = Rect::from_min_size(pos2(x0 + card_w + 24.0 + (1.0 - k) * 60.0, top), vec2(card_w, h));
            let mut child = ui.new_child(UiBuilder::new().max_rect(right));
            child.set_opacity(k);
            theme::card().show(&mut child, |ui| {
                ui.set_min_size(right.size() - vec2(36.0, 36.0));
                self.generate_card(ui, &ctx);
            });
        }
    }

    fn scan_contents(&mut self, ui: &mut Ui) {
        let s = &self.stats;
        let name = s["name"].as_str().map(str::to_owned).or_else(|| self.folder.as_ref().map(|f| f.name())).unwrap_or_default();
        // Once prepared: the scan kind, its depth range and the sky, e.g. "Outdoor · depth to 8 m · sky found".
        let header = if self.stage == Stage::Preparing { name } else { scan_kind(s) };
        ui.horizontal(|ui| {
            ui.label(egui::RichText::new("SCAN CONTENTS").size(12.0).color(MUTED).extra_letter_spacing(1.6));
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                ui.label(egui::RichText::new(header).monospace().size(12.0).color(MUTED));
            });
        });
        ui.add_space(10.0);
        if self.stage == Stage::Preparing {
            // A spinner, the elapsed time and an estimate, so a long step doesn't look stuck.
            ui.horizontal(|ui| {
                ui.add(egui::Spinner::new().size(14.0).color(GLOW));
                ui.label(egui::RichText::new(self.log.last().cloned().unwrap_or_default()).color(TEXT));
            });
            let elapsed = self.prep_started.elapsed().as_secs_f32();
            let mut timing = format!("{:.0}%  ·  {} elapsed", self.progress * 100.0, theme::clock(elapsed));
            if self.steps.is_empty() {
                bar(ui, self.progress, GLOW);
            } else {
                // One segment a step; the running one's name and share above the bar.
                let (i, from, to) = step_at(&self.steps, self.progress);
                let within = ((self.progress - from) / (to - from).max(1e-6)).clamp(0.0, 1.0);
                ui.label(
                    egui::RichText::new(format!("Step {} of {}  ·  {}  {:.0}%", i + 1, self.steps.len(), self.steps[i].0, within * 100.0))
                        .size(12.0)
                        .color(TEXT),
                );
                segmented_bar(ui, &self.steps, self.progress);
            }
            if self.prep_seen.last().is_none_or(|&(_, p)| p != self.progress) {
                self.prep_seen.push((elapsed, self.progress));
            }
            self.prep_seen.retain(|&(t, _)| t >= elapsed - 60.0);
            if let Some(left) = time_left(self.progress, elapsed, &self.prep_seen) {
                timing += &format!("  ·  about {} left", theme::clock(left));
            }
            ui.label(egui::RichText::new(timing).size(12.0).color(MUTED));
            ui.add_space(8.0);
            if ui.button("Cancel").clicked()
                && let Some((job, _, _)) = &self.tool
            {
                job.cancel();
                self.tool_cancelled = true;
            }
        } else {
            // The scan's points, slowly turning.
            if let Some(pv) = &self.points {
                let (r, _) = ui.allocate_exact_size(vec2(ui.available_width(), (ui.available_height() * 0.42).clamp(160.0, 300.0)), Sense::hover());
                points::frame(ui, r);
                let t = ui.input(|i| i.time) as f32;
                pv.draw(ui, r.shrink(8.0), t * 0.25);
                let what = if s["fusedPoints"].as_f64().unwrap_or(0.0) > 0.0 { "Fused points" } else { "Points" };
                points::caption(ui, r, &format!("{what}, {} · preview", theme::n(pv.total as u64)));
                ui.ctx().request_repaint();
                ui.add_space(14.0);
            }
            let num = |k: &str| s[k].as_f64();
            let mut rows: Vec<(&str, String)> = Vec::new();
            let int = |v: Option<f64>| v.map(|v| theme::n(v.round() as u64));
            if let Some(v) = int(num("picked")) {
                rows.push(("Sharp frames", v));
            }
            if let Some(v) = int(num("keyframes")) {
                rows.push(("Keyframes", v));
            }
            if let Some(v) = int(num("depthFrames")) {
                rows.push(("Depth frames", v));
            }
            if let Some(v) = int(num("capturedPoints")) {
                rows.push(("Captured points", v));
            }
            if let Some(v) = int(num("fusedPoints")) {
                rows.push(("Fused points", v));
            }
            if let Some(v) = num("sureDepth") {
                rows.push(("Sure depth", format!("{:.0}%", v * 100.0)));
            }
            if let Some(v) = int(num("farFill")).filter(|_| num("farFill").unwrap_or(0.0) > 0.0) {
                rows.push(("Far fill", v));
            }
            if let Some(v) = int(num("placesSeenAgain")) {
                rows.push(("Places seen again", v));
            }
            if let Some(v) = num("largestCm") {
                rows.push(("Largest correction", format!("{v:.1} cm")));
            }
            if let Some(v) = int(num("cleaned")) {
                rows.push(("Noisy points removed", v));
            }
            if let (Some(a), Some(b)) = (num("photoBeforePx"), num("photoAfterPx")) {
                rows.push(("Photo match", format!("{a:.1} → {b:.2} px")));
            }
            if let Some(v) = num("matchPx") {
                rows.push(("Photo match", format!("{v:.2} px")));
            }
            if let Some(v) = int(num("stills")).filter(|_| num("stills").unwrap_or(0.0) > 0.0) {
                rows.push(("12 MP stills", v));
            }
            if let Some(v) = num("seconds") {
                rows.push(("Scan length", theme::clock(v as f32)));
            }
            // Four to a row, each a small label over its value.
            let col = (ui.available_width() / 4.0).floor();
            egui::Grid::new("stats").num_columns(4).min_col_width(col - 8.0).spacing([8.0, 10.0]).show(ui, |ui| {
                for (i, (k, v)) in rows.iter().enumerate() {
                    ui.vertical(|ui| {
                        ui.spacing_mut().item_spacing.y = 2.0;
                        ui.label(egui::RichText::new(*k).size(11.5).color(MUTED));
                        ui.label(egui::RichText::new(v).monospace().size(15.0).color(TEXT));
                    });
                    if i % 4 == 3 {
                        ui.end_row();
                    }
                }
            });
            if let Some(b) = s["depthBands"].as_array().filter(|b| b.len() == 5) {
                ui.add_space(8.0);
                let shares: Vec<f64> = b.iter().map(|v| v.as_f64().unwrap_or(0.0)).collect();
                points::chart(ui, &shares);
            }
            ui.add_space(12.0);
        }
        ui.separator();
        log_lines(ui, &self.log, &self.log_at, ui.available_height().max(60.0));
    }

    fn generate_card(&mut self, ui: &mut Ui, ctx: &egui::Context) {
        ui.label(egui::RichText::new("GENERATE SPLATS").size(12.0).color(MUTED).extra_letter_spacing(1.6));
        ui.add_space(14.0);
        ui.label(egui::RichText::new("Quality").color(MUTED));
        let picked = seg(ui, &QUALITIES.map(|q| q.0), self.quality);
        if picked != self.quality {
            self.quality = picked;
            self.limit = QUALITIES[picked].2;
        }
        let (_, steps, _) = QUALITIES[self.quality];
        ui.label(egui::RichText::new(estimate(steps, self.speed)).monospace().color(FAINT).size(12.0));
        ui.add_space(12.0);
        ui.label(egui::RichText::new("Splat limit").color(MUTED));
        ui.horizontal(|ui| {
            ui.spacing_mut().slider_width = ui.available_width() - 80.0;
            ui.add(egui::Slider::new(&mut self.limit, 100_000..=1_500_000).step_by(50_000.0).show_value(false));
            ui.label(egui::RichText::new(theme::splats(self.limit)).monospace());
        });
        ui.add_space(12.0);
        let s = &self.stats;
        let far = s["farFill"].as_f64().unwrap_or(0.0) > 0.0;
        let sky = s["sky"].as_bool().unwrap_or(false);
        let stills = s["stills"].as_f64().unwrap_or(0.0) > 0.0;
        toggle(ui, &mut self.far_fill, far, "Far fill", if far { "Coarse points past the depth range (outdoor)" } else { "None in this scan" });
        toggle(ui, &mut self.sky, sky, "Sky background", if sky { "A sky sphere behind everything" } else { "No sky in this scan" });
        toggle(ui, &mut self.stills, stills, "12 MP stills", if stills { "Train on the sharp stills too" } else { "No stills in this scan" });
        ui.add_space(18.0);
        if let Some(e) = &self.error {
            ui.label(egui::RichText::new(e).color(theme::BAD));
        }
        if big(ui, "Generate splats", ui.available_width()).clicked() {
            self.error = None;
            self.generate(ctx);
        }
    }

    fn header(&mut self, ui: &mut Ui, ctx: &egui::Context) {
        let rect = ui.available_rect_before_wrap();
        let rect = Rect::from_min_size(rect.min, vec2(rect.width(), 52.0));
        ui.allocate_rect(rect, Sense::hover());
        ui.painter().hline(rect.x_range(), rect.bottom(), Stroke::new(1.0, LINE));
        let third = rect.width() / 3.0;
        let left = Rect::from_min_size(rect.min + vec2(14.0, 0.0), vec2(third, 52.0));
        let mid = Rect::from_center_size(rect.center(), vec2(180.0, 52.0));
        let right = Rect::from_min_max(pos2(rect.right() - third - 40.0, rect.top()), rect.right_bottom() - vec2(14.0, 0.0));

        let mut l = ui.new_child(UiBuilder::new().max_rect(left).layout(egui::Layout::left_to_right(egui::Align::Center)));
        if self.stage == Stage::Viewing {
            self.file_menu(&mut l, ctx);
        }
        let title = if self.stage == Stage::Training {
            if self.training.as_ref().is_some_and(|t| t.more) { "TRAINING MORE" } else { "TRAINING SPLATS" }.to_string()
        } else {
            self.folder.as_ref().map(|f| f.name().to_uppercase()).unwrap_or_default()
        };
        l.label(egui::RichText::new(title).size(12.0).color(MUTED).extra_letter_spacing(1.6));

        let mut m = ui.new_child(UiBuilder::new().max_rect(mid).layout(egui::Layout::centered_and_justified(egui::Direction::LeftToRight)));
        if self.stage == Stage::Training {
            let frac = self.training.as_ref().map_or(0.0, |t| (t.last.iter - t.from) as f32 / (t.total - t.from).max(1) as f32);
            if edge_button(&mut m, "Cancel", TEXT, Some(frac)).clicked() {
                if let Some(t) = &self.training {
                    t.job.cancel();
                    self.cancelled = true;
                } else if let Some((job, _, _)) = &self.tool {
                    // Still writing the training inputs.
                    job.cancel();
                    self.tool_cancelled = true;
                }
            }
        } else if self.stage == Stage::Viewing && edge_button(&mut m, "+  Train more", GLOW, None).clicked() && self.tool.is_none() {
            self.tm_info = self.folder.as_ref().map(|f| (f.runs(), f.loss()));
            self.modal = Modal::TrainMore;
        }

        let mut r = ui.new_child(UiBuilder::new().max_rect(right).layout(egui::Layout::right_to_left(egui::Align::Center)));
        if self.stage == Stage::Viewing {
            if primary(&mut r, "Export video").clicked() {
                if self.cams.is_empty() {
                    self.toast(ctx, "No camera yet", "Add camera makes one from this view", MUTED);
                } else {
                    self.modal = Modal::ExportVideo;
                }
            }
            if r.button("Add camera").clicked() {
                self.new_name = format!("Camera {}", self.cams.len() + 1);
                self.new_lens = self.view.pose.lens;
                self.modal = Modal::AddCamera;
            }
            self.view_menu(&mut r, ctx);
        } else if let Some(t) = &self.training {
            r.label(egui::RichText::new(&t.label).monospace().color(MUTED));
        }
    }

    fn file_menu(&mut self, ui: &mut Ui, ctx: &egui::Context) {
        ui.menu_button("File", |ui| {
            ui.set_min_width(220.0);
            if ui.button("Open scan zip…").clicked() {
                ui.close();
                if let Some(p) = rfd::FileDialog::new().add_filter("Scan zip", &["zip"]).pick_file() {
                    self.open(ctx, p);
                }
            }
            if ui.button("Open video…").clicked() {
                ui.close();
                if let Some(p) = pick_video() {
                    self.open(ctx, p);
                }
            }
            if ui.button("Open 3D view…").clicked() {
                ui.close();
                if let Some(p) = rfd::FileDialog::new().pick_folder() {
                    self.open(ctx, p);
                }
            }
            ui.separator();
            if ui.add(egui::Button::new("Save project").shortcut_text("Ctrl S")).clicked() {
                ui.close();
                self.save_project(ctx);
            }
            if ui.button("Export HTML 3D view").clicked() {
                ui.close();
                let saved = self.save_cleanup(ctx, true);
                if let Some(view) = self.folder.as_ref().map(|f| f.view.clone()) {
                    if self.tool.is_none() && !saved {
                        self.run_tool(ctx, vec!["--export".into(), view.display().to_string()], Step::Export);
                    }
                    open_folder(&view);
                }
            }
            if ui.button("Export PLY…").clicked() {
                ui.close();
                self.save_cleanup(ctx, true);
                if let Some(f) = &self.folder
                    && let Some(to) = rfd::FileDialog::new().set_file_name(format!("{}.ply", f.name())).add_filter("PLY", &["ply"]).save_file()
                {
                    match std::fs::copy(f.splats(), &to) {
                        Ok(_) => self.toast(ctx, "Splats exported", to.display().to_string(), OK),
                        Err(e) => self.toast(ctx, "Couldn't export", e.to_string(), theme::BAD),
                    }
                }
            }
            if self.has_original() && ui.button("Restore original splats").on_hover_text("Undo every saved cleanup").clicked() {
                ui.close();
                self.restore_original(ctx);
            }
            if ui.button("Show in folder").clicked() {
                ui.close();
                if let Some(f) = &self.folder {
                    open_folder(&f.view);
                }
            }
            ui.separator();
            if ui.button("Settings").clicked() {
                ui.close();
                self.modal = Modal::Settings;
            }
        });
    }

    fn view_menu(&mut self, ui: &mut Ui, _ctx: &egui::Context) {
        let name = self.through.and_then(|i| self.cams.get(i)).map_or("Default".to_string(), |c| c.name.clone());
        ui.menu_button(format!("View  {name}"), |ui| {
            ui.set_min_width(220.0);
            if ui.selectable_label(self.through.is_none(), "Default view").clicked() {
                ui.close();
                self.view_through(None);
            }
            for i in 0..self.cams.len() {
                let label = format!("{}  ·  {} keyframe{}", self.cams[i].name, self.cams[i].keys.len(), if self.cams[i].keys.len() == 1 { "" } else { "s" });
                if ui.selectable_label(self.through == Some(i), label).clicked() {
                    ui.close();
                    self.view_through(Some(i));
                }
            }
            ui.separator();
            if let Some(f) = self.folder.as_ref().filter(|f| f.sky_picture().is_some()) {
                if ui.checkbox(&mut self.sky, "Sky").on_hover_text("The sky sphere behind the splats; the next HTML export follows it").changed() {
                    let _ = f.set_scan_flag("sky", self.sky);
                    self.render.send(Req::Sky(f.sky()));
                    self.redraw = true;
                }
                ui.separator();
            }
            ui.label(egui::RichText::new("1 swaps with the last camera").size(11.0).color(MUTED));
        });
    }

    /// Looks through camera `i` (its pose at the timeline's time), or back at the default view.
    fn view_through(&mut self, i: Option<usize>) {
        if self.through == i {
            return;
        }
        if let Some(prev) = self.through {
            self.last_cam = Some(prev);
        }
        match i {
            Some(i) if i < self.cams.len() => {
                if self.through.is_none() {
                    self.free = Some(self.view);
                }
                self.through = Some(i);
                self.last_cam = Some(i);
                self.tl_cam = i;
                self.t = self.t.min(self.cams[i].length());
                self.view.pose = self.cams[i].at(self.t);
            }
            _ => {
                self.through = None;
                if let Some(v) = self.free.take() {
                    self.view = v;
                }
            }
        }
    }
}

const VIDEOS: [&str; 6] = ["mp4", "mov", "m4v", "mkv", "avi", "webm"];

fn has_ext(p: &Path, any: &[&str]) -> bool {
    p.extension().is_some_and(|e| any.iter().any(|x| e.eq_ignore_ascii_case(x)))
}

fn is_video(p: &Path) -> bool {
    has_ext(p, &VIDEOS)
}

fn has_photos(dir: &Path) -> bool {
    std::fs::read_dir(dir).is_ok_and(|d| d.flatten().any(|f| has_ext(&f.path(), &["jpg", "jpeg", "png"])))
}

fn pick_video() -> Option<PathBuf> {
    // Both cases: some systems' file windows match them exactly, and GoPros write .MP4.
    let upper = VIDEOS.map(str::to_uppercase);
    let all: Vec<&str> = VIDEOS.iter().copied().chain(upper.iter().map(String::as_str)).collect();
    rfd::FileDialog::new().add_filter("Video", &all).pick_file()
}

/// "Outdoor · depth to 8 m · sky found" from stats.json.
fn scan_kind(s: &serde_json::Value) -> String {
    if s["source"] == "video" {
        return if s["seconds"].is_null() { "Photos" } else { "Video" }.into();
    }
    let outdoor = s["outdoor"].as_bool().unwrap_or(false);
    let kind = if s["flat"].as_bool().unwrap_or(false) { "Flat" } else if outdoor { "Outdoor" } else { "Indoor" };
    let to = s["depthTo"].as_f64().unwrap_or(if outdoor { 8.0 } else { 5.0 });
    let mut t = format!("{kind} · depth to {to:.0} m");
    if outdoor {
        t += if s["sky"].as_bool().unwrap_or(false) { " · sky found" } else { " · no sky" };
    }
    t
}

/// "15,000 steps · about 9 min on the RTX 3050": from this computer's last run, else a rough guess
/// from the kind of graphics card.
fn estimate(steps: u32, speed: Option<f32>) -> String {
    let card = memap_splat::adapter_name().map(short_card);
    let guess = card.as_deref().map_or(8.0, |c| {
        let c = c.to_lowercase();
        if c.contains("llvmpipe") || c.contains("lavapipe") || c.contains("swiftshader") || c.contains("software") {
            0.5
        } else if c.contains("rtx") || c.contains("radeon rx") || c.contains("arc a") {
            28.0
        } else if c.contains("apple") {
            7.0 // Mac mini M4: 7.3 steps/s on Best with 1M splats (user, Dec 18)
        } else {
            8.0
        }
    });
    let measured = speed.filter(|v| *v > 0.0);
    let secs = steps as f32 / measured.unwrap_or(guess);
    let mut t = format!("{} steps · {} {}", theme::n(steps as u64), if measured.is_some() { "about" } else { "roughly" }, minutes(secs));
    if let Some(c) = card {
        t += &format!(" on the {c}");
    }
    t
}

fn minutes(secs: f32) -> String {
    if secs < 90.0 { "1 min".into() } else if secs < 5400.0 { format!("{:.0} min", secs / 60.0) } else { format!("{:.1} h", secs / 3600.0) }
}

/// "NVIDIA GeForce RTX 3050 Laptop GPU" -> "RTX 3050 Laptop GPU".
fn short_card(name: &str) -> String {
    let mut n = name.to_string();
    for w in ["NVIDIA ", "GeForce ", "AMD ", "(R)", "(TM)", "Intel "] {
        n = n.replace(w, "");
    }
    // "llvmpipe (LLVM 20.1.2, 256 bits)" -> "llvmpipe".
    if let Some(i) = n.find(" (") {
        n.truncate(i);
    }
    n.trim().to_string()
}

fn init_ply(project: &Path) -> Option<PathBuf> {
    let v: serde_json::Value = crate::project::read_json(&project.join("transforms.json"))?;
    let p = project.join(v["ply_file_path"].as_str()?);
    p.is_file().then_some(p)
}

fn open_folder(p: &Path) {
    let cmd = if cfg!(windows) {
        "explorer"
    } else if cfg!(target_os = "macos") {
        "open"
    } else {
        "xdg-open"
    };
    let _ = std::process::Command::new(cmd).arg(p).spawn();
}

/// 15k, or 60 below a thousand.
fn short(steps: u32) -> String {
    if steps >= 1000 { format!("{}k", steps / 1000) } else { steps.to_string() }
}

fn ease(k: f32) -> f32 {
    1.0 - (1.0 - k).powi(3)
}

// ----- Small widgets in the mockup's style -----

pub fn primary(ui: &mut Ui, text: &str) -> egui::Response {
    ui.add(egui::Button::new(egui::RichText::new(text).color(BG).strong()).fill(GLOW).stroke(Stroke::NONE))
}

fn big(ui: &mut Ui, text: &str, w: f32) -> egui::Response {
    ui.add_sized([w, 44.0], egui::Button::new(egui::RichText::new(text).color(BG).size(15.0).strong()).fill(GLOW).corner_radius(CornerRadius::same(12)))
}

/// The mockup's segmented control; returns the picked index.
pub fn seg(ui: &mut Ui, names: &[&str], current: usize) -> usize {
    let mut picked = current;
    ui.horizontal(|ui| {
        ui.spacing_mut().item_spacing.x = 4.0;
        for (i, n) in names.iter().enumerate() {
            let on = i == current;
            let b = egui::Button::new(egui::RichText::new(*n).color(if on { BG } else { TEXT })).fill(if on { GLOW } else { BUTTON }).min_size(vec2(56.0, 30.0));
            if ui.add(b).clicked() {
                picked = i;
            }
        }
    });
    picked
}

fn toggle(ui: &mut Ui, on: &mut bool, enabled: bool, name: &str, sub: &str) {
    ui.add_enabled_ui(enabled, |ui| {
        ui.horizontal(|ui| {
            let mut v = *on && enabled;
            if switch(ui, &mut v).changed() {
                *on = v;
            }
            ui.vertical(|ui| {
                ui.spacing_mut().item_spacing.y = 0.0;
                ui.label(name);
                ui.label(egui::RichText::new(sub).size(11.5).color(MUTED));
            });
        });
    });
    ui.add_space(6.0);
}

fn switch(ui: &mut Ui, on: &mut bool) -> egui::Response {
    let size = vec2(36.0, 20.0);
    let (rect, mut resp) = ui.allocate_exact_size(size, Sense::click());
    if resp.clicked() {
        *on = !*on;
        resp.mark_changed();
    }
    let k = ui.ctx().animate_bool_with_time(resp.id, *on, 0.15);
    let p = ui.painter();
    let fill = if ui.is_enabled() { Color32::from_rgb(0x2a, 0x32, 0x38).lerp_to_gamma(GLOW, k) } else { Color32::from_rgb(0x1c, 0x22, 0x27) };
    p.rect_filled(rect, CornerRadius::same(10), fill);
    let x = egui::lerp(rect.left() + 10.0..=rect.right() - 10.0, k);
    p.circle_filled(pos2(x, rect.center().y), 7.0, if k > 0.5 { BG } else { TEXT });
    resp
}

/// Time left at the pace so far, once there's enough to go on (10% and 5 s); rounded to 5 s.
/// Seconds left (rounded up to 5) at the speed of the last minute ([seen]: seconds elapsed and
/// progress), or the whole run's average speed before there are 10 s of samples. The steps vary in
/// speed (learned matching is slower than what comes before it), so the average alone kept rising.
fn time_left(progress: f32, elapsed: f32, seen: &[(f32, f32)]) -> Option<f32> {
    if !(progress >= 0.1 && progress < 1.0 && elapsed >= 5.0) {
        return None;
    }
    let speed = match seen.first() {
        Some(&(t0, p0)) if elapsed - t0 >= 10.0 => (progress - p0) / (elapsed - t0),
        _ => progress / elapsed,
    };
    (speed > 0.0).then(|| ((1.0 - progress) / speed / 5.0).ceil() * 5.0)
}

/// The step that [progress] is in: its index, start and end.
fn step_at(steps: &[(String, f32)], progress: f32) -> (usize, f32, f32) {
    let mut from = 0.0;
    for (i, (_, end)) in steps.iter().enumerate() {
        if progress < *end || i + 1 == steps.len() {
            return (i, from, *end);
        }
        from = *end;
    }
    (0, 0.0, 1.0)
}

/// [bar] cut into one segment a step, sized by its share: done ones full, the running one filling.
fn segmented_bar(ui: &mut Ui, steps: &[(String, f32)], progress: f32) {
    let (rect, _) = ui.allocate_exact_size(vec2(ui.available_width(), 6.0), Sense::hover());
    let p = ui.painter();
    let mut from = 0.0;
    for (name, end) in steps {
        let x0 = rect.left() + rect.width() * from;
        let x1 = (rect.left() + rect.width() * end - 2.0).max(x0 + 1.0);
        let seg = Rect::from_x_y_ranges(x0..=x1, rect.y_range());
        p.rect_filled(seg, CornerRadius::same(2), LINE);
        let done = ((progress - from) / (end - from).max(1e-6)).clamp(0.0, 1.0);
        if done > 0.0 {
            let mut d = seg;
            d.set_width(seg.width() * done);
            p.rect_filled(d, CornerRadius::same(2), GLOW);
        }
        ui.interact(seg, ui.id().with(("step", name)), Sense::hover()).on_hover_text(name);
        from = *end;
    }
}

fn bar(ui: &mut Ui, frac: f32, color: Color32) {
    let (rect, _) = ui.allocate_exact_size(vec2(ui.available_width(), 4.0), Sense::hover());
    ui.painter().rect_filled(rect, CornerRadius::same(2), LINE);
    let mut r = rect;
    r.set_width(rect.width() * frac.clamp(0.0, 1.0));
    ui.painter().rect_filled(r, CornerRadius::same(2), color);
}

/// The log, newest at the bottom. New lines glow in as in the mockup: a character every 16 ms,
/// each flashing lime with a glow, then settling to the log colour over 1.1 s.
fn log_lines(ui: &mut Ui, log: &[String], at: &[Instant], h: f32) {
    // The whole log to the clipboard, for sending on when something goes wrong.
    ui.allocate_ui_with_layout(vec2(ui.available_width(), 20.0), egui::Layout::right_to_left(egui::Align::Center), |ui| {
        let copy = ui.add_enabled(!log.is_empty(), egui::Button::new(egui::RichText::new("Copy log").size(11.5)).small());
        if copy.clicked() {
            ui.ctx().copy_text(log.join("\n"));
        }
    });
    egui::ScrollArea::vertical().max_height(h).stick_to_bottom(true).auto_shrink([false, true]).show(ui, |ui| {
        let mut animating = false;
        for (i, l) in log.iter().enumerate() {
            let age = at.get(i).map_or(f32::MAX, |t| t.elapsed().as_secs_f32());
            if age >= GLOW_S + l.chars().count() as f32 * CHAR_S {
                ui.label(egui::RichText::new(l).monospace().size(11.5).color(MUTED));
            } else {
                glow_line(ui, l, age, MUTED);
                animating = true;
            }
        }
        if animating {
            ui.ctx().request_repaint();
        }
    });
}

/// Seconds between characters, and how long each one's glow-in lasts (the mockup's `.g`).
const CHAR_S: f32 = 0.016;
const GLOW_S: f32 = 1.1;

/// One log line `age` seconds after it was added: each character's colour and glow at its own time.
fn glow_line(ui: &mut Ui, text: &str, age: f32, settled: Color32) {
    let font = FontId::monospace(11.5);
    let flash = Color32::from_rgb(0xfb, 0xff, 0xe6);
    let width = ui.available_width();
    let mut job = egui::text::LayoutJob::default();
    let mut halo = egui::text::LayoutJob::default();
    job.wrap.max_width = width;
    halo.wrap.max_width = width;
    let mut buf = [0u8; 4];
    for (i, ch) in text.chars().enumerate() {
        let t = age - i as f32 * CHAR_S;
        // 0 to 12%: fades in from near-white to lime; then eases to the settled colour.
        let k = (t / GLOW_S).clamp(0.0, 1.0);
        let (color, glow) = if t < 0.0 {
            (Color32::TRANSPARENT, 0.0)
        } else if k < 0.12 {
            let u = k / 0.12;
            (lerp_color(flash, GLOW, u).gamma_multiply(u), 1.0)
        } else {
            let u = (k - 0.12) / 0.88;
            let e = 1.0 - (1.0 - u) * (1.0 - u); // ease-out
            (lerp_color(GLOW, settled, e), 1.0 - e)
        };
        let s = ch.encode_utf8(&mut buf);
        job.append(s, 0.0, egui::TextFormat::simple(font.clone(), color));
        halo.append(s, 0.0, egui::TextFormat::simple(font.clone(), GLOW.gamma_multiply(0.22 * glow)));
    }
    let painter = ui.painter().clone();
    let galley = painter.layout_job(job);
    let glow = painter.layout_job(halo);
    let (rect, _) = ui.allocate_exact_size(vec2(width, galley.size().y), Sense::hover());
    // A soft halo: the glowing characters drawn faintly around themselves.
    for d in [vec2(-1.0, 0.0), vec2(1.0, 0.0), vec2(0.0, -1.0), vec2(0.0, 1.0)] {
        painter.galley(rect.min + d, glow.clone(), GLOW);
    }
    painter.galley(rect.min, galley, settled);
}

fn lerp_color(a: Color32, b: Color32, t: f32) -> Color32 {
    let f = |x: u8, y: u8| (x as f32 + (y as f32 - x as f32) * t).round() as u8;
    Color32::from_rgb(f(a.r(), b.r()), f(a.g(), b.g()), f(a.b(), b.b()))
}

/// The mockup's 168 × 40 button with a thin edge; `progress` draws the glow edge partway round.
fn edge_button(ui: &mut Ui, text: &str, color: Color32, progress: Option<f32>) -> egui::Response {
    let rect = Rect::from_center_size(ui.max_rect().center(), vec2(168.0, 40.0));
    let resp = ui.allocate_rect(rect, Sense::click());
    let p = ui.painter();
    let fill = if resp.hovered() { Color32::from_rgb(0x13, 0x17, 0x1b) } else { BUTTON };
    p.rect_filled(rect, CornerRadius::same(12), fill);
    let edge = if progress.is_some() { Color32::from_rgb(0x2a, 0x32, 0x38) } else { GLOW.linear_multiply(0.45) };
    p.rect_stroke(rect.shrink(0.5), CornerRadius::same(12), Stroke::new(1.0, edge), StrokeKind::Inside);
    if let Some(f) = progress {
        let pts = rounded_outline(rect.shrink(1.0), 11.0);
        let n = ((pts.len() as f32) * f.clamp(0.0, 1.0)) as usize;
        if n >= 2 {
            p.add(egui::Shape::line(pts[..n].to_vec(), Stroke::new(2.0, GLOW)));
        }
    }
    p.text(rect.center(), Align2::CENTER_CENTER, text, FontId::proportional(14.0), color);
    resp
}

/// Points round a rounded rectangle, clockwise from the top middle.
fn rounded_outline(r: Rect, rad: f32) -> Vec<Pos2> {
    let mut pts = vec![pos2(r.center().x, r.top())];
    let corners = [
        (pos2(r.right() - rad, r.top() + rad), -90.0f32),
        (pos2(r.right() - rad, r.bottom() - rad), 0.0),
        (pos2(r.left() + rad, r.bottom() - rad), 90.0),
        (pos2(r.left() + rad, r.top() + rad), 180.0),
    ];
    for (c, start) in corners {
        for s in 0..=8 {
            let a = (start + s as f32 * 90.0 / 8.0).to_radians();
            pts.push(c + vec2(a.cos(), a.sin()) * rad);
        }
    }
    pts.push(pos2(r.center().x, r.top()));
    // Even spacing, so progress goes round at a steady pace.
    let mut out = vec![pts[0]];
    let step = 2.0;
    let mut carry = 0.0;
    for w in pts.windows(2) {
        let d = w[0].distance(w[1]);
        let mut s = step - carry;
        while s <= d {
            out.push(w[0] + (w[1] - w[0]) * (s / d));
            s += step;
        }
        carry = d - (s - step);
    }
    out
}

mod clean;
mod fill;
mod focus;
mod measure;
mod path;
mod points;
mod timeline;
mod view;

#[cfg(test)]
mod tests {
    use super::{step_at, time_left};

    #[test]
    fn step_at_finds_the_running_step() {
        let steps: Vec<(String, f32)> = [("A", 0.3), ("B", 0.5), ("C", 1.0)].iter().map(|(n, e)| (n.to_string(), *e)).collect();
        assert_eq!(step_at(&steps, 0.0), (0, 0.0, 0.3));
        assert_eq!(step_at(&steps, 0.3), (1, 0.3, 0.5));
        assert_eq!(step_at(&steps, 0.7), (2, 0.5, 1.0));
        assert_eq!(step_at(&steps, 1.0), (2, 0.5, 1.0));
    }

    #[test]
    fn time_left_follows_the_last_minute() {
        // 50% in the first 60 s, then 1% a minute: the average says 60 s, the last minute says ~49 min.
        let seen = [(60.0, 0.50), (120.0, 0.51)];
        let left = time_left(0.51, 120.0, &seen).unwrap();
        assert!((2900.0..=2950.0).contains(&left), "{left}");
        // Fewer than 10 s of samples: the run's average.
        assert_eq!(time_left(0.5, 60.0, &[(55.0, 0.49)]), Some(60.0));
        // Nothing moved in the last minute: no estimate rather than a wrong one.
        assert_eq!(time_left(0.5, 120.0, &[(60.0, 0.5)]), None);
    }
}
