use std::f32::consts::FRAC_1_SQRT_2;

use crate::{
    adam_scaled::{AdamScaled, AdamState},
    config::TrainConfig,
    msg::{RefineStats, TrainStepStats},
    multinomial::multinomial_sample,
    near_lens::NearLens,
    quat_vec::quaternion_vec_multiply,
    scope_light::ScopeLight,
    splat_init::bounds_from_pos,
    stats::RefineRecord,
};
use brush_dataset::scene::SceneBatch;
use brush_loss::{ImageLossConfig, TILE_SIZE, image_loss, image_loss_partials};
use brush_render::bwd::render_splats;
use brush_render::gaussian_splats::Splats;
use brush_render::{AlphaMode, bounding_box::BoundingBox, sh::sh_coeffs_for_degree};
use burn::{
    module::Param,
    tensor::{
        Bool, Device, Distribution, Gradients, IndexingUpdateOp::Assign, Int, Tensor, TensorData,
        activation::sigmoid, s,
    },
};

use hashbrown::HashSet;
use rand::SeedableRng;
use tracing::{Instrument, trace_span};

pub const BOUND_PERCENTILE: f32 = 0.8;

const MIN_OPACITY: f32 = 1.0 / 255.0;

/// Fraction of training after which the Mip-Splatting 3D-filter floor stops
/// being recomputed and is held frozen (still applied), so splats settle
/// against a fixed target instead of chasing a moving floor.
const MIN_SCALE_FREEZE_FRAC: f32 = 0.9;

/// The three per-parameter Adam states of a [`Splats`] module, owned directly
/// so the trainer can update LR scaling every step and surgically edit the
/// momentum tensors during refine — all GPU-side, no record round-trips.
struct SplatOptim {
    adam: AdamScaled,
    transforms: AdamState<2>,
    sh_coeffs: AdamState<3>,
    opacities: AdamState<1>,
}

/// Step one parameter: pull its gradient, run Adam on the inner
/// (autodiff-free) tensor, and re-wrap tracking. Parameters without a
/// gradient this step are left untouched.
fn step_param<const D: usize>(
    adam: &AdamScaled,
    lr: f64,
    param: Param<Tensor<D>>,
    state: &mut AdamState<D>,
    grads: &mut Gradients,
    grad_sq_mean: Option<Tensor<D>>,
) -> Param<Tensor<D>> {
    param.map(|t| {
        let Some(grad) = t.grad_remove(grads) else {
            return t;
        };
        let stepped = adam.step(lr, t.inner(), &grad, grad_sq_mean, state);
        Tensor::from_inner(stepped).require_grad()
    })
}

pub struct SplatTrainer {
    config: TrainConfig,
    /// Per-step multiplier of the exponential mean-LR schedule:
    /// `lr(n) = lr_mean * decay^(n-1)`.
    lr_mean_decay: f64,
    /// Per-column LR scales for `transforms` (`means(3) + rotations(4) +
    /// log_scales(3)`) with the mean columns zeroed, and a mask of those
    /// columns: the scheduled mean LR is mixed in on the device each step so
    /// the optimizer never waits on a host upload.
    lr_scaling_fixed: Tensor<2>,
    lr_mean_columns: Tensor<2>,
    refine_record: Option<RefineRecord>,
    optim: Option<SplatOptim>,
    ssim_enabled: bool,
    bounds: BoundingBox,
    step_count: u32,
    max_sh_degree: u32,
    rng: rand::rngs::StdRng,
    /// Per-train-view (world center, focal in px at native res) for the
    /// Mip-Splatting 3D filter. Empty disables it. The floor itself lives on
    /// the splats (recomputed at each refine), not here.
    view_cams: Vec<(glam::Vec3, f32)>,
    /// (Memap) Splats to clear from in front of the lenses, see [`NearLens`].
    near_lens: Option<NearLens>,
    /// (Memap) Per-view colour correction, see [`ViewColor`].
    view_color: Option<ViewColor>,
    /// (Memap) A light at the lens (`scope-light`), see [`ScopeLight`].
    scope_light: Option<ScopeLight>,
    /// (Memap) Local training: fixed splats drawn with the trained ones, see [`LocalContext`].
    context: Option<LocalContext>,
}

/// (Memap) Local training trains only the splats of one region (a slab round a plane); the rest of
/// the scene is fixed and split by that plane. Each step draws the side the camera is on in front
/// of the trained splats and the other side behind them, so the loss sees the whole picture while
/// only the region's splats change (and only they are grown or pruned).
pub struct LocalContext {
    /// Plane `normal · p = d`; `plus` holds the fixed splats with `normal · p >= d`.
    pub normal: glam::Vec3,
    pub d: f32,
    pub plus: Splats,
    pub minus: Splats,
    /// Where the trained splats must stay (see [`SplatTrainer::keep_in_area`]).
    pub area: Option<Area>,
}

/// (Memap) The painted area of a local training: its outline on the plane, how far a splat's centre
/// may stray from the plane or past the outline (`reach`), and the longest a splat may get.
#[derive(Clone, Debug)]
pub struct Area {
    pub outline: Vec<glam::Vec3>,
    pub reach: f32,
    pub max_size: f32,
}

impl Area {
    /// For each centre (x, y, z in a row): outside the area.
    pub fn outside(&self, normal: glam::Vec3, d: f32, means: &[f32]) -> Vec<bool> {
        let u = normal.any_orthonormal_vector();
        let v = normal.cross(u);
        let flat = |p: glam::Vec3| glam::Vec2::new(p.dot(u), p.dot(v));
        let poly: Vec<glam::Vec2> = self.outline.iter().map(|p| flat(*p)).collect();
        means
            .chunks_exact(3)
            .map(|m| {
                let p = glam::Vec3::new(m[0], m[1], m[2]);
                if (normal.dot(p) - d).abs() > self.reach || poly.len() < 3 {
                    return poly.len() >= 3;
                }
                let q = flat(p);
                let mut odd = false;
                let mut near = f32::MAX;
                for i in 0..poly.len() {
                    let (a, b) = (poly[i], poly[(i + poly.len() - 1) % poly.len()]);
                    if (a.y > q.y) != (b.y > q.y) && q.x < (b.x - a.x) * (q.y - a.y) / (b.y - a.y) + a.x {
                        odd = !odd;
                    }
                    let t = ((q - a).dot(b - a) / (b - a).length_squared().max(1e-12)).clamp(0.0, 1.0);
                    near = near.min(q.distance(a + (b - a) * t));
                }
                !odd && near > self.reach
            })
            .collect()
    }
}

/// (Memap) Puts `region` (rendered over black) between the fixed `front` and `back` renders, then
/// adds the background where nothing covers. All [H, W, 4] with colour premultiplied by alpha.
fn layer(front: Tensor<3>, region: Tensor<3>, back: Tensor<3>, bg: glam::Vec3) -> Tensor<3> {
    let rgb = |t: &Tensor<3>| t.clone().slice(s![.., .., 0..3]);
    let clear = |t: &Tensor<3>| t.clone().slice(s![.., .., 3..4]).neg().add_scalar(1.0);
    let mid_rgb = rgb(&region) + clear(&region) * rgb(&back);
    let mid_clear = clear(&region) * clear(&back);
    let out_rgb = rgb(&front) + clear(&front) * mid_rgb;
    let out_clear = clear(&front) * mid_clear;
    let device = front.device();
    let bg = Tensor::<1>::from_floats([bg.x, bg.y, bg.z], &device).reshape([1, 1, 3]);
    let out_rgb = out_rgb + out_clear.clone() * bg;
    Tensor::cat(vec![out_rgb, out_clear.neg().add_scalar(1.0)], 2)
}

/// (Memap) A learned correction per training photo: three log gains (r, g, b) in linear light,
/// on top of the photo's recorded exposure, applied to the render before the loss. It lets the
/// scene keep one set of colours while the photos differ in exposure and white balance
/// (WildGaussians / PPISP style). Adam state lives on the inner device; nothing is read back.
struct ViewColor {
    delta: Tensor<2>,
    m: Tensor<2>,
    v: Tensor<2>,
    steps: Vec<i32>,
}

/// Steps before the learned correction starts, so the scene's colours settle first.
const VIEW_COLOR_START: u32 = 500;
/// Pull of each offset back to zero, which also keeps the offsets from drifting together.
const VIEW_COLOR_REG: f32 = 0.01;
/// Largest offset in linear log units (about ×2 or ½ on screen).
const VIEW_COLOR_MAX: f32 = 1.5;
/// Renders are display values, about linear light to the power 1 / 2.2.
pub(crate) const DISPLAY_GAMMA: f32 = 2.2;

/// 1 where a ground-truth colour channel is clipped (≥ 250), for r, g, b; 0 for alpha.
fn clipped_mask(gt_packed: &Tensor<2, Int>) -> Tensor<3> {
    let [h, w] = gt_packed.dims();
    let mut planes: Vec<Tensor<3>> = (0..3)
        .map(|c| {
            gt_packed
                .clone()
                .bitwise_right_shift_scalar(8 * c)
                .bitwise_and_scalar(255)
                .greater_equal_elem(250)
                .float()
                .reshape([h, w, 1])
        })
        .collect();
    planes.push(Tensor::zeros([h, w, 1], &gt_packed.device()));
    Tensor::cat(planes, 2)
}

/// How much of the loss burnt-out spots lose with `scope-light`; the rest keeps things that are white in every photo white.
const GLARE_IGNORED: f32 = 0.9;

/// 1 where the photo is burnt out in all three colours, and up to 3 px round it, for r, g, b; 0 for alpha.
fn glare_mask(gt_packed: &Tensor<2, Int>) -> Tensor<3> {
    let [h, w] = gt_packed.dims();
    let clipped = clipped_mask(gt_packed).slice(s![.., .., 0..3]).min_dim(2).reshape([1, 1, h, w]);
    let around = burn::tensor::ops::MaxPoolOptions { stride: [1, 1], padding: [(3, 3), (3, 3)], ..burn::tensor::ops::MaxPoolOptions::new([7, 7]) };
    let wide = burn::tensor::module::max_pool2d(clipped, around).reshape([h, w, 1]);
    Tensor::cat(vec![wide.repeat_dim(2, 3), Tensor::zeros([h, w, 1], &gt_packed.device())], 2)
}

impl ViewColor {
    /// One Adam step on view `i`'s row, all on the device.
    fn step(&mut self, i: usize, grad: Tensor<2>, lr: f32) {
        const B1: f32 = 0.9;
        const B2: f32 = 0.999;
        self.steps[i] += 1;
        let t = self.steps[i];
        let rows = s![i..i + 1, 0..3];
        let m = self.m.clone().slice(rows.clone()).mul_scalar(B1) + grad.clone().mul_scalar(1.0 - B1);
        let v = self.v.clone().slice(rows.clone()).mul_scalar(B2)
            + grad.clone().mul(grad).mul_scalar(1.0 - B2);
        let m_hat = m.clone().div_scalar(1.0 - B1.powi(t));
        let v_hat = v.clone().div_scalar(1.0 - B2.powi(t));
        let d = self.delta.clone().slice(rows.clone())
            - m_hat.div(v_hat.sqrt().add_scalar(1e-8)).mul_scalar(lr);
        let d = d.clamp(-VIEW_COLOR_MAX, VIEW_COLOR_MAX);
        self.m = self.m.clone().slice_assign(rows.clone(), m);
        self.v = self.v.clone().slice_assign(rows.clone(), v);
        self.delta = self.delta.clone().slice_assign(rows, d);
    }
}

fn inv_sigmoid(x: Tensor<1>) -> Tensor<1> {
    (x.clone() / (1.0f32 - x)).log()
}

/// Per-splat world-space scale floor for the Mip-Splatting 3D filter:
/// `f_i = sqrt(factor) · min_v(||mean_i - cam_v|| / focal_px_v)`. `means` and
/// the result are on the inner (non-autodiff) backend; `f` is a frozen
/// constant. Returns `None` if disabled or there are no cameras.
fn compute_min_scale(
    means: &Tensor<2>,
    view_cams: &[(glam::Vec3, f32)],
    factor: f32,
) -> Option<Tensor<1>> {
    if factor <= 0.0 || view_cams.is_empty() {
        return None;
    }
    let device = means.device();
    let n = means.dims()[0] as i32;

    let mut min_ratio: Option<Tensor<1>> = None;
    for (center, focal) in view_cams {
        let c = Tensor::<1>::from_floats([center.x, center.y, center.z], &device).reshape([1, 3]);
        let diff = means.clone() - c;
        let dist = diff.clone().mul(diff).sum_dim(1).sqrt().reshape([n]);
        let ratio = dist.div_scalar(focal.max(1e-6));
        min_ratio = Some(match min_ratio {
            Some(m) => m.min_pair(ratio),
            None => ratio,
        });
    }
    min_ratio.map(|r| r.mul_scalar(factor.sqrt()))
}

pub async fn get_splat_bounds(splats: Splats, percentile: f32) -> BoundingBox {
    let means: Vec<f32> = splats
        .means()
        .into_data_async()
        .await
        .expect("Failed to fetch splat data")
        .try_to_vec()
        .expect("Failed to get means");
    bounds_from_pos(percentile, &means)
}

impl SplatTrainer {
    pub fn new(config: &TrainConfig, device: &Device, bounds: BoundingBox) -> Self {
        Self::new_seeded(config, device, bounds, 42)
    }

    pub fn new_seeded(
        config: &TrainConfig,
        device: &Device,
        bounds: BoundingBox,
        seed: u64,
    ) -> Self {
        // The per-step decay reaching lr_mean_end at the last iteration. With
        // one iteration or fewer there is nothing to decay over (and the
        // exponent 1/iters would be undefined), so hold the LR.
        let decay = if config.total_train_iters > 1 {
            (config.lr_mean_end / config.lr_mean).powf(1.0 / config.total_train_iters as f64)
        } else {
            1.0
        };

        let ssim_enabled = config.ssim_weight > 0.0;

        // Optimizer state lives on the inner device.
        let opt_device = device.clone().inner();
        let (rot, scale) = (config.lr_rotation as f32, config.lr_scale as f32);
        let lr_scaling_fixed = Tensor::<1>::from_floats(
            [0.0, 0.0, 0.0, rot, rot, rot, rot, scale, scale, scale],
            &opt_device,
        )
        .reshape([1, 10]);
        let lr_mean_columns = Tensor::<1>::from_floats(
            [1.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            &opt_device,
        )
        .reshape([1, 10]);

        // Growth is gated on the global iter. LOD phases run past
        // total_train_iters but their refines should never grow — clamp
        // here so growth_stop is never effectively past end-of-training,
        // and growth_start never past growth_stop.
        let mut config = config.clone();
        config.growth_stop_iter = config.growth_stop_iter.min(config.total_train_iters);
        config.growth_start_iter = config.growth_start_iter.min(config.growth_stop_iter);

        Self {
            config,
            lr_mean_decay: decay,
            lr_scaling_fixed,
            lr_mean_columns,
            optim: None,
            refine_record: None,
            ssim_enabled,
            bounds,
            step_count: 0,
            max_sh_degree: 0,
            rng: rand::rngs::StdRng::seed_from_u64(seed),
            view_cams: Vec::new(),
            near_lens: None,
            view_color: None,
            scope_light: None,
            context: None,
        }
    }

    /// (Memap) Local training: see [`LocalContext`].
    pub fn set_context(&mut self, context: LocalContext) {
        self.context = Some(context);
    }

    /// (Memap) Number of training views, to give each its learned colour correction
    /// (`view_color_lr` > 0). Batches carry their view index.
    pub fn set_view_count(&mut self, views: usize, device: &Device) {
        self.scope_light = (self.config.scope_light > 0.0 && views > 0)
            .then(|| ScopeLight::new(views, self.config.scope_light, self.config.scope_share, &device.clone().inner()));
        if self.config.view_color_lr <= 0.0 || views == 0 {
            self.view_color = None;
            return;
        }
        let inner = device.clone().inner();
        let zeros = || Tensor::<2>::zeros([views, 3], &inner);
        self.view_color = Some(ViewColor {
            delta: zeros(),
            m: zeros(),
            v: zeros(),
            steps: vec![0; views],
        });
    }

    /// (Memap) The learned share of the light that moves with the camera, per photo; empty without `scope-light`.
    pub async fn light_shares(&self) -> Vec<f32> {
        match &self.scope_light {
            Some(l) => l.shares().await,
            None => Vec::new(),
        }
    }

    /// Percentile bounding box of the splats, refreshed on each refine.
    pub fn bounds(&self) -> BoundingBox {
        self.bounds
    }

    /// Supply per-train-view (world center, focal-px at native res) to enable
    /// the Mip-Splatting 3D filter (gated on `config.min_scale_factor > 0`).
    pub fn set_view_cams(&mut self, view_cams: Vec<(glam::Vec3, f32)>) {
        self.view_cams = view_cams;
    }

    /// (Memap) Keeps the space in front of the cameras clear (`lens-clearance`), except near the
    /// starting splats at `start` (x, y, z…). Call after [`Self::set_view_cams`].
    pub fn set_lens_clearance(&mut self, start: &[f32]) {
        let mut clearance = self.config.lens_clearance;
        // A scope goes through tight places: no more than half way to what is typically nearest.
        if self.config.scope_light > 0.0 && !self.view_cams.is_empty() && start.len() >= 3 {
            let nearest = |c: &glam::Vec3| {
                start.chunks_exact(3).map(|p| glam::Vec3::from_slice(p).distance_squared(*c)).fold(f32::INFINITY, f32::min)
            };
            let mut near: Vec<f32> = self.view_cams.iter().map(|(c, _)| nearest(c)).collect();
            near.sort_by(f32::total_cmp);
            clearance = clearance.min(0.5 * near[near.len() / 2].sqrt());
        }
        self.near_lens = (clearance > 0.0)
            .then(|| NearLens::new(self.view_cams.iter().map(|(c, _)| *c), start, clearance));
    }

    /// (Memap) In a local training with an area: hides (fully transparent, so the next refine
    /// prunes them) splats whose centre left the area, and shortens splats past its size.
    pub async fn keep_in_area(&self, mut splats: Splats) -> Splats {
        let Some((ctx, area)) = self.context.as_ref().and_then(|c| c.area.as_ref().map(|a| (c, a))) else {
            return splats;
        };
        let device = splats.device();
        let means = splats
            .means()
            .into_data_async()
            .await
            .expect("Failed to read splat positions")
            .try_into_vec::<f32>()
            .expect("Splat positions are floats");
        let out = area.outside(ctx.normal, ctx.d, &means);
        if out.iter().any(|o| *o) {
            let mask = Tensor::<1, Bool>::from_data(TensorData::from(out.as_slice()), &device);
            splats.raw_opacities = splats.raw_opacities.map(|o| o.mask_fill(mask, -20.0));
        }
        if area.max_size > 0.0 {
            let logs = splats.log_scales().clamp_max(area.max_size.ln());
            splats.transforms = splats.transforms.map(|t| t.slice_assign(s![.., 7..10], logs));
        }
        splats
    }

    /// (Memap) Shortens splats past `size-limit`. For every refine and the finished splats.
    pub fn limit_sizes(&self, mut splats: Splats) -> Splats {
        let cams: Vec<_> = self.view_cams.iter().map(|(c, _)| (*c, 1.0)).collect();
        let limit = self.config.size_limit;
        if let Some(longest) = compute_min_scale(&splats.means(), &cams, limit * limit) {
            let longest = longest.log().unsqueeze_dim(1).repeat_dim(1, 3);
            let logs = splats.log_scales().min_pair(longest);
            splats.transforms = splats.transforms.map(|t| t.slice_assign(s![.., 7..10], logs));
        }
        splats
    }

    pub async fn step(&mut self, batch: SceneBatch, splats: Splats) -> (Splats, TrainStepStats) {
        let mut splats = splats;

        // Track max SH degree from the first splats we see.
        if self.step_count == 0 {
            self.max_sh_degree = splats.sh_degree();
        }
        self.step_count += 1;

        let [img_h, img_w] = batch.img_size();
        let camera = batch.camera;

        let device = splats.device();
        let has_alpha = batch.has_alpha;
        // GT lives on the GPU as packed `[H, W]` u32 (RGBA u8). All mixing
        // (bg compositing, alpha matching, mask) is folded into the loss
        // kernels; no f32 GT image is ever materialised here.
        // GT is pure data — never differentiated. Build it on the inner
        // backend so it doesn't inherit the autodiff device's residual
        // checkpointing flag (the LPIPS `unpack_gt_rgb` path, via
        // `unwrap_wgpu_int`, expects a clean Wgpu tensor).
        let gt_packed: Tensor<2, Int> =
            Tensor::from_data(batch.img_packed, &device.clone().inner());
        let img_size = glam::uvec2(img_w as u32, img_h as u32);
        let base = &self.config.background_color;
        let base_bg = glam::Vec3::new(base[0], base[1], base[2]);
        let background = sample_background_color(
            base_bg,
            self.config.background_noise_strength,
            &mut self.rng,
        );

        let median_scale = self.bounds.median_size();

        let lr_mean = self.config.lr_mean
            * self.lr_mean_decay.powi(self.step_count as i32 - 1)
            * median_scale as f64;
        let masked_alpha = batch.alpha_mode == AlphaMode::Masked;
        let do_alpha_match = has_alpha && !masked_alpha && self.config.match_alpha_weight > 0.0;

        // The optimizer runs with base LR 1 and these per-column scales.
        let lr_scaling =
            self.lr_scaling_fixed.clone() + self.lr_mean_columns.clone() * lr_mean as f32;

        let (
            mut grads,
            visible,
            opacities,
            num_visible,
            loss_inner,
            refine_weight,
            max_radius,
            coeffs_grad_sq,
        ) = {
            // The splats already carry their 3D-filter floor (set at refine);
            // the render path folds it in. Optimizer/refine work on raw params.
            let view = batch.view;
            let light = self.scope_light.as_ref().and_then(|l| l.logit(self.step_count, view));
            let render_input = match (&self.scope_light, &light) {
                (Some(l), Some(logit)) => l.lit(&splats, &camera, logit),
                _ => splats.clone(),
            };
            let region_bg = if self.context.is_some() { glam::Vec3::ZERO } else { background };
            let diff_out = render_splats(render_input, &camera, img_size, region_bg)
                .instrument(trace_span!("Forward"))
                .await;

            let pred_image = diff_out.img;
            let pred_image = match &self.context {
                Some(cx) => {
                    let near_plus = cx.normal.dot(camera.position) >= cx.d;
                    let (front, back) = if near_plus { (&cx.plus, &cx.minus) } else { (&cx.minus, &cx.plus) };
                    let draw = |s: &Splats| {
                        let s = match (&self.scope_light, &light) {
                            (Some(l), Some(logit)) => l.lit(s, &camera, &logit.clone().inner()),
                            _ => s.clone(),
                        };
                        brush_render::render_splats(s, &camera, img_size, glam::Vec3::ZERO, None, brush_render::TextureMode::Float)
                    };
                    let (f, _) = draw(front).await;
                    let (b, _) = draw(back).await;
                    layer(f, pred_image, b, background)
                }
                None => pred_image,
            };
            let refine_weight_holder = diff_out.refine_weight_holder;
            let visible = diff_out.visible;
            let max_radius = diff_out.max_radius;
            let opacities = diff_out.opacities;

            // RGB loss is `(1 - w) * L1 + (-w) * SSIM` per pixel. Bg
            // compositing always runs in the kernel; for synthesised opaque
            // alpha or zero bg it's a no-op. Mask multiplies the loss-map
            // by `gt.a`; for synthesised opaque alpha that's a no-op too.
            // Alpha matching needs a real alpha source (synthesised
            // a = 1 would pull predicted alpha to fully opaque); we feed
            // `pred` with 4 channels and the kernel's `c == 3` workgroup
            // emits `|pred.a - gt.a|` into the alpha channel.
            let (l1_w, ssim_w) = if self.ssim_enabled {
                (1.0 - self.config.ssim_weight, -self.config.ssim_weight)
            } else {
                (1.0, 0.0)
            };
            // Only composite when there's a real alpha channel and a non-zero
            // bg to mix in; the kernel skips the per-pixel `(1-a)*bg` math
            // entirely when this is None.
            let composite_bg = (has_alpha && background != glam::Vec3::ZERO).then_some(background);
            let cfg = ImageLossConfig {
                l1_weight: l1_w,
                ssim_weight: ssim_w,
                composite_bg,
                mask: masked_alpha,
                alpha_weight: if do_alpha_match {
                    self.config.match_alpha_weight
                } else {
                    0.0
                },
            };
            // The kernel takes the RGBA image as rendered.
            // (Memap: Brush's optional LPIPS loss is removed.)
            // (Memap) The photo's recorded exposure and its learned colour offset scale the
            // render before it is compared with the photo.
            let color_row = self
                .view_color
                .as_ref()
                .filter(|vc| self.step_count > VIEW_COLOR_START && view < vc.steps.len())
                .map(|vc| {
                    Tensor::<2>::from_inner(vc.delta.clone().slice(s![view..view + 1, 0..3]))
                        .require_grad()
                });
            let log_exposure = batch.exposure.max(1e-6).ln();
            let pred_image = if color_row.is_some() || log_exposure.abs() > 1e-4 {
                let log_gain = match &color_row {
                    Some(row) => row.clone().add_scalar(log_exposure),
                    None => Tensor::<2>::zeros([1, 3], &device).add_scalar(log_exposure),
                };
                let gain = log_gain.div_scalar(DISPLAY_GAMMA).exp();
                let gain = Tensor::cat(vec![gain, Tensor::<2>::ones([1, 1], &device)], 1)
                    .reshape([1, 1, 4]);
                let pred = pred_image * gain;
                // Where the photo is clipped, a brighter render is not wrong: no loss past 1.
                let clipped = Tensor::<3>::from_inner(clipped_mask(&gt_packed));
                let over = burn::tensor::activation::relu(pred.clone().sub_scalar(1.0));
                pred - clipped * over
            } else {
                pred_image
            };
            // (Memap) With a light at the lens: glare slides over surfaces and close walls burn out,
            // so burnt-out spots (and a rim round them) say little about the surface's colour. As far as
            // the light is found to be on: a bright window in a clip without it counts as usual.
            let pred_image = if let Some(logit) = &light {
                let share = burn::tensor::activation::sigmoid(logit.clone().inner());
                let on = share.sub_scalar(0.05).mul_scalar(10.0).clamp(0.0, 1.0).reshape([1, 1, 1]);
                let glare = Tensor::<3>::from_inner(glare_mask(&gt_packed) * on).mul_scalar(GLARE_IGNORED);
                pred_image.clone() + glare * pred_image.neg().add_scalar(1.0)
            } else {
                pred_image
            };
            // (Memap) Blur tolerance needs the plain rgb loss (no alpha matching).
            let mut loss = if self.config.blur_tolerance > 0.0 && !do_alpha_match {
                blur_tolerant_loss(pred_image.clone(), gt_packed.clone(), cfg, self.config.blur_tolerance)
            } else {
                image_loss(pred_image.clone(), gt_packed.clone(), cfg)
            };
            // (Memap) Depth: the scan's own depth for this view against the splats' depth.
            // Every few steps (it costs a second render), weighted to match.
            if self.config.depth_weight > 0.0
                && self.step_count % DEPTH_EVERY == 0
                && let Some(depth) = &batch.depth
            {
                let d = depth_loss(&splats, &camera, depth).await;
                loss = loss + d.mul_scalar(self.config.depth_weight * DEPTH_EVERY as f32);
            }
            // (Memap) Stretch limit: mean over splats of how far log(longest / middle axis) goes past
            // log(limit): needles, not the flat discs surfaces are made of. Works on the log scales directly, so it is cheap.
            if self.config.stretch_limit > 1.0 {
                let ls = splats.log_scales();
                let longest = ls.clone().max_dim(1);
                let middle = ls.clone().sum_dim(1) - longest.clone() - ls.min_dim(1);
                let excess = longest - middle;
                let over = burn::tensor::activation::relu(excess.sub_scalar(self.config.stretch_limit.ln()));
                loss = loss + over.mean().mul_scalar(self.config.stretch_weight);
            }
            if let Some(row) = &color_row {
                loss = loss + row.clone().powi_scalar(2).sum().mul_scalar(VIEW_COLOR_REG);
            }

            // Strip the autodiff graph off the loss so consumers can read the
            // scalar later without keeping the backward pass alive.
            let loss_inner = loss.clone().inner();
            let mut grads = splats.bwd_validate(loss).await;
            if let (Some(row), Some(vc)) = (color_row, self.view_color.as_mut())
                && let Some(grad) = row.grad_remove(&mut grads)
            {
                vc.step(view, grad, self.config.view_color_lr as f32);
            }

            let lit = light.is_some();
            if let (Some(logit), Some(l)) = (light, self.scope_light.as_mut())
                && let Some(grad) = logit.grad_remove(&mut grads)
            {
                l.step(view, grad);
            }

            let refine_weight = refine_weight_holder
                .grad_remove(&mut grads)
                .expect("XY gradients need to be calculated.")
                .without_autodiff();
            // Reduced in the backward off the compact rows, so the dense SH
            // gradient never gets squared just to be summed away.
            let coeffs_grad_sq = diff_out
                .coeffs_grad_sq_holder
                .grad_remove(&mut grads)
                .map(Tensor::without_autodiff)
                // That is for the colours as lit, not the splats' own.
                .filter(|_| !lit);

            (
                grads,
                visible,
                opacities,
                diff_out.num_visible,
                loss_inner,
                refine_weight,
                max_radius,
                coeffs_grad_sq,
            )
        };

        // The optimizer strips autodiff before stepping, so optimizer state
        // (scaling, momentum) lives on the inner device.
        let opt_device = device.clone().inner();
        let optimizer =
            self.optim.get_or_insert_with(|| {
                let sh_degree = splats.sh_degree();
                let num_coeffs = sh_coeffs_for_degree(sh_degree) as usize;

                // DC (band 0) uses full LR; bands 1+ are scaled down.
                let mut scales = vec![1.0f32; num_coeffs];
                let rest_scale = 1.0 / self.config.lr_coeffs_sh_scale;
                for s in &mut scales[1..] {
                    *s = rest_scale;
                }
                let sh_lr_scales = Tensor::<1>::from_floats(scales.as_slice(), &opt_device)
                    .reshape([1, num_coeffs as i32, 1]);

                SplatOptim {
                    adam: AdamScaled::new(1e-15),
                    transforms: AdamState::new(None, false),
                    sh_coeffs: AdamState::new(Some(sh_lr_scales), true),
                    opacities: AdamState::new(None, false),
                }
            });

        optimizer.transforms.scaling = Some(lr_scaling);

        splats = trace_span!("Optimizer step").in_scope(|| {
            splats.transforms = trace_span!("Transforms step").in_scope(|| {
                step_param(
                    &optimizer.adam,
                    1.0,
                    splats.transforms,
                    &mut optimizer.transforms,
                    &mut grads,
                    None,
                )
            });
            splats.sh_coeffs = trace_span!("SH Coeffs step").in_scope(|| {
                step_param(
                    &optimizer.adam,
                    self.config.lr_coeffs_dc,
                    splats.sh_coeffs,
                    &mut optimizer.sh_coeffs,
                    &mut grads,
                    coeffs_grad_sq,
                )
            });
            splats.raw_opacities = trace_span!("Opacity step").in_scope(|| {
                step_param(
                    &optimizer.adam,
                    self.config.lr_opac,
                    splats.raw_opacities,
                    &mut optimizer.opacities,
                    &mut grads,
                    None,
                )
            });
            splats
        });

        trace_span!("Housekeeping").in_scope(|| {
            // Refine state accumulates on the inner (non-autodiff) device.
            // Kept after the optimizer so it doesn't sit between the
            // backward's gradient gathers and the step that consumes them.
            let device = splats.device().inner();
            let record = self
                .refine_record
                .get_or_insert_with(|| RefineRecord::new(splats.num_splats(), &device));
            record.gather_stats(refine_weight, visible.clone(), max_radius);
        });

        // Noise uses the forward's floored opacities, without building an autodiff graph.
        let samples = Tensor::random(
            [splats.num_splats() as usize, 3],
            Distribution::Normal(0.0, 1.0),
            &splats.device().inner(),
        );

        splats.transforms = splats.transforms.map(|t| {
            let inner = t.inner();
            // Resolve random generation and views before the arithmetic so the
            // gate through means addition can fuse as one rank-2 expression.
            let means = inner.clone().slice(s![.., 0..3]);
            let opacities = opacities.unsqueeze_dim::<2>(1);
            let visible = visible.unsqueeze_dim::<2>(1);
            let inv_opac: Tensor<2> = 1.0 - opacities;
            let noise_weight = inv_opac.powi_scalar(150.0).clamp(0.0, 1.0) * visible;
            let noise_weight_means =
                noise_weight * (lr_mean as f32 * self.config.mean_noise_weight);
            let noise_m = (samples * noise_weight_means).clamp(-median_scale, median_scale);
            let noised_means = means + noise_m;
            let out = inner.slice_assign(s![.., 0..3], noised_means);
            Tensor::from_inner(out).require_grad()
        });

        let stats = TrainStepStats {
            num_visible,
            lr_mean,
            lr_rotation: self.config.lr_rotation,
            lr_scale: self.config.lr_scale,
            lr_coeffs: self.config.lr_coeffs_dc,
            lr_opac: self.config.lr_opac,
            loss: loss_inner,
        };

        (splats, stats)
    }

    pub async fn refine(&mut self, iter: u32, splats: Splats) -> (Splats, RefineStats) {
        let progress = iter as f32 / self.config.total_train_iters.max(1) as f32;
        // Refine manipulates the canonical (un-floored) params, so bake the
        // current 3D-filter floor into them first — split/clone/prune then see
        // the splat's true scales with no double-apply. A freshly recomputed
        // floor is attached at the end (below), once positions/count are known.
        let splats = splats.bake_min_scale();
        let device = splats.device();

        let refiner = self
            .refine_record
            .take()
            .expect("Can only refine if refine stats are initialized");

        let max_allowed_bounds = self.bounds.extent.max_element() * 100.0;

        // If not refining, update splat to step with gradients applied.
        // Prune dead splats. This ALWAYS happen even if we're not "refining" anymore.
        let mut optim = self
            .optim
            .take()
            .expect("Can only refine after optimizer is initialized");
        let alpha_mask = splats.opacities().lower_elem(MIN_OPACITY);
        let scales = splats.scales();

        // Note: we do NOT cull on a minimum scale. A genuinely flat splat
        // (a thin "pancake" representing a surface) legitimately has a tiny
        // smallest axis, so there's no correct min-scale threshold — the
        // non-finite check below still removes actually-degenerate splats.
        let scale_big = scales
            .clone()
            .greater_elem(max_allowed_bounds)
            .any_dim(1)
            .squeeze_dim(1);

        // Remove splats that are way out of bounds.
        let center = self.bounds.center;
        let bound_center =
            Tensor::<1>::from_floats([center.x, center.y, center.z], &device).reshape([1, 3]);
        let splat_dists = (splats.means() - bound_center).abs();
        let bound_mask = splat_dists
            .greater_elem(max_allowed_bounds)
            .any_dim(1)
            .squeeze_dim(1);

        // Prune parameter that's NaN.
        fn row_non_finite(t: &Tensor<2>) -> Tensor<1, Bool> {
            t.clone().is_finite().bool_not().any_dim(1).squeeze_dim(1)
        }
        let transforms_bad = row_non_finite(&splats.transforms.val());
        let sh_bad = row_non_finite(&splats.sh_coeffs.val().flatten(1, 2));
        let opac_bad = row_non_finite(&splats.raw_opacities.val().unsqueeze_dim(1));
        let non_finite_mask = transforms_bad.bool_or(sh_bad).bool_or(opac_bad);
        let num_pruned_non_finite = non_finite_mask
            .clone()
            .int()
            .sum()
            .into_scalar_async::<i32>()
            .await
            .expect("Failed to count non-finite splats") as u32;

        let mut prune_mask = alpha_mask
            .bool_or(scale_big)
            .bool_or(bound_mask)
            .bool_or(non_finite_mask);
        if let Some(near) = &self.near_lens {
            let means = splats
                .means()
                .into_data_async()
                .await
                .expect("Failed to read splat positions")
                .try_into_vec::<f32>()
                .expect("Splat positions are floats");
            let mask = near.mask(&means);
            log::info!("near the lens: {}", mask.iter().filter(|m| **m).count());
            prune_mask = prune_mask.bool_or(Tensor::from_data(TensorData::from(mask.as_slice()), &device));
        }

        let (mut splats, refiner, pruned_count) =
            prune_points(splats, &mut optim, refiner, prune_mask).await;
        let mut split_inds = HashSet::new();

        // Always replace dead gaussians, so that the pruned budget is reused.
        if pruned_count > 0 {
            // Replacement weighting: opacity × visibility.
            let vis_f = refiner.vis_mask().float();
            let resampled_weights = splats.opacities() * vis_f.clone();
            let resampled_weights = resampled_weights
                .into_data_async()
                .await
                .expect("Failed to get weights")
                .try_into_vec::<f32>()
                .expect("Failed to read weights");
            let resampled_inds =
                multinomial_sample(&mut self.rng, &resampled_weights, pruned_count);
            split_inds.extend(resampled_inds);
        }

        // Force-split splats that are too big on screen (every refine). Rather
        // than killing them (the old `kill_at_screen_size`), we split them and
        // shrink the children down to `split_at_screen_size` on screen — see
        // `refine_splats`. Capped by the remaining `max_splats` budget.
        let pre_oversized = split_inds.len();
        if self.config.split_at_screen_size > 0.0 {
            let oversized = refiner.above_screen_size(self.config.split_at_screen_size);
            let oversized_inds = oversized.argwhere_async().await;
            if oversized_inds.dims()[0] > 0 {
                let oversized_inds = oversized_inds
                    .squeeze_dim::<1>(1)
                    .into_data_async()
                    .await
                    .expect("Failed to get oversized indices")
                    .try_into_vec::<i32>()
                    .expect("Failed to read oversized indices");
                let mut budget = self
                    .config
                    .max_splats
                    .saturating_sub(splats.num_splats() + split_inds.len() as u32);
                for ind in oversized_inds {
                    if budget == 0 {
                        break;
                    }
                    if split_inds.insert(ind) {
                        budget -= 1;
                    }
                }
            }
        }
        let num_split_oversized = (split_inds.len() - pre_oversized) as u32;

        let pre_high_grad = split_inds.len();
        if iter >= self.config.growth_start_iter && iter < self.config.growth_stop_iter {
            let above_threshold = refiner.above_threshold(self.config.growth_grad_threshold);

            let threshold_count = above_threshold
                .clone()
                .int()
                .sum()
                .into_scalar_async::<i32>()
                .await
                .expect("Failed to get threshold") as u32;

            let grow_count =
                (threshold_count as f32 * self.config.growth_select_fraction).round() as u32;

            let sample_high_grad = grow_count.saturating_sub(pruned_count);

            // Saturating — cur_splats can exceed max_splats if the scene
            // was loaded above cap, and the u32 underflow would request
            // ~4B new splats.
            let cur_splats = splats.num_splats() + split_inds.len() as u32;
            let headroom = self.config.max_splats.saturating_sub(cur_splats);
            let grow_count = sample_high_grad.min(headroom);

            // If still growing, sample from indices which are over the threshold.
            if grow_count > 0 {
                let weights = above_threshold.float() * refiner.refine_weight_norm.clone();
                let weights = weights
                    .into_data_async()
                    .await
                    .expect("Failed to get weights")
                    .try_into_vec::<f32>()
                    .expect("Failed to read weights");
                let growth_inds = multinomial_sample(&mut self.rng, &weights, grow_count);
                split_inds.extend(growth_inds);
            }
        }

        let num_split_high_grad = (split_inds.len() - pre_high_grad) as u32;
        let refine_count = split_inds.len();
        // Per-splat max on-screen extent, used by `refine_splats` to cap the
        // split shrink so oversized splats' children land at `split_at_screen_size`.
        let screen_sizes = refiner.max_screen_size.clone();
        splats = self.refine_splats(&device, optim, splats, split_inds, screen_sizes, iter);

        // Update current bounds based on the splats.
        self.bounds = get_splat_bounds(splats.clone(), BOUND_PERCENTILE).await;
        device.memory_cleanup();

        // Recompute the per-splat 3D-filter floor against the new positions/
        // count and attach it — the floor is part of the splat from here until
        // the next refine. Past the freeze fraction we stop refreshing and leave
        // it baked in, so the tail settles against fixed params.
        if progress < MIN_SCALE_FREEZE_FRAC {
            // `splats` is already on the inner backend here, so `means()` is too.
            // No-op when there are no view cameras (e.g. unit tests).
            let means = splats.means();
            if let Some(f) =
                compute_min_scale(&means, &self.view_cams, self.config.min_scale_factor)
            {
                splats = splats.with_min_scale(f);
            }
        }

        let splat_count = splats.num_splats();

        (
            splats,
            RefineStats {
                num_added: refine_count as u32,
                num_split_oversized,
                num_split_high_grad,
                num_pruned: pruned_count,
                num_pruned_non_finite,
                total_splats: splat_count,
            },
        )
    }

    fn refine_splats(
        &mut self,
        device: &Device,
        mut optim: SplatOptim,
        mut splats: Splats,
        split_inds: HashSet<i32>,
        screen_sizes: Tensor<1>,
        iter: u32,
    ) -> Splats {
        let refine_count = split_inds.len();

        if refine_count > 0 {
            let refine_inds = Tensor::from_data(
                TensorData::new(split_inds.into_iter().collect::<Vec<_>>(), [refine_count]),
                device,
            );

            let cur_transforms = splats.transforms.val().select(0, refine_inds.clone());
            let cur_means = cur_transforms.clone().slice(s![.., 0..3]);
            let cur_rots_raw = cur_transforms.clone().slice(s![.., 3..7]);
            let magnitudes = Tensor::clamp_min(
                Tensor::sum_dim(cur_rots_raw.clone().powi_scalar(2), 1).sqrt(),
                1e-32,
            );
            let cur_rots = cur_rots_raw.clone() / magnitudes;
            let cur_log_scale = cur_transforms.slice(s![.., 7..10]);
            let cur_sh_coeffs = splats.sh_coeffs.val().select(0, refine_inds.clone());
            let cur_raw_opac = splats.raw_opacities.val().select(0, refine_inds.clone());

            let cur_scales = cur_log_scale.clone().exp();

            let cur_opac = sigmoid(cur_raw_opac);
            let inv_opac: Tensor<1> = 1.0 - cur_opac;
            // Post-split child opacity as a power law in transmittance,
            // p = 0.5 would keep the transmittance for cloning splats but as we offset them
            // choose a higher p.
            let new_opac: Tensor<1> = 1.0 - inv_opac.powf_scalar(FRAC_1_SQRT_2);
            let new_raw_opac = inv_sigmoid(new_opac.clamp(MIN_OPACITY, 1.0 - MIN_OPACITY));

            // Smooth covariance-aware split. Per-axis shrink + mass-conserving
            // deterministic offset (one child at +offset, the other at -offset).
            // Children inherit the
            // parent's rotation; the split is the scale shrink + ±offset.
            let cur_scales_sq = cur_scales.clone().powi_scalar(2);
            let max_scale_sq = cur_scales_sq.clone().max_dim(1).clamp_min(1e-30);
            let ratio = cur_scales_sq / max_scale_sq;
            // Max-axis shrink factor `k` (per splat). The standard split uses
            // 1/√2 (mass-conserving). When `split_at_screen_size` is set, splats
            // that are too big on screen shrink harder so their children land at
            // (at most) the cap: `k = min(1/√2, split_at_screen_size / screen)`.
            // Splats already within √2× of the cap are unaffected (min → 1/√2).
            let k_per_axis: Tensor<2> = if self.config.split_at_screen_size > 0.0 {
                let k_max = screen_sizes
                    .select(0, refine_inds.clone())
                    .unsqueeze_dim(1)
                    .clamp_min(1e-6)
                    .recip()
                    .mul_scalar(self.config.split_at_screen_size)
                    .clamp_max(FRAC_1_SQRT_2);
                -(ratio * (-k_max + 1.0)) + 1.0
            } else {
                -(ratio * (1.0_f32 - FRAC_1_SQRT_2)) + 1.0
            };
            let offset_factor = (-k_per_axis.clone().powi_scalar(2) + 1.0)
                .clamp_min(0.0)
                .sqrt();
            let offset_local = offset_factor * cur_scales;
            let samples = quaternion_vec_multiply(cur_rots.clone(), offset_local);
            let new_log_scales = cur_log_scale + k_per_axis.log();
            let child_rots = cur_rots;

            let parent_transforms = Tensor::cat(
                vec![
                    cur_means.clone() - samples.clone(),
                    cur_rots_raw,
                    new_log_scales.clone(),
                ],
                1,
            );
            splats.transforms = splats
                .transforms
                .map(|t| t.select_assign(0, refine_inds.clone(), parent_transforms, Assign));
            splats.raw_opacities = splats
                .raw_opacities
                .map(|m| m.select_assign(0, refine_inds.clone(), new_raw_opac.clone(), Assign));

            // Child sits at parent_mean + samples (parent moves to
            // parent_mean - samples) — anti-correlated, centroid-preserving.
            // Build new transforms row: means(3) + rotations(4) + log_scales(3)
            let new_transforms =
                Tensor::cat(vec![cur_means + samples, child_rots, new_log_scales], 1);

            // Optimizer state lives on the inner (non-autodiff) device.
            let opt_device = device.clone().inner();
            let opt_inds = refine_inds.to_device(&opt_device);

            splats = map_splats_and_opt(
                splats,
                &mut optim,
                |x| Tensor::cat(vec![x, new_transforms], 0),
                |x| Tensor::cat(vec![x, cur_sh_coeffs], 0),
                |x| Tensor::cat(vec![x, new_raw_opac], 0),
                |x: Tensor<2>| {
                    let d1 = x.dims()[1];
                    let zeros = Tensor::zeros([refine_count, d1], &opt_device);
                    let x = x.select_assign(0, opt_inds.clone(), zeros.clone(), Assign);
                    Tensor::cat(vec![x, zeros], 0)
                },
                |x: Tensor<3>| {
                    let [_, d1, d2] = x.dims();
                    let zeros = Tensor::zeros([refine_count, d1, d2], &opt_device);
                    let x = x.select_assign(0, opt_inds.clone(), zeros.clone(), Assign);
                    Tensor::cat(vec![x, zeros], 0)
                },
                |x: Tensor<1>| {
                    let zeros = Tensor::zeros([refine_count], &opt_device);
                    let x = x.select_assign(0, opt_inds.clone(), zeros.clone(), Assign);
                    Tensor::cat(vec![x, zeros], 0)
                },
            );
        }

        let train_t = (iter as f32 / self.config.total_train_iters.max(1) as f32).clamp(0.0, 1.0);
        let t_shrink_strength = 1.0 - train_t;
        let minus_opac = self.config.opac_decay * t_shrink_strength;

        // Lower opacity slowly over time.
        splats.raw_opacities = splats.raw_opacities.map(|f| {
            let new_opac = sigmoid(f) - minus_opac;
            inv_sigmoid(new_opac.clamp(1e-12, 1.0 - 1e-12))
        });

        self.optim = Some(optim);
        splats
    }
}

fn map_splats_and_opt(
    mut splats: Splats,
    optim: &mut SplatOptim,
    map_transforms: impl FnOnce(Tensor<2>) -> Tensor<2>,
    map_sh_coeffs: impl FnOnce(Tensor<3>) -> Tensor<3>,
    map_opac: impl FnOnce(Tensor<1>) -> Tensor<1>,

    map_opt_transforms: impl Fn(Tensor<2>) -> Tensor<2>,
    map_opt_sh_coeffs: impl Fn(Tensor<3>) -> Tensor<3>,
    map_opt_opac: impl Fn(Tensor<1>) -> Tensor<1>,
) -> Splats {
    splats.transforms = splats.transforms.map(map_transforms);
    optim.transforms.map_momentum(map_opt_transforms);
    splats.sh_coeffs = splats.sh_coeffs.map(map_sh_coeffs);
    optim.sh_coeffs.map_momentum(map_opt_sh_coeffs);
    splats.raw_opacities = splats.raw_opacities.map(map_opac);
    optim.opacities.map_momentum(map_opt_opac);
    splats
}

// Prunes points based on the given mask.
//
// Args:
//   mask: bool[n]. If True, prune this Gaussian.
async fn prune_points(
    mut splats: Splats,
    optim: &mut SplatOptim,
    mut refiner: RefineRecord,
    prune: Tensor<1, Bool>,
) -> (Splats, RefineRecord, u32) {
    assert_eq!(
        prune.dims()[0] as u32,
        splats.num_splats(),
        "Prune mask must have same number of elements as splats"
    );

    let prune_count = prune.dims()[0];
    if prune_count == 0 {
        return (splats, refiner, 0);
    }

    let valid_inds = prune.bool_not().argwhere_async().await;

    if valid_inds.dims()[0] == 0 {
        log::warn!("Trying to create empty splat!");
        return (splats, refiner, 0);
    }

    let start_splats = splats.num_splats();
    let new_points = valid_inds.dims()[0] as u32;
    if new_points < start_splats {
        let valid_inds = valid_inds.squeeze_dim(1);
        let inner_valid_inds = valid_inds.clone().without_autodiff();
        splats = map_splats_and_opt(
            splats,
            optim,
            |x| x.select(0, valid_inds.clone()),
            |x| x.select(0, valid_inds.clone()),
            |x| x.select(0, valid_inds.clone()),
            |x| x.select(0, valid_inds.clone()),
            |x| x.select(0, valid_inds.clone()),
            |x| x.select(0, valid_inds.clone()),
        );
        refiner = refiner.keep(inner_valid_inds);
    }
    (splats, refiner, start_splats - new_points)
}

/// Sample a background color: base + uniform noise in [-strength, +strength], clamped to [0, 1].
fn sample_background_color<R: rand::Rng + ?Sized>(
    base: glam::Vec3,
    strength: f32,
    rng: &mut R,
) -> glam::Vec3 {
    if strength <= 0.0 {
        return base.clamp(glam::Vec3::ZERO, glam::Vec3::ONE);
    }
    use rand::RngExt as _;
    let noise = glam::Vec3::new(
        rng.random_range(-strength..strength),
        rng.random_range(-strength..strength),
        rng.random_range(-strength..strength),
    );
    (base + noise).clamp(glam::Vec3::ZERO, glam::Vec3::ONE)
}

/// (Memap) The Gaussian blur, `sigma` pixels, of an `[H, W, C]` image (zero outside): two
/// per-channel convolutions, so it carries gradients.
fn gauss_blur(x: Tensor<3>, sigma: f32) -> Tensor<3> {
    use burn::tensor::{module::conv2d, ops::ConvOptions};
    let [h, w, c] = x.dims();
    let r = (3.0 * sigma).ceil().max(1.0) as usize;
    let taps: Vec<f32> = (0..=2 * r).map(|k| (-((k as f32 - r as f32).powi(2)) / (2.0 * sigma * sigma)).exp()).collect();
    let total: f32 = taps.iter().sum();
    let taps: Vec<f32> = (0..c).flat_map(|_| taps.iter().map(|t| t / total)).collect();
    let k = 2 * r + 1;
    let device = x.device();
    let row = Tensor::<1>::from_floats(taps.as_slice(), &device);
    let x = x.permute([2, 0, 1]).reshape([1, c, h, w]);
    let x = conv2d(x, row.clone().reshape([c, 1, 1, k]), None, ConvOptions::new([1, 1], [0, r], [1, 1], c));
    let x = conv2d(x, row.reshape([c, 1, k, 1]), None, ConvOptions::new([1, 1], [r, 0], [1, 1], c));
    x.reshape([c, h, w]).permute([1, 2, 0])
}

/// (Memap) Sharpness of the choice between the sharp and the blurred comparison: a tile whose
/// loss (per pixel) is 0.01 lower on one side takes about 92% of its weight from that side.
const BLUR_CHOICE: f32 = 250.0;

/// (Memap) The image loss, made tolerant of blurry photos: per 16 px tile and colour, a soft
/// minimum of the loss against the render and against the render blurred by `sigma` px. A photo
/// blurrier than the render then costs nothing for detail the render has beyond it; a render
/// blurrier than the photo gains nothing from more blur. After Spirula Studio's blur-tolerant
/// SSIM (there per 11 px window and SSIM only; here per tile, for L1 and SSIM together, using
/// the loss kernel's tile sums).
fn blur_tolerant_loss(pred: Tensor<3>, gt_packed: Tensor<2, Int>, cfg: ImageLossConfig, sigma: f32) -> Tensor<1> {
    let [h, w, _] = pred.dims();
    let blurred = gauss_blur(pred.clone(), sigma);
    let sharp = image_loss_partials(pred, gt_packed.clone(), cfg);
    let soft = image_loss_partials(blurred, gt_packed, cfg);
    // Tile sums are weighted by 1/(3·H·W); this turns them into per-pixel means of a full tile.
    let to_mean = (3 * h * w) as f32 / (TILE_SIZE * TILE_SIZE) as f32;
    let (a, b) = (sharp.mul_scalar(to_mean), soft.mul_scalar(to_mean));
    let m = a.clone().min_pair(b.clone()).detach();
    let t = BLUR_CHOICE;
    let ea = (a - m.clone()).mul_scalar(-t).exp();
    let eb = (b - m.clone()).mul_scalar(-t).exp();
    // Less ln 2 / t: two equal branches score what either does.
    let soft_min = m - (ea + eb).mul_scalar(0.5).log().div_scalar(t);
    soft_min.sum().div_scalar(to_mean)
}

/// (Memap) The depth loss runs every this many steps.
const DEPTH_EVERY: u32 = 4;

/// (Memap) SH band-0 constant: a colour is `0.5 + SH_C0 · dc`.
pub(crate) const SH_C0: f32 = 0.282_094_8;

/// (Memap) Mean |rendered depth − scan depth| over pixels where both are known, in units of the
/// view's median depth. The depth is rendered by the same rasterizer, at the depth map's size,
/// with each splat's colour set to its own depth along the camera's axis (computed from its
/// position, so the loss moves positions and opacities, not colours).
async fn depth_loss(splats: &Splats, camera: &brush_render::camera::Camera, depth: &brush_dataset::scene::Depth) -> Tensor<1> {
    use burn::module::ParamId;
    let device = splats.device();
    let n = splats.num_splats() as i32;
    let w2l = camera.world_to_local();
    let m = w2l.matrix3;
    let axis = Tensor::<2>::from_floats([[m.x_axis.z], [m.y_axis.z], [m.z_axis.z]], &device);
    let z = splats.means().matmul(axis).add_scalar(w2l.translation.z).div_scalar(depth.median);
    let dc = z.sub_scalar(0.5).div_scalar(SH_C0).reshape([n, 1, 1]).repeat_dim(2, 3);
    let depth_splats = Splats {
        transforms: splats.transforms.clone(),
        sh_coeffs: Param::initialized(ParamId::new(), dc),
        raw_opacities: splats.raw_opacities.clone(),
        render_mip: splats.render_mip,
        min_scale: splats.min_scale.clone(),
    };
    let out = render_splats(depth_splats, camera, glam::uvec2(depth.w, depth.h), glam::Vec3::ZERO).await;
    let (h, w) = (depth.h as usize, depth.w as usize);
    let img = out.img;
    let d = img.clone().slice(s![.., .., 0..1]).reshape([h, w]);
    let a = img.slice(s![.., .., 3..4]).reshape([h, w]);
    let target: Vec<f32> = depth.metres.iter().map(|m| m / depth.median).collect();
    let target = Tensor::<2>::from_data(burn::tensor::TensorData::new(target, [h, w]), &device);
    // Only where the scan knows the depth and the splats cover the pixel well.
    let mask = target.clone().greater_elem(0.0).float() * a.clone().detach().greater_elem(0.5).float();
    let rendered = d / a.clamp_min(0.5);
    let err = (rendered - target).abs() * mask.clone();
    err.sum() / mask.sum().clamp_min(1.0)
}

#[cfg(test)]
mod area_tests {
    use super::Area;
    use glam::Vec3;

    #[test]
    fn splats_leave_the_painted_area() {
        // A 1 m square on the floor (y = 0), 5 cm reach.
        let outline = vec![Vec3::new(0.0, 0.0, 0.0), Vec3::new(1.0, 0.0, 0.0), Vec3::new(1.0, 0.0, 1.0), Vec3::new(0.0, 0.0, 1.0)];
        let area = Area { outline, reach: 0.05, max_size: 0.0 };
        let means = [
            0.5, 0.01, 0.5, // inside, on the floor
            0.5, 0.3, 0.5, // inside the outline but 30 cm above: haze
            1.03, 0.0, 0.5, // just past the edge, within reach
            1.5, 0.0, 0.5, // far past the edge
        ];
        assert_eq!(area.outside(Vec3::Y, 0.0, &means), vec![false, true, false, true]);
    }
}
