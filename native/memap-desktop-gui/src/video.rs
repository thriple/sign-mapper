//! Video export: renders a camera's path frame by frame and writes an H.264 MP4
//! (OpenH264, built from source, for the frames; Muxide for the file).

use crate::cams::Cam;
use crate::gpu::Req;
use anyhow::{Context, Result, bail};
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{Sender, channel};

pub enum Msg {
    Progress(f32),
    Done(Result<PathBuf, String>),
}

pub struct Settings {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
}

/// Starts the export on its own thread; set the returned flag to stop it.
pub fn export(cam: Cam, s: Settings, out: PathBuf, render: Sender<Req>, tx: Sender<Msg>, wake: impl Fn() + Send + 'static) -> Arc<AtomicBool> {
    let stop = Arc::new(AtomicBool::new(false));
    let flag = stop.clone();
    std::thread::Builder::new()
        .name("video".into())
        .spawn(move || {
            let r = write(&cam, &s, &out, &render, &flag, &mut |p| {
                let _ = tx.send(Msg::Progress(p));
                wake();
            });
            if r.is_err() {
                let _ = std::fs::remove_file(&out);
            }
            let _ = tx.send(Msg::Done(r.map(|_| out).map_err(|e| format!("{e:#}"))));
            wake();
        })
        .expect("video thread");
    stop
}

/// The frame times (seconds along the path at speed 1) for a video at `fps`.
pub fn frame_times(cam: &Cam, fps: u32) -> Vec<f32> {
    let secs = cam.length() / cam.speed.max(0.01);
    let n = (secs * fps as f32).round() as usize + 1;
    (0..n).map(|i| (i as f32 / fps as f32 * cam.speed).min(cam.length())).collect()
}

fn write(cam: &Cam, s: &Settings, out: &std::path::Path, render: &Sender<Req>, stop: &AtomicBool, progress: &mut dyn FnMut(f32)) -> Result<()> {
    use openh264::encoder::{BitRate, Encoder, EncoderConfig, FrameRate, FrameType};
    use openh264::formats::{RgbaSliceU8, YUVBuffer};

    let (w, h) = (s.width & !1, s.height & !1);
    let bps = ((w * h) as f64 * s.fps as f64 * 0.2).min(80e6) as u32;
    let config = EncoderConfig::new().bitrate(BitRate::from_bps(bps)).max_frame_rate(FrameRate::from_hz(s.fps as f32));
    let mut enc = Encoder::with_api_config(openh264::OpenH264API::from_source(), config).context("Starting the video encoder")?;
    let file = std::io::BufWriter::new(std::fs::File::create(out).with_context(|| format!("Creating {}", out.display()))?);
    let mut mux = muxide::api::MuxerBuilder::new(file).video(muxide::api::VideoCodec::H264, w, h, s.fps as f64).build()?;

    let times = frame_times(cam, s.fps);
    let mut bits = Vec::new();
    for (i, t) in times.iter().enumerate() {
        if stop.load(Ordering::Relaxed) {
            bail!("Cancelled");
        }
        let (reply, rx) = channel();
        let pose = cam.at(*t);
        render.send(Req::Frame { camera: pose.camera(w, h), size: glam::uvec2(w, h), reply }).ok().context("The renderer stopped")?;
        let rgba = rx.recv().context("The renderer stopped")?;
        let yuv = YUVBuffer::from_rgb_source(RgbaSliceU8::new(&rgba, (w as usize, h as usize)));
        let frame = enc.encode(&yuv)?;
        bits.clear();
        frame.write_vec(&mut bits);
        if !bits.is_empty() {
            let key = matches!(frame.frame_type(), FrameType::IDR | FrameType::I);
            mux.write_video(i as f64 / s.fps as f64, &bits, key)?;
        }
        progress((i + 1) as f32 / times.len() as f32);
    }
    mux.finish()?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::cams::{Cam, Pose};

    #[test]
    fn frames_cover_the_path() {
        let p = Pose { pos: [0.0; 3], yaw: 0.0, pitch: 0.0, lens: 24.0 };
        let mut c = Cam::new("c".into(), p);
        c.toggle_key(0.0, p, 0.01);
        c.toggle_key(2.0, p, 0.01);
        let t = frame_times(&c, 30);
        assert_eq!(t.len(), 61);
        assert_eq!(*t.last().unwrap(), 2.0);
        c.speed = 2.0;
        assert_eq!(frame_times(&c, 30).len(), 31);
    }

    /// Renders a short video of the splats in `MEMAP_TEST_PLY` to `MEMAP_TEST_MP4` (needs a GPU).
    #[test]
    #[ignore]
    fn writes_a_video() {
        let (Ok(ply), Ok(out)) = (std::env::var("MEMAP_TEST_PLY"), std::env::var("MEMAP_TEST_MP4")) else { return };
        let r = crate::gpu::Renderer::start(|| {});
        r.send(Req::Load(ply.into()));
        let crate::gpu::Reply::Loaded { center, radius, .. } = r.rx.recv().unwrap() else { panic!("not loaded") };
        let v = crate::cams::View::around(center, radius);
        let mut c = Cam::new("c".into(), v.pose);
        c.toggle_key(0.0, v.pose, 0.01);
        let mut v2 = v;
        v2.orbit(0.8, 0.1);
        c.toggle_key(1.0, v2.pose, 0.01);
        let (tx, rx) = channel();
        export(c, Settings { width: 640, height: 360, fps: 24 }, out.clone().into(), r.sender(), tx, || {});
        loop {
            if let Msg::Done(d) = rx.recv().unwrap() {
                d.unwrap();
                break;
            }
        }
        assert!(std::fs::metadata(out).unwrap().len() > 1000);
    }
}
