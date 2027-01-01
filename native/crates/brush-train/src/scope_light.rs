//! (Memap) A light that moves with the camera, as on an endoscope.
//!
//! Splats have fixed colours, but such a light makes a surface darker the further the camera backs
//! off, and training explains that with haze and extra splats in front of the lenses. Here each
//! splat's brightness in a photo is `1 − s + s · fall`, where `fall` is what a light at the lens gives
//! it (1 straight ahead at the reference distance, inverse square with distance, dimmer off to the
//! side), and `s` is the share of the light that comes from the scope: learned, for the whole video
//! and with an offset per photo, so the light can be off, on, mixed with a lamp, or dimmed on the way.
//! The splats end up with the colours of even light.

use brush_render::camera::Camera;
use brush_render::gaussian_splats::Splats;
use burn::{
    module::{Param, ParamId},
    tensor::{Device, Tensor, s},
};

use crate::train::{DISPLAY_GAMMA, SH_C0};

/// Steps before it starts, so the starting splats' colours settle first (not when continuing a
/// training that found such a light: its splats already have even colours).
const START: u32 = 100;
/// Learning rates (Adam) of the video's share and of each photo's offset. A photo comes round only
/// every hundred steps or so, hence the larger one.
const LR_ALL: f32 = 0.02;
const LR_VIEW: f32 = 0.05;
/// Pull of each photo's offset back to the video's share.
const VIEW_REG: f32 = 0.001;
/// Brightest a splat close to the light gets, relative to the reference distance.
const FALL_MAX: f32 = 16.0;

pub(crate) struct ScopeLight {
    reference: f32,
    start: u32,
    all: Tensor<2>,
    all_m: Tensor<2>,
    all_v: Tensor<2>,
    all_steps: i32,
    views: Tensor<2>,
    views_m: Tensor<2>,
    views_v: Tensor<2>,
    views_steps: Vec<i32>,
}

/// One Adam update of `x`; returns the new value, first and second moments.
fn adam(x: Tensor<2>, m: Tensor<2>, v: Tensor<2>, grad: Tensor<2>, t: i32, lr: f32) -> [Tensor<2>; 3] {
    let m = m.mul_scalar(0.9) + grad.clone().mul_scalar(0.1);
    let v = v.mul_scalar(0.999) + grad.clone().mul(grad).mul_scalar(0.001);
    let m_hat = m.clone().div_scalar(1.0 - 0.9f32.powi(t));
    let v_hat = v.clone().div_scalar(1.0 - 0.999f32.powi(t));
    [x - m_hat.div(v_hat.sqrt().add_scalar(1e-10)).mul_scalar(lr), m, v]
}

impl ScopeLight {
    /// `reference`: the distance at which the splats keep their own colours. `share`: where the scope's share starts.
    pub fn new(views: usize, reference: f32, share: f32, device: &Device) -> Self {
        let zeros = |n: usize| Tensor::<2>::zeros([n, 1], device);
        let share = share.clamp(0.01, 0.99);
        Self {
            reference,
            start: if share > 0.1 { 0 } else { START },
            all: zeros(1).add_scalar((share / (1.0 - share)).ln()),
            all_m: zeros(1),
            all_v: zeros(1),
            all_steps: 0,
            views: zeros(views),
            views_m: zeros(views),
            views_v: zeros(views),
            views_steps: vec![0; views],
        }
    }

    /// The scope's share for photo `view`, ready to be learned from; none in the first steps.
    pub fn logit(&self, step: u32, view: usize) -> Option<Tensor<2>> {
        (step > self.start && view < self.views_steps.len()).then(|| {
            let own = self.views.clone().slice(s![view..view + 1, 0..1]);
            Tensor::<2>::from_inner(self.all.clone() + own).require_grad()
        })
    }

    /// `splats` as the camera's light and the steady light show them.
    pub fn lit(&self, splats: &Splats, camera: &Camera, logit: &Tensor<2>) -> Splats {
        let device = splats.device();
        let n = splats.num_splats() as i32;
        // Constants of this step: the light must not move splats.
        let means = splats.means().inner();
        let inner = means.device();
        let c = camera.position;
        let z = camera.rotation * glam::Vec3::Z;
        let to = means - Tensor::<1>::from_floats([c.x, c.y, c.z], &inner).reshape([1, 3]);
        let d2 = to.clone().mul(to.clone()).sum_dim(1).clamp_min(1e-6);
        let along = to.matmul(Tensor::<2>::from_floats([[z.x], [z.y], [z.z]], &inner));
        let cos2 = along.clone().mul(along).div(d2.clone());
        let fall = cos2.div(d2).mul_scalar(self.reference * self.reference).clamp(0.0, FALL_MAX);
        let fall = Tensor::<2>::from_inner(fall);
        debug_assert_eq!(fall.device(), device);

        let share = burn::tensor::activation::sigmoid(logit.clone());
        let light = (share * fall.sub_scalar(1.0)).add_scalar(1.0).clamp_min(1e-3);
        // Splat colours are display values, 0.5 + SH_C0 · dc + the rest.
        let gain = light.log().div_scalar(DISPLAY_GAMMA).exp().reshape([n, 1, 1]);
        let sh = splats.sh_coeffs.val();
        let [_, k, _] = sh.dims();
        let shift = gain.clone().sub_scalar(1.0).mul_scalar(0.5 / SH_C0);
        let sh = sh * gain;
        let dc = sh.clone().slice(s![.., 0..1, ..]) + shift;
        let sh = if k > 1 { Tensor::cat(vec![dc, sh.slice(s![.., 1..k, ..])], 1) } else { dc };
        Splats { sh_coeffs: Param::initialized(ParamId::new(), sh), ..splats.clone() }
    }

    /// One step of photo `view`'s share from the loss's gradient on its [`Self::logit`].
    pub fn step(&mut self, view: usize, grad: Tensor<2>) {
        self.all_steps += 1;
        [self.all, self.all_m, self.all_v] =
            adam(self.all.clone(), self.all_m.clone(), self.all_v.clone(), grad.clone(), self.all_steps, LR_ALL);
        self.views_steps[view] += 1;
        let row = || s![view..view + 1, 0..1];
        let own = |t: &Tensor<2>| t.clone().slice(row());
        let grad = grad + own(&self.views).mul_scalar(2.0 * VIEW_REG);
        let [x, m, v] =
            adam(own(&self.views), own(&self.views_m), own(&self.views_v), grad, self.views_steps[view], LR_VIEW);
        self.views = self.views.clone().slice_assign(row(), x);
        self.views_m = self.views_m.clone().slice_assign(row(), m);
        self.views_v = self.views_v.clone().slice_assign(row(), v);
    }

    /// The scope's share of the light in each photo, 0 to 1 (reads back from the GPU).
    pub async fn shares(&self) -> Vec<f32> {
        let logits = self.views.clone() + self.all.clone();
        burn::tensor::activation::sigmoid(logits)
            .into_data_async()
            .await
            .ok()
            .and_then(|d| d.try_to_vec().ok())
            .unwrap_or_default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use brush_render::{gaussian_splats::SplatRenderMode, kernels::camera_model::CameraModel};
    use wasm_bindgen_test::wasm_bindgen_test;

    /// Three grey splats 1, 2 and 4 m straight ahead of a camera at the origin.
    fn scene(device: &Device) -> (Splats, Camera) {
        let splats = Splats::from_raw(
            vec![0.0, 0.0, 1.0, 0.0, 0.0, 2.0, 0.0, 0.0, 4.0],
            [1.0, 0.0, 0.0, 0.0].repeat(3),
            vec![-3.0; 9],
            vec![0.0; 9],
            vec![0.0; 3],
            SplatRenderMode::Default,
            device,
        );
        let camera = Camera::new(glam::Vec3::ZERO, glam::Quat::IDENTITY, 1.0, 1.0, glam::vec2(0.5, 0.5), CameraModel::Pinhole);
        (splats, camera)
    }

    async fn greys(splats: Splats) -> Vec<f32> {
        let sh = splats.sh_coeffs.val().into_data_async().await.unwrap().try_to_vec::<f32>().unwrap();
        sh.iter().step_by(3).map(|dc| 0.5 + SH_C0 * dc).collect()
    }

    #[wasm_bindgen_test(unsupported = tokio::test)]
    async fn light_falls_off_with_distance_only_as_far_as_it_is_the_scopes() {
        let device: Device = brush_cube::test_helpers::test_device().await.into();
        let (splats, camera) = scene(&device);
        let light = ScopeLight::new(1, 2.0, 0.5, &device);
        let logit = |x: f32| Tensor::<2>::zeros([1, 1], &device).add_scalar(x);
        let near = |a: Vec<f32>, b: [f32; 3]| a.iter().zip(b).for_each(|(a, b)| assert!((a - b).abs() < 1e-3, "{a} {b}"));
        // Off: as they are.
        near(greys(light.lit(&splats, &camera, &logit(-20.0))).await, [0.5; 3]);
        // The scope alone: 4 times the light at half the distance, a quarter at twice it.
        let g = |x: f32| 0.5 * x.powf(1.0 / 2.2);
        near(greys(light.lit(&splats, &camera, &logit(20.0))).await, [g(4.0), g(1.0), g(0.25)]);
        // Half and half.
        near(greys(light.lit(&splats, &camera, &logit(0.0))).await, [g(2.5), g(1.0), g(0.625)]);
    }

    #[wasm_bindgen_test(unsupported = tokio::test)]
    async fn finds_out_whether_the_light_is_on() {
        let device = Device::from(brush_cube::test_helpers::test_device().await).autodiff();
        let (splats, camera) = scene(&device);
        for truth in [-20.0, 20.0] {
            let mut light = ScopeLight::new(1, 2.0, 0.1, &device.clone().inner());
            let colours = |logit: &Tensor<2>| light.lit(&splats, &camera, logit).sh_coeffs.val();
            let photo = Tensor::<3>::from_inner(colours(&Tensor::zeros([1, 1], &device).add_scalar(truth)).inner());
            for step in START + 1..START + 201 {
                let logit = light.logit(step, 0).unwrap();
                let off = light.lit(&splats, &camera, &logit).sh_coeffs.val() - photo.clone();
                let mut grads = off.clone().mul(off).mean().backward();
                light.step(0, logit.grad_remove(&mut grads).unwrap());
            }
            let share = light.shares().await[0];
            assert!(if truth > 0.0 { share > 0.8 } else { share < 0.03 }, "{truth}: {share}");
        }
    }
}
