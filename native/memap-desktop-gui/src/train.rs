//! Training in this program, on its own thread, showing the splats live as they train.

use crate::gpu::Req;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::Sender;
use std::sync::Arc;
use std::time::{Duration, Instant};

pub enum Msg {
    Progress(memap_splat::Progress),
    /// Training ended: Ok(true) finished, Ok(false) cancelled (`checkpoint.ply` in the run folder holds where it got to).
    Done(Result<bool, String>),
}

pub struct Training {
    stop: Arc<AtomicBool>,
}

impl Training {
    /// Trains the dataset in `dataset` (transforms.json) into `out` with `settings` (memap-splat JSON),
    /// sending the splats to the renderer a few times a second when `live`.
    pub fn start(dataset: PathBuf, out: PathBuf, settings: String, live: bool, render: Sender<Req>, tx: Sender<Msg>, wake: impl Fn() + Send + 'static) -> Self {
        let stop = Arc::new(AtomicBool::new(false));
        let flag = stop.clone();
        std::thread::Builder::new()
            .name("splat-train".into())
            .spawn(move || {
                let result = (|| -> anyhow::Result<bool> {
                    let settings = memap_splat::Settings::from_json(&settings)?;
                    let rt = tokio::runtime::Builder::new_current_thread().enable_all().build()?;
                    let mut last = Instant::now() - Duration::from_secs(1);
                    let outcome = rt.block_on(memap_splat::train_with(&dataset, &out, &settings, &mut |p, splats| {
                        let stop = flag.load(Ordering::Relaxed);
                        // On a stop, the last step too: the window records where training got to.
                        if stop || last.elapsed() > Duration::from_millis(300) || p.iter == p.total || p.loss.is_some() {
                            if live && last.elapsed() > Duration::from_millis(300) {
                                let _ = render.send(Req::Set(splats.clone()));
                                last = Instant::now();
                            }
                            let _ = tx.send(Msg::Progress(p));
                            wake();
                        }
                        !stop
                    }))?;
                    Ok(outcome == memap_splat::Outcome::Finished)
                })();
                let _ = tx.send(Msg::Done(result.map_err(|e| format!("{e:#}"))));
                wake();
            })
            .expect("training thread");
        Self { stop }
    }

    pub fn cancel(&self) {
        self.stop.store(true, Ordering::Relaxed);
    }
}
