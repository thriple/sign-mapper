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
    /// The sky sphere drawn behind the splats (an equirectangular JPEG, `project/sky.jpg`), or none.
    Sky(Option<PathBuf>),
    /// Tint where the splats cover less than half of a pixel (Repair holes' "Show holes").
    Holes(bool),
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
    let mut sky: Option<Sky> = None;
    let mut holes = false;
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
                Req::Holes(on) => holes = on,
                Req::Sky(path) => {
                    sky = path.and_then(|p| match Sky::load(&p) {
                        Ok(s) => Some(s),
                        Err(e) => {
                            log::warn!("No sky: {e:#}");
                            None
                        }
                    });
                }
                Req::Frame { camera, size, reply } => {
                    if let Some(m) = pending.take() {
                        splats = masked(&full, m);
                    }
                    let rgba = match &splats {
                        Some(s) => draw(s.clone(), &camera, size, sky.as_ref(), false).await,
                        None => empty(&camera, size, sky.as_ref()),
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
                Some(s) => draw(s.clone(), &camera, size, sky.as_ref(), holes).await,
                None => empty(&camera, size, sky.as_ref()),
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

/// The hole tint (magenta).
const HOLE: [f32; 3] = [236.0, 72.0, 153.0];

pub const BACKGROUND: Vec3 = Vec3::new(0.043, 0.051, 0.059);

/// Draws [splats] from [camera] as RGBA8, `size.x * size.y * 4` bytes, over the sky if there is one;
/// with `holes`, pixels the splats cover less than half of are tinted.
pub async fn draw(splats: Splats, camera: &Camera, size: UVec2, sky: Option<&Sky>, holes: bool) -> Vec<u8> {
    // With a sky: drawn over black, so each pixel is its splats' colour plus how much they cover (alpha).
    let bg = if sky.is_some() { Vec3::ZERO } else { BACKGROUND };
    let (img, _) = render_splats(splats, camera, size, bg, None, TextureMode::Packed).await;
    let mut out: Vec<u8> = match img.into_data_async().await.ok().and_then(|d| d.try_to_vec::<f32>().ok()) {
        Some(px) => px.iter().flat_map(|p| p.to_bits().to_le_bytes()).collect(),
        None => vec![0; (size.x * size.y * 4) as usize],
    };
    if holes {
        for p in out.chunks_exact_mut(4) {
            if p[3] < 128 {
                let k = 0.35 + 0.4 * (1.0 - p[3] as f32 / 128.0);
                for (c, t) in p.iter_mut().zip(HOLE) {
                    *c = (*c as f32 * (1.0 - k) + t * k) as u8;
                }
                p[3] = p[3].max(128);
            }
        }
    }
    match sky {
        Some(sky) => sky.behind(&mut out, camera, size),
        None => out.chunks_exact_mut(4).for_each(|p| p[3] = 255),
    }
    out
}

/// Nothing loaded: the background, or the sky.
fn empty(camera: &Camera, size: UVec2, sky: Option<&Sky>) -> Vec<u8> {
    let mut out = vec![0; (size.x * size.y * 4) as usize];
    if let Some(sky) = sky {
        sky.behind(&mut out, camera, size);
    }
    out
}

/// The scan's sky sphere: an equirectangular picture (Y up, longitude 0 down -Z, row 0 straight up),
/// as geo/Far.kt `skyBin` paints it and the phone and the HTML view draw it.
pub struct Sky {
    w: usize,
    h: usize,
    rgb: Vec<u8>,
}

impl Sky {
    pub fn load(path: &std::path::Path) -> Result<Self> {
        let img = image::open(path).with_context(|| format!("Reading {}", path.display()))?.to_rgb8();
        Ok(Self { w: img.width() as usize, h: img.height() as usize, rgb: img.into_raw() })
    }

    /// The sky's colour looking along `d` (unit, scan frame), bilinear.
    fn at(&self, d: Vec3) -> [f32; 3] {
        let lon = d.x.atan2(-d.z);
        let lat = d.y.clamp(-1.0, 1.0).asin();
        let u = (lon / std::f32::consts::TAU + 0.5) * self.w as f32 - 0.5;
        let v = ((0.5 - lat / std::f32::consts::PI) * self.h as f32 - 0.5).clamp(0.0, (self.h - 1) as f32);
        let (u0, v0) = (u.floor(), v.floor());
        let (fu, fv) = (u - u0, v - v0);
        let x0 = (u0 as isize).rem_euclid(self.w as isize) as usize;
        let x1 = (x0 + 1) % self.w;
        let y0 = v0 as usize;
        let y1 = (y0 + 1).min(self.h - 1);
        let px = |x: usize, y: usize, c: usize| self.rgb[(y * self.w + x) * 3 + c] as f32;
        std::array::from_fn(|c| {
            let top = px(x0, y0, c) * (1.0 - fu) + px(x1, y0, c) * fu;
            let bottom = px(x0, y1, c) * (1.0 - fu) + px(x1, y1, c) * fu;
            top * (1.0 - fv) + bottom * fv
        })
    }

    /// Fills in the sky where the splats don't cover: colour + (1 - alpha) × sky; alpha becomes 255.
    fn behind(&self, rgba: &mut [u8], camera: &Camera, size: UVec2) {
        let (w, h) = (size.x as usize, size.y as usize);
        if w == 0 || h == 0 {
            return;
        }
        let rot = glam::Mat3::from_quat(camera.rotation);
        let tx = (camera.fov_x as f32 / 2.0).tan();
        let ty = (camera.fov_y as f32 / 2.0).tan();
        let threads = std::thread::available_parallelism().map_or(4, |n| n.get()).min(16);
        let rows = h.div_ceil(threads);
        std::thread::scope(|scope| {
            for (i, chunk) in rgba.chunks_mut(rows * w * 4).enumerate() {
                scope.spawn(move || {
                    for (j, p) in chunk.chunks_exact_mut(4).enumerate() {
                        let a = p[3];
                        if a < 255 {
                            let (x, y) = (j % w, i * rows + j / w);
                            // Brush's camera: x right, y down, z forward.
                            let local = Vec3::new(((x as f32 + 0.5) / w as f32 * 2.0 - 1.0) * tx, ((y as f32 + 0.5) / h as f32 * 2.0 - 1.0) * ty, 1.0);
                            let sky = self.at((rot * local).normalize());
                            let k = 1.0 - a as f32 / 255.0;
                            for c in 0..3 {
                                p[c] = (p[c] as f32 + k * sky[c]).round().min(255.0) as u8;
                            }
                        }
                        p[3] = 255;
                    }
                });
            }
        });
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
