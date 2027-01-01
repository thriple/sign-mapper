//! Memap's splat trainer.
//!
//! Trains Gaussian splats for one scan with Brush's training core (vendored in `../crates`).
//! Input: a Nerfstudio dataset folder (`transforms.json`, `keyframes/`, and the starting splats
//! named by `ply_file_path`). Output: `checkpoint.ply` every few steps and `splats.ply` at the end,
//! both standard 3DGS PLY files.
//!
//! Settings come as JSON. Every Brush training, model and dataset setting can be set by its
//! kebab-case name (for example `"total-train-iters": 500`), plus Memap's own keys in
//! [`RunConfig`]. Unknown keys are an error, so a typo doesn't silently fall back to a default.

use anyhow::{Context, Result, anyhow, bail};
use brush_dataset::{load_dataset, scene_loader::SceneLoader};
use brush_render::gaussian_splats::{SplatRenderMode, Splats};
use brush_train::{
    eval::eval_stats,
    msg::RefineStats,
    to_init_splats,
    train::{BOUND_PERCENTILE, SplatTrainer, get_splat_bounds},
};
use brush_vfs::BrushVfs;
use burn::module::Module;
use burn_wgpu::{RuntimeOptions, WgpuDevice, graphics::AutoGraphicsApi};
use clap::{Args, Parser};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use web_time::{Duration, Instant};

#[cfg(target_os = "android")]
mod jni_api;

/// Memap's own settings (Brush's are flattened alongside in [`Settings`]).
#[derive(Clone, Debug, Args, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub struct RunConfig {
    /// Random seed.
    #[arg(long, default_value = "42")]
    pub seed: u64,
    /// Write `checkpoint.ply` every this many steps (0 = only at the end).
    #[arg(long, default_value = "100")]
    pub export_every: u32,
    /// Measure held-out views every this many steps (0 = only at the end). Needs
    /// `eval-split-every` so some keyframes are held out.
    #[arg(long, default_value = "0")]
    pub eval_every: u32,
    /// Save held-out renders as PNG under `<out>/eval_<step>/`.
    #[arg(long, default_value = "false")]
    pub eval_save_images: bool,
    /// Continue from this splat PLY (a checkpoint) instead of the dataset's starting splats.
    #[arg(long)]
    pub resume_ply: Option<String>,
    /// Step to continue from (with `resume-ply`).
    #[arg(long, default_value = "0")]
    pub start_iter: u32,
    /// Local training: the plane `[nx, ny, nz, d]` (`n · p = d`) the trained region lies on, and
    /// the fixed splats on each side of it (`context-plus-ply`: `n · p >= d`). Only the starting
    /// splats (`resume-ply`) are trained; the fixed ones are drawn with them each step.
    #[arg(long, num_args = 4)]
    pub context_plane: Option<Vec<f32>>,
    #[arg(long)]
    pub context_plus_ply: Option<String>,
    #[arg(long)]
    pub context_minus_ply: Option<String>,
    /// Local training: the painted outline (x, y, z of each corner, on the plane). With it, a
    /// trained splat whose centre goes more than `context-reach` off the plane or past the outline
    /// is removed, and none may get longer than `context-max-size` (0 = no limit).
    #[arg(long, num_args = 1..)]
    pub context_outline: Option<Vec<f32>>,
    #[arg(long, default_value = "0")]
    pub context_reach: f32,
    #[arg(long, default_value = "0")]
    pub context_max_size: f32,
}

#[derive(Clone, Parser, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub struct Settings {
    #[clap(flatten)]
    #[serde(flatten)]
    pub train: brush_train::config::TrainConfig,
    #[clap(flatten)]
    #[serde(flatten)]
    pub model: brush_dataset::config::ModelConfig,
    #[clap(flatten)]
    #[serde(flatten)]
    pub load: brush_dataset::config::LoadDatasetConfig,
    #[clap(flatten)]
    #[serde(flatten)]
    pub run: RunConfig,
}

impl Default for Settings {
    fn default() -> Self {
        Self::parse_from([""])
    }
}

impl Settings {
    /// Brush's defaults with the given JSON object's keys applied on top.
    pub fn from_json(json: &str) -> Result<Self> {
        let mut base = serde_json::to_value(Self::default())?;
        let overrides: serde_json::Value = if json.trim().is_empty() {
            serde_json::json!({})
        } else {
            serde_json::from_str(json).context("Settings are not valid JSON")?
        };
        let (Some(base_map), Some(over_map)) = (base.as_object_mut(), overrides.as_object()) else {
            bail!("Settings must be a JSON object");
        };
        for (key, value) in over_map {
            if !base_map.contains_key(key) {
                bail!("Unknown setting: {key}");
            }
            base_map.insert(key.clone(), value.clone());
        }
        Ok(serde_json::from_value(base)?)
    }
}

/// Progress reported to the caller.
#[derive(Clone, Copy, Debug, Default)]
pub struct Progress {
    /// Steps done.
    pub iter: u32,
    /// Steps in the whole run.
    pub total: u32,
    pub splats: u32,
    /// Training time so far.
    pub elapsed: Duration,
    /// Latest held-out average, when measured.
    pub eval: Option<EvalResult>,
    /// This step's training loss (photo error), read every [`LOSS_EVERY`] steps (reading it waits for the GPU).
    pub loss: Option<f32>,
}

/// How often [`Progress::loss`] is read.
pub const LOSS_EVERY: u32 = 25;

#[derive(Clone, Copy, Debug)]
pub struct EvalResult {
    pub iter: u32,
    pub psnr: f32,
    pub ssim: f32,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Outcome {
    Finished,
    /// The caller asked to stop; `checkpoint.ply` holds the latest state.
    Cancelled,
}

pub const CHECKPOINT_NAME: &str = "checkpoint.ply";
pub const FINAL_NAME: &str = "splats.ply";
/// With `scope-light`: `{"share": 0.9}`, the middle photo's learned share of the light that moves with the camera.
pub const LIGHT_NAME: &str = "scope_light.json";

fn burn_options() -> RuntimeOptions {
    RuntimeOptions {
        tasks_max: 64,
        memory_config: burn_wgpu::MemoryConfiguration::ExclusivePages,
    }
}

static DEVICE: std::sync::OnceLock<burn::tensor::Device> = std::sync::OnceLock::new();
static ADAPTER: std::sync::OnceLock<String> = std::sync::OnceLock::new();

/// The graphics card's name, once [device] has set it up (e.g. "NVIDIA GeForce RTX 3050").
pub fn adapter_name() -> Option<&'static str> {
    ADAPTER.get().map(String::as_str)
}

/// The GPU device (Vulkan on Android), set up once per process.
pub async fn device() -> burn::tensor::Device {
    if let Some(d) = DEVICE.get() {
        return d.clone();
    }
    let setup = burn_wgpu::init_setup_async::<AutoGraphicsApi>(&WgpuDevice::default(), burn_options()).await;
    let _ = ADAPTER.set(setup.adapter.get_info().name);
    let d: burn::tensor::Device = WgpuDevice::default().into();
    let _ = DEVICE.set(d.clone());
    DEVICE.get().cloned().unwrap_or(d)
}

/// Runs one training job to the end or until `progress` returns false.
pub fn train_blocking(
    dataset_dir: &Path,
    out_dir: &Path,
    settings: &Settings,
    progress: &mut dyn FnMut(Progress) -> bool,
) -> Result<Outcome> {
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;
    rt.block_on(train(dataset_dir, out_dir, settings, progress))
}

pub async fn train(
    dataset_dir: &Path,
    out_dir: &Path,
    settings: &Settings,
    progress: &mut dyn FnMut(Progress) -> bool,
) -> Result<Outcome> {
    train_with(dataset_dir, out_dir, settings, &mut |p, _| progress(p)).await
}

/// [`train`], also handing the splats after each step to `progress` (Memap Desktop shows them live;
/// cloning them is cheap, the data stays on the GPU).
pub async fn train_with(
    dataset_dir: &Path,
    out_dir: &Path,
    settings: &Settings,
    progress: &mut dyn FnMut(Progress, &Splats) -> bool,
) -> Result<Outcome> {
    let device = device().await;
    device.seed(settings.run.seed);
    tokio::fs::create_dir_all(out_dir)
        .await
        .with_context(|| format!("Creating {}", out_dir.display()))?;

    let vfs = Arc::new(
        BrushVfs::from_path(dataset_dir)
            .await
            .with_context(|| format!("Reading {}", dataset_dir.display()))?,
    );
    let loaded = load_dataset(vfs.clone(), &settings.load).await?;
    for warning in &loaded.warnings {
        log::warn!("{warning}");
    }
    let dataset = loaded.dataset;

    let render_mode = settings.train.render_mode.unwrap_or(SplatRenderMode::Default);
    let max_splats = settings.train.max_splats as usize;

    // Starting splats: a checkpoint to resume from, else the dataset's `ply_file_path`.
    let (init_data, up_axis) = if let Some(path) = &settings.run.resume_ply {
        let file = tokio::fs::File::open(path)
            .await
            .with_context(|| format!("Opening {path}"))?;
        let msg = brush_serde::load_splat_from_ply(tokio::io::BufReader::new(file), None).await?;
        (msg.data, msg.meta.up_axis)
    } else {
        let msg = loaded
            .init_splat
            .ok_or_else(|| anyhow!("The dataset names no starting splats (ply_file_path)"))?;
        (msg.data, msg.meta.up_axis)
    };
    let init_data = init_data.subsample(max_splats);
    let start = init_data.means.clone();
    let init = to_init_splats(init_data, render_mode, &device)
        .with_sh_degree(settings.model.sh_degree);
    let up_axis = up_axis.or(Some(dataset.estimate_up()));

    let mut splats: Splats = init;
    let bounds = get_splat_bounds(splats.clone(), BOUND_PERCENTILE).await;
    device.memory_cleanup();

    let mut loader = SceneLoader::new(&dataset.train, settings.run.seed, &settings.load);
    let mut view_cams = Vec::with_capacity(dataset.train.views.len());
    for view in dataset.train.views.iter() {
        let (w, h) = view.image.dimensions().await.unwrap_or((1, 1));
        view_cams.push((view.camera.position, view.camera.focal(glam::uvec2(w, h)).x));
    }
    let mut trainer = SplatTrainer::new_seeded(&settings.train, &device, bounds, settings.run.seed);
    trainer.set_view_cams(view_cams);
    trainer.set_lens_clearance(&start);
    trainer.set_view_count(dataset.train.views.len(), &device);
    if let (Some(plane), Some(plus), Some(minus)) =
        (&settings.run.context_plane, &settings.run.context_plus_ply, &settings.run.context_minus_ply)
    {
        if plane.len() != 4 {
            bail!("context-plane needs 4 numbers");
        }
        let load = async |path: &str| -> Result<Splats> {
            let file = tokio::fs::File::open(path)
                .await
                .with_context(|| format!("Opening {path}"))?;
            let msg = brush_serde::load_splat_from_ply(tokio::io::BufReader::new(file), None).await?;
            Ok(to_init_splats(msg.data, render_mode, &device).with_sh_degree(settings.model.sh_degree))
        };
        trainer.set_context(brush_train::train::LocalContext {
            normal: glam::Vec3::new(plane[0], plane[1], plane[2]),
            d: plane[3],
            plus: load(plus).await?,
            minus: load(minus).await?,
            area: settings.run.context_outline.as_ref().map(|o| brush_train::train::Area {
                outline: o.chunks_exact(3).map(|c| glam::Vec3::new(c[0], c[1], c[2])).collect(),
                reach: settings.run.context_reach,
                max_size: settings.run.context_max_size,
            }),
        });
    }

    let total = settings.train.total_train_iters;
    let units = settings.load.units_per_meter;
    let mut elapsed = Duration::ZERO;
    let mut last_eval = None;
    let mut iter = settings.run.start_iter.min(total);

    while iter < total {
        let t0 = Instant::now();
        let batch = loader.next_batch().await;
        let (stepped, stats) = trainer.step(batch, splats.train()).await;
        splats = stepped.valid();

        let loss = if iter.is_multiple_of(LOSS_EVERY) {
            stats.loss.into_scalar_async::<f32>().await.ok()
        } else {
            None
        };
        let progress_frac = iter as f32 / total as f32;
        let refine: Option<RefineStats> = if iter > 0
            && iter.is_multiple_of(settings.train.refine_every)
            && progress_frac <= 0.95
        {
            let (refined, stats) = trainer.refine(iter, splats).await;
            splats = refined;
            Some(stats)
        } else {
            None
        };
        if let Some(r) = refine {
            log::info!(
                "step {iter}: refine +{} -{} = {}",
                r.num_added,
                r.num_pruned,
                r.total_splats
            );
        }

        iter += 1;
        let last = iter == total;
        // Also in the last steps, which no longer refine.
        if last || iter.is_multiple_of(settings.train.refine_every) {
            splats = trainer.limit_sizes(splats);
        }
        // A fill's splats are few: keep them in the painted area often, before haze can form.
        if last || iter.is_multiple_of(25) {
            splats = trainer.keep_in_area(splats).await;
        }
        elapsed += t0.elapsed();

        let every = settings.run.eval_every;
        if dataset.eval.is_some() && ((every > 0 && iter.is_multiple_of(every)) || last) {
            let save = settings.run.eval_save_images.then(|| out_dir.join(format!("eval_{iter}")));
            last_eval = run_eval(&device, &splats, dataset.eval.as_ref(), iter, save).await?;
            if let Some(e) = last_eval {
                log::info!("step {iter}: held-out PSNR {:.2}, SSIM {:.3}", e.psnr, e.ssim);
            }
        }

        let export_every = settings.run.export_every;
        if !last && export_every > 0 && iter.is_multiple_of(export_every) {
            write_ply(&splats, out_dir, CHECKPOINT_NAME, up_axis, units).await?;
        }

        let keep_going = progress(
            Progress {
                iter,
                total,
                splats: splats.num_splats(),
                elapsed,
                eval: last_eval,
                loss,
            },
            &splats,
        );
        if !keep_going && !last {
            splats = trainer.limit_sizes(splats);
            splats = trainer.keep_in_area(splats).await;
            write_ply(&splats, out_dir, CHECKPOINT_NAME, up_axis, units).await?;
            write_light(&trainer, out_dir).await?;
            return Ok(Outcome::Cancelled);
        }
    }

    write_light(&trainer, out_dir).await?;
    write_ply(&splats, out_dir, FINAL_NAME, up_axis, units).await?;
    let _ = tokio::fs::remove_file(out_dir.join(CHECKPOINT_NAME)).await;
    Ok(Outcome::Finished)
}

/// Writes [`LIGHT_NAME`], when the training had a light at the lens.
async fn write_light(trainer: &SplatTrainer, out_dir: &Path) -> Result<()> {
    let mut shares = trainer.light_shares().await;
    if shares.is_empty() {
        return Ok(());
    }
    shares.sort_by(f32::total_cmp);
    let at = |tenth: usize| shares[tenth * (shares.len() - 1) / 10];
    log::info!("share of the light that moves with the camera: {:.2} ({:.2} to {:.2} for most photos)", at(5), at(1), at(9));
    tokio::fs::write(out_dir.join(LIGHT_NAME), serde_json::json!({"share": at(5)}).to_string()).await?;
    Ok(())
}

async fn run_eval(
    device: &burn::tensor::Device,
    splats: &Splats,
    scene: Option<&brush_dataset::scene::Scene>,
    iter: u32,
    save_dir: Option<PathBuf>,
) -> Result<Option<EvalResult>> {
    let Some(scene) = scene.filter(|s| !s.views.is_empty()) else {
        return Ok(None);
    };
    let (mut psnr, mut ssim) = (0.0, 0.0);
    for view in scene.views.iter() {
        let img = view.image.load().await?;
        let sample = eval_stats(
            splats.clone(),
            &view.camera,
            img,
            view.image.alpha_mode(),
            device,
        )
        .await?;
        psnr += sample.psnr.clone().into_scalar_async::<f32>().await?;
        ssim += sample.ssim.clone().into_scalar_async::<f32>().await?;
        if let Some(dir) = &save_dir {
            let name = view
                .image
                .path()
                .file_stem()
                .map(|s| s.to_string_lossy().into_owned())
                .unwrap_or_else(|| "view".into());
            tokio::fs::create_dir_all(dir).await?;
            sample.save_to_disk(&dir.join(format!("{name}.png"))).await?;
        }
    }
    let n = scene.views.len() as f32;
    Ok(Some(EvalResult {
        iter,
        psnr: psnr / n,
        ssim: ssim / n,
    }))
}

/// Writes atomically (temp file, then rename) so a killed process never leaves half a file.
async fn write_ply(
    splats: &Splats,
    dir: &Path,
    name: &str,
    up_axis: Option<glam::Vec3>,
    units_per_meter: f32,
) -> Result<()> {
    let bytes = brush_serde::splat_to_ply(splats.clone().scaled(units_per_meter), up_axis).await?;
    let tmp = dir.join(format!("{name}.tmp"));
    tokio::fs::write(&tmp, bytes).await?;
    tokio::fs::rename(&tmp, dir.join(name)).await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn json_overrides_brush_defaults() {
        let s = Settings::from_json(r#"{"total-train-iters": 500, "export-every": 50}"#).unwrap();
        assert_eq!(s.train.total_train_iters, 500);
        assert_eq!(s.run.export_every, 50);
        // Untouched keys keep Brush's defaults.
        assert_eq!(s.train.refine_every, Settings::default().train.refine_every);
    }

    #[test]
    fn unknown_setting_is_an_error() {
        assert!(Settings::from_json(r#"{"total-train-itres": 500}"#).is_err());
    }

    #[test]
    fn empty_json_is_defaults() {
        let s = Settings::from_json("").unwrap();
        assert_eq!(s.train.total_train_iters, 30000);
    }
}
