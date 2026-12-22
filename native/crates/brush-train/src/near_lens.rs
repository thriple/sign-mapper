//! (Memap) Splats hanging in front of the lens: sun flare and haze in a photo get explained by small
//! splats close to its camera, which then fog every other view from there.

use glam::Vec3;
use hashbrown::HashMap;

/// A splat this close (metres) to a starting splat belongs to something the scan measured, and stays.
const MEASURED: f32 = 0.1;

/// Points in cubes of side `reach`, to ask whether any lies within `reach` of a place.
struct Nearby {
    reach: f32,
    cells: HashMap<(i32, i32, i32), Vec<Vec3>>,
}

impl Nearby {
    fn new(points: impl Iterator<Item = Vec3>, reach: f32) -> Self {
        let mut cells: HashMap<_, Vec<Vec3>> = HashMap::new();
        for p in points {
            cells.entry(Self::cell(p, reach)).or_default().push(p);
        }
        Self { reach, cells }
    }

    fn cell(p: Vec3, reach: f32) -> (i32, i32, i32) {
        let c = (p / reach).floor().as_ivec3();
        (c.x, c.y, c.z)
    }

    fn any(&self, p: Vec3) -> bool {
        let (x, y, z) = Self::cell(p, self.reach);
        let r2 = self.reach * self.reach;
        (-1..=1).any(|i| {
            (-1..=1).any(|j| {
                (-1..=1).any(|k| {
                    self.cells
                        .get(&(x + i, y + j, z + k))
                        .is_some_and(|c| c.iter().any(|q| q.distance_squared(p) < r2))
                })
            })
        })
    }
}

pub struct NearLens {
    cameras: Nearby,
    measured: Nearby,
}

impl NearLens {
    /// `clearance`: metres around each camera to keep clear. `start`: the starting splats' x, y, z…
    pub fn new(cameras: impl Iterator<Item = Vec3>, start: &[f32], clearance: f32) -> Self {
        Self {
            cameras: Nearby::new(cameras, clearance),
            measured: Nearby::new(start.chunks_exact(3).map(Vec3::from_slice), MEASURED),
        }
    }

    /// Which of the splats at `means` (x, y, z…) hang in front of a lens, away from anything measured.
    pub fn mask(&self, means: &[f32]) -> Vec<bool> {
        means
            .chunks_exact(3)
            .map(Vec3::from_slice)
            .map(|p| self.cameras.any(p) && !self.measured.any(p))
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_unmeasured_splats_near_a_camera_go() {
        // A camera at the origin 30 cm from a wall point, another camera far away.
        let near = NearLens::new([Vec3::ZERO, Vec3::X * 5.0].into_iter(), &[0.0, 0.0, -0.3], 0.5);
        let splats = [
            [0.0, 0.0, -0.15], // between lens and wall: goes
            [0.05, 0.0, -0.33], // on the wall: stays
            [0.0, 0.0, 0.6],   // clear of the camera: stays
            [5.2, 0.1, 0.1],   // by the other camera: goes
            [-0.45, 0.0, 0.0], // across a cell border: goes
        ];
        assert_eq!(near.mask(splats.as_flattened()), [true, false, false, true, true]);
    }
}
