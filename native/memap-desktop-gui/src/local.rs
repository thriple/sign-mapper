//! Local training (Pen plane, Repair holes): the user marks where a surface should be; new splats
//! are seeded there and only that area is trained, with the rest of the scene fixed.
//!
//! [`prepare`] writes `project/local/`: the region's splats to train (`init.ply`: the splats already
//! in the region and a grid of new flat ones), the fixed splats on each side of its plane
//! (`context_plus.ply`, `context_minus.ply`), and a dataset of the photos that see the region with a
//! mask over it (`transforms.json`, the photos, `masks/`). The trainer (`memap_splat`, `context-*`
//! settings) then trains `init.ply` into `out/splats.ply`, and [`merge`] joins that with the fixed
//! splats into the view's `splats.ply`.

use crate::ply::Ply;
use anyhow::{Context, Result, bail};
use glam::{Mat3, Quat, Vec2, Vec3};
use serde_json::Value;
use std::path::{Path, PathBuf};

/// How far either side of the plane the region reaches (m).
pub const THICK: f32 = 0.03;
/// Most new splats in one fill.
const MAX_SEEDS: usize = 30_000;
/// Masks are made at this fraction of the photo's size; the loader scales them up.
const MASK_SCALE: f32 = 0.25;
/// Margin round the region's outline in the masks (mask pixels).
const MASK_MARGIN: f32 = 6.0;

/// A closed outline on a plane.
#[derive(Clone, Debug)]
pub struct Region {
    /// Corners, on the plane, in order.
    pub pts: Vec<Vec3>,
    pub normal: Vec3,
    pub d: f32,
}

/// The least-squares plane through points: (unit normal, d) with `normal · p = d`.
pub fn fit_plane(pts: &[Vec3]) -> (Vec3, f32) {
    let c = pts.iter().copied().sum::<Vec3>() / pts.len().max(1) as f32;
    let mut m = [[0.0f32; 3]; 3];
    for p in pts {
        let q = *p - c;
        for (i, row) in m.iter_mut().enumerate() {
            for (j, v) in row.iter_mut().enumerate() {
                *v += q[i] * q[j];
            }
        }
    }
    let n = smallest_eigenvector(m);
    (n, n.dot(c))
}

/// Jacobi rotations on a symmetric 3×3 matrix; the eigenvector of the smallest eigenvalue.
fn smallest_eigenvector(mut a: [[f32; 3]; 3]) -> Vec3 {
    let mut v = Mat3::IDENTITY.to_cols_array_2d();
    for _ in 0..32 {
        let (mut p, mut q, mut big) = (0, 1, 0.0f32);
        for (i, j) in [(0, 1), (0, 2), (1, 2)] {
            if a[i][j].abs() > big {
                (p, q, big) = (i, j, a[i][j].abs());
            }
        }
        if big < 1e-12 {
            break;
        }
        let theta = (a[q][q] - a[p][p]) / (2.0 * a[p][q]);
        let t = theta.signum() / (theta.abs() + (theta * theta + 1.0).sqrt());
        let t = if theta == 0.0 { 1.0 } else { t };
        let (c, s) = (1.0 / (t * t + 1.0).sqrt(), t / (t * t + 1.0).sqrt());
        for k in 0..3 {
            let (akp, akq) = (a[k][p], a[k][q]);
            a[k][p] = c * akp - s * akq;
            a[k][q] = s * akp + c * akq;
        }
        for k in 0..3 {
            let (apk, aqk) = (a[p][k], a[q][k]);
            a[p][k] = c * apk - s * aqk;
            a[q][k] = s * apk + c * aqk;
        }
        for row in v.iter_mut() {
            let (vp, vq) = (row[p], row[q]);
            row[p] = c * vp - s * vq;
            row[q] = s * vp + c * vq;
        }
    }
    let k = (0..3).min_by(|&i, &j| a[i][i].total_cmp(&a[j][j])).unwrap_or(2);
    Vec3::new(v[0][k], v[1][k], v[2][k]).normalize_or(Vec3::Y)
}

impl Region {
    /// The outline's points with the plane fitted through them, the points put onto it.
    pub fn from_points(pts: &[Vec3]) -> Region {
        let (normal, d) = fit_plane(pts);
        let pts = pts.iter().map(|p| *p - normal * (normal.dot(*p) - d)).collect();
        Region { pts, normal, d }
    }

    /// Two directions along the plane.
    fn basis(&self) -> (Vec3, Vec3) {
        let u = self.normal.any_orthonormal_vector();
        (u, self.normal.cross(u))
    }

    fn flat(&self) -> (Vec<Vec2>, Vec3, Vec3, Vec3) {
        let (u, v) = self.basis();
        let o = self.normal * self.d;
        (self.pts.iter().map(|p| Vec2::new((*p - o).dot(u), (*p - o).dot(v))).collect(), o, u, v)
    }

    pub fn area(&self) -> f32 {
        let (q, ..) = self.flat();
        let mut a = 0.0;
        for i in 0..q.len() {
            let (p0, p1) = (q[i], q[(i + 1) % q.len()]);
            a += p0.x * p1.y - p1.x * p0.y;
        }
        a.abs() / 2.0
    }

    pub fn centre(&self) -> Vec3 {
        self.pts.iter().copied().sum::<Vec3>() / self.pts.len().max(1) as f32
    }
}

fn inside(poly: &[Vec2], p: Vec2) -> bool {
    let mut odd = false;
    let mut j = poly.len() - 1;
    for i in 0..poly.len() {
        let (a, b) = (poly[i], poly[j]);
        if (a.y > p.y) != (b.y > p.y) && p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x {
            odd = !odd;
        }
        j = i;
    }
    odd
}

fn edge_dist(poly: &[Vec2], p: Vec2) -> f32 {
    let mut d = f32::MAX;
    for i in 0..poly.len() {
        let (a, b) = (poly[i], poly[(i + 1) % poly.len()]);
        let t = ((p - a).dot(b - a) / (b - a).length_squared().max(1e-12)).clamp(0.0, 1.0);
        d = d.min(p.distance(a + (b - a) * t));
    }
    d
}

/// What [`prepare`] made.
pub struct Job {
    pub dataset: PathBuf,
    pub out: PathBuf,
    pub settings: String,
    pub views: usize,
    pub seeds: usize,
    pub trained: usize,
}

pub fn dir(project: &Path) -> PathBuf {
    project.join("local")
}

/// Writes the local training inputs for `region` of the splats in `splats` (see the module notes).
pub fn prepare(project: &Path, splats: &Path, region: &Region, steps: u32) -> Result<Job> {
    let all = Ply::read(splats)?;
    let col = |n: &str| all.col(n).with_context(|| format!("the splats have no {n}"));
    let (cx, cy, cz) = (col("x")?, col("y")?, col("z")?);
    let scales = [col("scale_0")?, col("scale_1")?, col("scale_2")?];
    let (poly, o, u, v) = region.flat();
    let n = region.normal;
    let span = poly.iter().fold(Vec2::splat(f32::MAX), |m, p| m.min(*p)).distance(poly.iter().fold(Vec2::splat(f32::MIN), |m, p| m.max(*p)));
    let band_margin = (span * 0.2).max(0.1);

    let (mut init, mut plus, mut minus) = (Ply::empty_like(&all), Ply::empty_like(&all), Ply::empty_like(&all));
    // Splats near the outline (on the plane, inside it or within the margin): their sizes set the
    // new splats' spacing and their colours start the new splats off.
    let mut band: Vec<(Vec2, usize)> = Vec::new();
    let mut sizes: Vec<f32> = Vec::new();
    for i in 0..all.len() {
        let r = all.row(i);
        let p = Vec3::new(r[cx], r[cy], r[cz]);
        let h = n.dot(p) - region.d;
        let q = Vec2::new((p - o).dot(u), (p - o).dot(v));
        let within = inside(&poly, q);
        if h.abs() < 3.0 * THICK && (within || edge_dist(&poly, q) < band_margin) {
            band.push((q, i));
            sizes.push(scales.iter().map(|&c| r[c]).fold(f32::MIN, f32::max).exp());
        }
        if h.abs() < THICK && within {
            init.push(r);
        } else if h >= 0.0 {
            plus.push(r);
        } else {
            minus.push(r);
        }
    }
    let trained = init.len();

    // New splats: a grid over the outline, flat along the plane, half opaque, coloured like the
    // nearest splat round it.
    sizes.sort_by(f32::total_cmp);
    let mut step = sizes.get(sizes.len() / 2).copied().unwrap_or(0.01).clamp(0.004, 0.05);
    step = step.max((region.area() / MAX_SEEDS as f32).sqrt());
    let lo = poly.iter().fold(Vec2::splat(f32::MAX), |m, p| m.min(*p));
    let hi = poly.iter().fold(Vec2::splat(f32::MIN), |m, p| m.max(*p));
    let rot = Quat::from_rotation_arc(Vec3::Z, n);
    let mut seed = vec![0.0f32; all.names.len()];
    let set = |row: &mut [f32], name: &str, value: f32| {
        if let Some(c) = all.col(name) {
            row[c] = value;
        }
    };
    set(&mut seed, "scale_0", (step * 0.7).ln());
    set(&mut seed, "scale_1", (step * 0.7).ln());
    set(&mut seed, "scale_2", (step * 0.1).ln());
    set(&mut seed, "rot_0", rot.w);
    set(&mut seed, "rot_1", rot.x);
    set(&mut seed, "rot_2", rot.y);
    set(&mut seed, "rot_3", rot.z);
    set(&mut seed, "opacity", 0.0);
    let dc: Vec<usize> = (0..3).filter_map(|k| all.col(&format!("f_dc_{k}"))).collect();
    // A sample of the band is plenty to pick colours from, and keeps big fills quick.
    let pick_every = (band.len() / 4000).max(1);
    let palette: Vec<(Vec2, usize)> = band.iter().copied().step_by(pick_every).collect();
    let mut seeds = 0;
    let mut y = lo.y + step / 2.0;
    while y < hi.y {
        let mut x = lo.x + step / 2.0;
        while x < hi.x {
            let q = Vec2::new(x, y);
            if inside(&poly, q) {
                let p = o + u * x + v * y;
                set(&mut seed, "x", p.x);
                set(&mut seed, "y", p.y);
                set(&mut seed, "z", p.z);
                if let Some(&(_, j)) = palette.iter().min_by(|a, b| a.0.distance_squared(q).total_cmp(&b.0.distance_squared(q))) {
                    for &c in &dc {
                        seed[c] = all.row(j)[c];
                    }
                }
                init.push(&seed);
                seeds += 1;
            }
            x += step;
        }
        y += step;
    }
    if seeds == 0 {
        bail!("the outline is too small to fill");
    }
    // The trainer needs a splat on each side; an empty side gets one that can't be seen.
    for side in [&mut plus, &mut minus] {
        if side.len() == 0 {
            let mut r = seed.clone();
            set(&mut r, "opacity", -20.0);
            side.push(&r);
        }
    }

    let local = dir(project);
    let _ = std::fs::remove_dir_all(&local);
    std::fs::create_dir_all(local.join("masks"))?;
    init.write(&local.join("init.ply"))?;
    plus.write(&local.join("context_plus.ply"))?;
    minus.write(&local.join("context_minus.ply"))?;
    let views = write_views(project, &local, region)?;
    if views == 0 {
        bail!("no photo sees that area");
    }
    let out = local.join("out");
    std::fs::create_dir_all(&out)?;
    let path = |name: &str| local.join(name).display().to_string();
    let mut settings = serde_json::json!({
        "total-train-iters": steps,
        "max-resolution": 4096,
        "max-splats": ((trained + seeds) * 4).max(50_000),
        "sh-degree": 1,
        "export-every": 0,
        "resume-ply": path("init.ply"),
        "context-plane": [n.x, n.y, n.z, region.d],
        "context-plus-ply": path("context_plus.ply"),
        "context-minus-ply": path("context_minus.ply"),
        // New splats stay in the painted outline, near the plane, and small: without this, training
        // grows a haze away from the surface to explain the patch from some views.
        "context-outline": region.pts.iter().flat_map(|p| [p.x, p.y, p.z]).collect::<Vec<f32>>(),
        "context-reach": area_reach(step),
        "context-max-size": area_max_size(step),
        "depth-weight": 0.0,
        "view-color-lr": 0.0,
        "blur-tolerance": 0.0,
    });
    crate::project::add_scope_light(project, &mut settings, true);
    Ok(Job { dataset: local, out, settings: settings.to_string(), views, seeds, trained })
}

/// How far a fill's splat may stray from the plane or past the outline: the flat band the region's
/// own splats were taken from, or two seed spacings.
pub fn area_reach(step: f32) -> f32 {
    THICK.max(2.0 * step)
}

/// The longest a fill's splat may get: three seed spacings.
pub fn area_max_size(step: f32) -> f32 {
    3.0 * step
}

/// The photos that see the region: copies of their frames (hard links where possible) and masks
/// over the region's outline plus a margin, listed in `local/transforms.json`.
fn write_views(project: &Path, local: &Path, region: &Region) -> Result<usize> {
    let t: Value = serde_json::from_slice(&std::fs::read(project.join("transforms.json")).context("Reading transforms.json")?)?;
    let top = t.as_object().context("transforms.json isn't an object")?;
    let num = |f: &Value, k: &str| f.get(k).or_else(|| top.get(k)).and_then(Value::as_f64).map(|v| v as f32);
    let centre = region.centre();
    let mut frames = Vec::new();
    for f in t["frames"].as_array().context("transforms.json has no frames")? {
        let (Some(fx), Some(fy), Some(px), Some(py), Some(w), Some(h)) = (num(f, "fl_x"), num(f, "fl_y"), num(f, "cx"), num(f, "cy"), num(f, "w"), num(f, "h")) else { continue };
        let Some(m) = f["transform_matrix"].as_array() else { continue };
        let rows: Vec<Vec<f32>> = m.iter().map(|r| r.as_array().map(|r| r.iter().filter_map(Value::as_f64).map(|v| v as f32).collect()).unwrap_or_default()).collect();
        if rows.len() < 3 || rows.iter().take(3).any(|r| r.len() < 4) {
            continue;
        }
        let cam = Vec3::new(rows[0][3], rows[1][3], rows[2][3]);
        // Camera axes (OpenGL: x right, y up, looking down -z).
        let axis = |k: usize| Vec3::new(rows[0][k], rows[1][k], rows[2][k]);
        let (right, up, back) = (axis(0), axis(1), axis(2));
        let to = centre - cam;
        if to.length() < 1e-3 || (region.normal.dot(to) / to.length()).abs() < 0.15 {
            continue; // the plane is seen edge-on
        }
        let (mw, mh) = ((w * MASK_SCALE).round().max(1.0) as u32, (h * MASK_SCALE).round().max(1.0) as u32);
        let Some(mask) = mask_for(region, cam, right, up, back, [fx, fy, px, py], MASK_SCALE, (mw, mh)) else { continue };
        let Some(file) = f["file_path"].as_str() else { continue };
        let src = project.join(file);
        let dst = local.join(file);
        if let Some(p) = dst.parent() {
            std::fs::create_dir_all(p)?;
        }
        if std::fs::hard_link(&src, &dst).is_err() {
            std::fs::copy(&src, &dst).with_context(|| format!("Copying {}", src.display()))?;
        }
        let stem = Path::new(file).file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
        mask.save(local.join("masks").join(format!("{stem}.png")))?;
        let mut f = f.clone();
        if let Some(o) = f.as_object_mut() {
            o.remove("memap_depth");
            o.remove("mask_path");
        }
        frames.push(f);
    }
    let n = frames.len();
    let mut out = t.clone();
    if let Some(o) = out.as_object_mut() {
        o.remove("ply_file_path");
        o.insert("frames".into(), Value::Array(frames));
    }
    std::fs::write(local.join("transforms.json"), serde_json::to_vec_pretty(&out)?)?;
    Ok(n)
}

/// The region's outline seen by a camera, filled and grown by the margin, or None when it misses
/// the picture (or covers too little of it to train).
#[allow(clippy::too_many_arguments)]
fn mask_for(region: &Region, cam: Vec3, right: Vec3, up: Vec3, back: Vec3, k: [f32; 4], s: f32, (w, h): (u32, u32)) -> Option<image::GrayImage> {
    const NEAR: f32 = 0.05;
    // Camera space (depth in front), clipped to in front of the camera.
    let q: Vec<Vec3> = region.pts.iter().map(|p| {
        let d = *p - cam;
        Vec3::new(d.dot(right), d.dot(up), -d.dot(back))
    }).collect();
    let mut clipped = Vec::new();
    for i in 0..q.len() {
        let (a, b) = (q[i], q[(i + 1) % q.len()]);
        if a.z >= NEAR {
            clipped.push(a);
        }
        if (a.z >= NEAR) != (b.z >= NEAR) {
            clipped.push(a + (b - a) * ((NEAR - a.z) / (b.z - a.z)));
        }
    }
    if clipped.len() < 3 {
        return None;
    }
    let [fx, fy, px, py] = k;
    let poly: Vec<Vec2> = clipped.iter().map(|c| Vec2::new((px + fx * c.x / c.z) * s, (py - fy * c.y / c.z) * s)).collect();
    let lo = poly.iter().fold(Vec2::splat(f32::MAX), |m, p| m.min(*p)) - Vec2::splat(MASK_MARGIN);
    let hi = poly.iter().fold(Vec2::splat(f32::MIN), |m, p| m.max(*p)) + Vec2::splat(MASK_MARGIN);
    let (x0, y0) = (lo.x.max(0.0) as u32, lo.y.max(0.0) as u32);
    let (x1, y1) = (hi.x.min(w as f32).max(0.0) as u32, hi.y.min(h as f32).max(0.0) as u32);
    let mut img = image::GrayImage::new(w, h);
    let mut count = 0;
    for y in y0..y1 {
        for x in x0..x1 {
            let p = Vec2::new(x as f32 + 0.5, y as f32 + 0.5);
            if inside(&poly, p) || edge_dist(&poly, p) < MASK_MARGIN {
                img.put_pixel(x, y, image::Luma([255]));
                count += 1;
            }
        }
    }
    (count >= 30).then_some(img)
}

/// Joins the trained region (`local/out/splats.ply`) with the fixed splats into `dst`. Returns
/// the splat count.
pub fn merge(project: &Path, dst: &Path) -> Result<usize> {
    let local = dir(project);
    let mut all = Ply::read(&local.join("context_plus.ply"))?;
    // Drop the invisible placeholders an empty side got, and the fill's splats that left the area.
    let real = |p: &Ply| {
        let opacity = p.col("opacity");
        let mut out = Ply::empty_like(p);
        for i in 0..p.len() {
            if opacity.is_none_or(|c| p.row(i)[c] > -19.0) {
                out.push(p.row(i));
            }
        }
        out
    };
    all = real(&all);
    all.append(&real(&Ply::read(&local.join("context_minus.ply"))?));
    all.append(&real(&Ply::read(&local.join("out").join("splats.ply"))?));
    all.write(dst)?;
    Ok(all.len())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn plane_fits_points() {
        let pts = [Vec3::new(0.0, 1.0, 0.0), Vec3::new(1.0, 1.0, 0.0), Vec3::new(1.0, 1.02, 1.0), Vec3::new(0.0, 0.98, 1.0)];
        let (n, d) = fit_plane(&pts);
        assert!(n.y.abs() > 0.99, "{n}");
        assert!((d / n.y - 1.0).abs() < 0.02, "{d}");
    }

    #[test]
    fn region_area_and_inside() {
        let r = Region::from_points(&[Vec3::new(0.0, 0.0, 0.0), Vec3::new(2.0, 0.0, 0.0), Vec3::new(2.0, 0.0, 1.0), Vec3::new(0.0, 0.0, 1.0)]);
        assert!((r.area() - 2.0).abs() < 1e-4);
        let (poly, ..) = r.flat();
        let c = poly.iter().copied().sum::<Vec2>() / 4.0;
        assert!(inside(&poly, c));
        assert!(!inside(&poly, c + Vec2::splat(5.0)));
    }

    #[test]
    fn mask_covers_the_outline_in_view() {
        // A 1 m square 2 m in front of a camera at the origin looking down -z.
        let r = Region::from_points(&[Vec3::new(-0.5, -0.5, -2.0), Vec3::new(0.5, -0.5, -2.0), Vec3::new(0.5, 0.5, -2.0), Vec3::new(-0.5, 0.5, -2.0)]);
        let m = mask_for(&r, Vec3::ZERO, Vec3::X, Vec3::Y, Vec3::Z, [400.0, 400.0, 320.0, 240.0], 0.25, (160, 120)).unwrap();
        // Centre in, corner out; the square spans 400·0.5/2 = 100 px either side, 25 mask px.
        assert_eq!(m.get_pixel(80, 60)[0], 255);
        assert_eq!(m.get_pixel(2, 2)[0], 0);
        assert_eq!(m.get_pixel(80 + 25 + 3, 60)[0], 255); // within the margin
        // Behind the camera: nothing.
        assert!(mask_for(&r, Vec3::ZERO, Vec3::X, Vec3::Y, -Vec3::Z, [400.0, 400.0, 320.0, 240.0], 0.25, (160, 120)).is_none());
    }

    /// Prepares a fill on a real view (run by hand): `MEMAP_TEST_PROJECT` (a project folder),
    /// `MEMAP_TEST_SPLATS`, `MEMAP_TEST_REGION` ("x,y,z;x,y,z;…"), `MEMAP_TEST_STEPS`. With
    /// `MEMAP_TEST_HOLE` (a path), first writes the splats less the region's there and fills that.
    #[test]
    #[ignore]
    fn prepare_on_a_view() {
        let env = |k: &str| std::env::var(k).unwrap_or_else(|_| panic!("{k}"));
        let project = PathBuf::from(env("MEMAP_TEST_PROJECT"));
        let mut splats = PathBuf::from(env("MEMAP_TEST_SPLATS"));
        let pts: Vec<Vec3> = env("MEMAP_TEST_REGION").split(';').map(|p| {
            let v: Vec<f32> = p.split(',').map(|x| x.trim().parse().unwrap()).collect();
            Vec3::new(v[0], v[1], v[2])
        }).collect();
        let region = Region::from_points(&pts);
        if let Ok(hole) = std::env::var("MEMAP_TEST_HOLE") {
            let all = Ply::read(&splats).unwrap();
            let (poly, o, u, v) = region.flat();
            let (x, y, z) = (all.col("x").unwrap(), all.col("y").unwrap(), all.col("z").unwrap());
            let mut out = Ply::empty_like(&all);
            for i in 0..all.len() {
                let r = all.row(i);
                let p = Vec3::new(r[x], r[y], r[z]);
                let q = Vec2::new((p - o).dot(u), (p - o).dot(v));
                if !((region.normal.dot(p) - region.d).abs() < THICK && inside(&poly, q)) {
                    out.push(r);
                }
            }
            println!("hole: {} of {} splats left", out.len(), all.len());
            out.write(Path::new(&hole)).unwrap();
            splats = PathBuf::from(hole);
        }
        let job = prepare(&project, &splats, &region, env("MEMAP_TEST_STEPS").parse().unwrap()).unwrap();
        std::fs::write(job.dataset.join("settings.json"), &job.settings).unwrap();
        println!("plane {} {} · {} views, {} new splats, {} trained", region.normal, region.d, job.views, job.seeds, job.trained);
    }

    /// Joins a finished local run into `MEMAP_TEST_OUT` (run by hand after the trainer).
    #[test]
    #[ignore]
    fn merge_a_view() {
        let env = |k: &str| std::env::var(k).unwrap_or_else(|_| panic!("{k}"));
        let n = merge(Path::new(&env("MEMAP_TEST_PROJECT")), Path::new(&env("MEMAP_TEST_OUT"))).unwrap();
        println!("merged: {n} splats");
    }
}
