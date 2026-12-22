//! Splat PLY files as Brush writes them (binary little-endian, one vertex element, every property a
//! float), read whole so rows can be split, added and joined by property name.

use anyhow::{Context, Result, bail};
use std::io::{BufRead, BufReader, Read, Write};
use std::path::Path;

#[derive(Clone)]
pub struct Ply {
    /// Header lines before `element vertex` (format, comments).
    pub head: Vec<String>,
    pub names: Vec<String>,
    /// Rows of `names.len()` floats.
    pub data: Vec<f32>,
}

impl Ply {
    pub fn empty_like(other: &Ply) -> Ply {
        Ply { head: other.head.clone(), names: other.names.clone(), data: Vec::new() }
    }

    pub fn read(path: &Path) -> Result<Ply> {
        let mut r = BufReader::with_capacity(1 << 20, std::fs::File::open(path).with_context(|| format!("Opening {}", path.display()))?);
        let (mut head, mut names, mut count) = (Vec::new(), Vec::new(), None);
        let mut line = String::new();
        loop {
            line.clear();
            if r.read_line(&mut line)? == 0 {
                bail!("{}: the PLY header has no end", path.display());
            }
            let words: Vec<&str> = line.split_whitespace().collect();
            match words.as_slice() {
                ["end_header"] => break,
                ["element", "vertex", n] if count.is_none() => count = Some(n.parse::<usize>()?),
                ["element", ..] => bail!("{}: more than one PLY element", path.display()),
                ["property", "float" | "float32", name] => names.push(name.to_string()),
                ["property", ..] => bail!("{}: a PLY property that isn't a float", path.display()),
                ["format", f, ..] if *f != "binary_little_endian" => bail!("{}: not a binary little-endian PLY", path.display()),
                _ if count.is_none() => head.push(line.trim_end().to_string()),
                _ => {}
            }
        }
        let n = count.context("the PLY has no splats")? * names.len();
        let mut bytes = vec![0u8; n * 4];
        r.read_exact(&mut bytes)?;
        let data = bytes.chunks_exact(4).map(|b| f32::from_le_bytes([b[0], b[1], b[2], b[3]])).collect();
        Ok(Ply { head, names, data })
    }

    pub fn write(&self, path: &Path) -> Result<()> {
        let tmp = path.with_extension("ply.tmp");
        {
            let mut w = std::io::BufWriter::new(std::fs::File::create(&tmp)?);
            for l in &self.head {
                writeln!(w, "{l}")?;
            }
            writeln!(w, "element vertex {}", self.len())?;
            for n in &self.names {
                writeln!(w, "property float {n}")?;
            }
            writeln!(w, "end_header")?;
            let mut bytes = Vec::with_capacity(self.data.len() * 4);
            for v in &self.data {
                bytes.extend_from_slice(&v.to_le_bytes());
            }
            w.write_all(&bytes)?;
            w.flush()?;
        }
        std::fs::rename(&tmp, path)?;
        Ok(())
    }

    pub fn len(&self) -> usize {
        self.data.len() / self.names.len().max(1)
    }

    pub fn col(&self, name: &str) -> Option<usize> {
        self.names.iter().position(|n| n == name)
    }

    pub fn row(&self, i: usize) -> &[f32] {
        let k = self.names.len();
        &self.data[i * k..(i + 1) * k]
    }

    pub fn push(&mut self, row: &[f32]) {
        self.data.extend_from_slice(row);
    }

    /// Appends `other`'s rows, matching properties by name (missing ones are 0).
    pub fn append(&mut self, other: &Ply) {
        let map: Vec<Option<usize>> = self.names.iter().map(|n| other.col(n)).collect();
        for i in 0..other.len() {
            let r = other.row(i);
            for m in &map {
                self.data.push(m.map_or(0.0, |j| r[j]));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_and_append_by_name() {
        let dir = std::env::temp_dir().join(format!("memap-ply-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let a = Ply { head: vec!["ply".into(), "format binary_little_endian 1.0".into()], names: vec!["x".into(), "y".into()], data: vec![1.0, 2.0, 3.0, 4.0] };
        a.write(&dir.join("a.ply")).unwrap();
        let back = Ply::read(&dir.join("a.ply")).unwrap();
        assert_eq!(back.len(), 2);
        assert_eq!(back.data, a.data);
        let b = Ply { head: a.head.clone(), names: vec!["y".into(), "z".into()], data: vec![9.0, 8.0] };
        let mut c = back.clone();
        c.append(&b);
        assert_eq!(c.row(2), &[0.0, 9.0]);
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
