//! The splat renderer: a thread that holds the splats on the GPU and draws them with Brush for
//! the window (and for video frames), reading each picture back as RGBA.

use anyhow::{Context, Result};
use brush_render::{TextureMode, camera::Camera, gaussian_splats::{SplatRenderMode, Splats}, render_splats};
use glam::{UVec2, Vec3};
use std::path::PathBuf;
use std::sync::mpsc::{Receiver, Sender, channel};

pub enum Req {
    /// Load a splat PLY (replaces the splats shown).
    Load(PathBuf),
    /// Show these splats (live training).
    Set(Splats),
    /// Show only the splats marked true (cleanup); None shows them all.
    Mask(Option<std::sync::Arc<Vec<bool>>>),
    /// Draw a picture; `tag` comes back with it.
    Draw { camera: Camera, size: UVec2, tag: u64 },
    /// Draw one picture for someone else (a video frame); never skipped.
    Frame { camera: Camera, size: UVec2, reply: Sender<Vec<u8>> },
}

pub enum Reply {
    Loaded { splats: u32, center: Vec3, radius: f32 },
    Picture { rgba: Vec<u8>, size: UVec2 },
    Failed(String),
}

pub struct Renderer {
    tx: Sender<Req>,
    pub rx: Receiver<Reply>,
}

impl Renderer {
    /// Starts the thread; `wake` is called after each reply (to repaint the window).
    pub fn start(wake: impl Fn() + Send + 'static) -> Self {
        let (tx, req_rx) = channel::<Req>();
        let (reply_tx, rx) = channel();
        std::thread::Builder::new()
            .name("splat-render".into())
            .spawn(move || {
                let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().expect("tokio");
                rt.block_on(serve(req_rx, reply_tx, wake));
            })
            .expect("render thread");
        Self { tx, rx }
    }

    pub fn send(&self, req: Req) {
        let _ = self.tx.send(req);
    }

    pub fn sender(&self) -> Sender<Req> {
        self.tx.clone()
    }
}

async fn serve(rx: Receiver<Req>, tx: Sender<Reply>, wake: impl Fn()) {
    let device = memap_splat::device().await;
    // Everything loaded, and what is shown (with cleanup's deleted splats left out).
    let mut full: Option<Splats> = None;
    let mut splats: Option<Splats> = None;
    while let Ok(first) = rx.recv() {
        // Take everything queued; only the newest splats, newest mask and newest picture of each
        // tag matter.
        let mut reqs = vec![first];
        reqs.extend(rx.try_iter());
        let mut draws: Vec<(Camera, UVec2, u64)> = Vec::new();
        let mut pending: Option<Option<std::sync::Arc<Vec<bool>>>> = None;
        for req in reqs {
            match req {
                Req::Load(path) => {
                    pending = None;
                    match load(&path, &device).await {
                        Ok((s, center, radius)) => {
                            let _ = tx.send(Reply::Loaded { splats: s.num_splats(), center, radius });
                            full = Some(s.clone());
                            splats = Some(s);
                        }
                        Err(e) => {
                            let _ = tx.send(Reply::Failed(format!("{e:#}")));
                        }
                    }
                }
                Req::Set(s) => {
                    pending = None;
                    full = Some(s.clone());
                    splats = Some(s);
                }
                Req::Mask(mask) => pending = Some(mask),
                Req::Frame { camera, size, reply } => {
                    if let Some(m) = pending.take() {
                        splats = masked(&full, m);
                    }
                    let rgba = match &splats {
                        Some(s) => draw(s.clone(), &camera, size).await,
                        None => vec![0; (size.x * size.y * 4) as usize],
                    };
                    let _ = reply.send(rgba);
                }
                Req::Draw { camera, size, tag } => {
                    draws.retain(|d| d.2 != tag);
                    draws.push((camera, size, tag));
                }
            }
        }
        if let Some(m) = pending.take() {
            splats = masked(&full, m);
        }
        for (camera, size, _) in draws {
            let rgba = match &splats {
                Some(s) => draw(s.clone(), &camera, size).await,
                None => vec![0; (size.x * size.y * 4) as usize],
            };
            let _ = tx.send(Reply::Picture { rgba, size });
        }
        wake();
    }
}

/// What to show of `full` with `mask` (None: all of it; nothing kept: nothing).
fn masked(full: &Option<Splats>, mask: Option<std::sync::Arc<Vec<bool>>>) -> Option<Splats> {
    let f = full.as_ref()?;
    match mask {
        Some(m) if m.len() == f.num_splats() as usize && !m.contains(&true) => None,
        Some(m) if m.len() == f.num_splats() as usize => Some(kept(f.clone(), &m)),
        _ => Some(f.clone()),
    }
}

/// Only the splats marked true in `keep`.
fn kept(mut s: Splats, keep: &[bool]) -> Splats {
    use burn::tensor::{Int, Tensor, TensorData};
    let idx: Vec<i32> = keep.iter().enumerate().filter(|(_, k)| **k).map(|(i, _)| i as i32).collect();
    let n = idx.len();
    let idx: Tensor<1, Int> = Tensor::from_data(TensorData::new(idx, [n]), &s.device());
    s.transforms = s.transforms.map(|t| t.select(0, idx.clone()));
    s.sh_coeffs = s.sh_coeffs.map(|c| c.select(0, idx.clone()));
    s.raw_opacities = s.raw_opacities.map(|o| o.select(0, idx.clone()));
    s.min_scale = s.min_scale.map(|m| m.select(0, idx));
    s
}

pub const BACKGROUND: Vec3 = Vec3::new(0.043, 0.051, 0.059);

/// Draws [splats] from [camera] as RGBA8, `size.x * size.y * 4` bytes.
pub async fn draw(splats: Splats, camera: &Camera, size: UVec2) -> Vec<u8> {
    let (img, _) = render_splats(splats, camera, size, BACKGROUND, None, TextureMode::Packed).await;
    match img.into_data_async().await.ok().and_then(|d| d.try_to_vec::<f32>().ok()) {
        Some(px) => px.iter().flat_map(|p| {
            let mut b = p.to_bits().to_le_bytes();
            b[3] = 255;
            b
        }).collect(),
        None => vec![0; (size.x * size.y * 4) as usize],
    }
}

/// Loads a splat PLY; returns the splats with the middle and size of the bulk of them.
pub async fn load(path: &std::path::Path, device: &burn::tensor::Device) -> Result<(Splats, Vec3, f32)> {
    let file = tokio::fs::File::open(path).await.with_context(|| format!("Opening {}", path.display()))?;
    let msg = brush_serde::load_splat_from_ply(tokio::io::BufReader::new(file), None).await?;
    let splats = brush_train::to_init_splats(msg.data, SplatRenderMode::Default, device);
    let b = brush_train::train::get_splat_bounds(splats.clone(), brush_train::train::BOUND_PERCENTILE).await;
    Ok((splats, b.center, b.extent.length().max(0.1)))
}
