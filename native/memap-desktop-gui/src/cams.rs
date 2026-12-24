//! The view's pose, conversion to Brush's camera, and saved cameras with keyframes along Bezier paths.

use brush_render::camera::Camera;
use brush_render::kernels::camera_model::CameraModel;
use glam::{Mat3, Quat, Vec2, Vec3};
use serde::{Deserialize, Serialize};

/// Where the view is and where it looks. Scan frame: Y up. Yaw 0 looks along -Z; pitch up is positive.
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
pub struct Pose {
    pub pos: [f32; 3],
    pub yaw: f32,
    pub pitch: f32,
    /// Lens in mm (full-frame equivalent, 16:9).
    pub lens: f32,
}

impl Pose {
    pub fn position(&self) -> Vec3 {
        Vec3::from(self.pos)
    }
    pub fn forward(&self) -> Vec3 {
        let (sy, cy) = self.yaw.sin_cos();
        let (sp, cp) = self.pitch.sin_cos();
        Vec3::new(-sy * cp, sp, -cy * cp)
    }
    pub fn right(&self) -> Vec3 {
        Vec3::new(self.yaw.cos(), 0.0, -self.yaw.sin())
    }
    pub fn up(&self) -> Vec3 {
        self.right().cross(self.forward())
    }
    /// Vertical field of view: a 16:9 frame on a full-frame sensor is 20.25 mm tall.
    pub fn fov_y(&self) -> f32 {
        2.0 * (10.125 / self.lens).atan()
    }

    /// Field of view across a 16:9 picture, in degrees (what the FOV slider shows).
    pub fn fov(&self) -> f32 {
        2.0 * (18.0 / self.lens).atan().to_degrees()
    }
    pub fn set_fov(&mut self, degrees: f32) {
        self.lens = 18.0 / (degrees.to_radians() / 2.0).tan();
    }

    /// Brush's camera (x right, y down, z forward) for a picture of `w` × `h`.
    pub fn camera(&self, w: u32, h: u32) -> Camera {
        let fov_y = self.fov_y() as f64;
        let aspect = w as f64 / h.max(1) as f64;
        let fov_x = 2.0 * ((fov_y / 2.0).tan() * aspect).atan();
        let rot = Quat::from_mat3(&Mat3::from_cols(self.right(), -self.up(), self.forward()));
        Camera::new(self.position(), rot, fov_x, fov_y, Vec2::splat(0.5), CameraModel::Pinhole)
    }

    /// Turns to look along `dir` (keeping the position).
    pub fn look_along(&mut self, dir: Vec3) {
        let d = dir.normalize_or(Vec3::NEG_Z);
        self.pitch = d.y.clamp(-1.0, 1.0).asin().clamp(-LIMIT, LIMIT);
        self.yaw = (-d.x).atan2(-d.z);
    }

}

/// Pitch stays short of straight up or down.
pub const LIMIT: f32 = 1.55;

/// The window's free view: a pose plus the point it orbits.
#[derive(Clone, Copy, Debug)]
pub struct View {
    pub pose: Pose,
    /// Distance to the orbit point along the view direction.
    pub dist: f32,
}

impl View {
    pub fn around(center: Vec3, radius: f32) -> Self {
        let mut pose = Pose { pos: [0.0; 3], yaw: 0.6, pitch: -0.45, lens: 24.0 };
        let dist = radius * 1.2;
        pose.pos = (center - pose.forward() * dist).into();
        Self { pose, dist }
    }
    /// From where a photo was taken: the one looking across the most of the scan (its middle farthest
    /// ahead). Training only checks the splats from the photos' side, so from outside the scan long
    /// ones can hide everything.
    pub fn from_photo(transforms: &serde_json::Value, center: Vec3) -> Option<Self> {
        let photos = transforms["frames"].as_array()?.iter().filter_map(|f| {
            let m = |r: usize, c: usize| f["transform_matrix"][r][c].as_f64().map(|v| v as f32);
            // OpenGL camera: looks down its -z.
            let pos = Vec3::new(m(0, 3)?, m(1, 3)?, m(2, 3)?);
            let fwd = -Vec3::new(m(0, 2)?, m(1, 2)?, m(2, 2)?);
            Some((pos, fwd, (center - pos).dot(fwd)))
        });
        let (pos, fwd, ahead) = photos.max_by(|a, b| a.2.total_cmp(&b.2))?;
        let mut pose = Pose { pos: pos.into(), yaw: 0.0, pitch: 0.0, lens: 24.0 };
        pose.look_along(fwd);
        Some(Self { pose, dist: ahead.max(0.5) })
    }
    pub fn pivot(&self) -> Vec3 {
        self.pose.position() + self.pose.forward() * self.dist
    }
    /// Turns around the orbit point.
    pub fn orbit(&mut self, dyaw: f32, dpitch: f32) {
        let pivot = self.pivot();
        self.pose.yaw -= dyaw;
        self.pose.pitch = (self.pose.pitch + dpitch).clamp(-LIMIT, LIMIT);
        self.pose.pos = (pivot - self.pose.forward() * self.dist).into();
    }
    /// Turns in place.
    pub fn look(&mut self, dyaw: f32, dpitch: f32) {
        self.pose.yaw -= dyaw;
        self.pose.pitch = (self.pose.pitch + dpitch).clamp(-LIMIT, LIMIT);
    }
    /// Moves sideways and up in the picture's plane.
    pub fn pan(&mut self, dx: f32, dy: f32) {
        let p = self.pose.position() - self.pose.right() * dx + self.pose.up() * dy;
        self.pose.pos = p.into();
    }
    /// Moves toward the orbit point by `factor` of the distance (wheel).
    pub fn dolly(&mut self, factor: f32) {
        let pivot = self.pivot();
        self.dist = (self.dist * factor).clamp(0.05, 500.0);
        self.pose.pos = (pivot - self.pose.forward() * self.dist).into();
    }
    /// Moves along the view (WASD, QE: forward, right, up in metres).
    pub fn fly(&mut self, fwd: f32, right: f32, up: f32) {
        let p = self.pose.position() + self.pose.forward() * fwd + self.pose.right() * right + Vec3::Y * up;
        self.pose.pos = p.into();
    }
    /// Looks along `dir` at the orbit point.
    pub fn look_along(&mut self, dir: Vec3) {
        let pivot = self.pivot();
        self.pose.look_along(dir);
        self.pose.pos = (pivot - self.pose.forward() * self.dist).into();
    }
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize)]
pub struct Key {
    /// Seconds along the path (at speed 1).
    pub t: f32,
    pub pose: Pose,
    /// The path's Bezier handles before and after this keyframe, as offsets from its position.
    /// None: automatic, from the neighbours and the camera's smoothing.
    #[serde(default, skip_serializing_if = "automatic")]
    pub handles: [Option<[f32; 3]>; 2],
}

fn automatic(h: &[Option<[f32; 3]>; 2]) -> bool {
    h.iter().all(Option::is_none)
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Cam {
    pub name: String,
    /// Sorted by `t`.
    pub keys: Vec<Key>,
    /// Where the camera is when it has no keyframes.
    pub pose: Pose,
    /// 0 = straight segments between keyframes, 1 = smooth curve.
    pub smoothing: f32,
    /// Playback speed (1 = keyframe times as set).
    pub speed: f32,
}

impl Cam {
    pub fn new(name: String, pose: Pose) -> Self {
        Self { name, keys: Vec::new(), pose, smoothing: 0.5, speed: 1.0 }
    }

    /// Path length in seconds at speed 1.
    pub fn length(&self) -> f32 {
        self.keys.last().map_or(0.0, |k| k.t)
    }

    /// The keyframe at `t`, if one is within `tol` seconds.
    pub fn key_near(&self, t: f32, tol: f32) -> Option<usize> {
        self.keys.iter().position(|k| (k.t - t).abs() <= tol)
    }

    /// Sets the keyframe at `t` to `pose`: updates the one within `tol`, else adds one. Returns its
    /// index and whether it was an update.
    pub fn set_key(&mut self, t: f32, pose: Pose, tol: f32) -> (usize, bool) {
        if let Some(i) = self.key_near(t, tol) {
            self.keys[i].pose = pose;
            (i, true)
        } else {
            let t = t.max(0.0);
            let i = self.keys.partition_point(|k| k.t < t);
            self.keys.insert(i, Key { t, pose, handles: [None; 2] });
            (i, false)
        }
    }

    /// Key times.
    pub fn times(&self) -> Vec<f32> {
        self.keys.iter().map(|k| k.t).collect()
    }

    /// Moves the keys `sel` (indices) together to `orig[i] + dt`, `orig` being every key's time when
    /// the move began. They stop at 0 s and [`MIN_GAP`] short of keys that aren't moving, so the
    /// order (and the indices) never change. Returns the `dt` used.
    pub fn move_keys(&mut self, orig: &[f32], sel: &[usize], dt: f32) -> f32 {
        let (lo, hi) = move_range(orig, sel);
        let dt = dt.clamp(lo, hi.max(lo));
        for (i, k) in self.keys.iter_mut().enumerate() {
            if let Some(t) = orig.get(i) {
                k.t = if sel.contains(&i) { t + dt } else { *t };
            }
        }
        dt
    }

    /// Sets key `i`'s time, kept between its neighbours.
    pub fn set_time(&mut self, i: usize, t: f32) {
        let orig = self.times();
        if i < orig.len() {
            self.move_keys(&orig, &[i], t - orig[i]);
        }
    }

    /// Removes the keys `sel`.
    pub fn remove_keys(&mut self, sel: &[usize]) {
        let mut i = 0;
        self.keys.retain(|_| {
            let keep = !sel.contains(&i);
            i += 1;
            keep
        });
    }

    /// A copy of key `i` at `t`, unless a key is already within `tol` there. Returns its index.
    pub fn duplicate_at(&mut self, i: usize, t: f32, tol: f32) -> Option<usize> {
        let pose = self.keys.get(i)?.pose;
        if self.key_near(t, tol).is_some() {
            return None;
        }
        Some(self.set_key(t, pose, tol).0)
    }

    /// The keys from `t0` to `t1` (either order).
    pub fn keys_between(&self, t0: f32, t1: f32) -> Vec<usize> {
        let (a, b) = (t0.min(t1), t0.max(t1));
        (0..self.keys.len()).filter(|&i| self.keys[i].t >= a && self.keys[i].t <= b).collect()
    }

    /// Key `i`'s handle before (0) or after (1) it, as an offset from its position: the one set by
    /// hand, else the automatic one. None where the path ends.
    pub fn handle(&self, i: usize, side: usize) -> Option<Vec3> {
        let k = &self.keys;
        if i >= k.len() || (side == 0 && i == 0) || (side == 1 && i + 1 == k.len()) {
            return None;
        }
        Some(k[i].handles[side].map_or_else(
            || {
                let (prev, next) = (&k[i.saturating_sub(1)], &k[(i + 1).min(k.len() - 1)]);
                let along = (next.pose.position() - prev.pose.position()) * (self.smoothing / 3.0);
                if side == 0 { -along } else { along }
            },
            Vec3::from,
        ))
    }

    /// Moves key `i`'s handle on `side` to `to`. `from` is both handles when the drag began: unless
    /// `alone`, two that were in line stay in line, so the path keeps no kink there.
    pub fn set_handle(&mut self, i: usize, side: usize, to: Vec3, from: [Option<Vec3>; 2], alone: bool) {
        let mut other = from[1 - side].filter(|o| o.length() > 1e-6);
        if let (Some(o), Some(h)) = (other, from[side])
            && !alone
            && o.normalize_or_zero().dot(h.normalize_or_zero()) < -0.999
        {
            other = Some(-to.normalize_or(-o.normalize()) * o.length());
        }
        self.keys[i].handles[side] = Some(to.into());
        self.keys[i].handles[1 - side] = other.map(Into::into);
    }

    /// The pose at `t` seconds (speed 1): a cubic Bezier through the keyframes. Positions follow the
    /// keys' handles; the rest has them a third of the way to the neighbours' tangent (Catmull-Rom)
    /// scaled by smoothing.
    pub fn at(&self, t: f32) -> Pose {
        let k = &self.keys;
        match k.len() {
            0 => return self.pose,
            1 => return k[0].pose,
            _ => {}
        }
        if t <= k[0].t {
            return k[0].pose;
        }
        if t >= k[k.len() - 1].t {
            return k[k.len() - 1].pose;
        }
        let i = k.windows(2).position(|w| t >= w[0].t && t <= w[1].t).unwrap_or(0);
        let (a, b) = (&k[i], &k[i + 1]);
        let u = if b.t > a.t { (t - a.t) / (b.t - a.t) } else { 0.0 };
        let prev = if i > 0 { &k[i - 1] } else { a };
        let next = if i + 2 < k.len() { &k[i + 2] } else { b };
        let v = |p: &Pose| [p.pos[0], p.pos[1], p.pos[2], p.yaw, p.pitch, p.lens];
        let (pa, pb, pp, pn) = (v(&a.pose), v(&b.pose), v(&prev.pose), v(&next.pose));
        let mut out = [0.0f32; 6];
        let s = self.smoothing / 3.0;
        for j in 0..6 {
            // Angles: take the short way round from a.
            let fix = |x: f32| if j == 3 { pa[3] + wrap(x - pa[3]) } else { x };
            let (p0, p3, pm, pq) = (pa[j], fix(pb[j]), fix(pp[j]), fix(pn[j]));
            let (mut c1, mut c2) = (p0 + (p3 - pm) * s, p3 - (pq - p0) * s);
            if j < 3 {
                c1 = p0 + self.handle(i, 1).map_or(0.0, |h| h[j]);
                c2 = p3 + self.handle(i + 1, 0).map_or(0.0, |h| h[j]);
            }
            let w = 1.0 - u;
            out[j] = w * w * w * p0 + 3.0 * w * w * u * c1 + 3.0 * w * u * u * c2 + u * u * u * p3;
        }
        Pose { pos: [out[0], out[1], out[2]], yaw: out[3], pitch: out[4].clamp(-LIMIT, LIMIT), lens: out[5].max(8.0) }
    }
}

/// Closest two keyframes may get when one is moved (seconds).
pub const MIN_GAP: f32 = 0.05;

/// How far keys `sel` may move together (min, max seconds): not below 0 s, and not within
/// [`MIN_GAP`] of a key that isn't moving.
pub fn move_range(times: &[f32], sel: &[usize]) -> (f32, f32) {
    let (mut lo, mut hi) = (f32::NEG_INFINITY, f32::INFINITY);
    for &i in sel {
        let Some(&t) = times.get(i) else { continue };
        let prev = (0..i).rev().find(|j| !sel.contains(j)).map(|j| times[j] + MIN_GAP).unwrap_or(0.0);
        lo = lo.max(prev - t);
        if let Some(j) = (i + 1..times.len()).find(|j| !sel.contains(j)) {
            hi = hi.min(times[j] - MIN_GAP - t);
        }
    }
    if lo == f32::NEG_INFINITY {
        lo = 0.0;
    }
    (lo.min(0.0), hi.max(0.0))
}

fn wrap(a: f32) -> f32 {
    let tau = std::f32::consts::TAU;
    (a + std::f32::consts::PI).rem_euclid(tau) - std::f32::consts::PI
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pose(x: f32, yaw: f32) -> Pose {
        Pose { pos: [x, 0.0, 0.0], yaw, pitch: 0.0, lens: 24.0 }
    }

    #[test]
    fn fov_slides_between_keyframes() {
        let mut p = Pose { pos: [0.0; 3], yaw: 0.0, pitch: 0.0, lens: 24.0 };
        assert!((p.fov() - 73.74).abs() < 0.01);
        let mut c = Cam::new("a".into(), p);
        c.set_key(0.0, p, 0.01);
        p.set_fov(120.0);
        assert!((p.fov() - 120.0).abs() < 1e-3);
        c.set_key(2.0, p, 0.01);
        let mid = c.at(1.0).fov();
        assert!((c.at(2.0).fov() - 120.0).abs() < 1e-3 && mid > 80.0 && mid < 110.0, "{mid}");
    }

    #[test]
    fn starts_from_the_photo_facing_the_middle() {
        // At z = 4: one photo looks at the middle (down -z), one away from it.
        let t = serde_json::json!({"frames": [
            {"transform_matrix": [[-1, 0, 0, 0], [0, 1, 0, 1], [0, 0, -1, 4], [0, 0, 0, 1]]},
            {"transform_matrix": [[1, 0, 0, 0], [0, 1, 0, 1], [0, 0, 1, 4], [0, 0, 0, 1]]}]});
        let v = View::from_photo(&t, Vec3::new(0.0, 1.0, 0.0)).unwrap();
        assert_eq!(v.pose.pos, [0.0, 1.0, 4.0]);
        assert!(v.pivot().distance(Vec3::new(0.0, 1.0, 0.0)) < 1e-4);
        assert!(View::from_photo(&serde_json::json!({}), Vec3::ZERO).is_none());
    }

    #[test]
    fn path_passes_through_keys_and_wraps_angles() {
        let mut c = Cam::new("Camera 1".into(), pose(0.0, 0.0));
        assert_eq!(c.set_key(0.0, pose(0.0, 3.0), 0.05), (0, false));
        assert_eq!(c.set_key(4.0, pose(4.0, -2.5), 0.05), (1, false));
        assert_eq!(c.set_key(2.0, pose(2.0, -3.0), 0.05), (1, false));
        assert_eq!(c.at(2.0).pos, [2.0, 0.0, 0.0]);
        // 3.0 to -3.0 goes the short way, through pi.
        let mid = c.at(1.0).yaw;
        assert!(mid > 3.0 || mid < -3.0, "{mid}");
        // Near an existing key: updates it, nothing added.
        assert_eq!(c.set_key(2.02, pose(9.0, 0.0), 0.05), (1, true));
        assert_eq!(c.keys.len(), 3);
        assert_eq!(c.keys[1].pose.pos[0], 9.0);
        assert_eq!(c.keys[1].t, 2.0);
    }

    #[test]
    fn handles_shape_the_path() {
        let mut c = Cam::new("Camera 1".into(), pose(0.0, 0.0));
        for t in [0.0, 1.0, 2.0] {
            c.set_key(t, pose(t * 2.0, 0.0), 0.05);
        }
        assert!(c.handle(0, 0).is_none() && c.handle(2, 1).is_none());
        // Automatic handles: along the path, in line, and not saved.
        assert!(c.handle(1, 1).unwrap().distance(Vec3::X * (4.0 * 0.5 / 3.0)) < 1e-5);
        assert_eq!(c.handle(1, 0).unwrap(), -c.handle(1, 1).unwrap());
        assert!(!serde_json::to_string(&c).unwrap().contains("handles"));
        // Fixing them where they are doesn't change the path.
        let from = [c.handle(1, 0), c.handle(1, 1)];
        let before: Vec<Pose> = (0..=20).map(|i| c.at(i as f32 / 10.0)).collect();
        c.set_handle(1, 1, from[1].unwrap(), from, false);
        for (i, b) in before.iter().enumerate() {
            assert!(c.at(i as f32 / 10.0).position().distance(b.position()) < 1e-5);
        }
        // Turned up: the other one turns down, keeping its length; the path still goes through the key.
        c.set_handle(1, 1, Vec3::Y, from, false);
        assert!(c.handle(1, 0).unwrap().distance(-Vec3::Y * from[0].unwrap().length()) < 1e-5);
        assert_eq!(c.at(1.0).pos, [2.0, 0.0, 0.0]);
        assert!(c.at(1.3).pos[1] > 0.1 && c.at(0.7).pos[1] < -0.05);
        // Alone: the other stays.
        c.set_handle(1, 1, Vec3::Z, from, true);
        assert!(c.handle(1, 0).unwrap().distance(from[0].unwrap()) < 1e-5);
        // Saved and read back; files from before have none.
        let back: Cam = serde_json::from_str(&serde_json::to_string(&c).unwrap()).unwrap();
        assert_eq!(back.keys[1].handles, c.keys[1].handles);
        let old: Key = serde_json::from_str(r#"{"t":1,"pose":{"pos":[0,0,0],"yaw":0,"pitch":0,"lens":24}}"#).unwrap();
        assert!(automatic(&old.handles));
    }

    #[test]
    fn moving_keys_keeps_order() {
        let mut c = Cam::new("Camera 1".into(), pose(0.0, 0.0));
        for t in [0.0, 2.0, 4.0, 6.0] {
            c.set_key(t, pose(t, 0.0), 0.05);
        }
        let orig = c.times();
        // One key stops short of its neighbour.
        let dt = c.move_keys(&orig, &[1], 5.0);
        assert!((dt - (2.0 - MIN_GAP)).abs() < 1e-5);
        assert!((c.keys[1].t - (4.0 - MIN_GAP)).abs() < 1e-5);
        // Two together: stop at 0 s and at the next unselected key.
        let dt = c.move_keys(&orig, &[1, 2], -9.0);
        assert!((dt + (2.0 - MIN_GAP)).abs() < 1e-5, "{dt}");
        let dt = c.move_keys(&orig, &[2, 3], 50.0);
        assert_eq!(dt, 50.0); // nothing after the last key
        assert_eq!(c.times(), vec![0.0, 2.0, 54.0, 56.0]);
        let dt = c.move_keys(&orig, &[0, 1], -1.0);
        assert_eq!(dt, 0.0); // the first key is at 0 s already
        c.set_time(0, 3.0);
        assert!((c.keys[0].t - (2.0 - MIN_GAP)).abs() < 1e-5);
    }

    #[test]
    fn remove_duplicate_and_box() {
        let mut c = Cam::new("Camera 1".into(), pose(0.0, 0.0));
        for t in [0.0, 1.0, 2.0, 3.0] {
            c.set_key(t, pose(t, 0.0), 0.05);
        }
        assert_eq!(c.keys_between(2.5, 0.5), vec![1, 2]);
        c.remove_keys(&[1, 2]);
        assert_eq!(c.times(), vec![0.0, 3.0]);
        assert_eq!(c.duplicate_at(1, 1.5, 0.05), Some(1));
        assert_eq!(c.keys[1].pose.pos[0], 3.0);
        assert_eq!(c.duplicate_at(0, 1.52, 0.05), None);
    }

    #[test]
    fn camera_looks_forward() {
        let p = Pose { pos: [0.0, 0.0, 0.0], yaw: 0.3, pitch: -0.2, lens: 24.0 };
        let cam = p.camera(160, 90);
        // Brush's z axis is the view direction.
        let z = cam.rotation * Vec3::Z;
        assert!((z - p.forward()).length() < 1e-5);
        let y = cam.rotation * Vec3::Y;
        assert!((y + p.up()).length() < 1e-5);
    }
}
