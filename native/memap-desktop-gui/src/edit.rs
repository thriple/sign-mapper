//! Cleanup: which splats are kept, the edit history (undo/redo), what the crop box, the clean
//! brush and the faint/huge filter select, and writing the kept splats back to the PLY file.
//!
//! The splats' positions, opacities and sizes are read straight from the PLY (the renderer loads
//! the same rows in the same order), and saving drops the deleted rows from the file as they are,
//! so nothing else about the splats changes.

use crate::cams::Pose;
use anyhow::{Context, Result, bail};
use glam::{Quat, Vec2, Vec3};
use std::io::{BufRead, BufReader, Read, Write};
use std::path::Path;

/// What cleanup needs to know about each splat (in the PLY's order).
pub struct Cloud {
    pub pos: Vec<Vec3>,
    /// 0..1.
    pub opacity: Vec<f32>,
    /// Largest of the three scales (world units).
    pub size: Vec<f32>,
}

/// The PLY's header: its text, the vertex count, the bytes per vertex, and where x, y, z, the
/// three log scales and the logit opacity sit in a vertex (byte offsets of f32 properties).
struct Header {
    text: Vec<u8>,
    count: usize,
    stride: usize,
    xyz: [usize; 3],
    scale: Option<[usize; 3]>,
    opacity: Option<usize>,
}

fn read_header(r: &mut impl BufRead) -> Result<Header> {
    let mut text = Vec::new();
    let mut line = String::new();
    let (mut count, mut stride, mut in_vertex, mut first_element) = (None, 0usize, false, true);
    let mut props: Vec<(String, usize)> = Vec::new();
    loop {
        line.clear();
        if r.read_line(&mut line)? == 0 {
            bail!("the PLY header has no end");
        }
        text.extend_from_slice(line.as_bytes());
        let words: Vec<&str> = line.split_whitespace().collect();
        match words.as_slice() {
            ["format", f, ..] if *f != "binary_little_endian" => bail!("only binary little-endian PLY files can be cleaned"),
            ["element", "vertex", n] => {
                if !first_element {
                    bail!("the PLY's splats aren't its first element");
                }
                count = Some(n.parse::<usize>()?);
                in_vertex = true;
                first_element = false;
            }
            ["element", ..] => {
                in_vertex = false;
                first_element = false;
            }
            ["property", ty, name] if in_vertex => {
                let size = match *ty {
                    "float" | "float32" | "int" | "int32" | "uint" | "uint32" => 4,
                    "double" | "float64" => 8,
                    "short" | "int16" | "ushort" | "uint16" => 2,
                    "char" | "int8" | "uchar" | "uint8" => 1,
                    _ => bail!("unknown PLY property type {ty}"),
                };
                if size == 4 && ty.starts_with('f') {
                    props.push((name.to_string(), stride));
                }
                stride += size;
            }
            ["property", "list", ..] if in_vertex => bail!("the PLY's splats have a list property"),
            ["end_header"] => break,
            _ => {}
        }
    }
    let at = |n: &str| props.iter().find(|p| p.0 == n).map(|p| p.1);
    let (Some(x), Some(y), Some(z)) = (at("x"), at("y"), at("z")) else { bail!("the PLY has no x, y, z") };
    let scale = match (at("scale_0"), at("scale_1"), at("scale_2")) {
        (Some(a), Some(b), Some(c)) => Some([a, b, c]),
        _ => None,
    };
    Ok(Header { text, count: count.context("the PLY has no splats")?, stride, xyz: [x, y, z], scale, opacity: at("opacity") })
}

fn f32_at(row: &[u8], at: usize) -> f32 {
    f32::from_le_bytes([row[at], row[at + 1], row[at + 2], row[at + 3]])
}

/// Reads the positions, opacities and sizes of a splat PLY written by Brush.
pub fn read_cloud(path: &Path) -> Result<Cloud> {
    let mut r = BufReader::with_capacity(1 << 20, std::fs::File::open(path).with_context(|| format!("Opening {}", path.display()))?);
    let h = read_header(&mut r)?;
    let mut cloud = Cloud { pos: Vec::with_capacity(h.count), opacity: Vec::with_capacity(h.count), size: Vec::with_capacity(h.count) };
    let mut row = vec![0u8; h.stride];
    for _ in 0..h.count {
        r.read_exact(&mut row)?;
        cloud.pos.push(Vec3::new(f32_at(&row, h.xyz[0]), f32_at(&row, h.xyz[1]), f32_at(&row, h.xyz[2])));
        cloud.opacity.push(h.opacity.map_or(1.0, |o| 1.0 / (1.0 + (-f32_at(&row, o)).exp())));
        cloud.size.push(h.scale.map_or(0.0, |s| s.iter().map(|&a| f32_at(&row, a)).fold(f32::MIN, f32::max).exp()));
    }
    Ok(cloud)
}

/// Writes `src` to `dst` with only the kept splats (rows in the same order); returns how many.
pub fn write_kept(src: &Path, dst: &Path, keep: &[bool]) -> Result<usize> {
    let mut r = BufReader::with_capacity(1 << 20, std::fs::File::open(src)?);
    let h = read_header(&mut r)?;
    if keep.len() != h.count {
        bail!("the splats changed on disk since they were opened");
    }
    let kept = keep.iter().filter(|k| **k).count();
    let header: String = String::from_utf8_lossy(&h.text)
        .split_inclusive('\n')
        .map(|l| match l.strip_prefix("element vertex ") {
            Some(rest) => format!("element vertex {kept}{}", &rest[rest.trim_end().len()..]),
            None => l.to_string(),
        })
        .collect();
    let mut w = std::io::BufWriter::with_capacity(1 << 20, std::fs::File::create(dst)?);
    w.write_all(header.as_bytes())?;
    let mut row = vec![0u8; h.stride];
    for k in keep {
        r.read_exact(&mut row)?;
        if *k {
            w.write_all(&row)?;
        }
    }
    // Anything after the splats (other elements) as it was.
    std::io::copy(&mut r, &mut w)?;
    w.flush()?;
    Ok(kept)
}

/// One step of the history: these splats were removed (or brought back).
struct Change {
    idx: Vec<u32>,
    removed: bool,
}

/// Which splats are kept, with undo and redo.
pub struct Edits {
    pub keep: Vec<bool>,
    undo: Vec<Change>,
    redo: Vec<Change>,
    /// The last change is a brush stroke still being painted (more is added to it).
    open: bool,
    /// Changed since opened or saved.
    pub dirty: bool,
}

impl Edits {
    pub fn new(n: usize) -> Self {
        Self { keep: vec![true; n], undo: Vec::new(), redo: Vec::new(), open: false, dirty: false }
    }

    /// Removes (or brings back) `idx`; with `stroke`, adds to the stroke being painted. Returns
    /// whether anything changed.
    pub fn change(&mut self, idx: Vec<u32>, removed: bool, stroke: bool) -> bool {
        let idx: Vec<u32> = idx.into_iter().filter(|&i| self.keep[i as usize] == removed).collect();
        if idx.is_empty() {
            return false;
        }
        for &i in &idx {
            self.keep[i as usize] = !removed;
        }
        match self.undo.last_mut() {
            Some(last) if stroke && self.open && last.removed == removed => last.idx.extend(idx),
            _ => self.undo.push(Change { idx, removed }),
        }
        self.open = stroke;
        self.redo.clear();
        self.dirty = true;
        true
    }

    /// Ends the stroke being painted (the next one is a new step).
    pub fn end_stroke(&mut self) {
        self.open = false;
    }

    /// Steps that can be undone.
    pub fn steps(&self) -> usize {
        self.undo.len()
    }

    pub fn undo(&mut self) -> bool {
        self.open = false;
        let Some(c) = self.undo.pop() else { return false };
        for &i in &c.idx {
            self.keep[i as usize] = c.removed;
        }
        self.redo.push(c);
        self.dirty = true;
        true
    }

    pub fn redo(&mut self) -> bool {
        self.open = false;
        let Some(c) = self.redo.pop() else { return false };
        for &i in &c.idx {
            self.keep[i as usize] = !c.removed;
        }
        self.undo.push(c);
        self.dirty = true;
        true
    }

    pub fn removed(&self) -> usize {
        self.keep.iter().filter(|k| !**k).count()
    }
}

/// Where a world point lands in a `size` canvas (pixels from its top left) and how far ahead
/// of the camera it is; None behind the camera.
pub struct Projector {
    pos: Vec3,
    right: Vec3,
    up: Vec3,
    fwd: Vec3,
    f: f32,
    half: Vec2,
}

impl Projector {
    pub fn new(pose: &Pose, size: Vec2) -> Self {
        let f = size.y / 2.0 / (pose.fov_y() / 2.0).tan();
        Self { pos: pose.position(), right: pose.right(), up: pose.up(), fwd: pose.forward(), f, half: size / 2.0 }
    }
    pub fn project(&self, p: Vec3) -> Option<(Vec2, f32)> {
        let d = p - self.pos;
        let z = d.dot(self.fwd);
        (z > 1e-3).then(|| (self.half + Vec2::new(d.dot(self.right), -d.dot(self.up)) * (self.f / z), z))
    }
    /// Pixels on screen per metre at `depth` ahead of the camera.
    pub fn px_per_m(&self, depth: f32) -> f32 {
        self.f / depth
    }
    /// How far a move of `d` pixels on screen carries a point `depth` ahead of the camera, facing the view.
    pub fn slide(&self, d: Vec2, depth: f32) -> Vec3 {
        (self.right * d.x - self.up * d.y) * (depth / self.f)
    }
    /// How far along `axis` (unit) from `p` the pointer at `s` is; None when the axis points at the viewer.
    pub fn along(&self, p: Vec3, axis: Vec3, s: Vec2) -> Option<f32> {
        let (o, d) = self.ray(s);
        let (w, b) = (p - o, axis.dot(d));
        let k = 1.0 - b * b;
        (k > 1e-3).then(|| (b * d.dot(w) - axis.dot(w)) / k)
    }
    /// The ray (origin, unit direction) through screen point `s`.
    pub fn ray(&self, s: Vec2) -> (Vec3, Vec3) {
        let d = self.fwd + self.right * ((s.x - self.half.x) / self.f) - self.up * ((s.y - self.half.y) / self.f);
        (self.pos, d.normalize())
    }
    /// The line a..b on screen, cut where it passes behind the camera.
    pub fn segment(&self, a: Vec3, b: Vec3) -> Option<(Vec2, Vec2)> {
        const NEAR: f32 = 0.01;
        let (za, zb) = ((a - self.pos).dot(self.fwd), (b - self.pos).dot(self.fwd));
        if za < NEAR && zb < NEAR {
            return None;
        }
        let cut = |p: Vec3, q: Vec3, zp: f32, zq: f32| if zp < NEAR { p + (q - p) * ((NEAR - zp) / (zq - zp)) } else { p };
        Some((self.project(cut(a, b, za, zb))?.0, self.project(cut(b, a, zb, za))?.0))
    }
}

/// The crop box: centre, half-size along its own axes, and its turn about the vertical (y) axis.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct CropBox {
    pub c: Vec3,
    pub e: Vec3,
    pub yaw: f32,
}

impl CropBox {
    pub fn new(lo: Vec3, hi: Vec3) -> Self {
        Self { c: (lo + hi) / 2.0, e: (hi - lo) / 2.0, yaw: 0.0 }
    }
    pub fn rot(&self) -> Quat {
        Quat::from_rotation_y(self.yaw)
    }
    /// The box's own axis `a` (0 x, 1 y, 2 z) in the world.
    pub fn axis(&self, a: usize) -> Vec3 {
        let mut v = Vec3::ZERO;
        v[a] = 1.0;
        self.rot() * v
    }
    /// A point given in the box's own frame (centre at 0), in the world.
    pub fn world(&self, local: Vec3) -> Vec3 {
        self.c + self.rot() * local
    }
    /// Corner `k` (bits: x, y, z high).
    pub fn corner(&self, k: usize) -> Vec3 {
        let s = |bit: usize| if k & bit == 0 { -1.0 } else { 1.0 };
        self.world(Vec3::new(s(1) * self.e.x, s(2) * self.e.y, s(4) * self.e.z))
    }
    /// The middle of face (`axis`, `side`: 0 low, 1 high).
    pub fn face(&self, axis: usize, side: usize) -> Vec3 {
        self.c + self.axis(axis) * if side == 0 { -self.e[axis] } else { self.e[axis] }
    }
    /// Moves face (`axis`, `side`) to `to` along its axis (signed distance from the centre it had when
    /// `from` was taken), keeping the opposite face where it was.
    pub fn move_face(&mut self, from: &CropBox, axis: usize, side: usize, to: f32) {
        let dir = from.axis(axis);
        let sign = if side == 0 { -1.0 } else { 1.0 };
        let opposite = -sign * from.e[axis];
        let to = if side == 0 { to.min(opposite - 0.01) } else { to.max(opposite + 0.01) };
        self.e[axis] = (to - opposite).abs() / 2.0;
        self.c = from.c + dir * ((to + opposite) / 2.0);
    }
    pub fn contains(&self, p: Vec3) -> bool {
        let q = self.rot().inverse() * (p - self.c);
        q.abs().cmple(self.e).all()
    }
}

/// Kept splats outside the crop box.
pub fn outside_box(cloud: &Cloud, keep: &[bool], b: &CropBox) -> Vec<u32> {
    (0..cloud.pos.len()).filter(|&i| keep[i] && !b.contains(cloud.pos[i])).map(|i| i as u32).collect()
}

/// Kept splats fainter than `min_opacity` or bigger than `max_size`.
pub fn faint_or_huge(cloud: &Cloud, keep: &[bool], min_opacity: f32, max_size: f32) -> Vec<u32> {
    (0..cloud.pos.len())
        .filter(|&i| keep[i] && (cloud.opacity[i] < min_opacity || cloud.size[i] > max_size))
        .map(|i| i as u32)
        .collect()
}

/// The clean brush at `at` (canvas pixels, radius `r`). `through`: every splat under the brush;
/// otherwise only the front surface (splats near the nearest solid splat under each part of the
/// brush). `kept`: choose among kept splats (to delete) or among deleted ones (to bring back).
/// `whole`: a splat counts when its visible size (two of its largest scale, at most 4 brush radii)
/// reaches into the brush (long thin spikes mostly lie away from their centres); otherwise only when
/// its centre is under the brush (specks, without the fuzzy splats round them).
pub fn under_brush(cloud: &Cloud, keep: &[bool], view: &Projector, at: Vec2, r: f32, through: bool, kept: bool, whole: bool) -> Vec<u32> {
    let mut hits: Vec<(u32, Vec2, f32)> = Vec::new();
    for i in 0..cloud.pos.len() {
        if keep[i] != kept {
            continue;
        }
        if let Some((p, z)) = view.project(cloud.pos[i])
            && p.distance(at) <= r + if whole { (2.0 * cloud.size[i] * view.px_per_m(z)).min(4.0 * r) } else { 0.0 }
        {
            hits.push((i as u32, p, z));
        }
    }
    if through || hits.is_empty() {
        return hits.into_iter().map(|h| h.0).collect();
    }
    // Front only: the nearest solid splat per small cell of the brush, then whatever lies within
    // a few percent of that depth (or within the splat's own size of it).
    let cell = (r / 6.0).max(3.0);
    let n = ((2.0 * r / cell).ceil() as usize + 1).max(1);
    let key = |p: Vec2| {
        let c = ((p - at + Vec2::splat(r)) / cell).floor();
        (c.y.clamp(0.0, (n - 1) as f32) as usize) * n + c.x.clamp(0.0, (n - 1) as f32) as usize
    };
    let mut solid = vec![f32::MAX; n * n];
    let mut any = vec![f32::MAX; n * n];
    for &(i, p, z) in &hits {
        let k = key(p);
        any[k] = any[k].min(z);
        if cloud.opacity[i as usize] >= 0.3 {
            solid[k] = solid[k].min(z);
        }
    }
    hits.into_iter()
        .filter(|&(i, p, z)| {
            let k = key(p);
            let front = if solid[k] < f32::MAX { solid[k] } else { any[k] };
            z <= front + (0.03 * front).max(2.0 * cloud.size[i as usize])
        })
        .map(|h| h.0)
        .collect()
}

/// The surface under screen point `at`, or None over empty space: where the splats along the
/// pointer's ray, front to back, have covered half of the pixel (each splat's opacity there is its
/// opacity times its Gaussian at that distance from its centre). That is the depth the render shows,
/// and faint fog in front of a wall doesn't stop it.
pub fn pick(cloud: &Cloud, keep: &[bool], view: &Projector, at: Vec2) -> Option<Vec3> {
    let mut hits: Vec<(f32, f32)> = Vec::new();
    for i in 0..cloud.pos.len() {
        if !keep[i] {
            continue;
        }
        if let Some((p, z)) = view.project(cloud.pos[i]) {
            let sigma = (cloud.size[i] * view.f / z).max(0.5);
            let d2 = p.distance_squared(at);
            if d2 < 9.0 * sigma * sigma {
                let a = cloud.opacity[i] * (-0.5 * d2 / (sigma * sigma)).exp();
                if a > 0.01 {
                    hits.push((z, a.min(0.99)));
                }
            }
        }
    }
    hits.sort_by(|a, b| a.0.total_cmp(&b.0));
    let mut clear = 1.0;
    for (z, a) in hits {
        clear *= 1.0 - a;
        if clear <= 0.5 {
            let (o, d) = view.ray(at);
            return Some(o + d * (z / d.dot(view.fwd)));
        }
    }
    None
}

/// The box around most of the splats (1st to 99th percentile on each axis), a little larger.
pub fn bounds(cloud: &Cloud) -> (Vec3, Vec3) {
    let mut lo = Vec3::ZERO;
    let mut hi = Vec3::ZERO;
    for a in 0..3 {
        let mut v: Vec<f32> = cloud.pos.iter().map(|p| p[a]).filter(|x| x.is_finite()).collect();
        if v.is_empty() {
            continue;
        }
        v.sort_by(f32::total_cmp);
        let at = |q: f32| v[((v.len() - 1) as f32 * q) as usize];
        let (a0, a1) = (at(0.01), at(0.99));
        let pad = (a1 - a0) * 0.05;
        lo[a] = a0 - pad;
        hi[a] = a1 + pad;
    }
    (lo, hi)
}

/// The size below which `q` of the splats fall (for the filter's slider).
pub fn size_at(cloud: &Cloud, q: f32) -> f32 {
    let mut v = cloud.size.clone();
    if v.is_empty() {
        return 0.0;
    }
    v.sort_by(f32::total_cmp);
    v[((v.len() - 1) as f32 * q.clamp(0.0, 1.0)) as usize]
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ply(rows: &[[f32; 7]]) -> Vec<u8> {
        let mut b = format!(
            "ply\nformat binary_little_endian 1.0\ncomment test\nelement vertex {}\nproperty float x\nproperty float y\nproperty float z\nproperty float scale_0\nproperty float scale_1\nproperty float scale_2\nproperty float opacity\nend_header\n",
            rows.len()
        )
        .into_bytes();
        for r in rows {
            for v in r {
                b.extend_from_slice(&v.to_le_bytes());
            }
        }
        b
    }

    #[test]
    fn along_an_axis() {
        let pose = Pose { pos: [1.0, 1.0, 4.0], yaw: 0.3, pitch: -0.2, lens: 24.0 };
        let view = Projector::new(&pose, Vec2::new(800.0, 600.0));
        let p = Vec3::new(0.2, 0.1, 0.0);
        for axis in [Vec3::X, Vec3::Y, Vec3::Z] {
            let (s, _) = view.project(p + axis * 0.7).unwrap();
            assert!((view.along(p, axis, s).unwrap() - 0.7).abs() < 1e-3);
        }
    }

    #[test]
    fn pick_finds_the_solid_surface_behind_fog() {
        // A wall 3 m ahead and a faint splat 1 m ahead on the same line of sight.
        let mut pos = Vec::new();
        for x in -5..=5 {
            for y in -5..=5 {
                pos.push(Vec3::new(x as f32 * 0.05, y as f32 * 0.05, -3.0));
            }
        }
        pos.push(Vec3::new(0.0, 0.0, -1.0));
        let n = pos.len();
        let mut opacity = vec![0.9; n];
        opacity[n - 1] = 0.3;
        let cloud = Cloud { pos, opacity, size: vec![0.05; n] };
        let pose = Pose { pos: [0.0; 3], yaw: 0.0, pitch: 0.0, lens: 35.0 };
        let view = Projector::new(&pose, Vec2::new(400.0, 300.0));
        let p = pick(&cloud, &vec![true; n], &view, Vec2::new(200.0, 150.0)).unwrap();
        assert!((p.z + 3.0).abs() < 0.01 && p.x.abs() < 0.01, "{p}");
        // Off the wall: nothing.
        assert!(pick(&cloud, &vec![true; n], &view, Vec2::new(5.0, 5.0)).is_none());
    }

    #[test]
    fn reads_and_writes_kept_rows() {
        let dir = std::env::temp_dir().join(format!("memap-edit-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let src = dir.join("a.ply");
        std::fs::write(&src, ply(&[[0.0, 0.0, 0.0, -2.0, -1.0, -3.0, 0.0], [1.0, 2.0, 3.0, 0.0, 0.0, 0.0, 10.0], [5.0, 5.0, 5.0, 0.0, 0.0, 0.0, -10.0]])).unwrap();
        let c = read_cloud(&src).unwrap();
        assert_eq!(c.pos[1], Vec3::new(1.0, 2.0, 3.0));
        assert!((c.opacity[0] - 0.5).abs() < 1e-6 && c.opacity[1] > 0.99 && c.opacity[2] < 0.01);
        assert!((c.size[0] - (-1.0f32).exp()).abs() < 1e-6);
        let dst = dir.join("b.ply");
        assert_eq!(write_kept(&src, &dst, &[true, false, true]).unwrap(), 2);
        let d = read_cloud(&dst).unwrap();
        assert_eq!(d.pos, vec![Vec3::ZERO, Vec3::splat(5.0)]);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn undo_and_redo_strokes() {
        let mut e = Edits::new(5);
        assert!(e.change(vec![0, 1], true, true));
        assert!(e.change(vec![1, 2], true, true)); // same stroke; 1 already gone
        e.end_stroke();
        assert!(e.change(vec![4], true, false));
        assert_eq!(e.removed(), 4);
        assert!(e.undo());
        assert_eq!(e.removed(), 3);
        assert!(e.undo()); // the whole stroke at once
        assert_eq!(e.removed(), 0);
        assert!(e.redo());
        assert_eq!(e.keep, vec![false, false, false, true, true]);
        assert!(e.change(vec![0], false, false)); // brought back
        assert!(!e.redo()); // a new change clears redo
        assert_eq!(e.removed(), 2);
    }

    #[test]
    fn front_brush_stops_at_the_surface() {
        // A wall of solid splats at 5 m, and splats behind it at 8 m, all straight ahead.
        let mut pos = Vec::new();
        for x in -2..=2 {
            for y in -2..=2 {
                pos.push(Vec3::new(x as f32 * 0.05, y as f32 * 0.05, -5.0));
                pos.push(Vec3::new(x as f32 * 0.05, y as f32 * 0.05, -8.0));
            }
        }
        let n = pos.len();
        let cloud = Cloud { pos, opacity: vec![0.9; n], size: vec![0.01; n] };
        let keep = vec![true; n];
        let pose = Pose { pos: [0.0; 3], yaw: 0.0, pitch: 0.0, lens: 24.0 };
        let view = Projector::new(&pose, Vec2::new(800.0, 450.0));
        let at = Vec2::new(400.0, 225.0);
        let front = under_brush(&cloud, &keep, &view, at, 60.0, false, true, true);
        let all = under_brush(&cloud, &keep, &view, at, 60.0, true, true, true);
        assert!(!front.is_empty());
        assert!(front.iter().all(|&i| cloud.pos[i as usize].z == -5.0));
        assert!(all.len() > front.len() && all.iter().any(|&i| cloud.pos[i as usize].z == -8.0));
    }

    #[test]
    fn brush_reaches_long_splats_by_their_size() {
        // Two splats 5 m ahead, 80 px right of the brush centre: a long spike (1 m) and a small one (1 cm).
        let pose = Pose { pos: [0.0; 3], yaw: 0.0, pitch: 0.0, lens: 24.0 };
        let view = Projector::new(&pose, Vec2::new(800.0, 450.0));
        let off = 80.0 / view.px_per_m(5.0);
        let cloud = Cloud { pos: vec![Vec3::new(off, 0.0, -5.0), Vec3::new(off, 0.001, -5.0)], opacity: vec![0.9; 2], size: vec![1.0, 0.01] };
        let hit = under_brush(&cloud, &[true, true], &view, Vec2::new(400.0, 225.0), 30.0, true, true, true);
        assert_eq!(hit, vec![0]);
        // Centre only: neither centre is under the brush.
        assert!(under_brush(&cloud, &[true, true], &view, Vec2::new(400.0, 225.0), 30.0, true, true, false).is_empty());
    }

    #[test]
    fn crop_box_turns_and_moves_faces() {
        // A 4 x 2 x 2 box turned 90 degrees: its long side now runs along z.
        let mut b = CropBox::new(Vec3::new(-2.0, -1.0, -1.0), Vec3::new(2.0, 1.0, 1.0));
        b.yaw = std::f32::consts::FRAC_PI_2;
        assert!(b.contains(Vec3::new(0.0, 0.0, 1.8)));
        assert!(!b.contains(Vec3::new(1.8, 0.0, 0.0)));
        // Pull the high x face (now pointing along -z) out by 1: the low face stays put.
        let from = b;
        let low = b.face(0, 0);
        b.move_face(&from, 0, 1, 3.0);
        assert!((b.face(0, 0) - low).length() < 1e-5);
        assert!((b.e.x - 2.5).abs() < 1e-5);
        assert!(b.contains(Vec3::new(0.0, 0.0, -2.8)) && !b.contains(Vec3::new(0.0, 0.0, -3.2)));
    }

    #[test]
    fn box_and_filter() {
        let cloud = Cloud { pos: vec![Vec3::ZERO, Vec3::splat(3.0)], opacity: vec![0.9, 0.02], size: vec![0.01, 0.5] };
        let keep = vec![true, true];
        assert_eq!(outside_box(&cloud, &keep, &CropBox::new(Vec3::splat(-1.0), Vec3::splat(1.0))), vec![1]);
        assert_eq!(faint_or_huge(&cloud, &keep, 0.05, 1.0), vec![1]);
        assert_eq!(faint_or_huge(&cloud, &keep, 0.0, 0.1), vec![1]);
        assert!(faint_or_huge(&cloud, &keep, 0.0, 1.0).is_empty());
    }
}
