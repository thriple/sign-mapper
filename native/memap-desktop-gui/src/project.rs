//! A view folder: the shared 3D view (<scan name>.html, splats.ply, …) with its `project/` folder, which
//! holds the prepared scan, `stats.json` (what preparing found), `project.json` (training runs; the
//! same file the Kotlin side's Train more reads), `cameras.json` and `loss.json` (photo error by step).

use crate::cams::Cam;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::path::{Path, PathBuf};

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Run {
    /// "quick" / "good" / "best", or "more" / "more-sharpen".
    pub kind: String,
    pub steps: u32,
    pub seconds: f32,
    pub splats: u32,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Runs {
    #[serde(default = "one")]
    pub version: u32,
    pub max_splats: u32,
    pub runs: Vec<Run>,
}

fn one() -> u32 {
    1
}

impl Runs {
    pub fn steps(&self) -> u32 {
        self.runs.iter().map(|r| r.steps).sum()
    }
    pub fn seconds(&self) -> f32 {
        self.runs.iter().map(|r| r.seconds).sum()
    }
    pub fn splats(&self) -> u32 {
        self.runs.last().map_or(0, |r| r.splats)
    }
}

/// A measured line, its ends in scan metres, or a video's units (`project/measures.json`).
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
pub struct Line {
    pub a: [f32; 3],
    pub b: [f32; 3],
}

/// How a view's units relate to metres: a phone scan's are metres; a video's are anyone's guess
/// until the user gives one real length (Measure).
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub enum Size {
    #[default]
    Scan,
    Video(Option<f32>),
}

pub struct Folder {
    pub view: PathBuf,
}

impl Folder {
    pub fn project(&self) -> PathBuf {
        self.view.join("project")
    }
    pub fn splats(&self) -> PathBuf {
        self.view.join("splats.ply")
    }
    pub fn has_splats(&self) -> bool {
        self.splats().is_file()
    }
    pub fn name(&self) -> String {
        self.stats().get("name").and_then(Value::as_str).map(str::to_owned).unwrap_or_else(|| {
            self.view.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default()
        })
    }
    pub fn stats(&self) -> Value {
        read_json(&self.project().join("stats.json")).unwrap_or(Value::Null)
    }
    pub fn runs(&self) -> Option<Runs> {
        read_json(&self.project().join("project.json"))
    }
    pub fn save_runs(&self, r: &Runs) -> std::io::Result<()> {
        write_json(&self.project().join("project.json"), r)
    }
    pub fn cameras(&self) -> Vec<Cam> {
        read_json(&self.project().join("cameras.json")).unwrap_or_default()
    }
    pub fn save_cameras(&self, c: &[Cam]) -> std::io::Result<()> {
        write_json(&self.project().join("cameras.json"), &c)
    }
    pub fn measures(&self) -> Vec<Line> {
        read_json(&self.project().join("measures.json")).unwrap_or_default()
    }
    pub fn save_measures(&self, m: &[Line]) -> std::io::Result<()> {
        write_json(&self.project().join("measures.json"), &m)
    }
    /// Photo error by step, over every run so far.
    pub fn loss(&self) -> Vec<(u32, f32)> {
        read_json(&self.project().join("loss.json")).unwrap_or_default()
    }
    pub fn save_loss(&self, l: &[(u32, f32)]) -> std::io::Result<()> {
        write_json(&self.project().join("loss.json"), &l)
    }
    /// The sky sphere picture (Outdoor scans with sky in view), whether or not it is switched on.
    pub fn sky_picture(&self) -> Option<PathBuf> {
        Some(self.project().join("sky.jpg")).filter(|p| p.is_file())
    }
    /// The scan's "sky" switch (on unless turned off).
    pub fn sky_on(&self) -> bool {
        read_json::<Value>(&self.project().join("scan.json")).and_then(|v| v["sky"].as_bool()).unwrap_or(true)
    }
    /// The sky to draw behind the splats: the picture when the switch is on.
    pub fn sky(&self) -> Option<PathBuf> {
        self.sky_picture().filter(|_| self.sky_on())
    }
    /// The view's size: metres in one of its units, known for scans, set by the user for videos.
    pub fn size(&self) -> Size {
        let v = read_json::<Value>(&self.project().join("scan.json")).unwrap_or(Value::Null);
        match (v["source"] == "video", v["metresPerUnit"].as_f64()) {
            (false, _) => Size::Scan,
            (true, m) => Size::Video(m.map(|m| m as f32)),
        }
    }
    pub fn save_size(&self, metres_per_unit: f32) -> std::io::Result<()> {
        self.set_scan_key("metresPerUnit", metres_per_unit.into())
    }
    /// Keeps the light share a training found (`memap_splat::LIGHT_NAME` in `out`), for [`add_scope_light`].
    pub fn save_scope_share(&self, out: &Path) {
        if let Some(share) = read_json::<Value>(&out.join(memap_splat::LIGHT_NAME)).and_then(|v| v["share"].as_f64()) {
            let _ = self.set_scan_key("scopeShare", share.into());
        }
    }
    /// Sets switches in the prepared scan's scan.json ("farFill", "sky": what the view and training use).
    pub fn set_scan_flag(&self, key: &str, on: bool) -> std::io::Result<()> {
        self.set_scan_key(key, Value::Bool(on))
    }
    fn set_scan_key(&self, key: &str, value: Value) -> std::io::Result<()> {
        let path = self.project().join("scan.json");
        let mut v: Value = read_json(&path).unwrap_or(Value::Null);
        if let Some(o) = v.as_object_mut() {
            o.insert(key.into(), value);
            write_json(&path, &v)?;
        }
        Ok(())
    }
}

/// Videos may be lit by a light on the camera (an endoscope's): the trainer then learns how strong it
/// is in each picture, off included. 2 is the usual distance to the subject (video.py's NOMINAL_M).
/// `go_on`: the training continues from splats an earlier one made, with the share it found.
pub fn add_scope_light(project: &Path, settings: &mut Value, go_on: bool) {
    let scan = read_json::<Value>(&project.join("scan.json")).unwrap_or(Value::Null);
    if scan["source"] == "video" {
        settings["scope-light"] = 2.0.into();
        if let Some(share) = scan["scopeShare"].as_f64().filter(|_| go_on) {
            settings["scope-share"] = share.into();
        }
    }
}

pub fn read_json<T: for<'a> Deserialize<'a>>(p: &Path) -> Option<T> {
    serde_json::from_slice(&std::fs::read(p).ok()?).ok()
}

pub fn write_json<T: Serialize + ?Sized>(p: &Path, v: &T) -> std::io::Result<()> {
    let tmp = p.with_extension("tmp");
    std::fs::write(&tmp, serde_json::to_vec_pretty(v).map_err(std::io::Error::other)?)?;
    std::fs::rename(tmp, p)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_kotlin_project_json() {
        let r: Runs = serde_json::from_str(r#"{"version":1,"maxSplats":600000,"runs":[{"kind":"good","steps":15000,"seconds":812.5,"splats":580000}]}"#).unwrap();
        assert_eq!(r.steps(), 15000);
        assert_eq!(r.splats(), 580000);
        let back = serde_json::to_string(&r).unwrap();
        assert!(back.contains("\"maxSplats\":600000"));
    }

    #[test]
    fn only_videos_get_the_scope_light() {
        let dir = std::env::temp_dir().join(format!("memap-scope-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let settings = |scan: &str, go_on: bool| {
            std::fs::write(dir.join("scan.json"), scan).unwrap();
            let mut s = serde_json::json!({});
            add_scope_light(&dir, &mut s, go_on);
            s.to_string()
        };
        assert_eq!(settings(r#"{"name":"Desk"}"#, false), "{}");
        assert_eq!(settings(r#"{"source":"video"}"#, true), r#"{"scope-light":2.0}"#);
        assert_eq!(settings(r#"{"source":"video","scopeShare":0.5}"#, true), r#"{"scope-light":2.0,"scope-share":0.5}"#);
        // Trained again from the start: found anew.
        assert_eq!(settings(r#"{"source":"video","scopeShare":0.5}"#, false), r#"{"scope-light":2.0}"#);
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
